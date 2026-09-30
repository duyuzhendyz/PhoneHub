@echo off
title PhoneHub Mirror Server - Port 5423
cd /d "C:\PhoneHub\cs_apps\Screen_mirroring\pc"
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
