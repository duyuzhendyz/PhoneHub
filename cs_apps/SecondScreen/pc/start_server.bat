@echo off
rem PhoneHub 副屏测试 · 电脑端启动脚本（双击即可）
cd /d "%~dp0"
echo ============================================
echo  PhoneHub 副屏测试 · 电脑端服务
echo  手机打开 App 填入本机 IP + 端口 5433
echo  本机自测: http://localhost:5433/
echo ============================================
python server.py
pause
