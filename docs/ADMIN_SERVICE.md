# HiBA 管理服務（第一版）

讓操作者在一台節點下管理指令，沿著 HiBA 既有的連線送到任何節點，**包括 NAT 後面、SSH 連不到的節點**。
完整目標見 `TARGET_ARCHITECTURE.md` 6.2；第一版先用簡化的方式取代「操作者登記上鏈」與「高風險操作要 Validator 核准」。

## 1. 流程

```
hiba_ctl.sh admin 12 restart
  └─ ssh 到操作者節點（173）→ curl localhost:8092/admin（只接受本機）
       └─ 173 用 TPM 簽 AdminCommand（操作、參數、目標 EK、commandId、有效期限）
            └─ AdminRequest 沿 broker／client 連線轉送（173 → 11 → 12，做法同 M1 的 SignRelay）
                 └─ 12：驗證 → 執行 → AdminResponse 沿原路回到 173 → 回給 hiba_ctl
```

## 2. 目標節點的驗證（`AdminService.verify`）

| 檢查 | 不通過時 |
|---|---|
| env.json `Management.operators` 有設定 | 停用：只轉送，不執行 |
| 操作是 `status`、`log`、`getfile`、`restart` 之一 | 拒絕（不提供任意 shell 指令） |
| 目標是自己的 EK；`*`（所有節點）只能用 `status`、`log` | 拒絕 |
| 操作者 EK 在 `operators` 名單（至少前 16 字） | 拒絕 |
| 沒過期、不是未來時間、有效期不超過 10 分鐘 | 拒絕 |
| `restart` 時 `allowRestart` 不是 false | 拒絕 |
| 操作者 EK 在鏈上登記，簽章對得上鏈上公鑰 | 拒絕 |
| 同一個 commandId 只處理一次 | 忽略（防重放、防重複轉送） |

轉送的節點不需要被信任：它改不了指令（簽章會不符），最多只能不轉送。
結果在回程經過的每一跳都有 TLS 與 TPM 訊息簽章，但沒有目標節點的端到端簽章（第一版）。

## 3. 操作

| 操作 | 參數 | 結果 |
|---|---|---|
| `status` | — | jar 版本、選舉角色、上層位址、下層節點、執行時間、channelTls |
| `log` | `grep`（正規表示式，最長 200 字）、`lines`（1～200，預設 20） | hiba.log 最後幾行符合的訊息（時間、等級、內容） |
| `getfile` | `fileName` | 在目標節點本機送一次 getFile，回傳結果 |
| `restart` | — | 先回覆，3 秒後結束 HiBA，由 systemd（`Restart=always`）重新啟動 |

每個指令在目標節點寫 `[Admin] Executing …` 或 `[Admin] Rejected …`，在操作者節點寫 `[Admin] Issued …`。

## 4. 設定

每台節點的 env.json（不會被自動更新覆蓋，要各自設定）：

```json
"Management": {
    "operators": ["621EB343B8E834135E05E703478D94FACE277B93BEC644FB5CAA0DD23BCEA604"],
    "allowRestart": true
}
```

2026-12-02 已在 173、141、205、11、12 設定（操作者＝173），原本的 env.json 備份在 `~/HiBA/env.json.before-admin`。

## 5. 使用（`deploy/hiba_ctl.sh admin`）

```bash
bash deploy/hiba_ctl.sh admin all status
bash deploy/hiba_ctl.sh admin all log 'grep=Rejected|expected EK' lines=3
bash deploy/hiba_ctl.sh admin 12 getfile fileName=wallet_test.txt
bash deploy/hiba_ctl.sh admin 205 restart
```

節點名稱由 pi 的狀態頁換成 EK；也可以直接寫 EK。操作者節點預設 173（環境變數 `HIBA_ADMIN_NODE`）。

## 6. 第一版的限制（之後改）

- 操作者名單寫在各節點的 env.json，不是鏈上角色（M1 第二版之後改成鏈上）。
- `restart` 只要操作者簽章，不需要 Validator 核准：操作者節點被攻破時，攻擊者能讓節點重啟（服務中斷），
  但不能執行任意程式或改檔案。
- 結果沒有目標節點的端到端簽章。
- accounting server（pi）不在 broker 樹上，收不到管理指令。
- 沒有「立刻檢查更新」：節點的自動更新由 root 的計時器執行（每 2 分鐘），HiBA 本身沒有權限觸發。

## 7. 測試

單元測試 `AdminServiceTest`（11 項）：簽章與竄改、名單、目標規則、時間、restart 開關、只執行一次、
restart 先回覆、操作者自己下指令、log 篩選、簽章內容不會有兩種解讀、設定讀取。

| # | 情境 | 預期 |
|---|---|---|
| A-1 | `admin all status` | 6 台中的 5 台節點（不含 pi）都回 ✔，版本一致 |
| A-2 | `admin 12 getfile fileName=wallet_test.txt` | 12 在 NAT 後面，經 173 → 11 → 12，結果 ✔ |
| A-3 | `admin 205 restart` | 回 `restarting in 3 s`；約 1 分鐘後 `admin all status` 205 的 uptime 歸零 |
| A-4 | 在 141 上直接 `curl localhost:8092/admin` 下指令 | 其他節點 `[Admin] Rejected … is not an operator` |
| A-5 | 從 173 以外的機器連 173:8092/admin | `Tasks are accepted from this machine only` |

**實機結果（2026-12-02，jar 435b516a，全部節點 enforce）：全部通過。**

- A-1：`admin all status` 5 台都回 ✔（含 NAT 後面的 11、12），版本都是 `435b516a`，角色與上下層和狀態頁一致。
- A-2：`admin 12 getfile fileName=wallet_test.txt` ✔（指令經 173 → 11 → 12；12 本機的 getFile 成功，73 bytes）。
- A-3：`admin 205 restart` 回 `restarting in 3 s`；205 記錄 `[Admin] Restarting HiBA as requested by operator 621EB343…`，
  systemd `NRestarts=1`、16:05:02 重新啟動，之後 `admin 205 status` 的 uptime 為 0h0m。
- A-4：在 141 本機下 `*` status：173、141、11、12 都回 `EK 42BD3E6B465662A5… is not an operator on this node`。
- A-5：從 Windows 連 `192.168.1.173:8092/admin` → `Tasks are accepted from this machine only`。
- `admin all log 'grep=\[Admin\] (Rejected|Restarting)' lines=1` 一次取回 5 台的紀錄。
