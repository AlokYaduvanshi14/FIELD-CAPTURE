# Windows PowerShell version of make_zip.sh: builds the app and packs the repo + APK into
# dist\FieldCapture.zip.  Run from the repo root:  powershell -ExecutionPolicy Bypass -File scripts\make_zip.ps1
$ErrorActionPreference = "Stop"
Set-Location (Join-Path $PSScriptRoot "..")
$root = Get-Location

Push-Location android
.\gradlew.bat -q :app:assembleDebug
if ($LASTEXITCODE -ne 0) { throw "Gradle build failed (is the Android SDK set in android\local.properties?)" }
Pop-Location

New-Item -ItemType Directory -Force release, dist | Out-Null
Copy-Item android\app\build\outputs\apk\debug\app-debug.apk release\FieldCapture.apk -Force

$exclude = '\\(\.git|dist|build|\.gradle|\.kotlin|\.venv|__pycache__|\.pytest_cache|\.idea)(\\|$)'
$files = Get-ChildItem -Recurse -File | Where-Object {
  $rel = $_.FullName.Substring($root.Path.Length)
  $rel -notmatch $exclude -and $_.Name -notin @('.env', 'local.properties', '.DS_Store') -and $rel -notmatch '\\backend\\data\\'
}
$zip = Join-Path $root "dist\FieldCapture.zip"
if (Test-Path $zip) { Remove-Item $zip }
Add-Type -AssemblyName System.IO.Compression.FileSystem
$archive = [System.IO.Compression.ZipFile]::Open($zip, 'Create')
foreach ($f in $files) {
  $entry = $f.FullName.Substring($root.Path.Length + 1).Replace('\', '/')
  [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($archive, $f.FullName, $entry) | Out-Null
}
$archive.Dispose()
Write-Host "wrote $zip; start with TRY_IT.md"
