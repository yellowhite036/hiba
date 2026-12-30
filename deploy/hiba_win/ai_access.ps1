# 選擇這台的 AI 可以讀哪些資料夾和資料庫（系統管理員）。雙擊 ai_access.cmd 會出現選單；也可以直接下指令：
#   ai_access.ps1 list
#   ai_access.ps1 scan                      找出執行中的系統，勾選要開放的
#   ai_access.ps1 add-folder D:\ERP\報表     AI 只拿到讀取權限
#   ai_access.ps1 remove-folder D:\ERP\報表
#   ai_access.ps1 add-db D:\ERP\data\erp.db （SQLite；密碼、薪資等欄位不開放。系統新增資料表後要再執行一次）
#   ai_access.ps1 remove-db 名稱
#   ai_access.ps1 remote on|off             別台裝置來問時，能不能用這裡開放的內容（預設不能）
#   ai_access.ps1 remote-status on|off|full 別台能不能查這台的磁碟空間、記憶體、開機時間（預設不能）；full 連程式清單和所有服務都能看
#   ai_access.ps1 add-service 名稱           別台可以查有沒有在執行的服務；remove-service 收回
#   ai_access.ps1 plugins                   列出 AI 的插件；plugin-on 名稱、plugin-off 名稱 開關
#   ai_access.ps1 plugin-add 資料夾          加入別的插件（先關著）；plugin-remove 名稱 移除
#   ai_access.ps1 clear                     全部收回
# 加入或移除後馬上生效，不用重新啟動。
param([string]$Action, [string]$Target, [string]$TestRoot)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'hiba_common.ps1')
$P = Get-HibaPaths $TestRoot
$utf8 = New-Object Text.UTF8Encoding $false
$file = Join-Path $P.AiData 'access.json'
$sid = if ($TestRoot) { 'S-1-5-32-546' } else { $AiSid }   # 測試時改用 Guests，不影響真正的 AI 帳號
$actions = 'list', 'scan', 'add-folder', 'remove-folder', 'add-db', 'remove-db', 'remote', 'remote-status', 'add-service', 'remove-service', 'plugins', 'plugin-on', 'plugin-off', 'plugin-add', 'plugin-remove', 'clear'
if (-not $TestRoot -and -not (Test-Admin)) { Write-Host '請用系統管理員身分執行（雙擊 ai_access.cmd）'; exit 1 }
if (-not (Test-Path (Join-Path $P.Ai 'python\python.exe'))) { Write-Host '這台還沒安裝 AI'; exit 1 }
$env:AI_ACCESS = $file; $env:DB_READERS = Join-Path $P.AiData 'databases.json'
$env:AI_DIR = $P.AiData; $env:HIBA_PROGRAM = $P.Program; $env:HIBA_DATA = $P.Data
try { [Console]::OutputEncoding = $utf8 } catch {}

function Invoke-Py {
    $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    $out = & (Join-Path $P.Ai 'python\python.exe') -X utf8 (Join-Path $P.Ai 'app\win_access.py') @args 2>&1
    $code = $LASTEXITCODE; $ErrorActionPreference = $old
    if ($code -ne 0) { throw "$($out | Select-Object -Last 1)" }
    $j = "$out" | ConvertFrom-Json
    foreach ($x in $j) { $x }   # PowerShell 5.1 會把整個清單當成一個物件
}
function Invoke-Plugins {
    $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    $out = & (Join-Path $P.Ai 'python\python.exe') -X utf8 (Join-Path $P.Ai 'app\ai_plugins.py') @args 2>&1
    $code = $LASTEXITCODE; $ErrorActionPreference = $old
    if ($code -ne 0) { throw "$($out | Select-Object -Last 1)" }
    $out | ForEach-Object { Write-Host "  $_" }
}
function Read-Access {
    $c = if (Test-Path $file) { Get-Content -Raw -Encoding UTF8 $file | ConvertFrom-Json } else { $null }
    @{ remote = [bool]($c -and $c.remoteSystemFiles); folders = @(if ($c) { $c.folders | Where-Object { $_ } }); acl = @(if ($c) { $c.acl | Where-Object { $_ } }); status = [bool]($c -and $c.remoteStatus); processes = [bool]($c -and $c.remoteProcesses); services = @(if ($c) { $c.remoteServices | Where-Object { $_ } }) }
}
function Save-Access($c) {
    $o = [ordered]@{ remoteSystemFiles = $c.remote; folders = @($c.folders); acl = @($c.acl); remoteStatus = $c.status; remoteProcesses = $c.processes; remoteServices = @($c.services) }
    [IO.File]::WriteAllText("$file.tmp", (ConvertTo-Json $o -Depth 5), $utf8)
    if (Test-Path $file) { [IO.File]::Replace("$file.tmp", $file, [NullString]::Value) } else { [IO.File]::Move("$file.tmp", $file) }
}
function Test-Rule([string]$Dir) {   # 這個帳號本來就有的權限不要動，可能是 ERP 自己要用的
    $rules = (Get-Acl -LiteralPath $Dir).GetAccessRules($true, $true, [Security.Principal.SecurityIdentifier])
    [bool]($rules | Where-Object { $_.IdentityReference.Value -eq $sid })
}
function Invoke-Icacls {
    $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    $o = & "$env:SystemRoot\System32\icacls.exe" @args /Q 2>&1; $code = $LASTEXITCODE; $ErrorActionPreference = $old
    if ($code -ne 0) { throw "設定權限失敗：$($o | Select-Object -First 1)" }
}
# 讓資料夾的權限和目前開放的項目一致。資料庫只開它所在的那一層（還要讀 -wal 檔），不含子資料夾
function Sync-Acl($c) {
    $want = @{}
    foreach ($d in Invoke-Py list-db) { if ($d) { $want[(Split-Path $d.path)] = 'files' } }
    foreach ($f in $c.folders) { $want[$f.path] = 'tree' }
    $keep = @()
    foreach ($a in $c.acl) {
        if ($want[$a.path] -eq $a.mode) { $keep += $a; continue }
        if (Test-Path -LiteralPath $a.path) { Invoke-Icacls $a.path /remove:g "*$sid" }
    }
    $c.acl = $keep; Save-Access $c
    foreach ($path in @($want.Keys | Sort-Object)) {
        if ($c.acl | Where-Object { $_.path -eq $path }) { continue }
        if (-not (Test-Path -LiteralPath $path) -or (Test-Rule $path)) { continue }
        # 先記下來再開放，中途失敗也收得回來
        $c.acl += [pscustomobject]@{ path = $path; mode = $want[$path] }; Save-Access $c
        Invoke-Icacls $path /grant "*${sid}:$(if ($want[$path] -eq 'tree') { '(OI)(CI)' } else { '(OI)(NP)' })(RX)"
    }
}
function Add-Folder([string]$Path) {
    $r = Invoke-Py check $Path
    if ($r.refused) { throw "$Path：$($r.refused)" }
    $c = Read-Access
    if ($c.folders | Where-Object { $_.path -eq $r.path }) { Write-Host "  已經開放過：$($r.path)"; return }
    $base = (Split-Path $r.path -Leaf) -replace '[/\s]+', '_'; $name = $base; $i = 2
    while ($c.folders | Where-Object { $_.name -eq $name }) { $name = "$base-$i"; $i++ }
    $c.folders += [pscustomobject]@{ name = $name; path = $r.path }
    Save-Access $c; Sync-Acl $c
    Write-Host "  [OK] 已開放資料夾 $($r.path)（AI 只能讀 PDF、Word、Excel、CSV、TXT）" -ForegroundColor Green
}
function Remove-Folder([string]$Path) {
    $c = Read-Access; $n = $c.folders.Count
    $c.folders = @($c.folders | Where-Object { $_.path -ne $Path.TrimEnd('\') -and $_.name -ne $Path })
    if ($c.folders.Count -eq $n) { throw "沒有開放這個資料夾：$Path" }
    Save-Access $c; Sync-Acl $c
    Write-Host "  [OK] 已收回 $Path" -ForegroundColor Green
}
function Add-Db([string]$Path) {
    $r = Invoke-Py add-db $Path
    Sync-Acl (Read-Access)
    Write-Host "  [OK] 已開放資料庫 $($r.name)（$($r.tables) 張表，AI 只能查）" -ForegroundColor Green
}
function Remove-Db([string]$Name) {
    if (-not (Invoke-Py remove-db $Name).removed) { throw "沒有開放這個資料庫：$Name" }
    Sync-Acl (Read-Access)
    Write-Host "  [OK] 已收回資料庫 $Name" -ForegroundColor Green
}
function Show-List {
    $c = Read-Access
    Write-Host "`n固定的資料夾：$(Join-Path $P.AiData 'files')"
    Write-Host '開放的資料夾：'; if ($c.folders) { $c.folders | ForEach-Object { Write-Host "  $($_.name)  $($_.path)" } } else { Write-Host '  （沒有）' }
    Write-Host '開放的資料庫：'; $d = @(Invoke-Py list-db | Where-Object { $_ }); if ($d) { $d | ForEach-Object { Write-Host "  $($_.name)  $($_.path)（$($_.tables) 張表）" } } else { Write-Host '  （沒有）' }
    Write-Host "別台來問時能不能用上面開放的內容：$(if ($c.remote) { '可以' } else { '不行，只能讀固定的資料夾' })"
    Write-Host "別台能不能查電腦狀態：$(if ($c.status -and $c.processes) { '可以，包含程式清單和所有服務' } elseif ($c.status) { "可以；可查的服務：$(if ($c.services) { $c.services -join '、' } else { '（沒有）' })" } else { '不行' })"
}
function Set-Status([string]$Level) { $c = Read-Access; $c.status = $Level -ne 'off'; $c.processes = $Level -eq 'full'; Save-Access $c; Write-Host "  [OK] 別台查電腦狀態：$(@{ on = '可以'; off = '不行'; full = '可以，包含程式清單和所有服務' }[$Level])" -ForegroundColor Green }
function Set-Service1([string]$Name, [bool]$Add) {
    if ($Name -notmatch '^[\w .\-@()]{1,80}$') { throw '服務名稱不正確' }
    $c = Read-Access; $c.services = @($c.services | Where-Object { $_ -ne $Name }); if ($Add) { $c.services += $Name }; Save-Access $c
    Write-Host "  [OK] 別台可以查的服務：$(if ($c.services) { $c.services -join '、' } else { '（沒有）' })" -ForegroundColor Green
}
function Switch-Plugin([string]$Name) {
    $f = Join-Path $P.AiData 'plugins.json'
    $on = if (Test-Path $f) { @((Get-Content -Raw -Encoding UTF8 $f | ConvertFrom-Json).on) } else { @('system') }
    Invoke-Plugins $(if ($on -contains $Name) { 'off' } else { 'on' }) $Name
}
function Set-Remote([bool]$On) { $c = Read-Access; $c.remote = $On; Save-Access $c; Write-Host "  [OK] 別台來問時：$(if ($On) { '可以用開放的內容' } else { '只能讀固定的資料夾' })" -ForegroundColor Green }
function Show-Scan {
    Write-Host '正在找執行中的系統，最多約 1 分鐘…'
    $r = Invoke-Py scan
    $items = @($r.databases | Where-Object { $_ -and -not $_.added } | ForEach-Object { [pscustomobject]@{ 種類 = '資料庫'; 位置 = $_.path; 使用的程式 = $_.program; 說明 = "$([math]::Round($_.size / 1KB)) KB，$($_.modified) 更新" } })
    $have = @((Read-Access).folders | ForEach-Object { $_.path })
    $items += @($r.folders | Where-Object { $_ -and $have -notcontains $_.path } | ForEach-Object { [pscustomobject]@{ 種類 = '資料夾'; 位置 = $_.path; 使用的程式 = $_.program; 說明 = "$($_.files) 個文件" } })
    if (-not $r.complete) { Write-Host '  時間到，可能還有沒找到的；可以自己輸入位置。' }
    if (-not $items) { Write-Host '  沒有找到新的項目。'; return }
    if ($TestRoot) { $items | Format-List | Out-String | Write-Host; return }
    $pick = @($items | Out-GridView -Title '選擇要開放給 AI 讀的項目（按住 Ctrl 可以多選），再按確定' -OutputMode Multiple)
    foreach ($x in $pick) { try { if ($x.種類 -eq '資料庫') { Add-Db $x.位置 } else { Add-Folder $x.位置 } } catch { Write-Host "  [失敗] $($_.Exception.Message)" -ForegroundColor Red } }
}
function Invoke-One([string]$Do, [string]$What) {
    if ($Do -in 'add-folder', 'remove-folder', 'add-db', 'remove-db', 'add-service', 'remove-service', 'plugin-on', 'plugin-off', 'plugin-add', 'plugin-remove' -and -not $What) { throw '還要指定路徑或名稱' }
    switch ($Do) {
        'list' { Show-List }
        'scan' { Show-Scan }
        'add-folder' { Add-Folder $What }
        'remove-folder' { Remove-Folder $What }
        'add-db' { Add-Db $What }
        'remove-db' { Remove-Db $What }
        'remote' { if ($What -notin 'on', 'off') { throw '要寫 on 或 off' }; Set-Remote ($What -eq 'on') }
        'remote-status' { if ($What -notin 'on', 'off', 'full') { throw '要寫 on、off 或 full' }; Set-Status $What }
        'add-service' { Set-Service1 $What $true }
        'remove-service' { Set-Service1 $What $false }
        'plugins' { Invoke-Plugins list }
        { $_ -in 'plugin-on', 'plugin-off', 'plugin-add', 'plugin-remove' } { Invoke-Plugins ($Do -replace '^plugin-', '') $What }
        'clear' {
            foreach ($d in @(Invoke-Py list-db | Where-Object { $_ })) { $null = Invoke-Py remove-db $d.name }
            $c = Read-Access; $c.folders = @(); $c.remote = $false; $c.status = $false; $c.processes = $false; $c.services = @(); Save-Access $c; Sync-Acl $c
            Write-Host '  [OK] 開放的資料夾和資料庫都收回了' -ForegroundColor Green
        }
        default { throw "沒有這個動作：$Do。可用：$($actions -join '、')" }
    }
}

if ($Action) {
    try { Invoke-One $Action $Target; exit 0 } catch { Write-Host "  [失敗] $($_.Exception.Message)" -ForegroundColor Red; exit 1 }
}
while ($true) {
    Show-List
    Write-Host "`n1 找出執行中的系統並勾選   2 加入資料夾   3 加入 SQLite 資料庫   4 收回一項   5 切換「別台能不能用」   6 設定「別台能不能查電腦狀態」   7 加入別台可以查的服務   8 插件開關   0 結束"
    $n = Read-Host '請選擇'
    try {
        switch ($n) {
            '1' { Show-Scan }
            '2' {
                Add-Type -AssemblyName System.Windows.Forms
                $d = New-Object Windows.Forms.FolderBrowserDialog; $d.Description = '選擇要給 AI 讀的資料夾'; $d.ShowNewFolderButton = $false
                if ($d.ShowDialog() -eq 'OK') { Add-Folder $d.SelectedPath }
            }
            '3' {
                Add-Type -AssemblyName System.Windows.Forms
                $d = New-Object Windows.Forms.OpenFileDialog; $d.Title = '選擇 SQLite 資料庫'; $d.Filter = 'SQLite|*.db;*.db3;*.sqlite;*.sqlite3|所有檔案|*.*'
                if ($d.ShowDialog() -eq 'OK') { Add-Db $d.FileName }
            }
            '4' { $w = Read-Host '輸入上面列出的名稱'; if ((Read-Access).folders | Where-Object { $_.name -eq $w }) { Remove-Folder $w } else { Remove-Db $w } }
            '5' { Set-Remote (-not (Read-Access).remote) }
            '6' { $w = Read-Host '輸入 off（不行）、on（磁碟、記憶體、開機時間）或 full（連程式清單）'; if ($w -in 'on', 'off', 'full') { Set-Status $w } }
            '7' { Set-Service1 (Read-Host '服務名稱（例如 HiBA Node、MSSQLSERVER）') $true }
            '8' { Invoke-Plugins list; $w = Read-Host '輸入插件名稱來切換開關（直接按 Enter 取消）'; if ($w) { Switch-Plugin $w } }
            '0' { exit 0 }
        }
    } catch { Write-Host "  [失敗] $($_.Exception.Message)" -ForegroundColor Red }
}
