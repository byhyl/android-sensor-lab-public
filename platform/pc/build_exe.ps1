param(
    [string]$Python = 'python',
    [string]$OutDir = '',
    [string]$Version = '0.1.0',
    [string]$ApiBase = 'https://api.example.invalid',
    [string]$UpdateBase = 'https://legacy.example.invalid/updates/windows',
    [switch]$Installer,
    [string]$Iscc = 'ISCC.exe'
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
if (-not $OutDir) { $OutDir = Join-Path (Split-Path -Parent $root) 'release\pc-dist' }
$OutDir = [System.IO.Path]::GetFullPath($OutDir)
$work = Join-Path (Split-Path -Parent $OutDir) 'pc-build'
New-Item -ItemType Directory -Force -Path $OutDir, $work | Out-Null
$metadata = Join-Path $work 'build-info.json'
Push-Location $root
try {
    & $Python -m pc.release.build_metadata $Version $ApiBase $UpdateBase $metadata
    if ($LASTEXITCODE -ne 0) { throw 'Invalid release metadata' }
    & $Python -m PyInstaller --noconfirm --clean --windowed --name SensorLabPC --paths $root `
        --add-data "$metadata;pc/app" --distpath $OutDir --workpath $work --specpath $work `
        (Join-Path $root 'sensorlab_pc_entry.py')
    if ($LASTEXITCODE -ne 0) { throw 'PyInstaller failed' }
    $appDir = Join-Path $OutDir 'SensorLabPC'
    if (-not (Test-Path (Join-Path $appDir 'SensorLabPC.exe'))) { throw 'EXE not found' }
    if ($Installer) {
        $setup = Join-Path $PSScriptRoot 'release\SensorLabPC.iss'
        & $Iscc "/DBuildVersion=$Version" "/DAppFolder=$appDir" "/DOutputFolder=$OutDir" $setup
        if ($LASTEXITCODE -ne 0) { throw 'Inno Setup failed' }
        if (-not (Test-Path (Join-Path $OutDir "SensorLabPC-$Version-win-x64.exe"))) {
            throw 'Installer not found'
        }
    }
} finally {
    Pop-Location
}
