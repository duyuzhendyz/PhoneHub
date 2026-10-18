@echo off
rem ============================================================
rem  真副屏 · 安装虚拟显示器驱动（Virtual Display Driver）
rem  需要管理员权限；脚本会自己请求提权。
rem ============================================================
net session >nul 2>&1
if %errorlevel% neq 0 (
    echo 需要管理员权限，正在请求提权...
    powershell -NoProfile -Command "Start-Process -FilePath '%~f0' -Verb RunAs"
    exit /b
)

powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0install_vdd.ps1"
echo.
pause
