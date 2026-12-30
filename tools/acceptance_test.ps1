# =====================================================================
#  Android Sensor Lab V1.0 - 真机验收测试脚本 (debug APK)
#
#  说明：本机 Demo Phone(ExampleVendor ROM) 会抑制 App 的 logcat 输出，因此本脚本
#        完全通过 adb shell 读取 App 写入的验收文件来驱动与判定：
#        /sdcard/Android/data/com.sensorlab.android/files/acceptance/*.txt
#        /sdcard/Android/data/com.sensorlab.android/files/sessions/<id>/
#
#  用法: powershell -ExecutionPolicy Bypass -File tools\acceptance_test.ps1
#        ... -SkipInstall
#        ... -Phase imu,camera,gnss,combined,export,negative
#  输出: reports\device_logs\*.log  + data_samples\
# =====================================================================
param(
    [switch]$SkipInstall,
    [string]$Phase = "all"
)

$ErrorActionPreference = "Continue"
$root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$logDir = Join-Path $root "reports\device_logs"
$dataDir = Join-Path $root "data_samples"
New-Item -ItemType Directory -Path $logDir -Force | Out-Null
New-Item -ItemType Directory -Path $dataDir -Force | Out-Null
$ADB = "D:\Android\Sdk\platform-tools\adb.exe"
$PKG = "com.sensorlab.android"
$TARGET = "com.sensorlab.android/.debug.AcceptanceReceiver"
$APK = Join-Path $root "app\build\outputs\apk\debug\app-debug.apk"
$APPFILES = "/sdcard/Android/data/com.sensorlab.android/files"
$ACC = "$APPFILES/acceptance"

function Log([string]$msg) {
    $line = "[{0}] {1}" -f (Get-Date -Format "HH:mm:ss"), $msg
    Write-Host $line
    Add-Content -Path (Join-Path $logDir "acceptance_run.log") -Value $line
}

function Broadcast([string]$action, [string]$extra = "") {
    if ($extra -ne "") { & $ADB -s $script:serial shell am broadcast -n $TARGET -a $action $extra | Out-Null }
    else { & $ADB -s $script:serial shell am broadcast -n $TARGET -a $action | Out-Null }
}

function Shell([string]$cmd) {
    return (& $ADB -s $script:serial shell $cmd 2>&1 | Out-String)
}

function ReadAccFile([string]$name) {
    return (Shell "cat $ACC/$name").Trim()
}

function Get-StatusText() {
    Broadcast "$PKG.debug.DUMP_STATUS"
    Start-Sleep -Seconds 1
    return (ReadAccFile "status.txt")
}

function Get-StatusField([string]$statusText, [string]$field) {
    $m = [regex]::Match($statusText, "(?m)^$field=(.*)$")
    if ($m.Success) { return $m.Groups[1].Value.Trim() }
    return ""
}

function ListSessions() {
    $out = Shell "ls $APPFILES/sessions"
    return ($out -split "\r?\n" | Where-Object { $_ -match "^S_" })
}

function Wait-SessionCompleted([int]$timeoutSec = 150) {
    $deadline = (Get-Date).AddSeconds($timeoutSec)
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Seconds 4
        $status = Get-StatusText
        $state = Get-StatusField $status "state"
        if ($state -eq "COMPLETED") { return $status }
        if ($state -eq "ERROR") { return $status }
    }
    return "TIMEOUT"
}

# ---------------- 0. 设备 ----------------
& $ADB start-server | Out-Null
$rawDevices = (& $ADB devices | Out-String)
$script:serial = ""
if ($rawDevices -match "(?m)^([0-9A-Za-z._:-]+)\s+device\b") { $script:serial = $Matches[1] }
if ([string]::IsNullOrEmpty($script:serial)) { Log "FAIL: 无已授权设备"; exit 1 }
Log "设备: $script:serial"
Shell "svc power stayon true" | Out-Null
Shell "settings put system screen_off_timeout 1800000" | Out-Null

# ---------------- 1. 安装 ----------------
if (-not $SkipInstall) {
    if (-not (Test-Path $APK)) { Log "FAIL: 未找到 APK"; exit 1 }
    $out = & $ADB -s $serial install -r -g $APK 2>&1 | Out-String
    Log ("install: " + ($out -replace "\s+", " ").Trim())
    if ($out -notmatch "Success") { Log "FAIL: 安装失败"; exit 1 }
}

# ---------------- 2. 启动 + 崩溃基线 ----------------
& $ADB -s $serial shell am force-stop $PKG | Out-Null
Start-Sleep -Seconds 1
& $ADB -s $serial shell am start -W -n "$PKG/.ui.MainActivity" | Out-Null
Start-Sleep -Seconds 5
$pid = (Shell "pidof $PKG").Trim()
Log "进程 PID: $pid"
if ($pid -eq "") { Log "FAIL: 进程未运行"; exit 1 }
$dropbox = Shell "dumpsys dropbox --print data_app_crash"
Set-Content -Path (Join-Path $logDir "01_crash_baseline.log") -Value $dropbox
if ($dropbox -match "com.sensorlab.android") { Log "WARN: dropbox 中存在本应用的崩溃记录" } else { Log "PASS: 启动后无崩溃记录" }

# ---------------- 3. 运行时传感器枚举 + 硬件审计 ----------------
if ($Phase -eq "all" -or $Phase -match "hardware") {
    Log "=== 阶段: 硬件审计（逐个注册探针，最长 180s） ==="
    $stampBefore = (Shell "stat -c %Y $ACC/hardware_report.json").Trim()
    Broadcast "$PKG.debug.HARDWARE_REPORT"
    $deadline = (Get-Date).AddSeconds(200)
    $done = $false
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Seconds 6
        $stampNow = (Shell "stat -c %Y $ACC/hardware_report.json").Trim()
        if ($stampNow -ne "" -and $stampNow -ne $stampBefore) { $done = $true; break }
    }
    if (-not $done) { Log "WARN: 硬件审计可能在超时前未完成" }
    Start-Sleep -Seconds 3
    & $ADB -s $serial pull "$ACC/hardware_report.json" (Join-Path $dataDir "hardware_report.json") 2>&1 | Out-Null
    $hr = Get-Content (Join-Path $dataDir "hardware_report.json") -Raw | ConvertFrom-Json
    Log ("硬件审计: sensors=" + $hr.sensors.Count + " cameras=" + $hr.camera.cameras.Count + " camera_audit_completed=" + $hr.camera.audit_completed)
    $withData = ($hr.sensors | Where-Object { $_.evidence -eq "DATA_RECEIVED" }).Count
    $registered = ($hr.sensors | Where-Object { $_.registered -eq $true }).Count
    Log ("传感器证据: 枚举=" + $hr.sensors.Count + " 注册成功=" + $registered + " 收到数据=" + $withData)
}

# ---------------- 4. IMU 60s 静态采集 ----------------
if ($Phase -eq "all" -or $Phase -match "imu") {
    Log "=== 阶段: IMU 60s 静态采集（手机静止平放，环境光通道同时采集） ==="
    $beforeSessions = ListSessions
    Broadcast "$PKG.debug.START_RECORD" "--ei duration_sec 60 --es imu_channels accel,accel_uncal,gyro,gyro_uncal,rotation_vector --ei rate_hz 100 --es env_channels light --es label imu_static_60s"
    Start-Sleep -Seconds 5
    Log ("启动结果: " + (ReadAccFile "start_result.txt"))
    $status = Wait-SessionCompleted 150
    Set-Content -Path (Join-Path $logDir "04_imu_status.txt") -Value $status
    Log ("IMU 结束状态: " + (Get-StatusField $status "state") + " 时长=" + (Get-StatusField $status "elapsed_sec"))
    $counters = ($status -split "\r?\n" | Where-Object { $_ -match "^counter " })
    foreach ($c in $counters) { Log ("  " + $c) }
    $ses = Get-StatusField $status "session"
    Log ("会话: " + $ses)
}

# ---------------- 5. 相机 ----------------
if ($Phase -eq "all" -or $Phase -match "camera") {
    Log "=== 阶段: Camera2 周期 JPEG 采集 (12s) ==="
    Broadcast "$PKG.debug.START_RECORD" "--ei duration_sec 12 --es imu_channels accel --ei rate_hz 100 --ez camera true --ei camera_period_ms 1000 --es label camera_12s"
    Start-Sleep -Seconds 4
    Log ("启动结果: " + (ReadAccFile "start_result.txt"))
    $status = Wait-SessionCompleted 70
    Log ("相机结束状态: " + (Get-StatusField $status "state"))
    $counters = ($status -split "\r?\n" | Where-Object { $_ -match "^counter " })
    foreach ($c in $counters) { Log ("  " + $c) }
    Set-Content -Path (Join-Path $logDir "05_camera_status.txt") -Value $status
}

# ---------------- 6. GNSS ----------------
if ($Phase -eq "all" -or $Phase -match "gnss") {
    Log "=== 阶段: GNSS 30s 采集（室内，预期等待天空视野） ==="
    Broadcast "$PKG.debug.START_RECORD" "--ei duration_sec 30 --es imu_channels accel --ez gnss true --es label gnss_30s_indoor"
    Start-Sleep -Seconds 4
    Log ("启动结果: " + (ReadAccFile "start_result.txt"))
    $status = Wait-SessionCompleted 90
    Log ("GNSS 结束状态: " + (Get-StatusField $status "state"))
    $counters = ($status -split "\r?\n" | Where-Object { $_ -match "^counter " })
    foreach ($c in $counters) { Log ("  " + $c) }
    Set-Content -Path (Join-Path $logDir "06_gnss_status.txt") -Value $status
}

# ---------------- 7. 联合采集 ----------------
if ($Phase -eq "all" -or $Phase -match "combined") {
    Log "=== 阶段: 多传感器联合采集 (20s: IMU+环境+相机+GNSS) ==="
    Broadcast "$PKG.debug.START_RECORD" "--ei duration_sec 20 --es imu_channels accel,accel_uncal,gyro,gyro_uncal,mag,rotation_vector --ei rate_hz 200 --es env_channels light,proximity --ez camera true --ei camera_period_ms 500 --ez gnss true --es label combined_20s"
    Start-Sleep -Seconds 5
    Log ("启动结果: " + (ReadAccFile "start_result.txt"))
    $status = Wait-SessionCompleted 90
    Log ("联合结束状态: " + (Get-StatusField $status "state"))
    $counters = ($status -split "\r?\n" | Where-Object { $_ -match "^counter " })
    foreach ($c in $counters) { Log ("  " + $c) }
    Set-Content -Path (Join-Path $logDir "07_combined_status.txt") -Value $status
}

# ---------------- 8. 导出 ZIP ----------------
if ($Phase -eq "all" -or $Phase -match "export") {
    Log "=== 阶段: 会话导出 ZIP ==="
    Broadcast "$PKG.debug.EXPORT_LAST"
    Start-Sleep -Seconds 12
    $zipList = Shell "ls -la $ACC"
    Set-Content -Path (Join-Path $logDir "08_export_listing.txt") -Value $zipList
    Log $zipList
    & $ADB -s $serial pull "$ACC/." (Join-Path $dataDir "acceptance") 2>&1 | Out-Null
}

# ---------------- 9. 负向测试 ----------------
if ($Phase -eq "all" -or $Phase -match "negative") {
    Log "=== 阶段: 负向测试 ==="
    # 9.1 重复启动
    Broadcast "$PKG.debug.START_RECORD" "--ei duration_sec 10 --es imu_channels accel --ei rate_hz 50 --es label negative_dup1"
    Start-Sleep -Seconds 3
    $firstStart = ReadAccFile "start_result.txt"
    Broadcast "$PKG.debug.START_RECORD" "--ei duration_sec 10 --es imu_channels accel --ei rate_hz 50 --es label negative_dup2"
    Start-Sleep -Seconds 3
    $secondStart = ReadAccFile "start_result.txt"
    Log ("首次启动: " + $firstStart)
    Log ("重复启动: " + $secondStart)
    # 9.2 等待结束后重复停止
    $status = Wait-SessionCompleted 60
    $stop1 = ReadAccFile "stop_result.txt"
    Broadcast "$PKG.debug.STOP_RECORD"
    Start-Sleep -Seconds 2
    $stop2 = ReadAccFile "stop_result.txt"
    Log ("自动停止后再次 STOP(空闲): " + $stop2)
    Set-Content -Path (Join-Path $logDir "09_negative.txt") -Value ("F1=" + $firstStart + "\nF2=" + $secondStart + "\nSTOP_IDLE=" + $stop2)
    # 9.3 权限撤销
    Log "撤销 CAMERA / ACCESS_FINE_LOCATION 后启动相机+GNSS 采集"
    Shell "pm revoke $PKG android.permission.CAMERA" | Out-Null
    Shell "pm revoke $PKG android.permission.ACCESS_FINE_LOCATION" | Out-Null
    Start-Sleep -Seconds 3
    & $ADB -s $serial shell am start -n "$PKG/.ui.MainActivity" | Out-Null
    Start-Sleep -Seconds 4
    Broadcast "$PKG.debug.START_RECORD" "--ei duration_sec 8 --es imu_channels accel --ez camera true --ez gnss true --es label perm_denied"
    Start-Sleep -Seconds 5
    $permStart = ReadAccFile "start_result.txt"
    Log ("无权限启动: " + $permStart)
    $status = Wait-SessionCompleted 60
    $permCounters = ($status -split "\r?\n" | Where-Object { $_ -match "^counter " })
    Log ("无权限会话计数: " + ($permCounters -join " | "))
    Set-Content -Path (Join-Path $logDir "10_permission_denied.log") -Value ($permStart + "\n" + $status)
    Shell "pm grant $PKG android.permission.CAMERA" | Out-Null
    Shell "pm grant $PKG android.permission.ACCESS_FINE_LOCATION" | Out-Null
}

# ---------------- 10. 拉取数据 + 崩溃终检 ----------------
Log "=== 拉取会话数据 ==="
& $ADB -s $serial pull "$APPFILES/sessions/." (Join-Path $dataDir "sessions") 2>&1 | Select-Object -Last 2
$pid2 = (Shell "pidof $PKG").Trim()
Log "结束进程 PID: $pid2"
$dropbox2 = Shell "dumpsys dropbox --print data_app_crash"
Set-Content -Path (Join-Path $logDir "99_final_crash_check.log") -Value $dropbox2
if ($dropbox2 -match "com.sensorlab.android") { Log "FAIL: 测试期间出现应用崩溃（见 dropbox）" } else { Log "PASS: 测试期间无应用崩溃记录" }
Log "=== 全部阶段结束 ==="
