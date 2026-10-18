@echo off
rem 真副屏 · 启用虚拟显示器设备（需要管理员）
net session >nul 2>&1
if %errorlevel% neq 0 (
    echo 需要管理员权限，正在请求提权...
    powershell -NoProfile -Command "Start-Process -FilePath '%~f0' -Verb RunAs"
    exit /b
)

set "INST=ROOT\DISPLAY\0001"

echo 1) 清掉「开机禁用」标记...
reg add "HKLM\SYSTEM\CurrentControlSet\Enum\%INST%" /v ConfigFlags /t REG_DWORD /d 0 /f

echo 2) 启用设备...
pnputil /enable-device "%INST%"
echo.

echo 3) 等 3 秒后看结果...
timeout /t 3 /nobreak >nul
pnputil /enum-devices /class Display | findstr /I "Virtual MttVDD"

echo.
echo 4) 现在去「显示设置」里把新出现的显示器设成「扩展」。
echo    如果这时候物理屏反而黑了：按 Win+P 选「仅电脑屏幕」，然后跑 disable_vdd.bat。
pause
