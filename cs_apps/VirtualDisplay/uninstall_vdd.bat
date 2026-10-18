@echo off
rem ============================================================
rem  真副屏 · 卸载虚拟显示器驱动
rem ============================================================
net session >nul 2>&1
if %errorlevel% neq 0 (
    echo 需要管理员权限，正在请求提权...
    powershell -NoProfile -Command "Start-Process -FilePath '%~f0' -Verb RunAs"
    exit /b
)

set "NEF=%~dp0driver\nefcon\x64\nefconc.exe"
if not exist "%NEF%" (
    echo [错误] 找不到 nefcon: %NEF%
    pause
    exit /b 1
)

echo 正在移除虚拟显示器设备 Root\MttVDD ...
"%NEF%" --remove-device-node --hardware-id "Root\MttVDD" --class-guid "{4D36E968-E325-11CE-BFC1-08002BE10318}"
echo 正在卸载驱动包 ...
"%NEF%" --uninstall-driver --inf-path "%~dp0driver\VirtualDisplayDriver\MttVDD.inf"
echo.
echo 完成。若显示设置里还留着那块虚拟屏，重启一次即可。
pause
