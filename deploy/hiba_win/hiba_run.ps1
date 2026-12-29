# 執行 HiBA，結束就在 10 秒後重新啟動（由排程工作「HiBA Node」在開機時執行）。
# HiBA 遇到錯誤時常以 exit code 0 結束，所以不能只靠排程的「失敗時重新啟動」。
param([string]$TestRoot)
$ErrorActionPreference = 'Continue'
. (Join-Path $PSScriptRoot 'hiba_common.ps1')
$P = Get-HibaPaths $TestRoot
Set-Location $P.Data
[IO.Directory]::SetCurrentDirectory($P.Data)
$null = New-Item -ItemType Directory -Force 'logs', 'tmp'
$log = Join-Path $P.Data 'logs\startup.log'
$utf8 = New-Object Text.UTF8Encoding $false
try { [Console]::OutputEncoding = $utf8 } catch {}

function Write-Log([string]$Line) {
    # 超過 10 MB 就換檔，保留 3 份
    if ((Test-Path $log) -and (Get-Item $log).Length -gt 10MB) {
        for ($i = 2; $i -ge 1; $i--) {
            if (Test-Path "$log.$i") { Move-Item -Force "$log.$i" "$log.$($i + 1)" }
        }
        Move-Item -Force $log "$log.1"
    }
    [IO.File]::AppendAllText($log, $Line + "`r`n", $utf8)
}

while ($true) {
    Write-Log "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') [hiba_run] start"
    & $P.Java '-DLOG_LEVEL=INFO' '-DTPM_LOG_LEVEL=WARN' '-Dstdout.encoding=UTF-8' '-Dstderr.encoding=UTF-8' `
        "-Djava.io.tmpdir=$($P.Data)\tmp" -jar $P.Jar 2>&1 | ForEach-Object { Write-Log "$_" }
    Write-Log "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') [hiba_run] HiBA ended (exit code $LASTEXITCODE), restart in 10 s"
    Start-Sleep -Seconds 10
}
