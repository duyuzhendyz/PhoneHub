@echo off
rem 真副屏 · 禁用虚拟显示器设备（需要管理员）—— 出问题时用这个恢复物理屏
net session >nul 2>&1
if %errorlevel% neq 0 (
    echo 需要管理员权限，正在请求提权...
    powershell -NoProfile -Command "Start-Process -FilePath '%~f0' -Verb RunAs"
    exit /b
)

set "INST=ROOT\DISPLAY\0001"

echo 1) 标记「开机禁用」（重启后一定不会占用主屏）...
reg add "HKLM\SYSTEM\CurrentControlSet\Enum\%INST%" /v ConfigFlags /t REG_DWORD /d 1 /f

echo 2) 禁用设备...
pnputil /disable-device "%INST%"

echo 3) 尝试把拓扑拉回「仅电脑屏幕」...
start "" %WINDIR%\System32\DisplaySwitch.exe /internal

echo.
echo 如果屏幕还是不正常，重启一次即可（设备已标记开机禁用）。
pause
