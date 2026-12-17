# Validator 設計：任務安全閘門（Task Safety Gate）

> 狀態：設計稿（2026-12-15），尚未實作。上層架構見 [TARGET_ARCHITECTURE.md](TARGET_ARCHITECTURE.md) 6.1；
> 現有 M1 授權的測試紀錄見 [M1_AUTHORIZATION_TEST.md](M1_AUTHORIZATION_TEST.md)。

## 1. 定位

Validator 是**派送前的安全閘門**：判斷一個任務能不能被派送、執行。它**不驗證任務結果**，也不需要理解每一種任務的內容。

要防的三種情況：

| # | 情況 | 例子 |
|---|---|---|
| 1 | 惡意節點派送任務 | 被入侵的節點或 broker 派送沒有授權、超出權限、具攻擊性的任務 |
| 2 | AI 派送做不到的任務 | AI 誤判設備或工具的能力，派出不可能完成的任務 |
| 3 | AI 派送危險的任務 | 可能損壞設備、危害人員、外洩資料、不可逆的操作 |

不在範圍內：任務結果是否正確、設備的硬體安全聯鎖（PLC 等，永遠不能由網路上的核准取代）。

## 2. 設計原則

1. **判斷必須確定**：同一個任務，每台 Validator 用同樣的鏈上政策，要得到同樣的等級與結論，簽章才能形成共識。
2. **安全底線在鏈上、由治理投票修改**：等級表、門檻都在鏈上；AI、broker、任何單一節點都改不了。
3. **只能加嚴，不能放寬**：發起者（包含 AI）不能填等級；AI 可以建議「多做哪些檢查」，Policy 只接受比底線嚴的組合。
   各台 Validator、設備可以比鏈上政策嚴，不能比較鬆。
4. **設備是最後一關**：Validator 全部同意，設備仍可依本地安全政策拒絕。
5. **每個決定都有 TPM 簽名的理由**：通過是簽章；拒絕是簽過名的拒絕聲明。中間的 broker 無法偽造或隱瞞。
6. **不信任中間節點**：broker、轉送節點、accounting server（Pi）只負責傳遞。
7. **漸進上線**：每個新檢查都有 off／log／enforce，先 log 觀察，再 enforce。

## 3. 風險等級

| 等級 | 性質 | 例子 | Validator 要求 | 人工 |
|---|---|---|---|---|
| L0 | 唯讀、無副作用 | 查狀態、讀感測器 | 網域過半數（現行 3/5） | 不需要 |
| L1 | 一般、可逆 | getFile、分析資料 | 網域過半數 | 不需要 |
| L2 | 可能影響設備或服務 | 修改設備參數、寫入檔案 | 4/5（BFT：n=5 容許 1 台惡意） | 不需要（可設定） |
| L3 | 人身安全、重大設備、不可逆 | 控制機械、刪除資料、更新程式 | 4/5，且必須經過 REVIEW | **必須** |

- 等級**由服務名稱（之後加參數規則）查鏈上政策得出**，發起者不能指定、不能降低。
- **政策表裡沒有的服務一律當作 L3**（失敗時偏向安全）。所以 enforce 前要先把現有服務都登記進去。

## 4. 審核流程

```
發起節點（人、排程或 AI）
  │ 本機 API；requestId 由發起者產生，放進 TPM 發起憑據
  ▼
Broker：選執行節點、請 Validator 審核（只負責傳遞）
  │ SignRelay 沿既有連線轉送
  ▼
每台 Validator 獨立執行審核（同一套程式、同一份鏈上政策）
  ├─ 1. 查等級：鏈上 ServicePolicy（服務 → 等級、門檻、是否需要 REVIEW）
  ├─ 2. 依序執行檢查模組，每個回傳 PASS / REJECT / REVIEW（附理由）
  │      ├─ Authorization：TPM 簽章、發起者角色、期限、nonce（現有的檢查）
  │      ├─ Capability（之後）：比對目標設備 TPM 簽過的能力清單
  │      └─ Safety（之後）：參數範圍、禁止的組合
  ├─ 3. 合併：任一 REJECT → REJECT；否則任一 REVIEW → REVIEW；否則 PASS
  └─ 4. PASS → TPM 簽授權憑證；REJECT → TPM 簽拒絕聲明；REVIEW → 等這台的操作者核准
  ▼
Broker 收集：簽章數 ≥ 該等級的門檻 → 派送；否則回報 REFUSED（附各台的拒絕聲明）
  ▼
Worker（設備）
  ├─ 自己查鏈：Validator 名單、該服務的等級與門檻、每個簽章、taskDigest、期限、nonce
  ├─ 本地安全政策：這台禁止的服務或參數、這台接受的最高等級
  └─ 通過才執行；留下紀錄
```

### REVIEW（人工核准）
- 任務停在 `AWAITING_APPROVAL`，有期限（例如 30 分鐘），逾時就取消。
- 核准 = **操作者在自己那台 Validator 的本機頁面**（類似 gov-ui，經 SSH 通道）按核准，該台才補簽。
  簽章裡標記「經人工審核」，Worker 可以計算經人工審核的簽章數。
- **不做中央的一鍵放行**，否則會變成新的單點。

## 5. 元件與介面

| 元件 | 職責 | 位置 | 狀態 |
|---|---|---|---|
| Policy（ServicePolicy 合約） | 服務 → 等級、各等級門檻、是否需要 REVIEW；版本號 | 鏈上，治理投票修改 | 新增 |
| 決策介面 | `審核(任務, 事實) → PASS / REJECT / REVIEW + 理由` | Validator（AuthorizationService） | 新增：把現有檢查搬進來 |
| 檢查模組 | Authorization（現有）、Capability、Safety；可插拔 | Validator | Authorization 已有，其餘之後做 |
| Validator Network | 獨立審核、TPM 簽章、依等級的門檻 | 現有 M1（SignRelay、ValidatorRegistry） | 擴充門檻 |
| 本地安全政策 | 這台禁止的服務或參數、最高等級 | Worker 的 env.json（不會被自動更新覆蓋） | 新增 |

### 授權憑證 V2（`HIBA-AUTH-V2`）
在 V1（服務、taskDigest、nonce、期限、名單版本、門檻）之外，加上：
- `level`：Validator 依鏈上政策算出的等級，簽章涵蓋它。
- `policyVersion`：用的是哪一版政策；Worker 用同一版重新計算，不一致就拒絕。
- 每個 Validator 簽章附 `reviewed`（是否經人工核准）。

新舊版混用：V2 欄位放在任務 Map 裡，舊版節點會忽略；Worker 收到 V1 憑證時照舊驗證，並視為 L1。

### 拒絕聲明
`{憑證 ID, taskDigest, 拒絕的 Validator EK, 理由, 時間}` + TPM 簽章，由 broker 原樣轉回發起者，
發起者自己驗證；`/api/tasks` 與網頁顯示是哪台、為什麼拒絕。

### 任務狀態
現有 `DISTRIBUTING, WAITING, MERGING, DONE, FAILED, TIMEOUT, CANCELLED`，新增：
`AUTHORIZING`（收集簽章中）、`REFUSED`（審核不通過，和執行失敗分開）、`AWAITING_APPROVAL`（等人工核准）。

## 6. 現況與差距

| 項目 | 現況 | 要做的 |
|---|---|---|
| 發起者身分、角色 | TPM 發起憑據＋鏈上 InitiatorRegistry（initiatorCheck log／enforce） | 搬進決策介面 |
| 任務內容綁定、防重放 | taskDigest、nonce | requestId 放進發起憑據 |
| Validator 共識 | 網域過半數，SignRelay 轉送 | 依等級提高門檻 |
| Worker 自己驗證 | 有 | 加上等級、政策版本、本地安全政策 |
| 服務限制 | 各台 env.json `allowedServices`（寫死） | 改由鏈上政策；`allowedServices` 留作本地加嚴 |
| 拒絕理由 | 只在 broker 的 log | TPM 簽的拒絕聲明、`REFUSED` |
| 人工核准 | 沒有 | REVIEW 流程 |
| 能力、安全檢查 | 沒有 | 之後的檢查模組 |

## 7. 實作階段

前提：發版簽章（jar 簽章，第 1 階段）已部署兩次並確認生效。

| 階段 | 內容 | 上線方式 |
|---|---|---|
| 2a | 決策介面（`Decision`、`TaskCheck`，`addCheck` 掛新模組）；現有檢查搬進來；TPM 簽名的拒絕聲明（`Refusal`，HTTP 403 與轉送回覆都帶）；`REFUSED`、`AUTHORIZING`；`/api/tasks` 的 `authorization` 欄位（requestId 已在發起憑據裡） | 行為不變，只多出理由與狀態（**已實作，2026-12-15**） |
| 2b | ServicePolicy 合約（`hiba-core/contract/ServicePolicy.sol`，`deploy/besu/deploy_policy.sh`）＋治理提案（/gov 與 `hiba_ctl gov level／unlist／rule／review-timeout`）；部署時登記現有 7 個服務的等級；broker 依政策評估收到的簽章，記在 `/api/tasks` 的 `authorization.policy` | log：只記錄「這個任務是幾級、依新規則會不會通過」，不影響派送（**已實作，2026-12-16**）。憑證 V2 移到 2d：等所有節點都看得懂 V2 之後才開始送，避免換版期間舊版 Validator 驗不過 |
| 2b+ | 本機執行的授權缺口（見第 9 節）：broker 分給自己的任務也收集 Validator 簽章並自己驗證（`Authorization.localExecution`）；發起節點自己處理的請求記錄政策等級 | log → enforce（**已實作，2026-12-17**） |
| 2c | Worker 本地安全政策 | log → enforce |
| 2d | 依等級的門檻（L2、L3 用 4/5）；REVIEW 與 `AWAITING_APPROVAL`；本機核准頁 | log → enforce |
| 之後 | Capability（設備 TPM 簽的能力清單）、Safety（參數規則）檢查模組；AI 派送 | 有實際需求時再做 |

## 8. 決定（2026-12-16，之後可以投票修改）

| # | 項目 | 決定 |
|---|---|---|
| 1 | 7 個服務的等級 | L0 BlockchainFileIntegrity（只比對雜湊）；L1 getFile、getModel；L2 trainDeepModel（大量運算）、BlockchainFileProtect（寫入鏈上）；L3 NTP（改系統時間，影響簽章期限與防重放）、InitializeDevice（刪除 log 與收到的檔案，無法復原） |
| 2 | L3 要幾人核准 | 至少 1 人（目前只有一位操作者；合約規定 L3 至少 1 人，投票也不能改成 0） |
| 3 | 人工核准期限 | 10 分鐘，逾時取消（合約允許 60 秒～7 天） |
| 4 | 分不分網域 | 全網一份；門檻仍以執行節點所屬網域的 Validator 數計算 |
| 5 | 本地安全政策怎麼改 | 只由該台的 root 改 env.json，不另外做網頁（少一個可被攻擊的入口） |

等級規則（合約預設）：L0、L1 需要 floor(n/2)+1（5 台要 3 台）；L2、L3 需要 floor(2n/3)+1（5 台要 4 台）。
高等級的規則不能比低等級鬆，由合約檢查。

## 9. 本機執行的授權缺口（2026-12-17）

**發現經過**：工廠總覽頁經 getData 讀 173 的 QMS 時，任務紀錄的 `authorization` 是 null。

**原因**：只有 broker 派給別台的任務會附授權憑證（`DistributionThreadExecutor` 呼叫 `attach()`，執行節點在
`ClientChannelHandlers.checkAuthorization` 用 `verify()` 自己驗證）。另外兩條路完全不檢查：

| 路徑 | 例子 | 以前 | 現在 |
|---|---|---|---|
| B：broker 分給自己（`DistributionThreadExecutor.handleLocalTask`） | 205 讀 173 的 QMS、讀 11 的 MES；對 173 發起 InitializeDevice | 不檢查：遠端發起者繞過發起者角色、Validator 共識、政策等級 | 和派給別台一樣：附發起憑據、替自己收集 Validator 簽章、自己驗證（`AuthorizationService.authorizeLocal`）；結果記在 `/api/tasks` |
| A：發起節點自己就能處理（`App.sendRequest` 的「Local can handle」） | 205 讀自己的 WMS | 不檢查 | 仍不檢查，記錄政策等級（`noteInitiatorLocal`）；L2、L3 記成 WARN |

**設定**：env.json `Authorization.localExecution`：`off`（舊行為）／`log`（預設：照常執行，記錄驗證結果）／`enforce`（驗證不過就不執行，
回 `authorizationRejected`）。不會比 `mode` 嚴（mode=log 時最多 log）。log 觀察約 1 天、確認沒有誤擋再改 enforce。

**A 為什麼暫時不擋**：HTTP 入口只接受本機連線，能發起的只有這台上的程式，它本來就能直接操作這台的系統，所以 L0、L1 擋了也沒有意義。
但 AI 在節點上「對自己發 L2、L3 任務」不該繞過人工核准（第 1 節的情況 3）。目前本機請求沒有取得授權憑證的路
（發起節點不一定連得到 Validator，例如廠區網路的 11、12），而 BlockchainFileProtect（L2）常在本機執行，
現在就擋會讓它無法使用。所以 A 的 L2、L3 留到第 2d 階段，和本機核准頁一起做。

**代價**：broker 本機執行的任務多一輪簽章（約 1 秒；Validator 連不到時最多等 `signTimeoutMs`）。
