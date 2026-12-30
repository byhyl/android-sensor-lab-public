@echo off
rem =====================================================================
rem  Android Sensor Lab V1.1 - build script
rem    build.bat        : Debug APK (compile + assemble)
rem    build.bat test   : + unit tests
rem    build.bat lint   : + Android Lint
rem    build.bat all    : + unit tests + lint
rem =====================================================================
setlocal EnableExtensions
cd /d "%~dp0"
call "%~dp0setup_env.bat"
if errorlevel 1 exit /b 1

set "GRADLEW=%~dp0gradlew.bat"
set "MODE=%~1"
if "%MODE%"=="" set "MODE=build"

echo.
echo ========== Android Sensor Lab V1.1 build (%MODE%) ==========
call "%GRADLEW%" --console=plain -q :app:compileDebugKotlin
if errorlevel 1 (
    echo [ERROR] Kotlin compilation failed
    exit /b 1
)

if /i "%MODE%"=="test" goto :with_tests
if /i "%MODE%"=="lint" goto :with_lint
if /i "%MODE%"=="all" goto :with_all
goto :assemble

:with_tests
call "%GRADLEW%" --console=plain :app:testDebugUnitTest
if errorlevel 1 (
    echo [ERROR] Unit tests failed
    exit /b 1
)
goto :assemble

:with_lint
call "%GRADLEW%" --console=plain :app:lintDebug
if errorlevel 1 (
    echo [ERROR] Android Lint failed
    exit /b 1
)
goto :assemble

:with_all
call "%GRADLEW%" --console=plain :app:testDebugUnitTest
if errorlevel 1 (
    echo [ERROR] Unit tests failed
    exit /b 1
)
call "%GRADLEW%" --console=plain :app:lintDebug
if errorlevel 1 (
    echo [ERROR] Android Lint failed
    exit /b 1
)
goto :assemble

:assemble
call "%GRADLEW%" --console=plain :app:assembleDebug
if errorlevel 1 (
    echo [ERROR] assembleDebug failed
    exit /b 1
)
set "APK=%~dp0app\build\outputs\apk\debug\app-debug.apk"
if not exist "%APK%" (
    echo [ERROR] APK not found: %APK%
    exit /b 1
)
echo.
echo [OK] APK: %APK%
for %%F in ("%APK%") do echo [OK] size: %%~zF bytes   modified: %%~tF
if not exist "%~dp0dist" mkdir "%~dp0dist"
copy /y "%APK%" "%~dp0dist\AndroidSensorLab-V1.1-debug.apk" >nul
echo [OK] copied to dist\AndroidSensorLab-V1.1-debug.apk
echo [HINT] install: install.bat    launch: run.bat
exit /b 0
