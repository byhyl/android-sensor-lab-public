@echo off
rem =====================================================================
rem  Android Sensor Lab V1.1 - launch the app on the connected device
rem    run.bat       : launch and print crash check
rem    run.bat logs  : launch and follow SensorLab logcat
rem =====================================================================
setlocal EnableExtensions
cd /d "%~dp0"
call "%~dp0setup_env.bat"
if errorlevel 1 exit /b 1
if not defined DEVICE_SERIAL (
    echo [ERROR] No device detected.
    exit /b 1
)

"%ADB%" -s %DEVICE_SERIAL% shell am force-stop com.sensorlab.android >nul 2>nul
"%ADB%" -s %DEVICE_SERIAL% logcat -c
echo [INFO] launching com.sensorlab.android ...
"%ADB%" -s %DEVICE_SERIAL% shell am start -W -n com.sensorlab.android/.ui.MainActivity
timeout /t 2 >nul
"%ADB%" -s %DEVICE_SERIAL% shell pidof com.sensorlab.android

if /i "%~1"=="logs" (
    echo [INFO] following logcat (Ctrl+C to stop)
    "%ADB%" -s %DEVICE_SERIAL% logcat -v time -s SensorLab:V AndroidRuntime:E
) else (
    echo [INFO] crash check:
    "%ADB%" -s %DEVICE_SERIAL% logcat -d -v brief -s AndroidRuntime:E
)
exit /b 0
