@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0"

set "ADB=%~dp0desktop\adb\adb.exe"
REM 兼容旧布局：desktop\adb 不存在时退回 android-sdk\platform-tools
if not exist "%ADB%" set "ADB=%~dp0android-sdk\platform-tools\adb.exe"
set "APK=%~dp0app\build\outputs\apk\debug\app-debug.apk"
set "PHONE=192.168.3.60:5555"

echo ============================================================
echo   PhoneHub APK 安装
echo ============================================================
echo.
echo  前提：手机上要开着「无线调试」。
echo        荣耀 9X 是 Android 10，用的是 adb tcpip 5555 方式，
echo        **手机一重启就会失效**，需要重新开一次。
echo        路径：设置 - 系统和更新 - 开发人员选项 - 无线调试
echo        （或先用数据线连一次，再执行 adb tcpip 5555）
echo.
echo  现象对照：若提示「由于目标计算机积极拒绝」，就是无线调试没开；
echo            此时 ping 手机是通的、IP 也没变，不要怀疑网络。
echo.

if not exist "%APK%" (
    echo [错误] 找不到 APK：
    echo        %APK%
    echo        请先编译：run_gradlew.bat
    echo.
    pause
    exit /b 1
)

echo [1/3] 连接手机 %PHONE% ...
"%ADB%" connect %PHONE%
echo.

echo [2/3] 当前设备列表：
"%ADB%" devices
echo.

echo [3/3] 安装（覆盖安装，保留数据）...
"%ADB%" install -r -d "%APK%"
echo.

if %errorlevel%==0 (
    echo [成功] 已安装到手机，打开 PhoneHub 即可。
) else (
    echo [失败] 安装未成功。
    echo        请确认：手机已开启无线调试、与电脑在同一局域网（本机 192.168.3.9）。
)
echo.
pause
