@echo off
title PhoneHub Mirror Server - Port 5423
rem %~dp0 = 本 bat 所在目录（相对定位，工程挪到哪都能用）
cd /d "%~dp0"
echo =========================================
echo   PhoneHub Screen Mirror - PC Server
echo   Port 5423  ^|  Record until /stop
echo   Output: fixed 60 fps
echo =========================================
echo.
"F:\Program Files\python38\python.exe" server.py
echo.
echo [Server exited] Press any key to close.
pause >nul
