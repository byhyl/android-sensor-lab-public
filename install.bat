@echo off
rem =====================================================================
rem  Android Sensor Lab V1.1 - build + install to connected device
rem =====================================================================
setlocal EnableExtensions
cd /d "%~dp0"
call "%~dp0setup_env.bat"
if errorlevel 1 exit /b 1

if not defined DEVICE_SERIAL (
    echo [ERROR] No device detected. Connect the device and allow USB debugging.
    "%ADB%" devices -l
    exit /b 1
)
echo [INFO] target device: %DEVICE_SERIAL%

call "%~dp0build.bat"
if errorlevel 1 exit /b 1

set "APK=%~dp0app\build\outputs\apk\debug\app-debug.apk"
echo.
echo ========== installing %APK% ==========
"%ADB%" -s %DEVICE_SERIAL% install -r -g "%APK%"
if errorlevel 1 (
    echo [ERROR] install failed. If the signature conflicts, uninstall com.sensorlab.android first.
    exit /b 1
)
"%ADB%" -s %DEVICE_SERIAL% shell pm list packages com.sensorlab.android
"%ADB%" -s %DEVICE_SERIAL% shell pm path com.sensorlab.android
echo [OK] installed
echo [HINT] launch: run.bat
exit /b 0
