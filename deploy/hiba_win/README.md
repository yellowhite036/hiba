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
powershell -ExecutionPolicy Bypass -File build_ai_package.ps1 -OpenCode <opencode.exe> -Python <python-3.x-embed-amd64.zip> -Out <安裝包資料夾>
```

| 項目 | 位置 |
|---|---|
| AI 程式 | `C:\Program Files\HiBA\ai` |
| 給 AI 讀的文件（AI 不能改） | `C:\ProgramData\HiBA-AI\files` |
| 模型設定（HiBA 寫入，有 API 金鑰） | `C:\ProgramData\HiBA-AI\config` |
| 問答紀錄 | `C:\ProgramData\HiBA-AI\home` |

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
- AI 只讀 `files` 資料夾，不會自動尋找系統和資料庫。安裝包沒有 `pdftotext.exe` 時不能讀 PDF。
- 自動更新不換 AI 程式；要更新時重新執行 `install_ai.cmd`。
