# HiBA Windows 版共用函式（install_hiba.ps1、hiba_run.ps1、hiba_update.ps1、uninstall_hiba.ps1 使用）
$JarName = 'hiba-core-0.0.1.jar'
$ServiceSid = 'S-1-5-19'   # LOCAL SERVICE：HiBA 用這個低權限帳號執行
$AiSid = 'S-1-5-20'        # NETWORK SERVICE：AI 用另一個低權限帳號，讀不到 HiBA 的金鑰和錢包

# -TestRoot：不需要系統管理員，裝在指定資料夾、用目前的帳號執行（測試用）
function Get-HibaPaths([string]$TestRoot) {
    if ($TestRoot) {
        $program = Join-Path $TestRoot 'program'; $data = Join-Path $TestRoot 'data'; $prefix = 'HiBA-Test'
    } else {
        $program = Join-Path $env:ProgramFiles 'HiBA'; $data = Join-Path $env:ProgramData 'HiBA'; $prefix = 'HiBA'
    }
    [pscustomobject]@{
        Program = $program; Data = $data
        Java = Join-Path $program 'jre\bin\java.exe'
        Jar = Join-Path $program "app\$JarName"
        Scripts = Join-Path $program 'scripts'
        Update = Join-Path $program 'update'   # 下載、備份、更新紀錄：只有系統管理員能寫
        Env = Join-Path $data 'env.json'
        NodeTask = "$prefix Node"; UpdateTask = "$prefix Update"
        FirewallGroup = $prefix
        Ai = Join-Path $program 'ai'           # AI 程式：一般帳號只能讀
        AiData = if ($TestRoot) { Join-Path $TestRoot 'ai-data' } else { Join-Path $env:ProgramData 'HiBA-AI' }
        AiTask = "$prefix AI"
    }
}

# AI 的程序（用執行檔路徑辨認）
function Get-AiProcess($P) {
    $dir = $P.Ai + '\'
    @(Get-Process -ErrorAction SilentlyContinue | Where-Object { $_.Path -and $_.Path.StartsWith($dir, [StringComparison]::OrdinalIgnoreCase) })
}

function Stop-Ai($P) {
    Stop-ScheduledTask -TaskName $P.AiTask -ErrorAction SilentlyContinue
    for ($i = 0; $i -lt 10; $i++) {
        $j = Get-AiProcess $P
        if (-not $j) { return }
        $j | Stop-Process -Force -ErrorAction SilentlyContinue
        Start-Sleep -Seconds 1
    }
    if (Get-AiProcess $P) { throw 'AI 停不下來' }
}

function Test-Admin {
    $id = [Security.Principal.WindowsIdentity]::GetCurrent()
    ([Security.Principal.WindowsPrincipal]$id).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
}

function Get-Url([string]$Url, [int]$TimeoutSec = 10) {
    $c = (Invoke-WebRequest -Uri $Url -UseBasicParsing -TimeoutSec $TimeoutSec).Content
    if ($c -is [byte[]]) { [Text.Encoding]::UTF8.GetString($c) } else { $c }   # 沒有 Content-Type 時是 byte[]
}

# accounting server 的 /api/nodes；連不到時回傳 $null
function Get-NodesApi([string]$Acct) {
    try { Get-Url "http://${Acct}:8092/api/nodes" | ConvertFrom-Json } catch { $null }
}

# 本機時間減 accounting server 時間（秒）；問不到時回傳 $null
function Get-ClockSkew([string]$Acct) {
    try {
        $t0 = [DateTimeOffset]::UtcNow
        $d = Get-NodesApi $Acct
        $t1 = [DateTimeOffset]::UtcNow
        if (-not $d -or -not $d.generatedAt) { return $null }
        [math]::Round((($t0.ToUnixTimeMilliseconds() + $t1.ToUnixTimeMilliseconds()) / 2 - [double]$d.generatedAt) / 1000, 1)
    } catch { $null }
}

# 這份安裝的 java 程序（用執行檔路徑辨認，不會碰到別的 Java 程式）
function Get-HibaJava($P) {
    @(Get-Process -Name java -ErrorAction SilentlyContinue | Where-Object { $_.Path -and $_.Path -ieq $P.Java })
}

function Stop-Hiba($P) {
    Stop-ScheduledTask -TaskName $P.NodeTask -ErrorAction SilentlyContinue
    for ($i = 0; $i -lt 10; $i++) {
        $j = Get-HibaJava $P
        if (-not $j) { return }
        $j | Stop-Process -Force -ErrorAction SilentlyContinue
        Start-Sleep -Seconds 1
    }
    if (Get-HibaJava $P) { throw 'HiBA 停不下來' }
}

# 啟動並觀察：java 要一直是同一個程序、至少活過 $Seconds 秒，而且本機網頁有回應。
# 網頁最多等 $MaxSeconds 秒：第一次用服務帳號啟動、或電腦較慢時會比較久
function Start-HibaAndCheck($P, [int]$Seconds = 25, [int]$MaxSeconds = 90) {
    Start-ScheduledTask -TaskName $P.NodeTask
    $first = $null; $web = $false
    $t = [Diagnostics.Stopwatch]::StartNew()
    while ($t.Elapsed.TotalSeconds -lt $MaxSeconds) {
        Start-Sleep -Seconds 1
        $now = Get-HibaJava $P | Select-Object -First 1
        if ($first) {
            if (-not $now -or $now.Id -ne $first.Id) { return $false }   # 中途結束
        } elseif ($now) { $first = $now; $since = $t.Elapsed.TotalSeconds }
        elseif ($t.Elapsed.TotalSeconds -gt 25) { return $false }
        if (-not $first) { continue }
        if (-not $web) { try { $null = Get-Url 'http://127.0.0.1:8092/api/acct' 3; $web = $true } catch {} }
        if ($web -and $t.Elapsed.TotalSeconds - $since -ge $Seconds) { return $true }
    }
    $false
}
