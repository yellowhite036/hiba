# 把 AI 加進 build_package.ps1 產生的安裝包（開發機執行）：
#   build_ai_package.ps1 -OpenCode <opencode.exe> -Python <python-3.x-embed-amd64.zip> -Out <安裝包資料夾>
# -PdfZip <pdf.zip>（選用）：沒有就不能讀 PDF。內容是 pdftotext.exe（Xpdf 4）和它的 DLL、cMap\、cidToUnicode\（中文字型對照表，取自 poppler-data）。
# 執行檔請自行核對來源和檢查碼。
param([Parameter(Mandatory)][string]$OpenCode, [Parameter(Mandatory)][string]$Python, [Parameter(Mandatory)][string]$Out, [string]$PdfZip)
$ErrorActionPreference = 'Stop'
$ai = Join-Path ([IO.Path]::GetFullPath($Out)) 'ai'
if (Test-Path $ai) { throw "$ai 已存在，請先改名或刪除" }
$null = New-Item -ItemType Directory -Force $ai
$src = Join-Path (Split-Path $PSScriptRoot) 'hiba_dist\ai'
foreach ($f in 'ai_ask.py', 'hiba_link.py', 'files_mcp.py', 'find_files.py', 'doc_text.py', 'win_file.py', 'win_access.py', 'db_access.py', 'lite_db.py', 'data_mcp.py', 'ai_plugins.py', 'data_hints.json', 'register.py', 'ai_ask_page.html', 'AGENTS_files.md', 'AGENTS_local.md') { Copy-Item (Join-Path $src $f) $ai }
Copy-Item -Recurse (Join-Path $src 'plugins') $ai -Exclude '__pycache__'
Copy-Item $OpenCode (Join-Path $ai 'opencode.exe')
Copy-Item $Python (Join-Path $ai 'python.zip')
if ($PdfZip) { Copy-Item $PdfZip (Join-Path $ai 'pdf.zip') }
foreach ($f in 'install_ai.cmd', 'install_ai.ps1', 'uninstall_ai.ps1', 'uninstall_hiba.ps1', 'hiba_ai_run.ps1', 'hiba_common.ps1', 'ai_access.ps1', 'ai_access.cmd') { Copy-Item -Force (Join-Path $PSScriptRoot $f) $Out }
$sums = Get-ChildItem -File -Recurse $ai | Sort-Object FullName | ForEach-Object { '{0}  {1}' -f (Get-FileHash -Algorithm SHA256 $_.FullName).Hash.ToLower(), $_.FullName.Substring($ai.Length).TrimStart('\').Replace('\', '/') }
[IO.File]::WriteAllLines((Join-Path $ai 'SHA256SUMS'), $sums)
$sums
