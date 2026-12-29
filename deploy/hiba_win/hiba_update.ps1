# HiBA Windows 版自動更新（排程工作「HiBA Update」每 5 分鐘以 SYSTEM 執行）。
#   1. 檢查時鐘：和 accounting server 差太多時立刻校時（節點只接受 30 秒內的訊息）
#   2. 比對 accounting server 提供的 jar；一樣就結束（同時回報本機版本給 /nodes 網頁）
#   3. 下載 → 比對 md5 → 要支援 Windows → 驗證發版簽章 → 備份 → 換版 → 觀察；起不來就換回舊版
# 和 Linux 版不同：簽章一律強制，不能用 env.json 關掉（env.json 在 HiBA 服務帳號讀得到的資料夾，這支程式是 SYSTEM）。
# 紀錄：C:\Program Files\HiBA\update\update.log
param([string]$TestRoot, [string]$TestBase, [switch]$NoDelay)   # TestBase：測試用的下載位址，只在 -TestRoot 時有效
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'hiba_common.ps1')
$P = Get-HibaPaths $TestRoot
$null = New-Item -ItemType Directory -Force $P.Update
$logFile = Join-Path $P.Update 'update.log'
$bad = Join-Path $P.Update 'bad_version.txt'       # 啟動失敗過的版本，不再重試
$refused = Join-Path $P.Update 'refused.txt'       # 被拒絕的版本與原因，同樣的只記一次

function Log([string]$m) {
    if ((Test-Path $logFile) -and (Get-Item $logFile).Length -gt 5MB) { Move-Item -Force $logFile "$logFile.1" }
    Add-Content -Path $logFile -Value "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $m" -Encoding UTF8
    Write-Output $m
}
function Read-Text([string]$f) { if (Test-Path $f) { ([IO.File]::ReadAllText($f)).Trim() } else { '' } }
function Refuse([string]$ver, [string]$why) {
    if ((Read-Text $refused) -ne "$ver $why") {
        Log "拒絕更新到 ${ver}：$why"
        [IO.File]::WriteAllText($refused, "$ver $why")
    }
    Remove-Item -Force $new, "$new.sig" -ErrorAction SilentlyContinue
    exit 1
}

$net = (Get-Content -Raw -Encoding UTF8 $P.Env | ConvertFrom-Json).HiBANetwork
$acct = [string]$net.accountingServer
if (-not $acct) { 'env.json 沒有 accountingServer'; exit 0 }

$base = if ($TestRoot -and $TestBase) { $TestBase } else { "http://${acct}:8092" }
$skew = Get-ClockSkew $acct
if ($null -ne $skew -and [math]::Abs($skew) -gt 10) {
    if ($TestRoot) { Log "時鐘差 $skew 秒（測試模式不校時）" }
    else {
        Start-Service w32time -ErrorAction SilentlyContinue
        $null = & "$env:SystemRoot\System32\w32tm.exe" /resync /force 2>&1
        Start-Sleep -Seconds 5
        Log "時鐘差 $skew 秒，已要求校時；現在差 $(Get-ClockSkew $acct) 秒"
    }
}

$have = (Get-FileHash -Algorithm MD5 $P.Jar).Hash.ToLower()
$running = [bool](Get-HibaJava $P)
try {
    $q = 'node={0}&have={1}&running={2}' -f [uri]::EscapeDataString([string]$net.nodeName), $have, [int]$running
    $remote = "$(Get-Url "$base/dist/$JarName.md5?$q")".Trim()
} catch { "連不到 accounting server $acct，下次再試"; exit 0 }
if ($remote -notmatch '^[0-9a-f]{32}$') { 'accounting server 沒有提供版本資訊'; exit 0 }
if ($remote -eq $have) { "已是最新版（$have）"; exit 0 }
if ((Read-Text $bad) -eq $remote) { "版本 $remote 之前啟動失敗過，不再重試"; exit 0 }
if ((Read-Text $refused).StartsWith("$remote NOWIN ")) { "版本 $remote 不支援 Windows，略過"; exit 0 }

if (-not $NoDelay) { Start-Sleep -Seconds (Get-Random -Maximum 61) }  # 避免所有節點同時下載、重啟
$new = Join-Path $P.Update $JarName
Remove-Item -Force $new, "$new.sig" -ErrorAction SilentlyContinue
$web = New-Object Net.WebClient
$web.Proxy = $null
try { $web.DownloadFile("$base/dist/$JarName", $new) } catch { Log "下載失敗：$($_.Exception.Message)"; exit 1 }
$got = (Get-FileHash -Algorithm MD5 $new).Hash.ToLower()
if ($got -ne $remote) { Remove-Item -Force $new; Log "下載的 jar md5 不符（$got），下次再試"; exit 1 }

# 不支援 Windows 的版本裝上去就讀不到 TPM 金鑰、節點會離線
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = $null
try {
    $zip = [IO.Compression.ZipFile]::OpenRead($new)
    $win = $null -ne $zip.GetEntry('org/gslab/tpm/FileKeyStore.class')
} catch { $win = $false } finally { if ($zip) { $zip.Dispose() } }
if (-not $win) { Refuse $remote 'NOWIN 這個版本不支援 Windows' }

try { $web.DownloadFile("$base/dist/$JarName.sig", "$new.sig") } catch { Refuse $remote '沒有發版簽章' }
# 用「目前安裝的」jar 驗證：簽署者、內容、簽章時間要比目前安裝版新
$ErrorActionPreference = 'Continue'
$out = & $P.Java -cp $P.Jar org.gslab.security.JarSignature verify $new "$new.sig" "$($P.Jar).sig" 2>&1 | Select-Object -Last 1
$rc = $LASTEXITCODE
$ErrorActionPreference = 'Stop'
if ($rc -ne 0 -or "$out" -notlike 'OK*') { Refuse $remote "發版簽章驗證不通過（$out）" }
Log "發現新版 $have → $remote，簽章驗證通過（$out）"

$backup = Join-Path $P.Update 'backup'
$null = New-Item -ItemType Directory -Force $backup
Remove-Item -Force "$backup\*" -ErrorAction SilentlyContinue
Copy-Item $P.Jar $backup
if (Test-Path "$($P.Jar).sig") { Copy-Item "$($P.Jar).sig" $backup }

Stop-Hiba $P
Move-Item -Force $new $P.Jar
Move-Item -Force "$new.sig" "$($P.Jar).sig"
if (-not $running) { Log "已換成 $remote（HiBA 原本沒在執行，不啟動）"; exit 0 }
if (Start-HibaAndCheck $P) {
    Remove-Item -Force $bad, $refused -ErrorAction SilentlyContinue
    Log "已更新並啟動 $remote"
    exit 0
}
Log "新版 $remote 啟動失敗，換回 $have"
[IO.File]::WriteAllText($bad, $remote)
Stop-Hiba $P
Copy-Item -Force "$backup\$JarName" $P.Jar
Remove-Item -Force "$($P.Jar).sig" -ErrorAction SilentlyContinue
if (Test-Path "$backup\$JarName.sig") { Copy-Item "$backup\$JarName.sig" "$($P.Jar).sig" }
if (Start-HibaAndCheck $P) { Log "已換回舊版 $have 並重新啟動" } else { Log "換回舊版後仍無法啟動，請手動檢查" }
exit 1
