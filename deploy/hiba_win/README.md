# HiBA Windows 安裝包

適用 Windows 10/11、Server 2019 以上（64 位元，要有 TPM 2.0）。不需要 Docker 或虛擬機。

## 產生安裝包（開發機）

```powershell
powershell -ExecutionPolicy Bypass -File build_package.ps1 -Jar <hiba-core-0.0.1.jar> -Jre <Temurin 21 JRE x64 .zip> -Template <env.json> -Out <新資料夾>
```

- JRE 從 https://adoptium.net 下載，自行核對 sha256。jar、JRE 和安裝包都不放進 git。
- `<jar>.sig` 存在時會一起放進去。範本裡有私鑰時會停止。

## 安裝

把整個安裝包複製到那台電腦，雙擊 `install.cmd`；要加參數時：

```powershell
.\install.cmd -Name NewNode-XXX -BrokerHosts "192.168.1.173,192.168.1.141"
```

參數與步驟見 `install_hiba.ps1` 開頭。中途失敗可以重跑，金鑰和設定會沿用。

| 項目 | 位置 |
|---|---|
| 程式（HiBA 只能讀） | `C:\Program Files\HiBA` |
| 設定、金鑰、檔案、紀錄 | `C:\ProgramData\HiBA` |
| 要分享的檔案 | `C:\ProgramData\HiBA\files` |
| 更新紀錄 | `C:\Program Files\HiBA\update\update.log` |

- HiBA 由排程工作「HiBA Node」在開機時以 LOCAL SERVICE 執行，結束後 10 秒自動重啟。
- 「HiBA Update」每 5 分鐘以 SYSTEM 檢查時鐘和新版。更新一定要有發版簽章、要支援 Windows；新版起不來會換回舊版。
- 防火牆只開放同一個區域網路連入 TCP 8088、8091、8095 和 UDP 4322。
- 放進 `files` 的新檔案約 20 秒後會自動出現在分享清單，不用重新啟動。
- **註冊後這台就有任務簽章的投票權**，門檻（過半數）可能提高。

## AI 問答（選用）

先裝好 HiBA，再雙擊 `install_ai.cmd`。安裝包要先用 `build_ai_package.ps1` 加入 AI：

```powershell
powershell -ExecutionPolicy Bypass -File build_ai_package.ps1 -OpenCode <opencode.exe> -Python <python-3.x-embed-amd64.zip> -PdfZip <pdf.zip> -Out <安裝包資料夾>
```

`pdf.zip` 沒有給就不能讀 PDF。內容：`pdftotext.exe`（Xpdf 4，Git for Windows 的 `ucrt64\bin` 就有）、它用到的三個 DLL（`libgcc_s_seh-1`、`libstdc++-6`、`libwinpthread-1`），以及 `cMap\`、`cidToUnicode\`（`poppler-data` 的 Adobe-CNS1、GB1、Japan1，沒有的話中文會變亂碼）。

| 項目 | 位置 |
|---|---|
| AI 程式 | `C:\Program Files\HiBA\ai` |
| 給 AI 讀的文件（AI 不能改） | `C:\ProgramData\HiBA-AI\files` |
| 模型設定（HiBA 寫入，有 API 金鑰） | `C:\ProgramData\HiBA-AI\config` |
| 問答紀錄 | `C:\ProgramData\HiBA-AI\home` |

### 開放其他資料夾和資料庫

AI 預設只讀 `C:\ProgramData\HiBA-AI\files`。要開放別的，雙擊 `C:\Program Files\HiBA\scripts\ai_access.cmd`，用選單操作：

- **找出執行中的系統並勾選**：列出找到的 SQLite 資料庫和文件資料夾，勾選的才開放。
- **加入資料夾**：AI 帳號得到讀取權限，只讀 PDF、Word、Excel、CSV、TXT；名稱像密碼的檔案、隱藏檔和捷徑不讀。
- **加入 SQLite 資料庫**：只能查，密碼、薪資、銀行帳號等欄位不開放。系統新增資料表後要再加一次。資料庫所在的那一層資料夾會一起給 AI 帳號讀取權限（要讀 `-wal` 檔）。
- **別台能不能用**：預設不能，別台來問時只讀固定的資料夾。

### 插件

AI 的額外工具做成插件，一個插件是 `ai\plugins\<名稱>\` 一個資料夾，開關後下一個問題就生效。內建的 `system`（電腦狀態）預設開啟；重裝會保留開關和自己加入的插件。

| 動作 | Windows（選單第 8 項，或 `ai_access.ps1`） | Linux |
|---|---|---|
| 列出 | `plugins` | `ai-erp plugin list` |
| 開關 | `plugin-on <名稱>`、`plugin-off <名稱>` | `ai-erp plugin on <名稱>`、`off <名稱>` |
| 加入（先關著） | `plugin-add <資料夾>` | `ai-erp plugin add <資料夾>` |
| 移除 | `plugin-remove <名稱>` | `ai-erp plugin remove <名稱>` |

自己寫插件時照 `hiba_dist/ai/plugins/system` 的格式：`plugin.json`、一支 Python 的 MCP 程式、選用的 `rules.md`。插件和 AI 用同一個帳號執行，Linux 上也就是 HiBA 的帳號，只加入信任的程式；能不能回答別台，由插件用環境變數 `AI_ORIGIN` 自己檢查。

### 電腦狀態（system 插件）

AI 可以查磁碟空間、記憶體、CPU、開機多久、服務有沒有在執行，以及執行中的程式清單。只能看，不能啟動或停止，也不顯示啟動指令。在這台電腦的 `http://127.0.0.1:8312` 提問都能用；別台來問預設不行，用選單第 6、7 項設定，或在系統管理員的 PowerShell 執行 `powershell -ExecutionPolicy Bypass -File "C:\Program Files\HiBA\scripts\ai_access.ps1" <指令>`：

| 指令 | 別台能看什麼 |
|---|---|
| `remote-status off`（預設） | 都不行 |
| `remote-status on` | 磁碟、記憶體、CPU、開機時間，以及用 `add-service <名稱>` 指定的服務有沒有在執行 |
| `remote-status full` | 再加上程式清單和所有服務（會透露這台裝了什麼軟體） |

Linux 用 `ai-erp remote-status share on|off|full`、`ai-erp remote-status service add|remove <名稱>`。

收回或移除 AI 時，會拿掉當初加上的權限；那個帳號原本就有的權限不動。Windows、使用者的整個資料夾、整個磁碟、網路磁碟和 HiBA 自己的資料夾不能開放。

- 排程工作「HiBA AI」以 NETWORK SERVICE 執行，和 HiBA 的帳號不同，讀不到 HiBA 的金鑰和錢包。
- 裝好約 2 分鐘後，在 accounting server 執行 `ai_key.sh` 發布一次 API 金鑰。不同客戶要用不同的群組和金鑰。
- 只移除 AI：`C:\Program Files\HiBA\scripts\uninstall_ai.ps1`。

## 移除

```powershell
powershell -ExecutionPolicy Bypass -File "C:\Program Files\HiBA\scripts\uninstall_hiba.ps1"
```

預設保留資料；`-RemoveData` 連金鑰一起刪除。鏈上的註冊要另外用投票暫停。

## 和 Linux 版的差別（尚未支援）

- 不會自動同步檔案合約位址；換合約時要改 `env.json`。
- 自動更新只換 jar，不換這些腳本、Java。
- 不能當跨網路站點的 broker（SSH 反向通道）。
- AI 找到系統後要由管理員勾選才開放；資料庫目前只支援 SQLite。
- 自動更新不換 AI 程式；要更新時重新執行 `install_ai.cmd`。
