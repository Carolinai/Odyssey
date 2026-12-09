# Convert the CURRENT docx to PDF as-is. Never rebuilds the docx, so manual Word
# edits are preserved. (Do NOT use build_all.ps1 after editing the docx by hand:
# it regenerates the docx from build_docx.py and would overwrite those edits.)
$ErrorActionPreference = 'Stop'
$dir  = Split-Path -Parent $MyInvocation.MyCommand.Path
$node = "D:\SoftWare\DSH-Desktop\DSH Desktop\DSH Desktop.exe"
$cli  = "D:\SoftWare\DSH-Desktop\DSH Desktop\resources\office-cli.mjs"
$py   = "D:\SoftWare\DSH-Desktop\DSH Desktop\resources\office-runtime\primary-runtime\dependencies\python\python.exe"
$env:ELECTRON_RUN_AS_NODE = '1'

$docx = (Get-ChildItem -LiteralPath $dir -Filter 'WMS*.docx' | Select-Object -First 1).FullName
$pdf  = [System.IO.Path]::ChangeExtension($docx, '.pdf')
$stamp = (Get-Item -LiteralPath $docx).LastWriteTime
Write-Host "input : $docx  ($stamp)"

if (Test-Path -LiteralPath $pdf) { Remove-Item -LiteralPath $pdf -Force }
& $node $cli convert --input $docx --output $pdf | Out-Null

if ((Get-Item -LiteralPath $docx).LastWriteTime -ne $stamp) { throw "docx was modified during conversion!" }
$b = [System.IO.File]::ReadAllBytes($pdf)
Write-Host "pdf   : $pdf  ($($b.Length) bytes, $([System.Text.Encoding]::ASCII.GetString($b[0..4])))"

# The checks below need the helper scripts; they live next to the deliverable but
# are deliberately not committed to the repo, so skip whatever is missing.
if (Test-Path -LiteralPath "$dir\count_pages.py") { & $py "$dir\count_pages.py" $pdf }
if (-not (Test-Path -LiteralPath "$dir\measure_pages.py")) { return }

$rd = "$dir\_render"
if (Test-Path -LiteralPath $rd) { Remove-Item -LiteralPath $rd -Recurse -Force }
& $node $cli render --input $pdf --output-dir $rd --pages all --dpi 100 | Out-Null
& $py "$dir\measure_pages.py" $rd
$m = Get-Content "$rd\manifest.json" -Raw -Encoding UTF8 | ConvertFrom-Json
Write-Host "missingFonts = [$($m.missingFonts -join ', ')]"
