@echo off
rem =====================================================================
rem  Android Sensor Lab V1.0 - shared environment bootstrap (ASCII, CRLF).
rem  Usage: call setup_env.bat
rem  Exports: JAVA_HOME, ANDROID_SDK_ROOT, ANDROID_HOME, ADB, DEVICE_SERIAL
rem =====================================================================
setlocal EnableExtensions

cd /d "%~dp0"

rem ---------- JDK (Android Studio JBR first) ----------
if not defined JAVA_HOME if exist "D:\Android\AndroidStudio\jbr\bin\java.exe" set "JAVA_HOME=D:\Android\AndroidStudio\jbr"
if not defined JAVA_HOME if exist "C:\Program Files\Android\Android Studio\jbr\bin\java.exe" set "JAVA_HOME=C:\Program Files\Android\Android Studio\jbr"
if not defined JAVA_HOME if exist "%LOCALAPPDATA%\Programs\Android Studio\jbr\bin\java.exe" set "JAVA_HOME=%LOCALAPPDATA%\Programs\Android Studio\jbr"
if not defined JAVA_HOME (
    for /f "delims=" %%J in ('where java 2^>nul') do call :derive_jdk "%%~dpJ"
)
if not defined JAVA_HOME (
    echo [ERROR] No JDK 17+ found. Install Android Studio or set JAVA_HOME.
    exit /b 1
)
if not exist "%JAVA_HOME%\bin\java.exe" (
    echo [ERROR] JAVA_HOME invalid: %JAVA_HOME%
    exit /b 1
)
set "PATH=%JAVA_HOME%\bin;%PATH%"

rem ---------- Android SDK ----------
if not defined ANDROID_SDK_ROOT if defined ANDROID_HOME set "ANDROID_SDK_ROOT=%ANDROID_HOME%"
if not defined ANDROID_SDK_ROOT if exist "D:\Android\Sdk\platform-tools\adb.exe" set "ANDROID_SDK_ROOT=D:\Android\Sdk"
if not defined ANDROID_SDK_ROOT if exist "%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe" set "ANDROID_SDK_ROOT=%LOCALAPPDATA%\Android\Sdk"
if not defined ANDROID_SDK_ROOT (
    for /f "delims=" %%A in ('where adb 2^>nul') do call :derive_sdk "%%~dpA"
)
if not defined ANDROID_SDK_ROOT (
    echo [ERROR] Android SDK not found. Set ANDROID_HOME or install the SDK to D:\Android\Sdk.
    exit /b 1
)
set "ANDROID_HOME=%ANDROID_SDK_ROOT%"
set "ADB=%ANDROID_SDK_ROOT%\platform-tools\adb.exe"
if not exist "%ADB%" (
    echo [ERROR] adb not found: %ADB%
    exit /b 1
)

rem ---------- device ----------
set "DEVICE_SERIAL="
for /f "skip=1 tokens=1,2" %%A in ('"%ADB%" devices 2^>nul') do (
    if "%%B"=="device" if not defined DEVICE_SERIAL set "DEVICE_SERIAL=%%A"
)
if not defined DEVICE_SERIAL echo [WARN] No authorized device. Connect the phone and allow USB debugging.

echo [ENV] JAVA_HOME = %JAVA_HOME%
echo [ENV] SDK       = %ANDROID_SDK_ROOT%
echo [ENV] ADB       = %ADB%
echo [ENV] DEVICE    = %DEVICE_SERIAL%

endlocal & (
    set "JAVA_HOME=%JAVA_HOME%"
    set "ANDROID_SDK_ROOT=%ANDROID_SDK_ROOT%"
    set "ANDROID_HOME=%ANDROID_SDK_ROOT%"
    set "ADB=%ADB%"
    set "DEVICE_SERIAL=%DEVICE_SERIAL%"
    set "PATH=%JAVA_HOME%\bin;%ANDROID_SDK_ROOT%\platform-tools;%PATH%"
)
exit /b 0

:derive_jdk
rem %1 = java.exe directory e.g. C:\jdk\bin\
set "_d=%~1"
set "JAVA_HOME=%_d:~0,-5%"
exit /b 0

:derive_sdk
rem %1 = platform-tools directory -> strip \platform-tools\ (17 chars)
set "_d=%~1"
set "ANDROID_SDK_ROOT=%_d:~0,-17%"
exit /b 0
