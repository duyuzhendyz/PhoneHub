@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0"

rem 用项目自带的 JDK17 / Android SDK / Gradle 8.9，不依赖系统环境
set JAVA_HOME=C:\PhoneHub\jdk17
set ANDROID_HOME=C:\PhoneHub\android-sdk
set ANDROID_SDK_ROOT=C:\PhoneHub\android-sdk
set PATH=%JAVA_HOME%\bin;%PATH%

echo ============================================================
echo   副屏测试 · 编译 APK
echo ============================================================
call "C:\PhoneHub\gradle-dist\gradle-8.9\bin\gradle.bat" assembleDebug ^
    --no-daemon --console=plain ^
    --project-dir "%~dp0"
echo.
echo === Gradle 退出码: %ERRORLEVEL% ===
echo 产物: %~dp0app\build\outputs\apk\debug\app-debug.apk
pause
