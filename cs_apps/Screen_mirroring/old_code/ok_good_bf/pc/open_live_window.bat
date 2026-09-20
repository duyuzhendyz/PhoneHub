@echo off
title PhoneHub - Live Phone Screen
echo Opening the live phone screen window ...
rem %~dp0 = 本 bat 所在目录；python 解释器属本机环境，保持绝对路径
"F:\Program Files\python38\pythonw.exe" "%~dp0live_window.py" 5423
echo Window closed.
pause >nul
