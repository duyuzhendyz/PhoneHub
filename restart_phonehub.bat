@echo off
chcp 65001 >nul
cd /d "%~dp0"

echo [1/2] Stopping running PhoneHub (python main.py)...
powershell -NoProfile -Command "Get-CimInstance Win32_Process -Filter \"Name='python.exe'\" | Where-Object { $_.CommandLine -like '*main.py*' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force; Write-Host ('  killed PID ' + $_.ProcessId) }"
timeout /t 2 >nul

echo [2/2] Starting PhoneHub...
set "PY=F:\Program Files\python38\python.exe"
if not exist "%PY%" set "PY=%~dp0desktop\python\python.exe"
start "PhoneHub" "%PY%" desktop\main.py

echo Done. Check the tray icon in the bottom-right corner.
timeout /t 3 >nul
