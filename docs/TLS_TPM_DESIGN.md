# C：TLS＋TPM 身分綁定（設計）

> 目標：節點之間的連線加密，且對方身分由 TPM 背書、對照鏈上確認，不需要憑證中心。
> 對應 `TARGET_ARCHITECTURE.md` 的 C。本文是 C1（加密與綁定）；C2（所有地方改用 EK 識別設備）另做。

---

## 1. 現況（2026-12-01 對照程式碼）

| port | 用途 | 伺服器端 | 用戶端 | pipeline |
|---|---|---|---|---|
| 8091 | HiBA 控制訊息 | `HiBANetwork.startServer` | `clientBootstrap`（`connectTo`/`connectToBroker`）、`sendMessage`、`sendConnectMessage`、`Traceroute.connectAccountingServerToCheckInterface` | `HiBAFrameDecoder` → `MessageCodec` → `tpmVerify` → `tpmSign` → 業務 |
| 8093 | accounting server 連線 | 同一個 `startServer`（acct 旗標） | `connectTo(…, acctPort())` | 同上 |
| 8088 | 檔案傳輸 | `HiBAFileTransferServer` | `FileTransferClient`（含反向 SSH 通道） | `ObjectEncoder` → `ObjectDecoder` → handler |

- 每則 HiBA 訊息已有 TPM 簽章（`MessageTPMSignHandler` → `SignedMessage`，RSA-2048、SHA256withRSA），
  收端以鏈上公鑰驗證（`MessageTPMVerifyHandler`，成功後設定 `PEER_EK_FINGERPRINT`）。**防竄改、防冒充，但內容是明文。**
- 簽章沒有綁定連線：簽好的訊息可以被別人轉送到別的連線上。
- 同一組 pipeline 在 `HiBANetwork` 裡複製了 4 份（`:241`、`:417`、`:740`、`:868`）。
- `netty-all` 4.1.107（有 `SslHandler`、`OptionalSslHandler`）、Java 21、`bcprov` 1.76（web3j 另帶進舊版 BouncyCastle，不能再加 `bcpkix`）。

## 2. 設計

### 2.1 TLS 金鑰與 TPM 聲明

1. **每次啟動產生一把新的 TLS 金鑰**（EC P-256），只在記憶體，不寫硬碟；自行組 DER 產生最精簡的自簽憑證。
2. **TPM 聲明**：啟動時用 TPM 簽章金鑰 `0x81000001` 簽一次：
   `HIBA-TLS-BINDING v1 | EK | TLS 公鑰（SPKI）的 SHA-256 | 產生時間 | 有效期限`。
   聲明本身可以公開；別人拿到也沒用，因為沒有對應的 TLS 私鑰。
3. **雙向 TLS（TLS 1.3）**：兩端都出示憑證；TLS 層不檢查憑證鏈（自簽），身分交給下一步。

### 2.2 連線建立後的身分確認

TLS 握手完成後，雙方的**第一則訊息**是 `TlsIdentityProof`（EK、TLS 公鑰雜湊、時間、TPM 簽章）。收到的一方檢查：

| 檢查 | 防什麼 |
|---|---|
| 聲明裡的 TLS 公鑰雜湊 ＝ 握手時對方憑證的公鑰雜湊 | 中間人轉送別人的聲明（他沒有那把 TLS 私鑰） |
| TPM 簽章可用鏈上這個 EK 的公鑰驗證（沿用 `getPublicKeyWithCache`、`LastKnownKeyStore`） | 偽造身分 |
| EK 在鏈上是啟用狀態、聲明沒過期 | 被撤銷的設備、舊聲明 |

通過後把 EK 記在連線上（沿用 `PEER_EK_FINGERPRINT`）。**之後這條連線上每則 `SignedMessage` 的 `deviceId` 都必須等於這個 EK**，
否則拒絕：訊息簽章從此綁定在連線上，別人簽的訊息不能被塞進這條連線。

### 2.3 涵蓋範圍

| 連線 | C1 處理 |
|---|---|
| 8091、8093（4 份 pipeline ＋ Traceroute） | ✔ 先把 4 份 pipeline 的前段抽成同一個方法，再加 TLS |
| 8088 檔案傳輸（含經反向 SSH 通道） | ✔ |
| 8092 HTTP（狀態頁、`/dist`） | ✘ 完整性由 G 處理；狀態頁之後再評估 HTTPS |
| 9081 NTP（`ServerSocket`）、8095 Validator HTTP | ✘ 另列；8095 改走 Netty 後可關閉 |
| Besu 8545 | ✘ 改成各站點本機（鏈 1～3） |

### 2.4 分階段換版

自動更新讓節點在不同時間換版，所以用 env.json `TransferSecurity.channelTls` 分階段（程式內有預設值，節點 env.json 不會被覆寫）：

| 值 | 伺服器端 | 用戶端 | 身分確認失敗時 |
|---|---|---|---|
| `off` | 只收明文 | 明文 | — |
| `accept`（新版預設） | **明文、TLS 都收**（`OptionalSslHandler`） | 明文 | 寫 log，不斷線 |
| `prefer` | 明文、TLS 都收 | **TLS** | 寫 log，不斷線 |
| `enforce` | **只收 TLS** | TLS | 斷線 |

換版順序：部署新版（全部 `accept`）→ 全部節點換版後改 `prefer`，看 log 沒有失敗 → 改 `enforce`。
跨網路的連線（`CrossSite.isWan`）可以先單獨改 `enforce`。

### 2.5 不做的事

- 不使用憑證中心、不在硬碟保存 TLS 私鑰。
- TLS 私鑰不放在 TPM（JDK 的 TLS 無法直接用 tpm2-tools 的金鑰）；由「每次啟動新產生＋TPM 聲明＋有效期限」限制風險。
- C2（`clients`、`reverseChannelList`、broker 清單改用 EK）不在 C1。

## 3. 要改的檔案（預計）

| 檔案 | 改什麼 |
|---|---|
| （不加依賴） | 自簽憑證自行組 DER；bcpkix 會和 web3j 帶進的舊版 BouncyCastle 衝突 |
| `security/TlsIdentity`（新） | 產生 TLS 金鑰與自簽憑證、TPM 聲明、建立 Netty `SslContext` |
| `security/TlsIdentityHandler`（新） | 送出與驗證 `TlsIdentityProof`、檢查 `deviceId` ＝ 連線 EK |
| `message_hiba/TlsIdentityProof`（新） | 聲明訊息 |
| `security/TransferSecurityConfig` | `channelTls` 模式 |
| `sdns/HiBANetwork` | 4 份 pipeline 的前段抽成同一個方法並加 TLS |
| `mService/multicast/Traceroute` | 同上 |
| `sdns/HiBAFileTransferServer`、`FileTransferClient` | 加 TLS 與身分確認 |
| `handlers/MessageTPMVerifyHandler` | `deviceId` 與連線 EK 一致的檢查 |
| 測試 | 自簽憑證與聲明、聲明與憑證不符、他人 EK、各模式的接受與拒絕、明文與 TLS 混合 |

## 4. 測試計畫（實機）

| # | 情境 | 預期 |
|---|---|---|
| C-1 | 部署新版（`accept`） | 拓撲、getFile、M1 簽章與更新前相同 |
| C-2 | 173、141 改 `prefer` | 兩台之間的連線 log 顯示 TLS 與 `TLS identity verified … EK …`；其他節點照常 |
| C-3 | 全部 `prefer` | 所有連線都是 TLS；X3 跨網路 getFile 成功 |
| C-4 | 用 tcpdump 看 8091、8088 | 看不到明文（之前看得到 `GSLAB` 標頭與類別名稱） |
| C-5 | 全部 `enforce`，用舊版或明文工具連 8091 | 被拒 |
| C-6 | 偽造：用別台的 TPM 聲明搭配自己的 TLS 金鑰 | 公鑰雜湊不符，斷線 |

## 5. 實機結果（2026-12-01，jar `48b4babd`）

| # | 結果 | 紀錄 |
|---|---|---|
| C-1 | ✅ | 5 台換版後拓撲不變（173 根；141、205、11 在 173 下；12 在 11 下）；173 getFile `success:true`；各台 log `channelTls=accept`、`New TLS key … bound to EK …` |
| C-2 | ✅ | 173、141 改 `prefer`：141 `Verified peer /192.168.1.173:8091 as EK 621EB343…`；173 `Verified peer /192.168.1.141:32900 as EK 42BD3E6B…`；173 主動連 205（`accept`）與 Pi `192.168.1.62:8091`（`accept`）也走 TLS 並驗證成功（EK 7C55477C…、1C24F3B4…），證明 `accept` 伺服器能接 TLS 用戶端；141 getFile `success:true`（8088 走 TLS，同一 EK 第二次驗證只寫 debug）；無 `Would reject` |
| C-3 | 進行中 | 全部 `prefer`，5 台 `Would reject` 都是 0。依序重啟後 10.10.2.x 網段改由 12 當 broker（12 在 173 下、11 在 12 下，屬正常選舉）。每段都互相驗證：173↔12（173 看到的來源是 NAT 位址 192.168.1.132）、12↔11、12→Pi、141/205↔173。**11 的 getFile 失敗**：12 每 17 秒重連 173 一次（見下） |

**C-3 發現的問題（與 TLS 無關）：** 下層 broker 連上層的流程是「建 TCP 連線 → 送 LoginMessage → 建反向 SSH 通道 → 才把連線交給心跳執行緒」。
a5cbe7d 讓建通道固定約 6 秒（2 秒＋最多 4 秒確認 ssh 沒結束），173 對區網位址（192.168.1.132）3 秒沒收到心跳就關連線，
同時刪掉 12 剛登記的反向通道（`Leave Group`）；12 再過 11 秒（跨網路的心跳門檻）判定 `Broker Lost`，重來一輪。
結果：173 轉發給 12 時 `reverseChannelList` 查不到 → NPE；M1 收不到 11、12 的簽章（`default 3/6 (need 4)`）。
R1（X3）沒遇到，因為 173 看到的是公網位址，心跳門檻較長。修正：先指定 `brokerChannel` 再建通道（三條路徑都改）。

修正版 jar `d2d403b0` 部署後：5 台都換版、`prefer` 保留，拓撲回到 11 為 broker（在 173 下）、12 在 11 下；
從最底層節點送 getFile `success:true`（經 12 → 11 → 173 兩段 TLS 與反向通道，且 M1 授權通過）。
173 換版後 11 只登記一次反向通道，不再出現 17 秒一輪的 `Leave Group`。**C-3 通過。**

| # | 結果 | 紀錄 |
|---|---|---|
| C-4 | ✅ | 在 173 用 `tcpdump -A` 抓 8091、8093、8088 共 60 秒（1099 個封包，其中 8088 36 個），同時從 205 送 getFile（141 → 173:8088 → 205）：`GSLAB`、`org.gslab`、`wallet` 都 0 次；173 收到 73 bytes 的檔案。送往 11、12 的部分走反向 SSH 通道，本來就加密 |

| C-5 | ✅ | Pi 與 5 台都改 `enforce` 後 5 台 online、拓撲不變（173 根；141、205、11 在 173 下；12 在 11 下）；173 重新驗證 141、205、11（NAT 位址 192.168.1.132）、Pi。從 141 用明文連 173：8088 送未簽章檔案（`FileTransferProbe`，在 `/tmp` 讀不到 env.json → 明文用戶端）結果 `rejected`，173 沒有建立 `/tmp/hiba_probe`；8091 送 `GSLAB-plaintext` 也被拒。173 log：`[TLS] Handshake with /192.168.1.141:… failed: NotSslRecordException` 各一筆；之後從 205 送 getFile `success:true` |
| C-6 | ✅（單元測試） | 實機要另寫偽造工具；以 `ChannelTlsTest.relayedProofIsRejected`（別台的聲明搭配自己的 TLS 金鑰 → 公鑰雜湊不符）、`tamperedProofIsRejected`、`unregisteredEkIsRejected`、`enforceRejectsUnregisteredPeer`（實際 loopback 連線被斷）驗證 |

## 6. C2a：節點名稱綁定 EK

**問題：** C1 之後每條連線的 EK 都是可信的，但 broker 登記下層時仍用對方**自己報的名稱**
（`LoginMessage.name`、`createReverseChannelMessage.lowerLayerNodeName`）。一台已登記的設備 B 可以報 `NewNode-141`，
把 173 上 `reverseChannelList["NewNode-141"]` 改指向自己，接走給 141 的任務與檔案。

**做法（`security/NodeIdentityBinding`）：**

| 項目 | 內容 |
|---|---|
| 綁定 | 名稱第一次出現時綁到簽那則訊息的 EK（`PEER_EK_FINGERPRINT`）；之後同名只接受同一個 EK。只在記憶體，broker 重啟後重建 |
| 檢查點 | broker 收到 `LoginMessage`（不含 acct 連線）、`createReverseChannelMessage` |
| 不符時 | `channelTls=enforce`：寫 `[Identity] Rejected …` 並斷線；其他模式寫 `[Identity] Would reject …` |
| 斷線清理 | 下層斷線時，若同名的新連線已經登入，不刪它剛登記的反向通道 |
| 反向通道 port | 記住每個 EK 上次分配的 port，重連時沿用（下層重建通道前會先結束自己的舊通道），不再每次重連佔一個新 port |

**限制：** 綁定是「先到先得」，broker 重啟後第一個用某名稱登入的 EK 取得該名稱；設備換 TPM 沿用名稱時要重啟 broker。
（C2b 起綁定存檔，重啟後沿用，見第 7 節。）

| # | 情境 | 預期 |
|---|---|---|
| C2-1 | 部署後 | 173、11 log 有 `[Identity] NewNode-… bound to EK …`；拓撲、getFile 正常；無 `Would reject`／`Rejected` |
| C2-2 | 重啟 11 | 173 log `The NewNode-11 is using port 9000 (same as before)`，port 不增加 |
| C2-3 | 冒名：在 205 上把 env.json `HiBANetwork.nodeName` 暫改成 `NewNode-11` 重啟 | 205 登入 173 時 `[Identity] Rejected login … bound to EK C3D5…, but the sender is EK 7C55…`；11 的反向通道不受影響；改回後正常 |

**實機結果（2026-12-01～02，jar d20beb09，全部節點 enforce）：全部通過。**

- C2-1：173 換版（12-01 22:19:52）後 205、141、11 依序綁到 `7C55477C…`、`42BD3E6B…`、`C3D5F6F8…`（與已知 EK 相符），
  11 分到 port 9000；沒有 `Rejected`／`Would reject`。換版前的重連迴圈（12 從 9000 一路用到 9084）不再出現。
- C2-2：重啟 11 後 173 記錄 `The NewNode-11 is using port 9000 (same as before)`。
- C2-3：173 記錄 `[Identity] Rejected login from /192.168.1.205:58676: name NewNode-11 is bound to EK C3D5F6F8650CC430…,
  but the sender is EK 7C55477C424BC1EE…`，之後沒有新的 `NewNode-11 join group`。

> 註：在**根 broker 本機**送 getFile 不會傳檔：173 看到同層資源有 `wallet_test.txt` 就「本機直接執行」，本機沒有檔案，
> 結果 `transferred=false` 但 HTTP 仍回 `success:true`（原本就有，與 TLS 無關，另列待修）。實測請從一般節點送。

## 7. C2b：連出去時確認是「那一台」，綁定存檔

C2a 之後 broker 收進來的名稱都對得上 EK。剩下兩個缺口：

1. **連出去的一方只確認「對方是某台已登記的設備」**（C1），不確認是不是要連的那台。
   - 上層送檔給下層 broker 走反向 SSH 通道：連 `localhost:<port>`，SSH 把它接到某台下層的 8088。舊通道沒關乾淨、
     或另一台的通道佔到同一個 port 時，檔案會送到錯的設備，C1 不會發現（對方也是已登記設備）。
   - 跨網路時下層連上層的公網位址；位址被別台已登記設備接走（DDNS、port forward 設錯）時同樣發現不了。
2. **綁定只在記憶體**：broker 重啟後第一個用某名稱登入的 EK 取得該名稱。

**做法：**

| 項目 | 內容 |
|---|---|
| `security/PeerPins` | 用戶端 TLS 連線確認對方聲明後（`TlsIdentityHandler`），若知道要連的是哪一台就比對 EK；不符與其他身分確認失敗相同：enforce 寫 `[TLS] Rejected … expected EK A at …, but the peer is EK B` 並斷線，其他模式只寫 log |
| 反向通道 | broker 分配（或沿用）port 時記下「這個 port 屬於申請它的 EK」（`[Identity] Reverse channel port N belongs to EK …`）。之後連 loopback 的這個 port 時對方必須是這個 EK |
| `CrossSite.upperBrokerEks` | `{"<upperBrokers 裡的位址>": "<上層 EK，至少前 16 字>"}`，可省略。連到該位址（含 `addressMap`／自動對應後的位址）的所有 TLS 連線（8091、8088）對方都必須是這個 EK。太短的設定寫警告並忽略 |
| 綁定存檔 | `NodeIdentityBinding` 寫到 `~/HiBA/identity_bindings.json`（新綁定時寫入，暫存檔＋換名），啟動時讀回（`[Identity] Loaded N name binding(s)`）。設備換 TPM 沿用名稱：停 HiBA → 刪掉檔案裡那個名稱 → 啟動。檔案壞掉時從空的開始並覆寫 |

**沒有改的（評估後不做或另列）：**

- `clients`、`reverseChannelList` 等內部表不改用 EK 當 key：名稱已綁 EK、任務走已驗證的連線，改 key 牽動轉發與 M1 全部路徑，安全上沒有多得到什麼。
- M1 憑證的 `targetNode` 不加 EK：任務只會經已綁定的連線送到那台，加欄位要換簽章格式（`HIBA-AUTH-V2`）、新舊版互不相容。
- 同網段 multicast 選 broker 的 UDP 訊息沒有簽章（可被同網段設備偽造）→ 第 8 節。
- accounting server 給的 broker 清單只有位址、沒有 EK（非 CrossSite 的關聯路徑）→ 第 8 節。

**單元測試：** `ChannelTlsTest.enforceRejectsUnexpectedPeer`、`expectedPeerIsAccepted`、`pinMatching`；
`NodeIdentityBindingTest.bindingsSurviveRestart`、`unreadableFileStartsEmpty`；`CrossSiteTest.pinsUpperBrokerEk`。

| # | 情境 | 預期 |
|---|---|---|
| C2b-1 | 部署後 | 173 log `[Identity] Reverse channel port 9000 belongs to EK C3D5…`；11 log 有 12 的對應行；173 的 `~/HiBA/identity_bindings.json` 有 141、205、11，11 的有 12；無 `expected EK` |
| C2b-2 | 從 11 送 getFile（檔案在 141，經 173 的反向通道送到 11） | `success:true`，11 收到檔案；173 無 `[TLS] Rejected` |
| C2b-3 | 重啟 173 | 173 log `[Identity] Loaded 3 name binding(s)`；拓撲恢復 |
| C2b-4 | 11、12 的 `CrossSite.upperBrokerEks` 暫設成錯的 EK（205 的）重啟 | 當上 broker 的那台 log `[TLS] Rejected …:8091: expected EK 7C55…, but the peer is EK 621E…`，連不上上層；改成 173 的 EK 後正常；最後還原 env.json |

**實機結果（2026-12-02，全部節點 enforce）：全部通過。**

- C2b-1：173 換版後記錄 `[Identity] Reverse channel port 9000 belongs to EK 714EDB2E…`（換版後 10.10.2.x 站點改由 12 當 broker）；
  173 的 `identity_bindings.json` 有 205、12、141 的完整 EK；沒有 `expected EK`。
- C2b-2：在 11 本機送 getFile：檔案 141 → 173 → 反向通道 9001（比對 12 的 EK）→ 12（`Verified wallet_test.txt from /127.0.0.1:… (sender 621EB343…)`）→ 11，
  11 收到 73 bytes；沒有 `Rejected`。11 的 curl 逾時是另一個問題：12 約 1 秒就做完，比 11 的 `WaitingRequestMessage` 早到，
  結果送到原本的請求連線而遺失（`No waiter channel found`，原本就有；C1 後開新連線較慢而較常發生）。
  已修：broker 先把結果留在 `RequestManager`（最多 60 秒），等待連線登記時補送
  （log `Result is ready before the requester's waiting connection; holding it …` → `Result was ready before this waiting connection; sending it now`）。
- 換版後再測發現另一個原本就有的問題：站點 broker（11）的最後一個下層（12）離開時，11 回到選舉、關掉反向 SSH 通道，
  卻沒關連上層的連線；再當上 broker 時因為 `brokerChannel` 還在，不會重新連上層、重建通道，173 往已關閉的 9001 送檔
  `Connection refused`。已修：回到選舉時一併關閉連上層的連線（log `Not a broker any more: closing the connection to the upper broker`），
  再當上 broker 時重新連上層並沿用原本的 port。
  實測（2026-12-02）：重啟站點內不是 broker 的那台 → broker 記錄 `Not a broker any more…` → 重新 `Connected to upper broker 192.168.1.173`、
  `ssh -CNR 9000:localhost:8088` 在執行；接著在 11 送 getFile，結果與檔案項目都是 `success:true`（73 bytes，雜湊相符）。
- C2b-3：重啟 173 後記錄 `[Identity] Loaded 3 name binding(s) from ./identity_bindings.json`，12 重新拿到 port（9001）並記錄 EK。
- C2b-4：11、12 都設成 205 的 EK；當上 broker 的 11 記錄 `[TLS] Rejected /192.168.1.173:8091: expected EK 7C55477C424BC1EE… at /192.168.1.173:8091,
  but the peer is EK 621EB343B8E83413…`，連不上 173。改成 `621EB343B8E83413` 後 `[CrossSite] Connected to upper broker 192.168.1.173`。

## 8. C2 收尾：選舉廣播簽章、broker 清單帶 EK

**缺口：**

1. 同網段的選舉廣播（UDP multicast，env.json `multicastIP`／`multicastPort`，實機是 `230.0.0.1:4322`：`init`、`brokerBroadcast`、`highestScoreBroadcast`、`checkVoteTimeout`）
   是明文。同網段任何一台機器（不必是已登記設備）都能假裝 broker 讓新節點去連它、用高分 `brokerBroadcast` 逼現任 broker 讓位、
   或在選舉時灌票。C1 讓它連不上，但選舉一直被打亂（服務中斷）。
2. accounting server 回的 broker 清單只有位址：下層 broker 用清單找上層時，C1 只確認連上的是「某台已登記設備」。

**做法：**

| 項目 | 內容 |
|---|---|
| `security/ElectionAuth` | 送出（`MulticastPublisher`）時加 `ek`、`ts`、`sig`：TPM 簽 `HIBA-MCAST-V1`＋EK＋時間＋其他欄位（依鍵排序，先做和接收端相同的去空白處理）。簽章用 base64url 無補位（廣播格式用「,」「=」切字串）。同樣內容 30 秒內沿用簽章，不會每次都叫 TPM |
| 收到時（`MulticastReceiver`） | EK 在鏈上有效、簽章正確、時間差 ≤ 2 分鐘；名稱已綁定 EK（`identity_bindings.json`）時要一致。同一則簽章驗過就記住結果 |
| env.json `TransferSecurity.electionAuth` | `off`／`log`／`enforce`，程式內預設 `log`：沒通過時寫 `[Election] Would reject (electionAuth=log) …` 照常處理；`enforce` 寫 `[Election] Rejected …` 並忽略。同一來源、同一原因每分鐘最多一行 |
| broker 清單 | accounting server（或代理的根網段 broker）記下每個下層 broker 登入 acct 連線時驗證過的 EK（TLS 身分優先，其次訊息簽章），`GetBrokerListResponse` 多帶 `brokerEks`（位址 → EK）。同一位址出現不同 EK（不同站點用了相同私有位址）時那個位址不帶 EK |
| 下層 broker | 拿到清單時 `PeerPins.pinBrokerList`（log `[Identity] Broker list: <位址> belongs to EK …`）；之後連到這些位址的 TLS 連線，對方必須是那個 EK（`CrossSite.upperBrokerEks` 優先）。每次取得清單整份換掉，1 小時沒更新就不用 |
| 新舊版相容 | `GetBrokerListResponse` 的 `serialVersionUID` 固定為原本自動算出的值（`-8821368594654994162`），已在 pi 上用舊 jar 與新類別互相讀寫確認；舊版收到有簽章的廣播會忽略多的欄位 |

**擋不了的：** 已登記設備謊報分數（分數是自己報的）；有效時間內原封不動重送別人的廣播（內容不變）。

**單元測試：** `ElectionAuthTest`（8 項）：經過實際的字串格式仍能驗證、竄改分數／位址、未簽章、未登記、過期、
名稱綁別的 EK、三種模式、簽章沿用、沒有 TPM、broker 清單的對應與過期、`GetBrokerListResponse` 序列化。

| # | 情境 | 預期 |
|---|---|---|
| C2c-1 | 部署後（預設 log） | 各台 `[Election] electionAuth=log`；觀察 10 分鐘以上沒有 `[Election] Would reject` |
| C2c-2 | 換版後 173、11 重新連 accounting server | `Received broker list: [...] (EKs for [...])`、`[Identity] Broker list: 192.168.1.173 belongs to EK 621EB343…`；11 連 173 沒有 `expected EK` |
| C2c-3 | 5 台 `electionAuth` 改 `enforce` 後重啟 | 拓撲恢復（173 broker，141、205、11 在下層，12 在 11 下）；沒有 `[Election] Rejected` |
| C2c-4 | enforce 下，從 141 送一則偽造、沒有簽章的高分 `brokerBroadcast` | 173 記錄 `[Election] Rejected brokerBroadcast from FakeBroker …: unsigned broadcast`，沒有讓位 |

**實機結果（2026-12-02，jar `c2f93b85`，electionAuth=log）：**

- C2c-1：5 台都記錄 `[Election] electionAuth=log`。`Would reject … unsigned broadcast` 只出現在換版期間（21:52～21:53，送出的 173、12 還是舊版）；
  全部換完（21:55:53）後 141、205 持續收到 173 每 5 秒的簽章信標，沒有再出現警告。
- C2c-2：11 記錄 `Received broker list: [192.168.1.173] (EKs for [192.168.1.173])`、`[Identity] Broker list: 192.168.1.173 belongs to EK 621EB343…`；
  173 記錄 `[Identity] Broker list: 10.10.2.11 belongs to EK C3D5F6F8…`；沒有 `expected EK`。拓撲與換版前相同，11、205 的 getFile 都成功。

**改成 enforce（2026-12-02 22:02～22:06）：** 5 台 env.json 加 `"electionAuth": "enforce"`（原檔備份 `~/HiBA/env.json.before-election`），
用管理服務依序重啟 12、141、205 → 11 → 173。

- C2c-3：5 台都記錄 `[Election] electionAuth=enforce`。期間在 enforce 下完成三次選舉（22:03 11、22:04 141、22:05 173），
  沒有任何 `[Election] Rejected`、`expected EK`；11、205 的 getFile 都成功。
  注意（原本的行為，與簽章無關）：重啟根 broker 173 時，141、205 先選出 141，173 回來後只當 client，
  而 11 的 `CrossSite.upperBrokers` 寫死 173，變成 11 掛在不是 broker 的 173 下面。重啟 141 讓 173 重新當選後恢復。
- C2c-4：從 141 送到 `230.0.0.1:4322` 兩種偽造的 `brokerBroadcast`（`mandatory=true`、`score=999`）各 3 次：
  173、141、205 都記錄 `[Election] Rejected brokerBroadcast from FakeBroker (192.168.1.141): unsigned broadcast` 與
  `… from FakeSigned …: signature is invalid: Bad signature length …`（冒用 141 的 EK、簽章是假的），各只寫一行；173 沒有讓位，拓撲不變。
