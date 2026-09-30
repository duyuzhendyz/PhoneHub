@echo off
title Open Phone Live Screen
echo Opening http://localhost:5423/live ...
start "" http://localhost:5423/live
echo.
echo If the browser shows nothing, make sure start_server.bat is running first.
timeout /t 3 >nul
