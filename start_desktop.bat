@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0"

set "PY=F:\Program Files\python38\python.exe"

REM 若系统没装 Python 3.8，改用工程内置的便携运行时（desktop\python\）
if not exist "%PY%" set "PY=%~dp0desktop\python\python.exe"

if not exist "%PY%" (
    echo [错误] 找不到 Python 解释器，系统路径和工程内置都没有：
    echo         F:\Program Files\python38\python.exe
    echo         %~dp0desktop\python\python.exe
    pause
    exit /b 1
)

REM 先杀掉已在跑的 PhoneHub 桌面端（不动 file_server 等其它 Python 程序）
powershell -NoProfile -Command "Get-CimInstance Win32_Process -Filter \"Name='python.exe'\" | Where-Object { $_.CommandLine -like '*PhoneHub*main.py*' -or ($_.CommandLine -like '*main.py*' -and $_.CommandLine -notlike '*file_server*') } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }" >nul 2>&1

echo 正在异步启动 PhoneHub 桌面端...
REM -WindowStyle Minimized：不抢当前窗口焦点，托盘常驻
powershell -NoProfile -Command "Start-Process -FilePath '%PY%' -ArgumentList 'main.py' -WorkingDirectory '%~dp0desktop' -WindowStyle Minimized"

echo 已发出启动指令，稍等约 8 秒后看右下角托盘图标。
endlocal