# 跨網路連線（第一版：位址寫死在 env.json）

> 讓同一套 HiBA 的節點分散在不同網路（不同區網、手機網卡、不同工廠）。
> 這一版的上層位址寫死在 env.json，之後再改成從鏈上取得。
> 修改 `sdns/CrossSite`、`HiBANetwork` 的 isBroker 流程、`AcctRole`、`ReverseSSHTunnelManager` 後應依本文件重新測試。

---

## 1. 運作方式

```
 根站點（有公網 IP，路由器做 port forward）               異地站點（NAT 後面）
 ┌──────────────────────────────┐                  ┌──────────────────────────────┐
 │ 141（根 broker）  173  205     │◀── 由下往上連 ───│ 站點 broker（multicast 選出）  │
 │ Pi：accounting server、Besu    │   8091 控制訊息  │   其他節點                    │
 └──────────────────────────────┘   8088 檔案上傳  └──────────────────────────────┘
                ▲                   22  反向 SSH 通道（上層送檔案給下層走這條）
                └─ 8092/8093 accounting server、8545 區塊鏈
```

| 項目 | 原本 | 設定 `CrossSite.upperBrokers` 後 |
|---|---|---|
| 站點內選 broker | multicast | 不變 |
| 站點只有自己一台 | 只有根網段的節點會自己當 broker | 也會自己當 broker |
| 找上層 broker | traceroute 第 2 跳比對 accounting server 的 broker 清單 | 直接連設定的位址（依序嘗試） |
| 上層回報的私有位址（handleBrokerHost、SSH 通道位址） | 直接連 | 自動改連實際連上的位址；其他寫死的對應放 `addressMap` |
| 根網段判斷 | accounting server 位址的 /24 | 一定不是根網段（兩站剛好同網段也一樣） |
| 找不到 accounting server 時 | 掃描根網段 254 個位址 | 不掃描 |
| 連線逾時 | 1 秒 | 跨網路的連線用 `connectTimeoutMs`（預設 5 秒） |
| 心跳斷線判定 | 3 秒 | 跨網路的連線用 `wanKeepaliveMisses`（預設 10 秒）；上層看到下層是公網位址時同樣適用 |

「跨網路的連線」：連到公網位址、網域名稱、設定的上層、或經過位址對應的連線。區網內的連線完全不變。

上層送檔案給下層（getFile 回傳等）沿用原本的反向 SSH 通道（下層主動 `ssh -R` 到上層），NAT 後面的站點不需要開任何 port。

## 2. 設定

**異地站點每台節點的 env.json**

```json
"accountingServer": "<根站點公網 IP>",
"CrossSite": {
    "upperBrokers": ["<根站點公網 IP>"],
    "addressMap": {},
    "sshPort": 22,
    "connectTimeoutMs": 5000,
    "wanKeepaliveMisses": 10
}
```

另外把區塊鏈 RPC（`TPMDeviceRegistry.rpcUrl` 等）改成 `http://<根站點公網 IP>:8545`。
`addressMap` 只有在要連的機器不是直接連上的上層時才需要，例如 `{"192.168.1.62": "<公網 IP>"}`。

**根站點路由器的 port forward**

| 外部 port | 轉到 | 用途 |
|---|---|---|
| 8091 | 根 broker（141） | 控制訊息、M1 簽章 |
| 8088 | 根 broker | 下層上傳檔案 |
| 22（或自訂，配合 `sshPort`） | 根 broker | 反向 SSH 通道 |
| 8092、8093 | accounting server（Pi） | 自動更新、節點狀態、accounting 連線 |
| 8545 | Besu（Pi） | 區塊鏈 RPC |

> 這一版還沒有 TLS：8091 的訊息有 TPM 簽章、8088 有簽章與雜湊，可以防竄改、防冒充，但內容可被監聽。
> 8545 開到公網等於讓任何人都能讀鏈上資料、送交易（合約仍有權限檢查）。正式使用前要做 C（TLS＋TPM 身分綁定）並限制來源 IP。
> 根 broker 換人時 port forward 不會跟著換，這一版請讓根站點固定由同一台當 broker，或在 `upperBrokers` 列多個位址。

**讓入口那台固定當根 broker：env.json `HiBANetwork.brokerPriority`**

同網段選 broker 的規則（選舉、兩個 broker 比較、重啟回來時接手都一樣）：選舉分數高的優先，相同時節點名稱字母順序小的優先。
選舉分數＝`brokerPriority`（0～100，預設 0）× 1,000,000 ＋ CPU 分數（`device/score.json`）。
`score.json` 每次啟動依 CPU 重算（`devicePerformanceEvaluation=on`；目前節點沒有 numpy，算出來都是 0），手動改會被覆蓋，
所以用 env.json（自動更新不會覆蓋）指定。把 port forward 指向的那台（或 `upperBrokers` 寫的那台）設成最高，例如只有它設 `"brokerPriority": 1`：

- 啟動時 log `Broker priority 1 (env.json HiBANetwork.brokerPriority), CPU score 0.0 -> election score 1000000.0`。
- 它重啟期間，同網段其他節點會暫時選出別台；它回來時聽到現任 broker 排名比自己低，會直接當 broker
  （log `Broker X ranks below local …, local becomes the broker and it will step down.`），現任 broker 讓位、下層重新連到它。
- 2026-12-03 起 173 設為 1（原檔 `~/HiBA/env.json.before-priority`），其他節點沒有設定（0）。

實測（2026-12-03，jar `8500415f`）：
- 換版時 141 先當上 broker；173 啟動後記錄 `Broker priority 1 … -> election score 1000000.0`，
  3 秒後 `Broker NewNode-141 ranks below local …`，141 記錄 `it wins over local (score 0.0)` 讓位，141、205、11 回到 173 下面。
- 重啟 173（以前要手動重啟 141 才恢復）：12:28:16 173 停止、141 暫時當 broker；12:28:27 173 啟動，12:28:31 接手，
  12:28:37 前 141、205、11 都連回 173，共約 21 秒，不用人工處理。
- 重啟 11：約 20 秒後 11 重新當 broker，12 在它下面。11、205 的 getFile 都成功；沒有 `Rejected`、`expected EK`。

## 3. 測試項目

### U3 單元測試 `CrossSiteTest`（9 項）

設定讀取、停用時不影響原本行為、自動學到的位址對應、同網段不對應、`addressMap` 優先、跨網路判斷、私有位址範圍、跨網路站點不是根網段、過小設定值的下限。

### X1 沒有設定時不影響原本行為（5 台換版後）

| # | 情境 | 預期 |
|---|---|---|
| X1-1 | 5 台節點狀態 | 全部 online，拓撲和換版前相同 |
| X1-2 | 透過 205 送 getFile | 成功 |

**結果（2026-11-26）：通過。** 單元測試 38 項（CrossSiteTest 9＋FileTransferSecurityTest 29）通過；換版後 5 台都更新到 `1576fa0a…` 並上線，
拓撲與換版前相同（173 為根 broker；141、205、11 在 173 下；12 在 11 下）；透過 205 送 getFile 成功（141 的 `wallet_test.txt`，73 bytes）。

### X2 區網模擬：11／12 的站點用設定的位址連上層

11、12 在 10.10.2.x，原本靠 traceroute 找到根 broker。改成 `CrossSite.upperBrokers=["<目前的根 broker>"]`（2026-11-26 為 192.168.1.173），驗證設定的路徑。

| # | 情境 | 預期 |
|---|---|---|
| X2-1 | 11、12 的 env.json 加上設定後重啟 | 站點 broker 的 log：`[CrossSite] Connected to upper broker 192.168.1.173 (it reports address 192.168.1.173)`，沒有 traceroute |
| X2-2 | 節點狀態 | 5 台 online，站點 broker 的上層是 173 |
| X2-3 | 從 11 或 12 送 getFile（檔案在 141） | 成功 |
| X2-4 | 停掉站點 broker，只留另一台 | 留下的那台 log：`local becomes the broker`，並連上 173（原本非根網段的單一節點不會當 broker） |

**X2-1～X2-3 結果（2026-11-26 16:44）：通過。** 11、12 加上設定重啟後，12 讀到設定（`[CrossSite] upperBrokers=[192.168.1.173] …`），
被選為站點 broker 並直接連上 173，11 成為 12 底下的節點，拓撲穩定。分別從 11、12 送 getFile 都成功
（141 的 `wallet_test.txt` 經 173 → 反向 SSH 通道 → 12 → 11）。

**X2-4 結果（16:47）：通過。** 停掉 12 後，11 log：`No other node answered in this network, local becomes the broker.`，
約 30 秒內成為 broker 並連上 173；12 重新啟動後加入 11 底下。舊版程式在非根網段只剩一台時不會當 broker。

### X3 實際跨網路（需要根站點有公網 IP 與 port forward）

| # | 情境 | 預期 |
|---|---|---|
| X3-1 | 一台節點接手機網卡，設定如第 2 節 | 連上根 broker，節點狀態頁看得到它 |
| X3-2 | 從異地節點送 getFile | 成功（檔案經反向 SSH 通道回到異地節點） |
| X3-3 | 手機網路短暫中斷 5 秒 | 不會被判定斷線、不重新選 broker |

**環境（2026-11-30）**：異地節點為新裝的 Ubuntu VM（NewNode-R1，VMware NAT `192.168.193.128`），
用 `install_node.sh` 在實驗室網路安裝、上鏈註冊後，筆電改接 iPhone 熱點（`172.20.10.x`，對外 `27.242.96.10`）。
根站點用 UPnP 暫時開 port：ASUS 路由器只允許每台機器替自己開 port，8091／8088／2222→22 要在根 broker（173）上開，
8092／8093／8545 在 Pi 上開。

**X3-1 結果：通過。** NewNode-R1 log：`No other node answered in this network, local becomes the broker.`、
`[CrossSite] 192.168.1.173 is reachable at 163.18.49.35`、`[CrossSite] Connected to upper broker 163.18.49.35 (it reports address 192.168.1.173)`；
節點狀態頁 NewNode-R1 online、上層為 173。反向通道 `ssh -CNR 9010:localhost:8088 abcd@163.18.49.35 -p 2222` 建立，173 上聽 `127.0.0.1:9010`。

**X3-2 結果：通過（16:44）。** 從 NewNode-R1 送 getFile，取得 141 的 `wallet_test.txt`（73 bytes，雜湊一致），
路徑 141 → 173 → 2222 反向 SSH 通道 → NewNode-R1。過程中發現並修正三個問題（見下）。

**X3-3 結果：通過（17:24，新版 `3c470972`）。** 在異地節點用 netem 讓網卡封包全部遺失約 6 秒
（`sudo tc qdisc add dev <網卡> root netem loss 100%; sleep 5; sudo tc qdisc del dev <網卡> root`），
之後 90 秒內沒有 `Channel inactive`、`Broker Lost`，也沒有重建通道；getFile 仍成功。修正版部署後斷線重連再送 getFile 也成功（173 不再卡住）。

模擬斷線的方法：
- **用 netem（建議）**：封包送出後沒有回應，和真實斷線相同。
- **不要用 `iptables -I OUTPUT … -j DROP`**：本機寫入會立刻失敗（Operation not permitted），HiBA 約 3 秒就關掉連線，測不到斷線容忍。
- **直接關手機熱點**：連同筆電重新連上通常超過 10 秒，HiBA 也會偵測到網卡中斷（`Detected that the network cable has been unplugged`），
  所以會判定斷線並重連；實測約 10 秒內自動接回、重建通道。

**測試中發現的問題**

| 問題 | 現象 | 修正 |
|---|---|---|
| 根 broker 的請求處理執行緒被無關連線中斷後永久停止 | 173 收下請求（`Local take request`）後沒有任何處理紀錄，請求端 30 秒後 `Timeout waiting for RequestFinishMessage`；thread dump 沒有 `DistributionThreadExecutor`。處理過下層 broker 轉上來的請求後，任何一條對外連線（accounting server、候選 broker）斷掉都會中斷這條執行緒，而執行緒結束後不會重開 | 只有和上層 broker 的連線斷掉才中止；根 broker 一律略過；被中斷時只放棄目前的請求，執行緒繼續執行。暫時處置：重啟 173 的 HiBA |
| 反向 SSH 通道一律被誤判建立失敗 | log `Failed to create SSH tunnel to 163.18.49.35:9010`，但通道其實已建立。檢查步驟用寫死的 `user@` 帳號 ssh 回上層跑 `netstat` | 改看本機 ssh 行程（`ExitOnForwardFailure`＋`BatchMode`，失敗會自己結束），失敗時記錄結束碼 |
| `install_node.sh` 在沒有 `sg` 的 Ubuntu 上不會啟動 HiBA | 第 6 步 `sg: command not found` | 已有 `hiba.service`（systemd 會給 tss 群組）或沒有 `sg` 時直接執行 `setup_node.sh` |

另外：
- 安裝後若改了節點的作業系統帳號名稱，`/etc/systemd/system/hiba-autoupdate.service` 的 `--user`／`--dir` 要一起改，
  否則自動更新每次都失敗（`id: 'user': no such user`），節點停在舊版。
- accounting server 的 broker 清單會出現異地站點 broker 的私有位址（`192.168.193.128`），根站點連不到；目前只出現在 log，之後處理。

## 4. 尚未完成

| 項目 | 說明 |
|---|---|
| 位址從鏈上取得 | 這一版寫死在 env.json |
| TLS＋TPM 身分綁定（C） | 跨網路的內容可被監聽 |
| 上層送檔案給下層 | 仍依賴反向 SSH 通道（根站點要開 SSH）；之後改成走既有的 HiBA 連線（B4） |
| `advertiseAddress` | 這一版用自動對應＋`addressMap`，沒有讓節點宣告自己的公網位址 |
| 兩個站點都在電信商 NAT 後面 | 至少要有一個站點連得到（公網 IP、port forward 或雲端轉送點） |
