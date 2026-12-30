# phase2_device_check.ps1 - Phase 2 (V1.1) real-device retest helper (adb driven).
#
# This script does NOT invent any hardware result: it only launches pages, takes screenshots,
# pulls files produced by the app and dumps system state for cross-checking.
#
# Usage (from the project root, with a device connected and USB debugging authorized):
#   powershell -NoProfile -ExecutionPolicy Bypass -File tools\phase2_device_check.ps1
#   ... -Install          # also install dist\AndroidSensorLab-V1.1-debug.apk first (-r)
#   ... -Serial <serial>  # pick a specific device
#
# Output: reports\phase2\device_screens\ (png), reports\phase2\device_pull\ (app files),
#         reports\phase2\device_check_<timestamp>.txt (summary log)
param(
    [string]$Serial = "",
    [switch]$Install,
    [int]$PageWaitSeconds = 6
)
$ErrorActionPreference = "Continue"
$root = Split-Path -Parent $PSScriptRoot
$pkg = "com.sensorlab.android"
$activity = "com.sensorlab.android/.ui.MainActivity"
$outScreens = Join-Path $root "reports\phase2\device_screens"
$outPull = Join-Path $root "reports\phase2\device_pull"
$stamp = Get-Date -Format "yyyyMMdd_HHmmss"
$logPath = Join-Path $root ("reports\phase2\device_check_" + $stamp + ".txt")
New-Item -ItemType Directory -Force -Path $outScreens, $outPull | Out-Null

# --- locate adb / java ---
$adb = "D:\Android\Sdk\platform-tools\adb.exe"
if (-not (Test-Path $adb)) { $adb = "adb" }
if (Test-Path "D:\Android\AndroidStudio\jbr\bin\java.exe") {
    $env:JAVA_HOME = "D:\Android\AndroidStudio\jbr"
    $env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
}

function Log([string]$text) {
    $line = "[" + (Get-Date -Format "HH:mm:ss") + "] " + $text
    $line | Tee-Object -FilePath $logPath -Append
}

function Adb([string]$argsLine) {
    $base = @()
    if ($Serial -ne "") { $base += @("-s", $Serial) }
    $all = $base + ($argsLine -split " ")
    & $adb @all 2>&1
}

function Shot([string]$name, [string]$screen) {
    Log ("launch " + $screen + " -> " + $name)
    if ($screen -ne "") { Adb ("shell am start -n " + $activity + " --es screen " + $screen) | Out-Null }
    Start-Sleep -Seconds $PageWaitSeconds
    $file = Join-Path $outScreens ($name + ".png")
    $bytes = & $adb exec-out screencap -p 2>$null
    if ($null -ne $bytes -and $bytes.Length -gt 0) {
        [System.IO.File]::WriteAllBytes($file, [byte[]]$bytes)
        Log ("screenshot saved: " + $file)
    } else {
        Log ("screenshot FAILED: " + $name)
    }
}

Log "=== Phase 2 device check ==="
$devices = & $adb devices 2>&1
$devices | ForEach-Object { Log $_ }
if (-not ($devices | Select-String "device$")) { Log "no authorized device - abort"; exit 2 }

if ($Install) {
    $apk = Join-Path $root "dist\AndroidSensorLab-V1.1-debug.apk"
    if (Test-Path $apk) {
        Log ("install " + $apk)
        Adb ("install -r `"" + $apk + "`"") | ForEach-Object { Log $_ }
    } else { Log "APK not found: $apk" }
}

# package info + permissions
Log "--- package ---"
Adb ("shell dumpsys package " + $pkg) | Select-String "versionName|versionCode|granted=true|requested permissions" | Select-Object -First 40 | ForEach-Object { Log $_.Line.Trim() }

# screenshots of every V1.1 page/entry
Shot "v1_1_overview"    "OVERVIEW"
Shot "v1_1_imu_3d"      "IMU"
Shot "v1_1_vision_pro"  "VISION"
Shot "v1_1_gnss_map"    "GNSS"
Shot "v1_1_fusion"      "FUSION"
Shot "v1_1_hardware_multi_camera" "HARDWARE"
Shot "v1_1_calibration" "CALIBRATION"

# system-side evidence
Log "--- media.camera (system view; hidden cameras are NOT app capability) ---"
Adb "shell dumpsys media.camera" | Select-String "Number of camera devices|camera\.|Camera ID|concurrent|Concurrent" | Select-Object -First 40 | ForEach-Object { Log $_.Line.Trim() }
Log "--- gnss provider ---"
Adb "shell settings get secure location_mode" | ForEach-Object { Log ("location_mode=" + $_) }
Adb "shell dumpsys location" | Select-String "gps|GNSS|last location" | Select-Object -First 15 | ForEach-Object { Log $_.Line.Trim() }

# pull app-produced evidence
Log "--- pull app files ---"
$remoteExports = "/sdcard/Android/data/$pkg/files/exports"
$remoteCalib = "/sdcard/Android/data/$pkg/files/calibration"
$remotePro = "/sdcard/Android/data/$pkg/files/pro_capture"
Adb ("pull " + $remoteExports + " `"" + $outPull + "`"") | ForEach-Object { Log $_ }
Adb ("pull " + $remoteCalib + " `"" + $outPull + "`"") | ForEach-Object { Log $_ }
Adb ("pull " + $remotePro + " `"" + $outPull + "`"") | ForEach-Object { Log $_ }

# crash check
Log "--- crash buffer ---"
Adb "logcat -b crash -d -t 200" | Select-Object -Last 40 | ForEach-Object { Log $_ }

Log "=== done. summary: $logPath ==="
Log "Next: verify multi_camera_audit json, pro_capture files, calibration pipeline (tools/calib/README.md)."
