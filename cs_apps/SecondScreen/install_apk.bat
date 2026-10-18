@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0"

set "ADB=C:\PhoneHub\android-sdk\platform-tools\adb.exe"
set "APK=%~dp0android\app\build\outputs\apk\debug\app-debug.apk"
set "PHONE=192.168.3.60:5555"

if not exist "%APK%" (
    echo [错误] 找不到 APK：%APK%
    echo        请先跑 android\build_apk.bat
    pause
    exit /b 1
)

echo [1/2] 连接手机 %PHONE% ...
"%ADB%" connect %PHONE%
echo.
echo [2/2] 安装（覆盖安装，保留数据）...
"%ADB%" install -r -d "%APK%"
echo.
if %errorlevel%==0 (
    echo [成功] 已装到手机，打开「副屏测试」。
) else (
    echo [失败] 手机「无线调试」可能没开（手机重启后会失效，需要重开一次）。
)
pause
