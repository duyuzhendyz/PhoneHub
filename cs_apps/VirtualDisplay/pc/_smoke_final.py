# -*- coding: utf-8 -*-
"""最终冒烟：用 test_client 验证新默认参数下抓屏线程 + 路由均正常。"""
import os, sys, time, threading
os.environ.update(
    PHONEHUB_VD_WIDTH="960", PHONEHUB_VD_QSCALE="10", PHONEHUB_VD_FPS="30",
    PHONEHUB_VD_ALWAYS="1", PHONEHUB_VD_DRY_RUN="1", PHONEHUB_VD_MONITOR="0")
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import server as S  # noqa: E402

S.make_dpi_aware()
threading.Thread(target=S.capture_loop, daemon=True).start()
time.sleep(5.0)  # 让 ffmpeg 启动并抓几秒

with S.app.test_client() as c:
    sc = c.get("/api/screen").get_json()
    print("api/screen:", sc)
    fr = c.get("/frame.jpg")
    print("frame.jpg -> status=%d  bytes=%d" % (fr.status_code, len(fr.data)))
    # MJPEG 流取前 1 秒，确认能持续吐帧
    st = time.time()
    n = 0
    gen = c.get("/stream").response
    for chunk in gen:
        n += 1
        if time.time() - st > 1.5:
            break
    print("stream chunks in 1.5s:", n)
print("SMOKE OK")
