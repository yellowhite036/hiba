# hiba_dist：節點安裝與自動更新腳本

accounting server（Pi）上的 `~/hiba_dist` 是新節點安裝時抓的資料夾。這裡只放腳本；
jar 和設定範本不進 git：

| 檔案 | 在 git 裡 | 說明 |
|---|---|---|
| `install_node.sh` | ✔ | 在新節點上執行：裝 JDK、建立軟體 TPM、建立 `~/HiBA`、註冊 TPM、設定開機自動啟動，最後呼叫 `setup_node.sh` |
| `setup_node.sh` | ✔ | 在節點上更新 jar／設定並重啟 HiBA，安裝自動更新計時器（`--status`、`--rollback` 等選項見檔頭） |
| `hiba_autoupdate.sh` | ✔ | 由 `setup_node.sh` 安裝成 `/usr/local/sbin/hiba-autoupdate`，每 2 分鐘向 accounting server 比對 jar 版本 |
| `register_node.sh` | ✔ | 在 accounting server 上把節點的 TPM 註冊到 TPMDeviceRegistry，第三個參數給錢包位址時一併綁定設備錢包（`install_node.sh` 透過 ssh 呼叫） |
| `bind_wallets.sh` | ✔ | 在有管理員私鑰的 Pi 上執行：讀各節點 TPM 簽過的錢包聲明（`/api/wallets`），用鏈上公鑰驗章後一次綁定所有節點的設備錢包 |
| `move_admin_key.sh` | ✔ | 在 Pi 上執行一次：把管理員私鑰從 `~/HiBA/env.json` 移到 `/home/user/.hiba_admin.key`（root、600），HiBA 改以唯讀模式連鏈；`register_node.sh`、`bind_wallets.sh` 改讀這個檔案 |
| `validators.sh` | ✔ | M1 多 Validator 授權：在 Pi 上管理鏈上的 ValidatorRegistry（`list`、`add <EK> <網域> <IP:8095>`、`suspend`/`resume`/`revoke`、`threshold`），`set-env` 把合約位址寫進 env.json |
| `install_ai.sh`、`ai/` | ✔ | AI 問答：`install_node.sh` 會自動安裝（`--no-ai` 略過），已裝好 HiBA 的節點可單獨執行 `install_ai.sh`。不會跟著 jar 自動更新，更新要重跑 |
| `~/hiba_ai/opencode-linux-x86_64` | ✘ | OpenCode 執行檔（約 260 MB），放在 Pi 的 `hiba_dist` **外面**，要裝 AI 的節點才下載；檢查碼在 `ai/opencode.sha256` |
| `hiba-core-0.0.1.jar` | ✘ | 編譯產物，由 Pi 編譯後複製進 `~/hiba_dist` |
| `template/` | ✘ | 新節點的 env.json 等設定範本，**含區塊鏈私鑰**，只放在 Pi 上 |

這些 `.sh` 也會被 `hiba-core/pom.xml` 打包進 jar 的 `hiba_dist/`。節點的自動更新換上新 jar 後，
會從 jar 取出新版 `hiba_autoupdate.sh` 自我更新，並順便把 `hiba.service` 改成 `Restart=always`、
調寬軟體 TPM 的字典攻擊保護，所以已安裝的節點只要 jar 是最新版就好。

## 更新 Pi 上的 hiba_dist

在 Pi 上編譯完之後：

```bash
cp -r ~/build/hiba-dev/hiba/deploy/hiba_dist/{*.sh,ai} ~/hiba_dist/ && cp ~/HiBA/hiba-core-0.0.1.jar ~/hiba_dist/
```

## 新節點安裝

```bash
scp -r user@192.168.1.62:/home/user/hiba_dist ~/ && bash ~/hiba_dist/install_node.sh --name NewNode-XXX
```

安裝 AI 時會問模型網址和金鑰；直接按 Enter 就先裝成「只能提問」，之後重跑 `bash ~/hiba_dist/install_ai.sh` 補上。
資料庫要另外授權才查得到：`ai-erp db list`、`ai-erp db grant 系統名稱`。
