"""增量传输：真实 HTTP 端到端验证。

启动真实 mirror_server，用 HTTP 客户端模拟手机端发：
  1. 整帧 → 建立底图
  2. 瓦片包 → 验证 /frame.jpg 返回的是**合成后**的画面（变化区域已更新）
  3. 不带 X-Tiles 的整帧 → 验证老路径仍可用
  4. 无底图时发瓦片 → 验证回 409

运行：python desktop/_smoke_tile_http.py
"""
import io
import os
import sys
import threading
import time

import cv2
import numpy as np
import requests

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
os.chdir(HERE)

PORT = int(os.environ.get("PHONEHUB_MIRROR_TEST_PORT", "5497"))
TOKEN = "541881452418845"
TILE = 64
Q = 80
BASE = "http://127.0.0.1:%d" % PORT
HDR = {"Authorization": "Bearer " + TOKEN}

fails = []


def check(cond, label):
    print(("  [OK]   " if cond else "  [FAIL] ") + label)
    if not cond:
        fails.append(label)


def enc_full(bgr):
    ok, e = cv2.imencode(".jpg", bgr, [int(cv2.IMWRITE_JPEG_QUALITY), Q])
    return e.tobytes()


def diff_tiles(cur, prev, tile=TILE):
    h, w = cur.shape[:2]
    out = []
    for ty in range(0, h, tile):
        for tx in range(0, w, tile):
            a = cur[ty:ty + tile, tx:tx + tile].astype(np.int16)
            b = prev[ty:ty + tile, tx:tx + tile].astype(np.int16)
            d = np.abs(a - b).sum(axis=2)
            if (d >= 120).any() or (d >= 24).sum() >= 12:
                out.append((tx, ty))
    return out


def enc_tiles(bgr, dirty, tile=TILE):
    h, w = bgr.shape[:2]
    body = bytearray()
    metas = []
    for (x, y) in dirty:
        sub = bgr[y:min(y + tile, h), x:min(x + tile, w)]
        ok, e = cv2.imencode(".jpg", sub, [int(cv2.IMWRITE_JPEG_QUALITY), Q])
        body += e.tobytes()
        metas.append((x, y, len(e.tobytes())))
    head = "%d,%d,%d,%d" % (w, h, tile, tile)
    for (x, y, ln) in metas:
        head += ";%d,%d,%d" % (x, y, ln)
    return bytes(body), head


def post_frame(body, tiles_head=None, ts=0):
    h = dict(HDR)
    h["Content-Type"] = "image/jpeg"
    h["X-Capture-Ts"] = str(ts)
    h["X-Seq"] = str(ts)
    if tiles_head:
        h["X-Tiles"] = tiles_head
    r = requests.post(BASE + "/upload", data=body, headers=h, timeout=10)
    return r


def main():
    os.environ["PHONEHUB_MIRROR_PORT"] = str(PORT)
    import mirror_server as ms

    t = threading.Thread(target=ms.start_server_thread, daemon=True)
    t.start()
    time.sleep(2.5)

    # 等端口就绪
    for _ in range(30):
        try:
            requests.get(BASE + "/status", headers=HDR, timeout=2)
            break
        except Exception:
            time.sleep(0.4)

    W, H = 320, 256
    f1 = np.full((H, W, 3), 45, np.uint8)
    f1[:, W // 2:] = 95
    f1[10:70, 10:70] = (210, 70, 70)

    print("1) 整帧建立底图")
    r = post_frame(enc_full(f1), ts=0)
    check(r.status_code == 200, "整帧上传返回 200（实际 %d）" % r.status_code)
    time.sleep(0.6)

    print("\n2) 瓦片包：/frame.jpg 应显示合成后的画面")
    # 等 /frame.jpg 可用
    r0 = requests.get(BASE + "/frame.jpg", headers=HDR, timeout=5)
    check(r0.status_code == 200 and len(r0.content) > 100, "整帧后 /frame.jpg 有内容")

    f2 = f1.copy()
    f2[150:200, 40:110] = (40, 230, 40)   # 明显的绿色块
    dirty = diff_tiles(f2, f1)
    body, head = enc_tiles(f2, dirty)
    print("     变化瓦片 %d 个，增量包 %.1f KB" % (len(dirty), len(body) / 1024))
    r2 = post_frame(body, head, ts=40)
    check(r2.status_code == 200, "瓦片包上传返回 200（实际 %d）" % r2.status_code)
    time.sleep(0.6)

    r3 = requests.get(BASE + "/frame.jpg", headers=HDR, timeout=5)
    check(r3.status_code == 200, "/frame.jpg 可取")
    got = cv2.imdecode(np.frombuffer(r3.content, np.uint8), cv2.IMREAD_COLOR)
    check(got is not None, "返回的是合法 JPEG")
    if got is not None:
        check(got.shape[:2] == (H, W), "尺寸保持 %dx%d（实际 %s）" % (W, H, got.shape[:2]))
        # 变化区域在电脑端画面里必须变绿
        patch = got[150:200, 40:110].astype(np.int16)
        is_green = patch[:, :, 1].mean() > patch[:, :, 0].mean() + 40
        check(is_green, "变化区域已在电脑端生效（绿色块可见）")
        # 未变化区域应保持
        keep = got[200:240, 200:300].astype(np.int16)
        check(abs(float(keep[:, :, 0].mean()) - 95) < 30, "未变化区域保持原样")

    print("\n3) 老客户端整帧路径")
    f3 = f1.copy()
    f3[0:40, 0:W] = (250, 250, 250)
    r4 = post_frame(enc_full(f3), ts=80)
    check(r4.status_code == 200, "整帧（无 X-Tiles）仍返回 200")
    time.sleep(0.5)

    print("\n4) 无底图时发瓦片 → 409")
    ms._set_base_frame(None)
    f4 = f3.copy()
    f4[100:140, 100:140] = (0, 0, 255)
    d4 = diff_tiles(f4, f3)
    b4, h4 = enc_tiles(f4, d4)
    r5 = post_frame(b4, h4, ts=120)
    check(r5.status_code == 409, "返回 409 要求整帧（实际 %d）" % r5.status_code)

    print("\n" + "=" * 52)
    if fails:
        print("失败 %d 项：" % len(fails))
        for f in fails:
            print("  - " + f)
        return 1
    print("全部通过")
    return 0


if __name__ == "__main__":
    sys.exit(main())
