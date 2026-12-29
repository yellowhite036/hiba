# Besu 私有鏈：取代 Anvil 測試鏈

正式使用時，HiBA 的設備註冊（`TPMDeviceRegistry`）與檔案保護（`FileProtectionContract`）合約部署在
Hyperledger Besu 私有鏈上（QBFT 共識、零手續費、資料存在硬碟、只給授權機器連線）。

| 檔案 | 在哪台執行 | 做什麼 |
|---|---|---|
| `setup_besu.sh` | Pi（鏈主機） | 用 Docker 建立 1 或 4 個 Besu 驗證節點，RPC 開在 `:8545` |
| `deploy_contracts.sh` | 有 Foundry 的 x86 機器（例如 192.168.1.60） | 產生正式的管理員 / 檔案上鏈帳號，部署兩份合約 |
| `update_env.sh` | Pi | 把 Pi 與節點範本的 env.json 換成新鏈的設定 |
| `deploy_validator_registry.sh` | 有 Foundry 的 x86 機器 | 部署 ValidatorRegistry（M1 授權簽章的 Validator 名單），用同一把管理員私鑰 |
| `rebuild_contracts.sh` | Pi（sudo，Foundry） | 鏈清空重建後，把 3 份合約部署回原本的位址，依匯出檔重新登記設備（見「重建鏈」） |
| `besu_watchdog.py` | 每台 Validator | 鏈停住時自動恢復（見「鏈停住時自動恢復」） |

## 步驟

1. **Pi：建立鏈**（需要 Docker；腳本會檢查並提示安裝方式）

   ```bash
   bash ~/build/hiba-dev/hiba/deploy/besu/setup_besu.sh
   ```

   記憶體 6 GB 以上會用 4 個驗證節點，否則 1 個（`--nodes` 可指定）。完成後 `--status` 可查看狀態。

2. **192.168.1.60：部署合約**

   ```bash
   bash deploy_contracts.sh --rpc http://192.168.1.62:8545
   scp -r besu-deploy user@192.168.1.62:~/besu-deploy
   ```

3. **Pi：更新設定並重啟**

   ```bash
   bash ~/build/hiba-dev/hiba/deploy/besu/update_env.sh --deploy ~/besu-deploy
   sudo systemctl restart hiba.service
   ```

4. **重新登記設備、更新已安裝節點的 env.json**：依 `update_env.sh` 最後印出的說明。

## 私鑰放哪裡

| 帳號 | 權限 | 放在 |
|---|---|---|
| 管理員（`admin.key`） | 登記、更新公鑰、撤銷設備、管理管理員 | 放在 Pi 的 `/home/user/.hiba_admin.key`（root、600，**不放進 env.json**：HiBA 執行時不需要管理權），另外離線備份 |
| 設備錢包（各節點 `~/HiBA/device_wallet.key`） | 綁定到該設備 EK 後才能登記檔案；設備被撤銷就失效 | 各節點自己產生，不離開那台 |
| 舊的共用上傳帳號（`uploader.key`） | 新版檔案合約不再接受它上鏈，只剩讀鏈 | 節點範本 env.json（相容用） |
| Besu 驗證節點金鑰（`~/besu/node*/key`） | 參與出塊 | 只放在鏈主機 |

## 設備錢包（哪台設備做的動作）

新版 `FileProtectionContract` 只接受「由管理員綁定到設備 EK、且設備未被撤銷」的錢包登記檔案，
每筆檔案紀錄會多一個 `FileStoredByDevice` 事件寫出 EK，`/chain` 頁面直接顯示是哪台設備。

- 節點第一次啟動（或 `install_node.sh`）時自動產生 `~/HiBA/device_wallet.key`。
- 節點每 10 分鐘用 TPM 簽一份「我的錢包是 0x…」送給 accounting server（`GET /api/wallets` 可看）。
- 一次綁定全部：在 Pi 上 `sudo bash /home/user/hiba_dist/bind_wallets.sh`（會用鏈上公鑰重新驗章，列出後確認才送出）。
- 單台綁定：`sudo bash ~/hiba_dist/register_node.sh <EK> <公鑰> <錢包位址>`（install_node.sh 會自動帶上）。
- 換新的檔案合約後，各節點的自動更新會自己改 env.json 的合約位址並重啟 HiBA。
- 已部署過、只要換檔案合約：`bash deploy_contracts.sh --rpc <RPC> --file-only`（沿用已登記的設備）。
- 不想用設備錢包（例如測試）：env.json 的 `BlockchainFileProtect.useDeviceWallet` 設為 `false`。

## 目前的鏈：5 台 Validator（2026-12-03 重建）

| 機器 | Besu 容器 | 角色 | Validator 位址（節點金鑰） |
|---|---|---|---|
| 173（192.168.1.173） | `besu-sync` | Validator | `0x274241197e31bd5c352a8c05576e10220d2c89f6` |
| 141 | `besu-node` | Validator | `0xbf5ebad15f7660f5314e3aff781a54d9a1b43baf` |
| 205 | `besu-node` | Validator | `0xd75fd7b17bb2c70a6058f754bed8bd343cbe57f3` |
| 11（10.10.2.11） | `besu-node` | Validator | `0x226130fae4de6f8029bc0567b90051b5d6c3d27a` |
| 12（10.10.2.12） | `besu-node` | Validator | `0x34e9a66a22facafae25aea0adb0d9eaf1583f564` |
| Pi（192.168.1.62） | `besu-node1` | 只同步 | （舊的 `0xdb64…`，不在名單內） |

- 出塊要 5 台中 4 台在線（⌈2n/3⌉）：停 1 台照常出塊，停 2 台以上暫停寫入（讀取不受影響），兩個站點之間斷線時也會暫停寫入。
- HiBA 節點的 `env.json` `rpcURL`：173 讀 `http://192.168.1.173:8545`，141、205、11、12 讀自己本機 `http://127.0.0.1:8545`，Pi 讀自己的 Besu。
- genesis（所有 Besu 都相同，備份 `genesis.json.before-reset` 是舊鏈的版本）：chainId 20261117、`blockperiodseconds` 2、
  **`emptyblockperiodseconds` 600**（沒有交易時 10 分鐘一塊，有交易時約 2 秒內打包；鏈一年約多 5 萬塊）、
  `extraData` 為上表 5 個位址（`besu rlp encode --type=QBFT_EXTRA_DATA`，位址排序後）。
- 節點金鑰是 Besu 第一次啟動時在 `~/besu/data/key` 產生的；Validator 位址＝該公鑰的 keccak 後 20 bytes
  （`cast keccak 0x<enode 公鑰> | cut -c27-66`）。清資料庫時要保留 `key`。
- **QBFT 投票 API 只開在本機**：8545（區網）只開 `ETH,NET,WEB3,TXPOOL`；`QBFT` 只開在 WebSocket `127.0.0.1:8546`，
  在那台機器上用 `python3 ~/besu/qbft_rpc.py qbft_getValidatorsByBlockNumber '["latest"]'`、
  `python3 ~/besu/qbft_rpc.py qbft_proposeValidatorVote '["0x<位址>", true]'`。否則區網上任何人都能對每台送投票、湊過半數加入自己的 Validator。
  （Pi 的 8545 仍開著 QBFT，它不是 Validator，投票無效。）
- **ADMIN 也只開在本機**：`--rpc-ws-api=QBFT,ETH,NET,ADMIN`（127.0.0.1:8546），給 HiBA 加減 peer 用（見下一節）。

### Besu 要連哪些節點：由 HiBA 管理（與網路架構無關）

不再依網段手寫 static nodes。規則只有一條：**每台 Besu 都去連其他所有已知的 Besu**。
連得上的方向自然會成功：NAT 後面的節點（例如 10.10.2.x）往外連；上層連不到下層只是失敗，連線由下層建立。

1. HiBA 每 30 秒回報本機 Besu 狀態時帶上 enode；accounting server 在回覆裡附上**其他 Besu 的 enode 名單**
   （Validator：用 enode 公鑰重新算出位址、比對鏈上的 Validator 名單；只同步的節點：只收已知 HiBA 節點回報的）。
   假的 enode 沒有用：Besu 建立連線時會驗證公鑰。
2. 節點依公鑰合併進 `~/HiBA/besu_peers.json`（新位址取代舊位址；7 天沒出現才移除，所以 accounting server 剛重開、名單不完整時不會刪掉節點），然後
   - **寫 `~/besu/static-nodes.json`**（容器以 `--static-nodes-file` 掛進去）：Besu 重開時直接照名單連，不用等 HiBA；
     HiBA 壞掉或 accounting server 離線時，鏈照樣連得起來；
   - **經本機 ADMIN 即時補連線**（`admin_peers` 比對、`admin_addPeer` 補上、`admin_removePeer` 移除換了位址的舊連線），不用重開 Besu。
3. env.json（`Blockchain` 區塊，可不設）：`staticNodesFile`（預設 `~/besu/static-nodes.json`，`~/besu` 存在才寫；設成 `""` 不寫）、
   `adminWsUrl`（預設 `ws://127.0.0.1:8546`；設成 `""` 不用 ADMIN）。`rpcURL` 不是本機時兩者都不做。
4. 結果在 `/api/besu` 各節點的 `peerSync`（名單數、寫檔與 ADMIN 的狀態）。

把現有的一台改成這個設定（可重複執行；**一次一台**，等它追上再做下一台，Validator 不能同時停兩台以上）：

```bash
bash ~/besu/besu_peers.sh apply --dry-run   # 先看會改什麼
bash ~/besu/besu_peers.sh apply             # 改 docker-compose.yml（備份 .before-peers）、重建容器、等追上
bash ~/besu/besu_peers.sh status            # compose、static-nodes.json、admin_peers
```

`apply` 會在 `--rpc-ws-api` 加 `ADMIN`、掛上 `static-nodes.json`、加 `--static-nodes-file`；static-nodes.json 不存在時先放 bootnodes
（或 `--seed enode,...` 給的名單），HiBA 換新版後會改寫成完整名單。容器不是 host 網路（例如 Pi 的 bridge）時，
8546 要另外對應到主機的 `127.0.0.1`。

2026-12-04 已套用 173、141、205、11、12，Pi 手動改（bridge 網路：`ports` 加 `"127.0.0.1:8546:8546"`、容器內 `--rpc-ws-host=0.0.0.0`，
映像固定 26.11.0，備份 `docker-compose.yml.before-peers`）。HiBA 換版（ba19e70a）後 6 台 Besu 兩兩相連（每台 5 條），
各節點 `peerSync` 都是 名單 5、寫檔 ok、ADMIN ok。之前 141 和 11、12 之間、11 和 12 之間都沒有連線，Pi 關機時 11、12 各只剩 2 條。

### 新增一台 Besu（Validator 或只同步）

1. 裝 `docker.io`、`docker-compose-v2`，帳號加入 `docker` 群組。
2. 從 Pi 拿安裝檔（部署時自動放好）：`scp -r user@192.168.1.62:hiba_dist/besu ~/besu`，裡面的 `genesis.json` 必須和其他台完全相同。
   在 `~/besu` 產生標準設定（`docker-compose.node.yml`）：
   `bash besu_peers.sh init --p2p-host <這台的 IP> --bootnodes <accounting server 的 Besu enode>`，然後 `cd ~/besu && docker compose up -d`。
   不用依網段加 static nodes：HiBA 回報後約 30 秒，其他節點的名單裡就有它，它的名單裡也有其他節點。
3. 同步：區塊少的時候幾分鐘；第一次可在 log 看到 `Unable to retrieve blocks … Restarting after short delay.`，會自己重試。
   `eth_blockNumber` 和其他台一致才算追上。
4. 要成為 Validator：在**現有每台 Validator** 上 `python3 ~/besu/qbft_rpc.py qbft_proposeValidatorVote '["0x<新位址>", true]'`，
   過半數投票後下一個 epoch 前生效（`qbft_getValidatorsByBlockNumber` 確認）。投票是鏈上變更，先確認。
5. HiBA 節點的 `rpcURL` 改讀它（先備份 env.json），重啟 HiBA。

### 重建鏈（清空）時：合約放回原本的位址

合約位址只由部署者與 nonce 決定。舊鏈上管理員（`0xd98f…Bac5`）的 nonce 0 = TPMDeviceRegistry、8 = FileProtectionContract、
26 = ValidatorRegistry。`rebuild_contracts.sh` 在新鏈上照這些 nonce 部署（中間用 0 元自轉帳補號），再依匯出檔重新登記設備、
綁定錢包、套用 ValidatorRegistry 的例外，所以**節點的 env.json 都不用改**：

1. 清空前先在 Pi 匯出（唯讀）：設備（EK、公鑰、active、錢包）與 ValidatorRegistry 的例外 → `~/chain-export-20261203.json`。
2. 停掉所有 Besu，刪除 `data/` 底下除了 `key` 以外的東西，換新 genesis，啟動，確認出塊。
3. Pi：`sudo env "PATH=/home/user/.foundry/bin:$PATH" bash rebuild_contracts.sh --export <匯出檔> --contracts <合約目錄>`。
- 鏈上的檔案紀錄（FileProtectionContract 的上傳紀錄）不會搬，重建後是空的；檔案本身還在各節點。
- 從 PowerShell 執行的 `.ps1` 不要放中文註解：Windows PowerShell 5.1 讀沒有 BOM 的 UTF-8 會亂碼，下一行指令可能被當成註解吃掉。

**2026-12-03 重建與驗證**

| 項目 | 結果 |
|---|---|
| 重建 | 6 台 Besu 清空換新 genesis，第 1 塊由 173 出（round 1）；3 份合約部署回原位址；7 台設備重新登記（173、141、205、11、12、Pi、R1），5 個錢包綁定，Pi 的授權投票暫停；M1 門檻 4／active 6 |
| HiBA | 5 台都在線；205 重啟後從新鏈查到 173 的 EK 並完成 TLS；205 取 141 的檔案成功 |
| 5 台都在 | 交易 0.9 秒打包（出塊者 141） |
| 停 12（4/5） | 交易 1.6 秒打包（出塊者 205） |
| 再停 Pi | 交易 2.4 秒打包（出塊者 11） |
| 再停 11（3/5） | 停止出塊（預期） |
| 11 開回來（4/5） | 約 **8.5 分鐘**後才恢復出塊，之後交易 0.4 秒打包，6 台高度與 genesis 一致 |
| 改讀本機 Besu | 141、205、11、12 重啟後 `RPC URL: http://127.0.0.1:8545`，取檔成功 |

**恢復慢的原因**：QBFT 每一輪逾時從 `requesttimeoutseconds`（4 秒）開始、每輪加倍。停了約 4 分鐘時已在第 7 輪（約 8.5 分鐘），
人數湊回來後也要等這一輪到期；若該輪的提議者正好是停機的那台，還要再等下一輪。停越久恢復越久。

### 鏈停住時自動恢復（`besu_watchdog.py`）

QBFT 逾時加倍是正常設計，但虛擬機常開關、分批啟動時，各台輪次會錯開，要等很久。每台 Validator 用 crontab 每 5 分鐘檢查：
最新區塊超過「空區塊間隔 + 60 秒」沒前進，且連得到的 Validator（含自己）達到 ⌈2n/3⌉ 台，隔 40 秒再確認一次，
就在該時段第 50 秒重啟自己的 Besu。各台時鐘同步，所以會一起從第 0 輪開始，不需要總指揮。

新節點由 `besu_peers.sh init` 自動裝好；現有節點用下面第一行。帳號要在 docker 群組，不需要 sudo。

```bash
bash besu_peers.sh watchdog                 # 安裝或更新
python3 ~/besu/besu_watchdog.py status      # 只看狀態
python3 ~/besu/besu_watchdog.py uninstall
```

- 在線人數不夠時不重啟，只在 `~/besu/watchdog.log` 記一次；人數不夠要把節點開回來。
- 同一個區塊試 4 次沒恢復，之後只在整點和 30 分再試。
- 重啟時，還沒寫進區塊的交易可能消失，要由送出的程式重送。
- 每台 Validator 都要裝，沒裝的那台不會一起重啟。只同步的節點裝了也不會重啟，投票成為 Validator 後才開始作用。
- 測試：`python3 test_besu_watchdog.py`。
- 2026-12-29 實測：鏈停在 2538 塊約 2 小時（各台輪次為 6 和 10），5 台在 13:55:49–50 一起重啟，13:56:02 出第 2539 塊。

### 歷史

- 鏈 1（2026-12-03 上午）：173 先以只同步節點追上舊鏈（59 萬塊，約 25 分鐘），根站點改讀它；停 Pi 的 Besu 時根站點仍讀得到鏈。
- 同日舊鏈從第 593,218 塊起用 genesis `transitions` 把空區塊間隔改成 60 秒（genesis hash 不變，備份 `genesis.json.before-emptyblock`）；
  之後決定重建，改成上面的 5 台 Validator、空區塊 600 秒。
- 舊鏈每 2 秒一個空區塊（約 1 KB），鏈每天長約 45 MB，是重建的原因之一。

## 還沒處理

- Pi 的 compose 用 `hyperledger/besu:latest`（目前是 26.11.0），其他台固定 26.11.0；Pi 重建容器時可能換版。要換版時全部一起換。
- `setup_besu.sh` 產生的是「Pi 上 1～4 個 Validator」的舊架構，沒有上面這些設定；新增機器用 `besu_peers.sh init`。
- 8545、30303 都對整個區網開放，沒有節點白名單；開到公網前要先加（見 `docs/TARGET_ARCHITECTURE.md`）。
- 停機後恢復慢：已由 `besu_watchdog.py` 處理。另一個選項是 Besu 的實驗功能 `--Xqbft-enable-early-round-change`（收到 f+1 台的較高輪次就跟上），還沒試。
- `--sync-mode=FULL` 加 Bonsai 會關掉 trie log 上限（log：`Forcing --bonsai-limit-trie-logs-enabled=false`），區塊少時影響不大。
- 新設備免同步（快照複製）還沒做。

## 注意

- RPC（8545）目前對整個區網開放；正式環境用防火牆只開放給 HiBA 的機器。
- `setup_besu.sh` 預設用 `hyperledger/besu:latest`；要固定版本可設 `BESU_IMAGE=hyperledger/besu:<版本>`。
