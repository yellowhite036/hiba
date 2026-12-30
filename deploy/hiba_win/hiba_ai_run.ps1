# 執行 AI 問答服務，結束就在 10 秒後重新啟動（由排程工作「HiBA AI」在開機時執行）。
param([string]$TestRoot)
$ErrorActionPreference = 'Continue'
. (Join-Path $PSScriptRoot 'hiba_common.ps1')
$P = Get-HibaPaths $TestRoot
$homeDir = Join-Path $P.AiData 'home'
$state = Join-Path $homeDir '.local\state'
$tmp = Join-Path $homeDir 'tmp'
$null = New-Item -ItemType Directory -Force $state, $tmp
Set-Location $homeDir
# 所有會寫入的東西都集中在 home 底下
$env:USERPROFILE = $env:HOME = $homeDir
$env:TEMP = $env:TMP = $tmp
$env:APPDATA = Join-Path $homeDir 'AppData\Roaming'
$env:LOCALAPPDATA = Join-Path $homeDir 'AppData\Local'
$env:XDG_CONFIG_HOME = Join-Path $homeDir '.config'
$env:XDG_DATA_HOME = Join-Path $homeDir '.local\share'
$env:XDG_CACHE_HOME = Join-Path $homeDir '.cache'
$env:XDG_STATE_HOME = $state
$env:OPENCODE_CONFIG = Join-Path $P.AiData 'config\opencode.json'
$env:OPENCODE_DISABLE_AUTOUPDATE = '1'
$env:AI_ASK_OPENCODE = Join-Path $P.Ai 'opencode.exe'
$env:AI_ASK_AGENT = Join-Path $P.Ai 'agent'
$env:AI_FILES = Join-Path $P.AiData 'files'
$env:AI_ACCESS = Join-Path $P.AiData 'access.json'       # 管理員用 ai_access.ps1 開放的項目，AI 不能改
$env:DB_READERS = Join-Path $P.AiData 'databases.json'
$env:AI_DIR = $P.AiData; $env:HIBA_PROGRAM = $P.Program; $env:HIBA_DATA = $P.Data
Remove-Item -Force (Join-Path $tmp 'hiba_pdf_*') -ErrorAction SilentlyContinue   # 上次中斷時留下的暫存檔
$env:AI_SOURCE = "$(Get-Content (Join-Path $P.Ai 'source.txt') -ErrorAction SilentlyContinue)".Trim()
$env:HIBA_LOG = Join-Path $P.Data 'logs\hiba.log'
if ($TestRoot) { $env:HIBA_URL = 'http://127.0.0.1:9' }   # 測試不連這台正式的 HiBA，題目才不會寫上鏈
$log = Join-Path $state 'ai_ask.log'
$utf8 = New-Object Text.UTF8Encoding $false
try { [Console]::OutputEncoding = $utf8 } catch {}

function Write-Log([string]$Line) {
    if ((Test-Path $log) -and (Get-Item $log).Length -gt 5MB) { Move-Item -Force $log "$log.1" }
    [IO.File]::AppendAllText($log, $Line + "`r`n", $utf8)
}

while ($true) {
    Write-Log "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') start"
    & (Join-Path $P.Ai 'python\python.exe') -X utf8 (Join-Path $P.Ai 'app\ai_ask.py') 2>&1 | ForEach-Object { Write-Log "$_" }
    Write-Log "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') ended (exit code $LASTEXITCODE), restart in 10 s"
    Start-Sleep -Seconds 10
}
