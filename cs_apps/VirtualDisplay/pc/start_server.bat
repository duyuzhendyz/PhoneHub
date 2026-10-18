@echo off
cd /d "%~dp0"
rem kill any old server still holding port 5433 (so we never run a stale build)
for /f "tokens=5" %%a in ('netstat -aon ^| findstr ":5433" ^| findstr LISTENING') do taskkill /f /pid %%a >nul 2>&1
rem PhoneHub VirtualDisplay - PC server launcher (double-click to run)
rem Tuned low-latency defaults (override via env vars if needed):
set PHONEHUB_VD_WIDTH=960
set PHONEHUB_VD_QSCALE=10
set PHONEHUB_VD_FPS=60
rem --- Capture backend: auto(推荐,优先 DXGI Desktop Duplication) / ddagrab / gdigrab / mss ---
set PHONEHUB_VD_BACKEND=auto
rem --- 若主屏与虚拟屏同分辨率、自动探测拿不准，取消下一行注释并填 _probe_ddagrab.py 看到的序号 ---
rem set PHONEHUB_VD_OUTPUT_IDX=0
rem --- Ultra-low-latency preset: uncomment these two lines for ~0.45MB/s ---
rem set PHONEHUB_VD_WIDTH=720
rem set PHONEHUB_VD_QSCALE=12

echo ============================================================
echo  PhoneHub VirtualDisplay server  (port 5433)
echo  PC test :  http://localhost:5433/
echo  Phone   :  App -> PC IP + port 5433
echo  Display :  Settings -> extend the Virtual Display Driver
echo ============================================================
python server.py
pause
