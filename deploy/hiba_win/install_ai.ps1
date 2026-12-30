# 在已經裝好 HiBA 的 Windows 電腦安裝 AI 問答：別台可以選這台回答，AI 只讀指定的文件和資料庫。
# 裝好後用 ai_access.cmd 選擇要開放哪些資料夾和資料庫；重裝會保留原本的選擇。
#
# 雙擊 install_ai.cmd，或在系統管理員 PowerShell 執行：
#   powershell -ExecutionPolicy Bypass -File install_ai.ps1
#
# 會做的事（重跑是安全的）：
#   1. 程式放 C:\Program Files\HiBA\ai
#   2. 資料放 C:\ProgramData\HiBA-AI：files 是給 AI 讀的文件（AI 只能讀），config 是 HiBA 同步來的模型設定
#   3. 登記到 HiBA 的 env.json，重新啟動 HiBA
#   4. 建立開機自動啟動的排程工作，用 NETWORK SERVICE 執行（讀不到 HiBA 的金鑰和錢包）
# API 金鑰不在這裡輸入：裝好後由管理員執行 ai_key.sh 發布一次。
#
#   -TestRoot   測試：裝在 install_hiba.ps1 -TestRoot 用的資料夾，不需要系統管理員，不登記、不動 HiBA
param([string]$TestRoot)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'hiba_common.ps1')
$P = Get-HibaPaths $TestRoot
$pkg = Join-Path $PSScriptRoot 'ai'
$utf8 = New-Object Text.UTF8Encoding $false
function Ok($m) { Write-Host "  [OK] $m" -ForegroundColor Green }
function Step($m) { Write-Host "`n== $m ==" }
function Fail($m) { Write-Host "  [失敗] $m" -ForegroundColor Red; exit 1 }
function Icacls { $o = & "$env:SystemRoot\System32\icacls.exe" @args 2>&1; if ($LASTEXITCODE -ne 0) { throw "設定權限失敗：$o" } }
trap { Write-Host "  [失敗] $($_.Exception.Message)" -ForegroundColor Red; exit 1 }

Step '0. 檢查'
if (-not $TestRoot -and -not (Test-Admin)) { Fail '請用系統管理員身分執行（雙擊 install_ai.cmd）' }
if (-not [Environment]::Is64BitProcess) { Fail '需要 64 位元的 Windows 和 PowerShell' }
if (-not $TestRoot -and (-not (Test-Path $P.Env) -or -not (Test-Path $P.Jar))) { Fail '這台還沒安裝 HiBA，請先執行 install.cmd' }
$listed = @{}
foreach ($line in Get-Content -Encoding UTF8 (Join-Path $pkg 'SHA256SUMS')) {
    if ($line -notmatch '^([0-9a-f]{64})  ([\w.-]+)$') { continue }
    $want = $Matches[1]; $file = $Matches[2]
    if (-not (Test-Path (Join-Path $pkg $file)) -or (Get-FileHash -Algorithm SHA256 (Join-Path $pkg $file)).Hash -ne $want) { Fail "$file 缺少或和安裝包清單不符，請重新複製安裝包" }
    $listed[$file] = 1
}
$scripts = 'ai_ask.py', 'hiba_link.py', 'files_mcp.py', 'find_files.py', 'doc_text.py', 'win_file.py', 'win_access.py', 'db_access.py', 'lite_db.py', 'data_mcp.py', 'system_mcp.py', 'data_hints.json', 'register.py', 'ai_ask_page.html'
foreach ($f in $scripts + 'AGENTS_files.md', 'AGENTS_local.md', 'opencode.exe', 'python.zip') { if (-not $listed[$f]) { Fail "安裝包缺少 $f" } }
# 一般使用者可以在 ProgramData 先建好同名資料夾，那種不能用
if (Test-Path $P.AiData) {
    $item = Get-Item -Force $P.AiData
    $owner = (Get-Acl $P.AiData).GetOwner([Security.Principal.SecurityIdentifier]).Value
    if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint -or (-not $TestRoot -and $owner -notin 'S-1-5-18', 'S-1-5-32-544')) {
        Fail "$($P.AiData) 不是由系統管理員建立的，請先檢查裡面的內容並移走"
    }
}
Ok '安裝包完整'

Step '1. 安裝程式'
if (Get-ScheduledTask -TaskName $P.AiTask -ErrorAction SilentlyContinue) { Stop-Ai $P }
if (Get-NetTCPConnection -State Listen -LocalPort 8312 -ErrorAction SilentlyContinue) { Fail '連接埠 8312 已被別的程式使用' }
$app = Join-Path $P.Ai 'app'; $agent = Join-Path $P.Ai 'agent'; $py = Join-Path $P.Ai 'python'; $pdf = Join-Path $P.Ai 'pdf'
foreach ($d in $app, $agent, "${agent}_local", $py, $pdf) { if (Test-Path $d) { Remove-Item -Recurse -Force $d }; $null = New-Item -ItemType Directory -Force $d }
$null = New-Item -ItemType Directory -Force $P.Scripts
foreach ($f in $scripts) { Copy-Item -Force (Join-Path $pkg $f) $app }
if ($listed['pdf.zip']) {
    Expand-Archive -Path (Join-Path $pkg 'pdf.zip') -DestinationPath $pdf
    $rc = Get-ChildItem (Join-Path $pdf 'cMap') -Directory | ForEach-Object { "cMapDir $($_.Name) `"$($_.FullName)`""; "cidToUnicode $($_.Name) `"$(Join-Path $pdf "cidToUnicode\$($_.Name)")`"" }
    [IO.File]::WriteAllLines((Join-Path $pdf 'xpdfrc'), [string[]]$rc, $utf8)   # 中文字型對照表
} else { Write-Host '  [注意] 安裝包沒有 pdf.zip，AI 不能讀 PDF' -ForegroundColor Yellow }
Copy-Item -Force (Join-Path $pkg 'opencode.exe') $P.Ai
Expand-Archive -Path (Join-Path $pkg 'python.zip') -DestinationPath $py
$pth = @(Get-ChildItem $py -Filter 'python*._pth')
if ($pth.Count -ne 1 -or -not (Test-Path "$py\python.exe")) { Fail 'python.zip 不是 Windows 的 embeddable 版' }
[IO.File]::AppendAllText($pth[0].FullName, "`r`n..\app`r`n", $utf8)   # 這個版本不會自動找程式所在的資料夾
foreach ($f in 'hiba_common.ps1', 'hiba_ai_run.ps1', 'uninstall_hiba.ps1', 'uninstall_ai.ps1', 'ai_access.ps1', 'ai_access.cmd') { Copy-Item -Force (Join-Path $PSScriptRoot $f) $P.Scripts }
Copy-Item -Force (Join-Path $pkg 'AGENTS_files.md') (Join-Path $agent 'AGENTS.md')
[IO.File]::WriteAllText("${agent}_local\AGENTS.md", ((@('AGENTS_files.md', 'AGENTS_local.md') | ForEach-Object { [IO.File]::ReadAllText((Join-Path $pkg $_)) }) -join "`n"), $utf8)
# agent 只能讀 files；agent_local 另外能用 ai_access.ps1 開放的資料夾和資料庫
foreach ($x in @{ dir = $agent; use = @{ files = @(); system = @() } }, @{ dir = "${agent}_local"; use = @{ files = @('--auto'); data = @(); system = @() } }) {
    $servers = [ordered]@{}; $rules = @(@{ action = '*'; resource = '*'; effect = 'deny' })
    foreach ($n in $x.use.Keys) {
        $servers[$n] = @{ type = 'local'; codemode = $false; command = @("$py\python.exe", '-X', 'utf8', "$app\${n}_mcp.py") + $x.use[$n] }
        $rules += @{ action = "${n}_*"; resource = '*'; effect = 'allow' }
    }
    $conf = [ordered]@{ '$schema' = 'https://opencode.ai/config.json'; automations = $false; mcp = @{ servers = $servers }; permissions = $rules }
    [IO.File]::WriteAllText((Join-Path $x.dir 'opencode.json'), ($conf | ConvertTo-Json -Depth 10), $utf8)
}
$v = & "$py\python.exe" -X utf8 -c 'import sys, sqlite3, ctypes, hiba_link, find_files, win_file, win_access, data_mcp, system_mcp; print(sys.version.split()[0])'
if ($LASTEXITCODE -ne 0) { Fail 'Python 不能執行' }
Ok "程式在 $($P.Ai)（Python $v）"

Step '2. 資料夾與權限'
$me = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
$ai = if ($TestRoot) { $me } else { $AiSid }
$hiba = if ($TestRoot) { $me } else { $ServiceSid }
$right = if ($TestRoot) { 'M' } else { 'RX' }   # 測試時 AI 就是目前的帳號，還要能建立下面的資料夾
$null = New-Item -ItemType Directory -Force $P.AiData
Icacls $P.AiData /inheritance:r /grant:r '*S-1-5-18:(OI)(CI)F' '*S-1-5-32-544:(OI)(CI)F' "*${ai}:(OI)(CI)$right"
foreach ($d in 'config', 'home', 'files') { $null = New-Item -ItemType Directory -Force (Join-Path $P.AiData $d) }
Icacls (Join-Path $P.AiData 'config') /grant "*${hiba}:(OI)(CI)M"
Icacls (Join-Path $P.AiData 'home') /grant "*${ai}:(OI)(CI)M"
Icacls (Join-Path $P.AiData 'files') /grant "*${me}:(OI)(CI)M"
if (-not $TestRoot) {
    Icacls $P.AiData /grant "*${me}:RX"
    Icacls (Join-Path $P.Data 'logs') /grant "*${AiSid}:(OI)(CI)RX"   # 只用來查是哪一台問的
}
Ok "給 AI 讀的文件放在 $($P.AiData)\files（AI 只能讀，不能改）"

if (-not $TestRoot) {
    Step '3. 登記到 HiBA'
    $env:HIBA_ENV = $P.Env; $env:AI_DIR = $P.AiData
    $out = & "$py\python.exe" -X utf8 "$app\register.py"
    if ($LASTEXITCODE -ne 0) { Fail "登記失敗：$out" }
    $c = Get-Content -Raw -Encoding UTF8 $P.Env | ConvertFrom-Json
    $source = $c.DataSources.PSObject.Properties | Where-Object { $_.Value.url -eq 'http://127.0.0.1:8312' } | Select-Object -First 1 -ExpandProperty Name
    if (-not $source -or -not $c.HiBANetwork.nodeName) { Fail 'env.json 登記後不正確' }
    [IO.File]::WriteAllText((Join-Path $P.Ai 'source.txt'), $source, $utf8)
    Ok "這台的 AI 名稱是 $source"
}

Step '4. 啟動 AI'
$a = "-NoProfile -NonInteractive -WindowStyle Hidden -ExecutionPolicy Bypass -File `"$(Join-Path $P.Scripts 'hiba_ai_run.ps1')`""
if ($TestRoot) { $a += " -TestRoot `"$TestRoot`"" }
$action = New-ScheduledTaskAction -Execute "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe" -Argument $a
$set = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -StartWhenAvailable -MultipleInstances IgnoreNew `
    -Priority 5 -ExecutionTimeLimit ([TimeSpan]::Zero) -RestartCount 999 -RestartInterval (New-TimeSpan -Minutes 1)
if ($TestRoot) { $null = Register-ScheduledTask -Force -TaskName $P.AiTask -Action $action -Settings $set }
else {
    $null = Register-ScheduledTask -Force -TaskName $P.AiTask -Description 'HiBA AI 問答（開機自動啟動）' -Action $action -Settings $set `
        -Trigger (New-ScheduledTaskTrigger -AtStartup) -Principal (New-ScheduledTaskPrincipal -UserId $AiSid -LogonType ServiceAccount)
}
Start-ScheduledTask -TaskName $P.AiTask
$up = $false
for ($i = 0; $i -lt 30 -and -not $up; $i++) {
    Start-Sleep -Seconds 1
    try { $up = [bool](Get-Url 'http://127.0.0.1:8312/api/list' 3) } catch {}
}
if (-not $up) { Fail "AI 問答服務沒有啟動，請看 $($P.AiData)\home\.local\state\ai_ask.log" }
Ok 'AI 問答服務執行中'

if (-not $TestRoot) {
    Step '5. 重新啟動 HiBA'
    Stop-Hiba $P
    if (-not (Start-HibaAndCheck $P 5)) { Fail "HiBA 沒有正常啟動，請看 $($P.Data)\logs\startup.log；env.json 的備份在同一個資料夾" }
    Ok 'HiBA 已重新啟動'
    if (Test-Path (Join-Path $P.AiData 'config\opencode.json')) { Ok '模型設定已經有了' }
    else { Write-Host "`n還差一步：約 2 分鐘後，由管理員在 accounting server 執行 bash ~/hiba_dist/ai_key.sh 發布一次 API 金鑰。" }
}
Write-Host "`n安裝完成。文件放在：$($P.AiData)\files"
Write-Host "要開放其他資料夾或資料庫：雙擊 $(Join-Path $P.Scripts 'ai_access.cmd')"
exit 0
