# 只移除 AI 問答，HiBA 繼續使用（系統管理員 PowerShell）：
#   powershell -ExecutionPolicy Bypass -File "C:\Program Files\HiBA\scripts\uninstall_ai.ps1"
# 會刪除這台的模型設定（有 API 金鑰）；files 裡的文件和問答紀錄保留。
param([string]$TestRoot)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'hiba_common.ps1')
$P = Get-HibaPaths $TestRoot
if (-not $TestRoot -and -not (Test-Admin)) { Write-Host '請用系統管理員身分執行'; exit 1 }
if (Get-ScheduledTask -TaskName $P.AiTask -ErrorAction SilentlyContinue) {
    Stop-Ai $P
    Unregister-ScheduledTask -TaskName $P.AiTask -Confirm:$false
}
if (-not $TestRoot -and (Test-Path $P.Env)) {
    $c = Get-Content -Raw -Encoding UTF8 $P.Env | ConvertFrom-Json
    $names = @($c.DataSources.PSObject.Properties | Where-Object { $_.Value.url -eq 'http://127.0.0.1:8312' } | ForEach-Object { $_.Name })
    foreach ($n in $names) { $c.DataSources.PSObject.Properties.Remove($n) }
    if ($c.SharedSettings -and $c.SharedSettings.PSObject.Properties['aiDir']) { $c.SharedSettings.PSObject.Properties.Remove('aiDir') }
    Copy-Item -Force $P.Env "$($P.Env).bak"
    [IO.File]::WriteAllText($P.Env, ($c | ConvertTo-Json -Depth 20), (New-Object Text.UTF8Encoding $false))
    Stop-Hiba $P
    if (-not (Start-HibaAndCheck $P 5)) { Write-Host "HiBA 沒有正常啟動，請看 $($P.Data)\logs\startup.log" }
}
$tool = Join-Path $P.Scripts 'ai_access.ps1'
if ((Test-Path $tool) -and (Test-Path (Join-Path $P.Ai 'python\python.exe'))) {   # 收回當初開放的讀取權限
    $a = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $tool, 'clear'); if ($TestRoot) { $a += '-TestRoot', $TestRoot }
    & "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe" @a
    if ($LASTEXITCODE -ne 0) { Write-Host '開放過的資料夾權限沒有完全收回，請先處理再移除'; exit 1 }
}
Set-Location $env:SystemRoot
if (Test-Path $P.Ai) { Remove-Item -Recurse -Force $P.Ai }
foreach ($f in 'opencode.json', 'opencode.json.previous') { Remove-Item -Force (Join-Path $P.AiData "config\$f") -ErrorAction SilentlyContinue }
Write-Host "AI 已移除。文件和問答紀錄保留在 $($P.AiData)。"
exit 0
