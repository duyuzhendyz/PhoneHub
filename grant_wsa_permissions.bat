@echo off
rem ============================================================
rem PhoneHub - WSA 一键授权脚本
rem ------------------------------------------------------------
rem 用途：在 Windows Subsystem for Android (WSA) 上，用 adb 直接
rem       把 PhoneHub 需要的敏感权限全部授好，免去在 WSA 里点界面
rem       （WSA 里没有无障碍设置页，点“开无障碍”会误跳到 Windows
rem        的辅助功能设置，所以这里全部走 adb）。
rem
rem 用法：双击运行，或在 cmd 里执行  grant_wsa_permissions.bat
rem       运行前请先把 WSA 打开并等它启动完成。
rem
rem 前提：脚本假定工程目录下已有 desktop\adb\adb.exe
rem       （PhoneHub 自带，无需系统装 adb）。
rem ============================================================

set "ADB=%~dp0desktop\adb\adb.exe"
set "DEV=127.0.0.1:58526"
set "PKG=com.phonehub"
set "A11Y=%PKG%/%PKG%.PhoneHubAccessibilityService"
set "NOTIF=%PKG%/%PKG%.NotificationListener"

echo ============================================================
echo  PhoneHub - WSA 一键授权
echo ============================================================
echo.

if not exist "%ADB%" (
    echo [错误] 找不到 adb: %ADB%
    echo        请确认本脚本放在 PhoneHub 工程根目录下。
    goto :end
)

rem ---- 1. 连接 WSA（最多重试 15 次，约 30 秒）----
echo [1/7] 连接 WSA %DEV% ...
"%ADB%" start-server >nul 2>&1

set /a TRY=0
:connect_loop
set /a TRY+=1
"%ADB%" connect %DEV% >nul 2>&1
"%ADB%" devices 2>nul | findstr /C:"%DEV%" | findstr /C:"device" >nul
if not errorlevel 1 goto connected
if %TRY% GEQ 15 goto connect_fail
echo        等待 WSA 就绪... (%TRY%/15)
timeout /t 2 /nobreak >nul
goto connect_loop

:connect_fail
echo.
echo [错误] 连不上 WSA。
echo        1) 请先打开「Windows Subsystem for Android」并等它完全启动
echo        2) 确认 WSA 设置里「开发者模式」已开启（ADB 端口 58526）
echo        3) 若 WSA 刚被关闭，重新打开后本脚本会自动连上
echo.
goto :end

:connected
echo        已连接。

rem ---- 2. 检查包 ----
echo [2/7] 检查 PhoneHub 是否已安装 ...
"%ADB%" -s %DEV% shell pm list packages 2>nul | findstr /C:"%PKG%" >nul
if errorlevel 1 (
    echo [错误] WSA 里还没装 PhoneHub。请先安装：
    echo        "%ADB%" -s %DEV% install -r app\build\outputs\apk\debug\app-debug.apk
    goto :end
)
echo        已安装。

rem ---- 3. 无障碍 ----
echo [3/7] 启用无障碍服务 ...
"%ADB%" -s %DEV% shell settings put secure enabled_accessibility_services %A11Y%
"%ADB%" -s %DEV% shell settings put secure accessibility_enabled 1
echo        OK

rem ---- 4. 通知使用权 ----
echo [4/7] 授予通知使用权 ...
"%ADB%" -s %DEV% shell cmd notification allow_listener %NOTIF%
echo        OK

rem ---- 5. 文件访问与悬浮窗 ----
echo [5/7] 授予所有文件访问 / 悬浮窗 ...
"%ADB%" -s %DEV% shell appops set %PKG% MANAGE_EXTERNAL_STORAGE allow
"%ADB%" -s %DEV% shell appops set %PKG% SYSTEM_ALERT_WINDOW allow
echo        OK

rem ---- 6. WRITE_SECURE_SETTINGS ----
echo [6/7] 授予 WRITE_SECURE_SETTINGS ...
"%ADB%" -s %DEV% shell pm grant %PKG% android.permission.WRITE_SECURE_SETTINGS >nul 2>&1
echo        OK

rem ---- 7. 复核 ----
echo [7/7] 复核授权结果：
echo.
echo -- 无障碍 --
"%ADB%" -s %DEV% shell settings get secure enabled_accessibility_services
echo -- 通知监听 --
"%ADB%" -s %DEV% shell settings get secure enabled_notification_listeners
echo -- 所有文件访问 --
"%ADB%" -s %DEV% shell appops get %PKG% MANAGE_EXTERNAL_STORAGE
echo -- 悬浮窗 --
"%ADB%" -s %DEV% shell appops get %PKG% SYSTEM_ALERT_WINDOW
echo.
echo 提示：重装或重启 App 后若权限失效，重新跑本脚本即可。
echo.

:end
echo.
pause
