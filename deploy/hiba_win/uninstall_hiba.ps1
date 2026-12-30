# 移除 HiBA（系統管理員 PowerShell）：
#   powershell -ExecutionPolicy Bypass -File "C:\Program Files\HiBA\scripts\uninstall_hiba.ps1"
# 預設保留 C:\ProgramData\HiBA（TPM 金鑰檔、錢包、設定、檔案），重新安裝時會沿用同一個身分。
#   -RemoveData   連資料一起刪除（要輸入節點名稱確認，刪掉後無法復原）
param([switch]$RemoveData, [string]$TestRoot)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'hiba_common.ps1')
$P = Get-HibaPaths $TestRoot
if (-not $TestRoot -and -not (Test-Admin)) { Write-Host '請用系統管理員身分執行'; exit 1 }
$name = ''; $ek = ''
if (Test-Path $P.Env) { $name = (Get-Content -Raw -Encoding UTF8 $P.Env | ConvertFrom-Json).HiBANetwork.nodeName }
$reg = Join-Path $P.Data 'tpm_registration.txt'
if (Test-Path $reg) { $ek = (Get-Content $reg | Where-Object { $_ -like 'EK=*' }) -replace '^EK=', '' }

if (Get-ScheduledTask -TaskName $P.UpdateTask -ErrorAction SilentlyContinue) {
    Stop-ScheduledTask -TaskName $P.UpdateTask
    Unregister-ScheduledTask -TaskName $P.UpdateTask -Confirm:$false
}
if (Get-ScheduledTask -TaskName $P.AiTask -ErrorAction SilentlyContinue) {
    Stop-Ai $P
    Unregister-ScheduledTask -TaskName $P.AiTask -Confirm:$false
    Write-Host "AI 已移除；它的文件和紀錄保留在 $($P.AiData)（裡面的 config 有 API 金鑰）。"
}
Stop-Hiba $P
if (Get-ScheduledTask -TaskName $P.NodeTask -ErrorAction SilentlyContinue) { Unregister-ScheduledTask -TaskName $P.NodeTask -Confirm:$false }
if (-not $TestRoot) { Get-NetFirewallRule -Group $P.FirewallGroup -ErrorAction SilentlyContinue | Remove-NetFirewallRule }
Set-Location $env:SystemRoot
if (Test-Path $P.Program) { Remove-Item -Recurse -Force $P.Program }
Write-Host 'HiBA 程式、排程工作和防火牆規則已移除。'
if ($RemoveData -and (Test-Path $P.Data)) {
    Write-Host "即將永久刪除 $($P.Data)：包含這台的簽章金鑰、錢包、設定，以及 files 和 receiveFile 裡的檔案。"
    if ((Read-Host "輸入節點名稱 $name 確認刪除") -ceq $name -and $name) {
        Remove-Item -Recurse -Force $P.Data; Write-Host '資料已刪除。'
    } else { Write-Host '沒有刪除資料。' }
} else { Write-Host "資料保留在 $($P.Data)。" }
if ($ek) {
    Write-Host "`n注意：這台在鏈上的註冊還在，仍算在簽章門檻的總數裡。不再使用時，請發起投票暫停它："
    Write-Host "  hiba_ctl.sh gov 173 suspend $ek `"node removed`""
}
