@echo off
REM PhoneHub desktop launcher -- entry point is main.pyw (no console window).
REM NOTE: keep this file ASCII-only. cmd.exe parses .bat in the OEM codepage,
REM so a UTF-8 file with Chinese text gets garbled and the lines break apart.
chcp 65001 >nul
setlocal
cd /d "%~dp0"

set "PY=F:\Program Files\python38\python.exe"
if not exist "%PY%" set "PY=%~dp0desktop\python\python.exe"

if not exist "%PY%" (
    echo [ERROR] Python interpreter not found:
    echo         F:\Program Files\python38\python.exe
    echo         %~dp0desktop\python\python.exe
    pause
    exit /b 1
)

REM Prefer pythonw.exe so no console window is shown.
set "PYW=%PY:python.exe=pythonw.exe%"
if not exist "%PYW%" set "PYW=%PY%"

REM Stop any running PhoneHub desktop instance (leave other Python programs alone).
powershell -NoProfile -Command "Get-CimInstance Win32_Process -Filter \"Name='python.exe' OR Name='pythonw.exe'\" | Where-Object { $_.CommandLine -like '*PhoneHub*main.py*' -or ($_.CommandLine -like '*main.py*' -and $_.CommandLine -notlike '*file_server*') } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }" >nul 2>&1

echo Starting PhoneHub desktop (no console window)...
powershell -NoProfile -Command "Start-Process -FilePath '%PYW%' -ArgumentList 'main.pyw' -WorkingDirectory '%~dp0desktop' -WindowStyle Hidden"

echo Started. Look for the tray icon in about 8 seconds.
echo Log file: %USERPROFILE%\PhoneHub\PhoneHub.log  (7 days, 100MB cap)
endlocal
