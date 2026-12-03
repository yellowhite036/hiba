# Besu 私有鏈：取代 Anvil 測試鏈

正式使用時，HiBA 的設備註冊（`TPMDeviceRegistry`）與檔案保護（`FileProtectionContract`）合約部署在
Hyperledger Besu 私有鏈上（QBFT 共識、零手續費、資料存在硬碟、只給授權機器連線）。

| 檔案 | 在哪台執行 | 做什麼 |
|---|---|---|
| `setup_besu.sh` | Pi（鏈主機） | 用 Docker 建立 1 或 4 個 Besu 驗證節點，RPC 開在 `:8545` |
| `deploy_contracts.sh` | 有 Foundry 的 x86 機器（例如 192.168.1.60） | 產生正式的管理員 / 檔案上鏈帳號，部署兩份合約 |
| `update_env.sh` | Pi | 把 Pi 與節點範本的 env.json 換成新鏈的設定 |
| `deploy_validator_registry.sh` | 有 Foundry 的 x86 機器 | 部署 ValidatorRegistry（M1 授權簽章的 Validator 名單），用同一把管理員私鑰 |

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

## 只同步、不出塊的 Besu 節點（鏈 1）

站點內的 HiBA 節點讀自己站點的 Besu，不必每台都連 Pi。同步節點不是 Validator：保存完整帳本、提供 RPC，
收到的交易經 P2P 轉給 Validator 打包。2026-12-03 起 173 跑一個，根站點（173、141、205）的 `rpcURL` 改讀它。

**Validator（Pi）要先開放 P2P**：`~/besu/docker-compose.yml` 加上

```yaml
    ports:
      - "30303:30303/tcp"
      - "30303:30303/udp"
    command:
      - --p2p-host=192.168.1.62     # 對外位址；不設的話 enode 會是 Docker 內部位址，別台連不到
```

Pi 的 enode（給同步節點當 bootnode）：

```bash
curl -s -X POST -H 'Content-Type: application/json' -d '{"jsonrpc":"2.0","method":"net_enode","params":[],"id":1}' http://192.168.1.62:8545
```

**同步節點**（例：173，帳號 `abcd`，需要 `docker.io`、`docker-compose-v2`，帳號加入 `docker` 群組）：
`~/besu/genesis.json` 從 Pi 的 `~/besu/genesis.json` 複製（必須完全相同），`~/besu/data` 建空目錄，
`~/besu/docker-compose.yml`：

```yaml
services:
  besu:
    image: hyperledger/besu:26.11.0     # 和 Validator 同一版
    container_name: besu-sync
    restart: unless-stopped
    user: "1000:1000"
    network_mode: host
    environment:
      - BESU_OPTS=-Xmx1g
    # 映像預設開 JFR，每次啟動在 /tmp 留約 250 MB，容器重啟不會清；啟動前先清掉
    entrypoint:
      - /bin/sh
      - -c
      - 'rm -rf /tmp/20*_1 /tmp/librocksdbjni*.so /tmp/besu_native_ec@*; exec besu-entry.sh "$$@"'
      - besu-wrap
    volumes:
      - ./genesis.json:/config/genesis.json:ro
      - ./data:/data
    command:
      - --data-path=/data
      - --genesis-file=/config/genesis.json
      - --min-gas-price=0
      - --sync-mode=FULL
      - --p2p-host=192.168.1.173
      - --p2p-port=30303
      - --bootnodes=enode://<Pi 的 enode 公鑰>@192.168.1.62:30303
      - --host-allowlist=*
      - --rpc-http-enabled
      - --rpc-http-host=0.0.0.0
      - --rpc-http-port=8545
      - --rpc-http-api=ETH,NET,WEB3,TXPOOL,QBFT
      - --rpc-http-cors-origins=*
```

```bash
cd ~/besu && docker compose up -d
```

- 第一次要從第 1 塊同步（2026-12-03 約 59 萬塊，173 約 25 分鐘，每秒 400～450 塊；資料約 1.4 GB、記憶體約 1 GB）。
  過程中會看到 `Unable to retrieve blocks … Chain download failed. Restarting after short delay.`，會自己重試，不影響。
- `eth_syncing` 回 `false`、`eth_blockNumber` 和 Pi 相差 1～2 塊以內才算追上；同步中不接受交易。
- 追上之後把站點內節點的 `~/HiBA/env.json` 的 `rpcURL` 改成 `http://<同步節點>:8545`（先備份），重啟 HiBA。
  啟動 log 的 `RPC URL:` 會顯示新位址。

**2026-12-03 驗證結果**

| 項目 | 結果 |
|---|---|
| 同步 | 173 追到 591,975 塊，和 Pi 一致 |
| 交易經同步節點送出 | 一次性帳號經 173 送 0 元交易，Pi 打包在 591,981 塊（status true），173 讀得到同一張收據；兩邊該塊 hash 相同 |
| 根站點改讀 173 | 173、141、205 重啟後 `RPC URL: http://192.168.1.173:8545`，TLS 對照鏈上 EK、Registry 權限檢查正常；205 取 141 的檔案成功；173 重啟約 1 分鐘內回到根 broker |
| Pi 的 Besu 停機 | 停 Pi 的 Besu 約 1 分 45 秒：173 照常回應（Registry、ValidatorRegistry 讀得到）；這段時間重啟 205，它照樣連回 173、從鏈上查 EK 並完成 TLS，取檔成功。Pi 是唯一 Validator，停機期間不出塊，重開後 Pi、173 都從 592,185 塊繼續 |

## 空區塊間隔（磁碟用量）

QBFT 沒有交易時也照 `blockperiodseconds`（2 秒）出空區塊，每塊約 1 KB，鏈每天長約 45 MB（每台 Besu 都要存一份）。
2026-12-03 起從第 **593,218** 塊開始 `emptyblockperiodseconds: 60`：沒有交易時每 60 秒一塊，有交易時照樣 2 秒左右打包，
鏈每天長約 1.5～2 MB。設定寫在 genesis 的 `config.transitions`（genesis hash 不變，不用重建鏈）：

```json
    "transitions": {
      "qbft": [
        { "block": 593218, "emptyblockperiodseconds": 60 }
      ]
    }
```

- **每一台 Besu**（Validator 與同步節點）的 genesis 都要完全相同；新加入的節點直接用含 transitions 的版本。
  改之前的版本備份為 `genesis.json.before-emptyblock`（Pi、173）。
- 要再改：在 `qbft` 陣列加一筆新的 `{ "block": <未來的區塊>, ... }`，所有節點換 genesis，在該區塊前逐台重啟。
- 原地改寫檔案（保留 inode），容器的 bind mount 才看得到新內容；改完 `docker restart`。
- 測試鏈驗證（Besu 26.11.0，10 秒）：生效前每 2 秒一塊、生效後沒有交易時每 10 秒一塊；送交易 2.2～2.4 秒內打包。

## 還沒處理（鏈 1 之後）

- Pi 的 compose 用 `hyperledger/besu:latest`（目前是 26.11.0）；重建容器時可能換版，和同步節點不同版。要換版時兩邊一起換。
- `setup_besu.sh` 產生的 compose 還沒有 30303 對外、`--p2p-host` 和 JFR 清理，產生的 genesis 也沒有 `emptyblockperiodseconds`；
  目前 Pi 上的是手動改過的（備份 `docker-compose.yml.before-chain1`、`genesis.json.before-emptyblock`）。
- 8545、30303 都對整個區網開放，沒有節點白名單；開到公網前要先加（見 `docs/TARGET_ARCHITECTURE.md`）。
- 11、12（10.10.2.x 站點）仍讀 Pi；要讀自己站點的 Besu 是鏈 2。

## 注意

- 4 個驗證節點都在同一台 Pi 上時，Pi 壞掉整條鏈就停了；正式環境把節點分散到不同機器。
- RPC（8545）目前對整個區網開放；正式環境用防火牆只開放給 HiBA 的機器。
- `setup_besu.sh` 預設用 `hyperledger/besu:latest`；要固定版本可設 `BESU_IMAGE=hyperledger/besu:<版本>`。
