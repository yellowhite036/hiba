# HiBA 節點安裝（Windows 10/11、Server 2019 以上，64 位元，要有 TPM 2.0）
#
# 雙擊 install.cmd，或在系統管理員 PowerShell 執行：
#   powershell -ExecutionPolicy Bypass -File install_hiba.ps1 -Name NewNode-XXX -BrokerHosts 192.168.1.173,192.168.1.141
#
# 會做的事（重跑是安全的：設定和金鑰已存在就沿用）：
#   0. 檢查系統、連線、連接埠
#   1. 校時，並讓 Windows 開機自動校時
#   2. 程式放 C:\Program Files\HiBA（Java、jar、腳本）
#   3. 設定與資料放 C:\ProgramData\HiBA（只有 SYSTEM、系統管理員、HiBA 服務帳號能讀）
#   4. 用這台的 TPM 建立簽章金鑰，建立上鏈錢包
#   5. 上鏈註冊（在 accounting server 上執行，需要管理員輸入密碼）
#   6. 防火牆規則（只開放同一個區域網路）與兩個排程工作：開機啟動 HiBA、每 5 分鐘檢查更新
#   7. 啟動並確認加入網路
#
# 參數：
#   -Name          節點名稱（預設 NewNode-<電腦名稱>，每台要不同）
#   -Acct          accounting server 位址（預設用範本裡的）
#   -BrokerHosts   收不到廣播時要詢問的節點，逗號分隔
#   -MigrateFrom   從舊的 HiBA 資料夾沿用身分與設定（env.json、TPM 金鑰檔、錢包）
#   -PiUser        ssh 到 accounting server 的帳號（預設 user）
#   -NoRegister    不自動 ssh，只印出註冊指令
#   -TestRoot      測試：裝在指定資料夾，不需要系統管理員，不動時鐘、防火牆與開機啟動
param(
    [string]$Name, [string]$Acct, [string[]]$BrokerHosts, [string]$MigrateFrom,
    [string]$PiUser = 'user', [switch]$NoRegister, [string]$TestRoot
)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'hiba_common.ps1')
$P = Get-HibaPaths $TestRoot
$pkg = $PSScriptRoot
$utf8 = New-Object Text.UTF8Encoding $false
function Ok($m) { Write-Host "  [OK] $m" -ForegroundColor Green }
function Warn($m) { Write-Host "  [注意] $m" -ForegroundColor Yellow }
function Step($m) { Write-Host "`n== $m ==" }
$script:wasRunning = $false
# 升級途中失敗：把原本在執行的 HiBA 重新啟動
function Restore-Hiba {
    if ($script:wasRunning -and (Test-Path $P.Jar) -and (Test-Path $P.Java)) {
        Start-ScheduledTask -TaskName $P.NodeTask -ErrorAction SilentlyContinue
        Write-Host '  已重新啟動原本的 HiBA'
    }
    $script:wasRunning = $false
}
function Fail($m) {
    Write-Host "  [失敗] $m" -ForegroundColor Red
    Restore-Hiba
    Write-Host "`n已停止。修正後重新執行即可（做過的步驟會沿用）。"
    exit 1
}
function Icacls { $o = & "$env:SystemRoot\System32\icacls.exe" @args 2>&1; if ($LASTEXITCODE -ne 0) { Fail "設定權限失敗：$o" } }
# 執行 java 並取回輸出文字（在資料夾 data 內執行）
function Invoke-Java([string[]]$JavaArgs) {
    $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    Push-Location $P.Data
    try { & $P.Java "-Djava.io.tmpdir=$($P.Data)\tmp" @JavaArgs 2>&1 | ForEach-Object { "$_" } }
    finally { Pop-Location; $ErrorActionPreference = $old }
}
trap { Write-Host "  [失敗] $($_.Exception.Message)" -ForegroundColor Red; Restore-Hiba; exit 1 }

# ---------------------------------------------------------------------------
Step '0. 前置檢查'
if (-not $TestRoot -and -not (Test-Admin)) { Fail '請用系統管理員身分執行（雙擊 install.cmd）' }
$null = New-Item -ItemType Directory -Force $P.Program
try { $null = Start-Transcript -Path (Join-Path $P.Program 'install.log') -Force } catch {}   # 不含私鑰
if (-not [Environment]::Is64BitProcess) { Fail '需要 64 位元的 Windows 和 PowerShell' }
foreach ($f in $JarName, 'jre.zip', 'env.template.json', 'SHA256SUMS') {
    if (-not (Test-Path (Join-Path $pkg $f))) { Fail "安裝包缺少 $f" }
}
foreach ($line in Get-Content (Join-Path $pkg 'SHA256SUMS')) {
    if ($line -notmatch '^([0-9a-f]{64})  (.+)$') { continue }
    $want = $Matches[1]; $file = $Matches[2]
    if ((Get-FileHash -Algorithm SHA256 (Join-Path $pkg $file)).Hash -ne $want) { Fail "$file 和安裝包清單不符，請重新複製安裝包" }
}
Ok '安裝包完整'

if ($MigrateFrom -and -not (Test-Path (Join-Path $MigrateFrom 'env.json'))) { Fail "$MigrateFrom 沒有 env.json" }
$srcEnv = if (Test-Path $P.Env) { $P.Env } elseif ($MigrateFrom) { Join-Path $MigrateFrom 'env.json' } else { Join-Path $pkg 'env.template.json' }
$conf = Get-Content -Raw -Encoding UTF8 $srcEnv | ConvertFrom-Json
$net = $conf.HiBANetwork
$isNewConf = $srcEnv -eq (Join-Path $pkg 'env.template.json')
if ($Name) { $net.nodeName = $Name } elseif ($isNewConf) { $net.nodeName = "NewNode-$env:COMPUTERNAME" }
$Name = [string]$net.nodeName
if ($Name -notmatch '^[A-Za-z0-9._-]+$') { Fail "節點名稱只能用英數字和 . _ -：$Name" }
if ($Acct) { $net.accountingServer = $Acct } else { $Acct = [string]$net.accountingServer }
if ($BrokerHosts) {
    $list = @($BrokerHosts | ForEach-Object { $_ -split ',' } | ForEach-Object { $_.Trim() } | Where-Object { $_ })
    $net | Add-Member -Force -NotePropertyName brokerHosts -NotePropertyValue $list
}
$net.isAccountingServer = $false
$net.autoGetNetworkInterface = $true
Write-Host "  節點名稱：$Name    accounting server：$Acct"

$api = Get-NodesApi $Acct
if (-not $api) { Fail "連不到 accounting server http://${Acct}:8092" }
Ok '連得到 accounting server'
if (Get-HibaJava $P) { $script:wasRunning = $true }
if (Get-ScheduledTask -TaskName $P.NodeTask -ErrorAction SilentlyContinue) { Stop-Hiba $P; Ok '已停止目前安裝的 HiBA（稍後會重新啟動）' }
$busy = @(Get-NetTCPConnection -State Listen -LocalPort 8088, 8091, 8092, 8095 -ErrorAction SilentlyContinue | Select-Object -ExpandProperty LocalPort -Unique)
if ($busy) { Fail "連接埠 $($busy -join '、') 已被別的程式使用（是不是已經有另一個 HiBA 在執行？）" }

# ---------------------------------------------------------------------------
Step '1. 時鐘'
$skew = Get-ClockSkew $Acct
if ($TestRoot) { Ok "相差 $skew 秒（測試模式不調整）" }
else {
    $w32tm = "$env:SystemRoot\System32\w32tm.exe"
    Set-Service w32time -StartupType Automatic
    Start-Service w32time
    if ([math]::Abs($skew) -gt 5) {
        $domain = (Get-CimInstance Win32_ComputerSystem).PartOfDomain
        foreach ($try in 1, 2) {
            if ($try -eq 2) {
                if ($domain) { break }   # 網域電腦的時間來源由網域管理，不改
                $null = & $w32tm /config '/manualpeerlist:time.stdtime.gov.tw,0x9 tock.stdtime.gov.tw,0x9' /syncfromflags:manual /update 2>&1
            }
            for ($i = 0; $i -lt 6 -and [math]::Abs($skew) -gt 5; $i++) {
                $null = & $w32tm /resync /force 2>&1
                Start-Sleep -Seconds 4
                $skew = Get-ClockSkew $Acct
            }
        }
    }
    if ([math]::Abs($skew) -gt 25) { Fail "時鐘差 $skew 秒，自動校時沒有成功。節點只接受 30 秒內的訊息，請先校正 Windows 時間" }
    Ok "與 accounting server 相差 $skew 秒；Windows 會自動校時"
}

# ---------------------------------------------------------------------------
Step '2. 安裝程式'
foreach ($d in $P.Program, (Join-Path $P.Program 'app'), $P.Scripts, $P.Update) { $null = New-Item -ItemType Directory -Force $d }
$jreHash = (Get-FileHash -Algorithm SHA256 (Join-Path $pkg 'jre.zip')).Hash
$jreMark = Join-Path $P.Program 'jre.sha256'
if (-not (Test-Path $P.Java) -or -not (Test-Path $jreMark) -or (Get-Content $jreMark) -ne $jreHash) {
    $jre = Join-Path $P.Program 'jre'; $tmp = Join-Path $P.Program 'jre.new'
    foreach ($d in $tmp, $jre) { if (Test-Path $d) { Remove-Item -Recurse -Force $d } }
    Expand-Archive -Path (Join-Path $pkg 'jre.zip') -DestinationPath $tmp
    Move-Item (Get-ChildItem -Directory $tmp | Select-Object -First 1).FullName $jre
    Remove-Item -Recurse -Force $tmp
    if (-not (Test-Path $P.Java)) { Fail 'Java 解壓後找不到 java.exe' }
    Set-Content $jreMark $jreHash
}
Copy-Item -Force (Join-Path $pkg $JarName) $P.Jar
Remove-Item -Force "$($P.Jar).sig" -ErrorAction SilentlyContinue
if (Test-Path (Join-Path $pkg "$JarName.sig")) { Copy-Item (Join-Path $pkg "$JarName.sig") "$($P.Jar).sig" }
foreach ($f in 'hiba_common.ps1', 'hiba_run.ps1', 'hiba_update.ps1', 'uninstall_hiba.ps1') { Copy-Item -Force (Join-Path $pkg $f) $P.Scripts }
Ok "程式在 $($P.Program)"

# ---------------------------------------------------------------------------
Step '3. 設定與資料'
$me = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
$firstTime = -not (Test-Path $P.Data)
$null = New-Item -ItemType Directory -Force $P.Data
$svc = if ($TestRoot) { $me } else { $ServiceSid }
# 先鎖好資料夾權限，再放金鑰進去
Icacls $P.Data /inheritance:r /grant:r '*S-1-5-18:(OI)(CI)F' '*S-1-5-32-544:(OI)(CI)F' "*${svc}:(OI)(CI)M"
foreach ($d in 'logs', 'files', 'request', 'response', 'receiveFile', 'uploadFile', 'resource', 'service', 'device', 'scripts', 'tmp') {
    $null = New-Item -ItemType Directory -Force (Join-Path $P.Data $d)
}
if ($MigrateFrom -and $firstTime) {
    foreach ($f in 'tpm_signing_key.json', 'device_wallet.key', 'device_wallet.bound', 'service.json', 'blockchain_file_protect.db') {
        $s = Join-Path $MigrateFrom $f
        if (Test-Path $s) { Copy-Item $s $P.Data }
    }
    foreach ($d in 'files', 'service', 'resource', 'device') {
        $s = Join-Path $MigrateFrom $d
        if (Test-Path $s) { Copy-Item -Recurse -Force "$s\*" (Join-Path $P.Data $d) }
    }
    Ok "已沿用 $MigrateFrom 的身分與設定"
} elseif ($MigrateFrom) { Warn "$($P.Data) 已經存在，不再從 $MigrateFrom 複製" }
$svcJson = Join-Path $P.Data 'service.json'
if (-not (Test-Path $svcJson) -and (Test-Path "$pkg\service.json")) { Copy-Item "$pkg\service.json" $svcJson }
if (Test-Path $P.Env) { Copy-Item -Force $P.Env "$($P.Env).bak" }
[IO.File]::WriteAllText($P.Env, ($conf | ConvertTo-Json -Depth 20), $utf8)
Ok "設定與資料在 $($P.Data)"

# ---------------------------------------------------------------------------
Step '4. TPM 身分'
$keyFile = Join-Path $P.Data 'tpm_signing_key.json'
$newKey = -not (Test-Path $keyFile)
$out = Invoke-Java @('-cp', $P.Jar, 'org.gslab.tpm.TpmIdentity')
$ek = $out | Where-Object { $_ -match '^EK=([0-9A-F]{64})$' } | ForEach-Object { $Matches[1] } | Select-Object -Last 1
$pub = $out | Where-Object { $_ -match '^PUBLIC_KEY=([A-Za-z0-9+/=]+)$' } | ForEach-Object { $Matches[1] } | Select-Object -Last 1
if (-not $ek -or -not $pub -or ($out -notcontains 'SIGN=OK')) {
    Fail "TPM 無法使用：$($out | Where-Object { $_ -match '^ERROR=|Exception' } | Select-Object -First 1)。請確認 BIOS 已開啟 TPM 2.0（tpm.msc 可查看）"
}
Ok "TPM 簽章正常，EK $ek"
$wallet = Invoke-Java @('-cp', $P.Jar, 'org.gslab.util.DeviceWallet', $P.Data) |
    Select-String -Pattern '0x[0-9a-fA-F]{40}' | ForEach-Object { $_.Matches[0].Value } | Select-Object -Last 1
if (-not $wallet) { Fail '無法建立設備錢包' }
Ok "設備錢包 $wallet"
# 金鑰、錢包、設定：HiBA 只能讀，不能改
foreach ($f in $keyFile, (Join-Path $P.Data 'device_wallet.key'), $P.Env) {
    Icacls $f /inheritance:r /grant:r '*S-1-5-18:F' '*S-1-5-32-544:F' "*${svc}:R"
    if ($TestRoot) { Icacls $f /grant:r "*${me}:F" }
}
[IO.File]::WriteAllText((Join-Path $P.Data 'tpm_registration.txt'), "EK=$ek`r`nPUB=$pub`r`nWALLET=$wallet`r`n", $utf8)

$sameEk = @($api.nodes | Where-Object { $_.ek -eq $ek -and $_.status -eq 'online' -and $_.name -ne $Name })
if ($sameEk) { Fail "在線節點 $($sameEk[0].name) 的 TPM 身分和這台相同，不能重複安裝" }
$sameName = @($api.nodes | Where-Object { $_.name -eq $Name -and $_.ek -and $_.ek -ne $ek })
if ($sameName) { Fail "節點名稱 $Name 已被另一台使用，請用 -Name 指定別的名稱" }

# ---------------------------------------------------------------------------
Step '5. 上鏈註冊'
function Test-Registered {
    $d = Get-NodesApi $Acct
    if (-not $d) { return $false }
    [bool](@($d.nodes | Where-Object { $_.ek -eq $ek -and $_.chain.registered }) + @($d.registeredNeverSeen | Where-Object { $_.ek -eq $ek }))
}
$boundFile = Join-Path $P.Data 'device_wallet.bound'
$bound = (Test-Path $boundFile) -and ((Get-Content $boundFile) -eq $wallet)
if (-not $bound) {
    # 舊資料夾沒有綁定紀錄，但 accounting server 看到的錢包狀態是 bound
    $n = @($api.nodes | Where-Object { $_.ek -eq $ek })
    $bound = $n.Count -gt 0 -and $n[0].chain.wallet.status -eq 'bound' -and "$($n[0].chain.wallet.bound)" -ieq $wallet
}
if ((Test-Registered) -and $bound -and -not $newKey) { Ok '這台已經註冊過' }
else {
    Warn '註冊後，這台就有任務簽章的投票權，簽章門檻可能跟著提高（過半數）。'
    $cmd = "sudo bash ~/hiba_dist/register_node.sh $ek $pub $wallet"
    $ssh = Get-Command ssh.exe -ErrorAction SilentlyContinue
    $done = $false
    if (-not $NoRegister -and $ssh) {
        Write-Host "  連到 $PiUser@$Acct 註冊，請依序輸入：該主機的登入密碼、sudo 密碼"
        & $ssh.Source -t -o ConnectTimeout=8 "$PiUser@$Acct" $cmd
        $done = $LASTEXITCODE -eq 0
        if (-not $done) { Warn '自動註冊沒有成功' }
    }
    if (-not $done) {
        Write-Host "`n  請在 accounting server（$Acct）執行這一行：`n`n    $cmd`n"
        $a = Read-Host '  執行完成後輸入 y 繼續（其他鍵停止）'
        if ($a -ne 'y') { Fail '尚未註冊' }
    }
    [IO.File]::WriteAllText($boundFile, $wallet, $utf8)
    Write-Host '  等待 accounting server 讀到註冊（最多 3 分鐘）…'
    for ($i = 0; $i -lt 18 -and -not (Test-Registered); $i++) { Start-Sleep -Seconds 10 }
    if (-not (Test-Registered)) { Fail '還沒看到註冊。區塊鏈可能停止出塊，請檢查後重新執行' }
    Ok '註冊完成'
}

# ---------------------------------------------------------------------------
Step '6. 自動啟動、自動更新、防火牆'
$ps = "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe"
function New-Action([string]$Script) {
    $a = "-NoProfile -NonInteractive -WindowStyle Hidden -ExecutionPolicy Bypass -File `"$(Join-Path $P.Scripts $Script)`""
    if ($TestRoot) { $a += " -TestRoot `"$TestRoot`"" }
    New-ScheduledTaskAction -Execute $ps -Argument $a
}
$common = @{ AllowStartIfOnBatteries = $true; DontStopIfGoingOnBatteries = $true; StartWhenAvailable = $true; MultipleInstances = 'IgnoreNew' }
# 排程工作預設優先權是 7（低），記憶體不足時最先被換到硬碟，HiBA 會停頓到和 broker 斷線；4 是一般程式的優先權
$runSet = New-ScheduledTaskSettingsSet @common -Priority 4 -ExecutionTimeLimit ([TimeSpan]::Zero) -RestartCount 999 -RestartInterval (New-TimeSpan -Minutes 1)
$updSet = New-ScheduledTaskSettingsSet @common -ExecutionTimeLimit (New-TimeSpan -Minutes 30)
if ($TestRoot) {
    $null = Register-ScheduledTask -Force -TaskName $P.NodeTask -Action (New-Action 'hiba_run.ps1') -Settings $runSet
    Ok '測試模式：只建立手動啟動的排程工作'
} else {
    $null = Register-ScheduledTask -Force -TaskName $P.NodeTask -Description 'HiBA 節點（開機自動啟動）' `
        -Action (New-Action 'hiba_run.ps1') -Settings $runSet -Trigger (New-ScheduledTaskTrigger -AtStartup) `
        -Principal (New-ScheduledTaskPrincipal -UserId $ServiceSid -LogonType ServiceAccount)
    $every5 = New-ScheduledTaskTrigger -Once -At (Get-Date) -RepetitionInterval (New-TimeSpan -Minutes 5)
    $null = Register-ScheduledTask -Force -TaskName $P.UpdateTask -Description 'HiBA 自動更新與時鐘檢查' `
        -Action (New-Action 'hiba_update.ps1') -Settings $updSet -Trigger $every5 `
        -Principal (New-ScheduledTaskPrincipal -UserId 'S-1-5-18' -LogonType ServiceAccount)
    Ok '開機會自動啟動 HiBA；每 5 分鐘檢查更新和時鐘'
    Get-NetFirewallRule -Group $P.FirewallGroup -ErrorAction SilentlyContinue | Remove-NetFirewallRule
    $fw = @{ Group = $P.FirewallGroup; Direction = 'Inbound'; Action = 'Allow'; Program = $P.Java; RemoteAddress = 'LocalSubnet'; Profile = 'Any' }
    $null = New-NetFirewallRule @fw -DisplayName 'HiBA (TCP)' -Protocol TCP -LocalPort 8088, 8091, 8095
    $null = New-NetFirewallRule @fw -DisplayName 'HiBA (multicast)' -Protocol UDP -LocalPort 4322
    Ok '防火牆只開放同一個區域網路連到 HiBA'
    # 安裝的人可以直接放要分享的檔案、看收到的檔案和紀錄
    Icacls (Join-Path $P.Data 'files') /grant "*${me}:(OI)(CI)M"
    foreach ($d in 'receiveFile', 'logs') { Icacls (Join-Path $P.Data $d) /grant "*${me}:(OI)(CI)RX" }
    Icacls $P.Data /grant "*${me}:RX"
}

# ---------------------------------------------------------------------------
Step '7. 啟動 HiBA'
$script:wasRunning = $false
if (-not (Start-HibaAndCheck $P 5)) { Fail "HiBA 沒有正常啟動，請看 $($P.Data)\logs\startup.log" }
$online = $false
for ($i = 0; $i -lt 24 -and -not $online; $i++) {
    Start-Sleep -Seconds 5
    $online = [bool]@((Get-NodesApi $Acct).nodes | Where-Object { $_.ek -eq $ek -and $_.status -eq 'online' })
}
if ($online) { Ok "$Name 已上線" }
else { Warn "HiBA 已啟動，但 2 分鐘內還沒加入網路。如果這個網路收不到廣播，請加上 -BrokerHosts 重新安裝" }
Write-Host "`n安裝完成。`n  要分享的檔案放在：$($P.Data)\files`n  紀錄：$($P.Data)\logs`n  移除：$($P.Scripts)\uninstall_hiba.ps1"
exit 0
