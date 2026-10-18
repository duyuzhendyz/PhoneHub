# -*- coding: utf-8 -*-
"""
真副屏 · 本地延迟探针
====================
直连 http://localhost:5433/stream，测量「服务端 -> 本机」逐帧到达间隔与帧大小。
作用：把"手机上看 0.5s 延迟"一刀切成两段 ——

  · 若本机逐帧间隔就已 ~0.5s  → 延迟在【服务端 / ffmpeg 抓屏编码】（与手机无关）
  · 若本机很快（~16~33ms）    → 延迟在【Wi-Fi 传输 或 手机解码/显示】

注意：本机探测不含 Wi-Fi 和手机，所以"本机快"就基本锁定 Wi-Fi/手机侧。

用法（在电脑上、server.py 正在抓屏时运行）：
  python _probe_latency.py
  python _probe_latency.py http://localhost:5433/stream
"""
import sys
import time
import statistics
from urllib.request import urlopen

URL = sys.argv[1] if len(sys.argv) > 1 else "http://localhost:5433/stream"
SOI, EOI = b"\xff\xd8\xff", b"\xff\xd9"
N_FRAMES = 300  # 收够这么多帧就停


def main():
    print("连接:", URL)
    resp = urlopen(URL, timeout=15)
    buf = bytearray()
    dts, sizes = [], []
    last = None
    start = time.time()
    count = 0
    try:
        while True:
            chunk = resp.read(65536)
            if not chunk:
                break
            buf += chunk
            while True:
                i = buf.find(SOI)
                if i < 0:
                    del buf[:-3]
                    break
                j = buf.find(EOI, i + 3)
                if j < 0:
                    if i > 0:
                        del buf[:i]
                    break
                frame = bytes(buf[i:j + 2])
                del buf[:j + 2]
                now = time.time()
                if last is not None:
                    dts.append(now - last)
                last = now
                sizes.append(len(frame))
                count += 1
                if count >= N_FRAMES:
                    raise StopIteration
    except StopIteration:
        pass
    except Exception as e:
        print("探测结束:", e)
    end = time.time()

    if not dts:
        print("没收到任何完整帧（确认 server.py 正在运行且已有人在观看，或设 PHONEHUB_VD_ALWAYS=1）")
        return

    ds = sorted(dts)

    def pct(p):
        return ds[min(len(ds) - 1, int(p * len(ds)))]

    print("=== 结果 ===")
    print("完整帧数 : %d    总时长 : %.1fs" % (len(dts), end - start))
    print("平均间隔 : %.1f ms" % (statistics.mean(dts) * 1000))
    print("中位间隔 : %.1f ms" % (statistics.median(dts) * 1000))
    print("P95 间隔 : %.1f ms" % (pct(0.95) * 1000))
    print("最小/最大: %.1f / %.1f ms" % (min(dts) * 1000, max(dts) * 1000))
    print("平均帧大小: %.1f KB" % (statistics.mean(sizes) / 1024))
    print("等效帧率 : %.1f fps" % (len(dts) / sum(dts)))

    if statistics.median(dts) * 1000 > 200:
        print("\n>>> 本机就已 >200ms：延迟在服务端/抓屏，重点查 ffmpeg 后端(FPS/backend)与帧大小。")
    else:
        print("\n>>> 本机很快：延迟在 Wi-Fi 或手机解码/显示（重点查手机端 read/decode 阻塞与 TCP 接收缓冲）。")


if __name__ == "__main__":
    main()
