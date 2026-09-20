"""冒烟测试：验证"录到点停止"+"固定 60fps 输出"+"不丢帧"+"时长一致"

流程：以 ~12fps 推 6 秒 → 静止 2 秒（模拟画面不动）→ 成串快发 10 帧 → POST /stop

检查项：
  · 没有死锁
  · 输出帧率固定 60fps
  · 静止那 2 秒被铺满（写入帧数 ≈ 时长 × 60，远多于收到的帧数）
  · 视频时长 == 真实录制时长（不等就会快放/慢放）
  · 解码回看，发出去的不同画面都还在（成串发来的中间帧没被丢）
  · 文件名正确、能下载

默认连 5424（避免打扰正在跑的 5423 实例），可用 PHONEHUB_MIRROR_PORT 覆盖。
"""

import io
import os
import sys
import time

import requests
from PIL import Image

PORT = os.environ.get("PHONEHUB_MIRROR_PORT", "5424")
BASE = f"http://127.0.0.1:{PORT}"
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "output")
EXPECT_FPS = 60
TARGET_FPS = 12


def make_frame(i):
    img = Image.new("RGB", (400, 800), (i * 7 % 255, 60, 180))
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=50)
    return buf.getvalue()


T0 = time.time()
SEQ = [0]


def post(i):
    """模拟手机：带上 X-Capture-Ts / X-Seq 头（真实手机端就是这么发的）"""
    SEQ[0] += 1
    ts_ms = int((time.time() - T0) * 1000)
    r = requests.post(
        BASE + "/upload",
        data=make_frame(i),
        headers={
            "Content-Type": "image/jpeg",
            "Connection": "keep-alive",
            "X-Capture-Ts": str(ts_ms),
            "X-Seq": str(SEQ[0]),
        },
        timeout=5,
    )
    if r.status_code != 200:
        print(f"  帧 {i} 返回 {r.status_code}: {r.text[:100]}")
        return False
    return True


def main():
    try:
        requests.get(BASE + "/status", timeout=3)
    except Exception as e:
        print(f"连不上 {BASE}: {e}")
        return 1

    before = set(os.listdir(OUT))
    interval = 1.0 / TARGET_FPS

    print(f"[1] 以 {TARGET_FPS}fps 推 6 秒...")
    ok = 0
    i = 0
    end = time.time() + 6
    while time.time() < end:
        if post(i):
            ok += 1
        i += 1
        time.sleep(interval)
    print(f"    推了 {ok} 帧")

    print("[2] 静止 2 秒不推帧（模拟画面不动）...")
    time.sleep(2)

    print("[3] 成串快发 10 帧（burst，检验中间帧会不会被丢）...")
    burst_ids = []
    for _ in range(10):
        if post(i):
            ok += 1
            burst_ids.append(i)
        i += 1
    burst = len(burst_ids)
    print(f"    快发 {burst} 帧（无间隔）")
    time.sleep(1)

    st = requests.get(BASE + "/status", timeout=5).json()
    print(f"    停止前: 收到{st['received']} 写入{st['written']} "
          f"输出fps={st['out_fps']} 实测fps={st['measured_fps']} 时长{st['elapsed']}s")
    received = st["received"]
    out_fps = st["out_fps"]

    print("[4] POST /stop ...")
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

    fails = []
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

    # 关键回归点：视频时长必须等于真实录制时长，否则播放会快放/慢放。
    # 之前节拍器"落后就对齐当前时刻"会静默丢帧，导致视频比真实时间短。
    video_dur = written / EXPECT_FPS
    diff = abs(video_dur - dur)
    print(f"    视频时长 {video_dur:.2f}s vs 真实录制 {dur:.2f}s，偏差 {diff:.2f}s")
    if diff > 0.4:
        fails.append(f"视频时长与真实时长偏差过大（{diff:.2f}s）→ 会表现为快放/慢放")

    r = requests.get(BASE + "/output/" + name, timeout=5)
    print(f"    下载路由 → HTTP {r.status_code}, {len(r.content)} bytes")
    if r.status_code != 200:
        fails.append("下载路由不可用")

    # 解码回来看：发出去的每一帧是否都真的进了视频。
    # 合成帧颜色按下标变化，所以"唯一帧数"≈"实际用上的不同画面数"。
    # 早期版本只保留"最新一帧"，成串发来的中间帧会被整串丢掉，这里就会暴露。
    uniq = count_unique_frames(path)
    print(f"    解码回看：唯一画面 {uniq} 个 / 发送过 {received} 个不同画面")
    if uniq < received * 0.9:
        fails.append(f"有丢帧：只保留了 {uniq}/{received} 个不同画面")

    if fails:
        print("\n失败：")
        for f in fails:
            print("  -", f)
        return 1

    print(f"\n全部通过：无死锁 / 录到 /stop 才结束 / 固定 {EXPECT_FPS}fps / "
          f"静止段已铺满 / 时长一致 / 无丢帧")
    return 0


def count_unique_frames(path):
    """解码 mp4，统计有多少个不同的画面（缩到 8x8 灰度后比对）"""
    import cv2
    cap = cv2.VideoCapture(path)
    seen = set()
    while True:
        ok, frame = cap.read()
        if not ok:
            break
        small = cv2.resize(frame, (8, 8), interpolation=cv2.INTER_AREA)
        seen.add(small.tobytes())
    cap.release()
    return len(seen)


if __name__ == "__main__":
    sys.exit(main())
