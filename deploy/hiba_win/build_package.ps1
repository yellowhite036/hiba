# 產生 Windows 安裝包資料夾（開發機執行）：
#   build_package.ps1 -Jar <hiba-core-0.0.1.jar> -Jre <Temurin 21 JRE x64 .zip> -Template <env.json 範本> -Out <資料夾>
# 範本裡不能有私鑰：有的話會停止。jar 旁邊有 .sig 時一起放進去。
param([Parameter(Mandatory)][string]$Jar, [Parameter(Mandatory)][string]$Jre,
    [Parameter(Mandatory)][string]$Template, [Parameter(Mandatory)][string]$Out)
$ErrorActionPreference = 'Stop'
if (Test-Path $Out) { throw "$Out 已存在，請先改名或刪除" }
$t = Get-Content -Raw -Encoding UTF8 $Template | ConvertFrom-Json
foreach ($s in 'BlockchainFileProtect', 'BlockchainTPMRegistry') {
    if ($t.$s.privateKey) { throw "範本的 $s.privateKey 不是空的，不能放進安裝包" }
}
$t.HiBANetwork.nodeName = ''
if ($t.HiBANetwork.PSObject.Properties['brokerHosts']) { $t.HiBANetwork.PSObject.Properties.Remove('brokerHosts') }
$t.DataSources = [pscustomobject]@{}
$null = New-Item -ItemType Directory $Out
$Out = (Resolve-Path $Out).Path
foreach ($f in 'install.cmd', 'install_hiba.ps1', 'uninstall_hiba.ps1', 'hiba_common.ps1', 'hiba_run.ps1', 'hiba_update.ps1') { Copy-Item (Join-Path $PSScriptRoot $f) $Out }
Copy-Item $Jar (Join-Path $Out 'hiba-core-0.0.1.jar')
if (Test-Path "$Jar.sig") { Copy-Item "$Jar.sig" (Join-Path $Out 'hiba-core-0.0.1.jar.sig') }
Copy-Item $Jre (Join-Path $Out 'jre.zip')
$svc = Join-Path (Split-Path $Template) 'service.json'
if (Test-Path $svc) { Copy-Item $svc $Out }
[IO.File]::WriteAllText((Join-Path $Out 'env.template.json'), ($t | ConvertTo-Json -Depth 20), (New-Object Text.UTF8Encoding $false))
$sums = Get-ChildItem -File $Out | Sort-Object Name | ForEach-Object { '{0}  {1}' -f (Get-FileHash -Algorithm SHA256 $_.FullName).Hash.ToLower(), $_.Name }
[IO.File]::WriteAllLines((Join-Path $Out 'SHA256SUMS'), $sums)
$sums
