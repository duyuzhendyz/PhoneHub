"""冒烟测试：验证录制链路 + 实时画面

流程：
  [1] 以 ~12fps 推 6 秒
  [2] 静止 2 秒（模拟画面不动）
  [3] 成串快发 10 帧（burst，检验中间帧会不会被丢）
  [4] 实时流测试：一边推帧一边读 /stream
  [5] POST /stop 收尾

检查项：
  · 没有死锁
  · 输出帧率固定 60fps
  · 静止那 2 秒被铺满（写入帧数 ≈ 时长 × 60，远多于收到的帧数）
  · 视频时长 == 真实录制时长（不等就会快放/慢放）
  · 解码回看，发出去的不同画面都还在（成串发来的中间帧没被丢）
  · /frame.jpg、/stream、/status.live 实时画面接口可用
  · 文件名正确、能下载

默认连 5424（避免打扰正在跑的 5423 实例），可用 PHONEHUB_MIRROR_PORT 覆盖。
"""

import io
import os
import sys
import threading
import time

import requests
from PIL import Image

PORT = os.environ.get("PHONEHUB_MIRROR_PORT", "5424")
BASE = f"http://127.0.0.1:{PORT}"
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "output")
EXPECT_FPS = 60
TARGET_FPS = 12

T0 = time.time()
SEQ = [0]
IDX = [0]          # 全局递增的帧序号 —— 必须连续！
                   # 之前用 i=10000+k 发第 4 步，而颜色函数 (i*47)%256 周期是 256，
                   # 10000 mod 256 == 16，颜色正好撞回第 1 步的 i=16..45，
                   # "唯一画面数"因此少算，白白误报了一次"丢帧"。


def make_frame(i):
    # 颜色按下标大幅跳变，且 0..255 内不重复（三个系数都是奇数、周期 256）
    img = Image.new("RGB", (400, 800), ((i * 47) % 256, (i * 97) % 256, (i * 61) % 256))
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=50)
    return buf.getvalue()


def post():
    """模拟手机：带上 X-Capture-Ts / X-Seq 头（真实手机端就是这么发的）"""
    SEQ[0] += 1
    idx = IDX[0]
    IDX[0] += 1
    ts_ms = int((time.time() - T0) * 1000)
    r = requests.post(
        BASE + "/upload",
        data=make_frame(idx),
        headers={
            "Content-Type": "image/jpeg",
            "Connection": "keep-alive",
            "X-Capture-Ts": str(ts_ms),
            "X-Seq": str(SEQ[0]),
        },
        timeout=5,
    )
    if r.status_code != 200:
        print(f"  帧 {idx} 返回 {r.status_code}: {r.text[:100]}")
        return False
    return True


def read_stream(seconds):
    """读 MJPEG 流，返回 (分片数, Content-Type)"""
    n_parts = 0
    ctype = ""
    raw = b""
    with requests.get(BASE + "/stream", stream=True, timeout=(5, 5)) as s:
        ctype = s.headers.get("Content-Type", "")
        deadline = time.time() + seconds
        for chunk in s.iter_content(8192):
            raw += chunk
            n_parts = raw.count(b"--frame\r\n")
            if time.time() > deadline:
                break
    return n_parts, ctype


def count_unique_frames(path):
    """解码 mp4，返回 (唯一画面数, 读出的总帧数)。缩到 8x8 灰度后比对。"""
    import cv2
    cap = cv2.VideoCapture(path)
    seen = set()
    total = 0
    while True:
        ok, frame = cap.read()
        if not ok:
            break
        total += 1
        small = cv2.resize(frame, (8, 8), interpolation=cv2.INTER_AREA)
        seen.add(small.tobytes())
    cap.release()
    return len(seen), total


def main():
    try:
        requests.get(BASE + "/status", timeout=3)
    except Exception as e:
        print(f"连不上 {BASE}: {e}")
        return 1

    before = set(os.listdir(OUT))
    interval = 1.0 / TARGET_FPS
    fails = []

    print(f"[1] 以 {TARGET_FPS}fps 推 6 秒...")
    ok = 0
    end = time.time() + 6
    while time.time() < end:
        if post():
            ok += 1
        time.sleep(interval)
    print(f"    推了 {ok} 帧")

    print("[2] 静止 2 秒不推帧（模拟画面不动）...")
    time.sleep(2)

    print("[3] 成串快发 10 帧（burst，检验中间帧会不会被丢）...")
    burst = 0
    for _ in range(10):
        if post():
            ok += 1
            burst += 1
    print(f"    快发 {burst} 帧（无间隔）")

    print("[4] 实时流测试（一边推帧一边读 /stream）...")
    def push_briefly():
        for _ in range(30):
            post()
            time.sleep(0.03)
    tp = threading.Thread(target=push_briefly, daemon=True)
    tp.start()
    try:
        n_parts, ctype = read_stream(2.0)
        print(f"    /stream → {ctype.split(';')[0]}, 2 秒内 {n_parts} 个画面分片")
        if "multipart/x-mixed-replace" not in ctype:
            fails.append("实时流 Content-Type 不对")
        if n_parts < 5:
            fails.append(f"实时流推帧太少（{n_parts} 片/2s）")
    except Exception as e:
        fails.append(f"实时流读取失败: {e}")
    tp.join(timeout=3)

    st = requests.get(BASE + "/status", timeout=5).json()
    print(f"    停止前: 收到{st['received']} 写入{st['written']} "
          f"输出fps={st['out_fps']} 实测fps={st['measured_fps']} 时长{st['elapsed']}s")
    received = st["received"]
    out_fps = st["out_fps"]

    print("[5] POST /stop ...")
    print(f"    {requests.post(BASE + '/stop', timeout=5).json()}")

    time.sleep(1)
    st = requests.get(BASE + "/status", timeout=5).json()
    after = set(os.listdir(OUT)) - before
    if not after:
        print("失败：output 目录没有新文件")
        return 1

    name = sorted(after)[0]
    path = os.path.join(OUT, name)
    size = os.path.getsize(path)
    rec = st["last_files"][0] if st["last_files"] else None
    print(f"    产出: {name}  {size} bytes")
    print(f"    记录: {rec}")
    if rec is None:
        return 1

    if rec["filename"] != name:
        fails.append(f"文件名不符: {rec['filename']} != {name}")
    if size < 1000:
        fails.append(f"mp4 太小({size}B)，可能没写进帧")

    dur = rec["duration"]
    written = rec["frames"]
    if dur < 8:
        fails.append(f"时长只有 {dur}s，应约 9s")

    if out_fps != EXPECT_FPS:
        fails.append(f"输出帧率不是 {EXPECT_FPS}: {out_fps}")

    print(f"    收到 {received} 帧 → 写入 {written} 帧"
          f"（多出的 {written - received} 帧为静止期补帧）")
    if written <= received:
        fails.append("静止段没有补帧，时间轴仍有空洞")

    expected = dur * EXPECT_FPS
    ratio = written / expected if expected else 0
    print(f"    填充率 {ratio:.0%}（写入 {written} / 期望约 {expected:.0f} = 时长×{EXPECT_FPS}）")
    if ratio < 0.85:
        fails.append(f"时间轴填充不足（{ratio:.0%}）")

    # 关键回归点：视频时长必须等于真实录制时长，否则播放会快放/慢放
    video_dur = written / EXPECT_FPS
    diff = abs(video_dur - dur)
    print(f"    视频时长 {video_dur:.2f}s vs 真实录制 {dur:.2f}s，偏差 {diff:.2f}s")
    if diff > 0.4:
        fails.append(f"视频时长与真实时长偏差过大（{diff:.2f}s）→ 会表现为快放/慢放")

    r = requests.get(BASE + "/output/" + name, timeout=5)
    print(f"    下载路由 → HTTP {r.status_code}, {len(r.content)} bytes")
    if r.status_code != 200:
        fails.append("下载路由不可用")

    # 解码回看：发出去的每一帧是否都真的进了视频
    uniq, total_read = count_unique_frames(path)
    print(f"    解码回看：读出 {total_read} 帧，唯一画面 {uniq} 个 / 发送过 {received} 个不同画面")
    if uniq < received * 0.95:
        fails.append(f"有丢帧：只保留了 {uniq}/{received} 个不同画面")

    # 实时画面：单帧接口 + 状态字段
    r = requests.get(BASE + "/frame.jpg", timeout=5)
    is_jpeg = r.content[:3] == b"\xff\xd8\xff"
    print(f"    /frame.jpg → HTTP {r.status_code}, {len(r.content)} bytes, 合法JPEG: {is_jpeg}")
    if r.status_code != 200 or not is_jpeg:
        fails.append("实时画面单帧接口不可用")

    live = st.get("live") or {}
    print(f"    /status.live = {live}")
    if not live.get("w"):
        fails.append("/status 里没有实时画面信息")

    if fails:
        print("\n失败：")
        for f in fails:
            print("  -", f)
        return 1

    print(f"\n全部通过：无死锁 / 录到 /stop 才结束 / 固定 {EXPECT_FPS}fps / "
          f"静止段已铺满 / 时长一致 / 无丢帧 / 实时画面可用")
    return 0


if __name__ == "__main__":
    sys.exit(main())
