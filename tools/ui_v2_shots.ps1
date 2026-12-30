# tools/ui_v2_shots.ps1 - capture UI V2 device screenshots (ASCII-only on purpose).
# Usage: powershell -NoProfile -ExecutionPolicy Bypass -File tools/ui_v2_shots.ps1 [-Serial 10ADA60C4Y002GK] [-Mode both] [-OutDir path]
param(
    [string]$Serial = "",
    [ValidateSet("dark", "light", "both")][string]$Mode = "dark",
    [string]$OutDir = ""
)
$ErrorActionPreference = "Continue"
$adb = "D:\Android\Sdk\platform-tools\adb.exe"
$proj = Split-Path -Parent $PSScriptRoot
if ($OutDir -eq "") { $OutDir = Join-Path $proj "reports\ui_v2\device" }
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$serialArgs = @()
if ($Serial -ne "") { $serialArgs = @("-s", $Serial) }
$remoteDir = "/sdcard/Pictures/ui_v2"

$screens = @(
    @{ file = "u01_overview"; screen = "OVERVIEW" },
    @{ file = "u02_imu"; screen = "IMU" },
    @{ file = "u03_gnss"; screen = "GNSS" },
    @{ file = "u04_vision"; screen = "VISION" },
    @{ file = "u05_fusion"; screen = "FUSION" },
    @{ file = "u06_record"; screen = "RECORD" },
    @{ file = "u07_environment"; screen = "ENVIRONMENT" },
    @{ file = "u08_hardware"; screen = "HARDWARE" },
    @{ file = "u09_sessions"; screen = "SESSIONS" },
    @{ file = "u10_quality"; screen = "QUALITY" },
    @{ file = "u11_calibration"; screen = "CALIBRATION" }
)

& $adb @serialArgs shell "mkdir -p $remoteDir" | Out-Null

function Set-Night([string]$v) {
    & $adb @serialArgs shell "cmd uimode night $v" | Out-Null
    Start-Sleep -Seconds 2
}

function Shot([string]$name, [string]$screen) {
    & $adb @serialArgs shell "am force-stop com.sensorlab.android" | Out-Null
    Start-Sleep -Milliseconds 500
    & $adb @serialArgs shell "am start -n com.sensorlab.android/.ui.MainActivity --es screen $screen" | Out-Null
    Start-Sleep -Seconds 3
    $remote = "$remoteDir/$name.png"
    & $adb @serialArgs shell "screencap -p $remote" | Out-Null
    Start-Sleep -Milliseconds 300
    & $adb @serialArgs pull $remote (Join-Path $OutDir "$name.png") | Out-Null
    Write-Output ("SHOT " + $name)
}

if ($Mode -eq "both" -or $Mode -eq "dark") {
    Set-Night yes
    foreach ($s in $screens) { Shot ($s.file + "_dark") $s.screen }
}
if ($Mode -eq "both" -or $Mode -eq "light") {
    Set-Night no
    foreach ($s in $screens) { Shot ($s.file + "_light") $s.screen }
}
Write-Output "DONE -> $OutDir"
