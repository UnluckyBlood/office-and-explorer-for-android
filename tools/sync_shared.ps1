# Keeps the shared ThemeManager/ThemeSettingsActivity/CodeEditorActivity sources in sync with the single app module.
# The app module compiles these files directly (no extra library module needed).
$root = Split-Path -Parent $PSScriptRoot
$src = Join-Path $root 'shared\java\com\wampi\common'
$targets = @(
    (Join-Path $root 'app\src\main\java\com\wampi\common')
)
foreach ($target in $targets) {
    New-Item -ItemType Directory -Force -Path $target | Out-Null
    Copy-Item -Path (Join-Path $src '*') -Destination $target -Recurse -Force
}
# Bundled assets: Python runtime (Skulpt), Pyodide loader assets and Carlito fonts (Calibri-metric-compatible).
$assetSrc = Join-Path $root 'shared\assets'
foreach ($module in 'app') {
    $assetTarget = Join-Path $root "$module\src\main\assets"
    New-Item -ItemType Directory -Force -Path $assetTarget | Out-Null
    Copy-Item -Path (Join-Path $assetSrc '*') -Destination $assetTarget -Recurse -Force
}
Write-Output 'Shared sources and assets synced to app.'
