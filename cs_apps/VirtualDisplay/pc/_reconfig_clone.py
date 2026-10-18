# -*- coding: utf-8 -*-
"""把虚拟屏收成 count=1 并重新设为复制(clone)模式，复测帧率。"""
import os, sys, time, subprocess
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import server as S  # noqa: E402

SOI, EOI = b"\xff\xd8\xff", b"\xff\xd9"


def run(cmd, timeout=60):
    print(">>", " ".join(cmd))
    try:
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
        print("   rc=%s | out=%s | err=%s"
              % (r.returncode, r.stdout.strip()[:160], r.stderr.strip()[:160]))
    except Exception as e:
        print("   EXC", e)


def topology(mons):
    rects = [(m["left"], m["top"], m["width"], m["height"]) for m in mons]
    def ov(a, b):
        return not (a[0]+a[2] <= b[0] or b[0]+b[2] <= a[0]
                    or a[1]+a[3] <= b[1] or b[1]+b[3] <= a[1])
    cloned = any(rects[i] == rects[j] for i in range(len(rects)) for j in range(len(rects)) if i != j and ov(rects[i], rects[j]))
    if len(mons) >= 2 and cloned:
        return "CLONE(复制)"
    if len(mons) >= 2:
        return "EXTEND(扩展)"
    return "单屏"


def measure_fps(width, q, dur=4.0):
    S.MAX_WIDTH, S.QSCALE, S.FPS = width, q, 30
    mon = S.current_monitor()
    exe = S._find_ffmpeg()
    if not mon or not exe:
        print("   measure 跳过: mon=%s exe=%s" % (mon, exe)); return
    args = S._ffmpeg_args(exe, mon)
    proc = subprocess.Popen(args, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=0)
    buf = bytearray(); frames = 0; total = 0; t0 = time.time()
    while time.time() - t0 < dur:
        ch = proc.stdout.read(65536)
        if not ch:
            break
        buf += ch
        while True:
            i = buf.find(SOI)
            if i < 0:
                del buf[:-3]; break
            j = buf.find(EOI, i+3)
            if j < 0:
                if i > 0:
                    del buf[:i]
                break
            data = bytes(buf[i:j+2]); del buf[:j+2]
            frames += 1; total += len(data)
    proc.kill()
    try:
        proc.wait(timeout=2)
    except Exception:
        pass
    el = time.time() - t0
    print("   抓帧: %dx%d 目标W=%d Q=%d -> %.1f fps, 帧均 %.1f KB, 码率 %.2f MB/s"
          % (mon["width"], mon["height"], width, q, frames/el if el else 0,
             (total/frames/1024.0) if frames else 0, (total/el/1024/1024.0) if el else 0))


print("=== 1) 写 count=1 ===")
S.write_vdd_settings(1, 1366, 768, 60, extra=[(1920, 1080, 60), (1280, 720, 60), (1024, 600, 60)])
time.sleep(1)

print("=== 2) 重启 VDD 设备节点 ===")
inst = S.find_vdd_instance()
print("   VDD instance:", inst)
if inst:
    run(["pnputil", "/restart-device", inst], timeout=60)
time.sleep(4)

print("=== 3) DisplaySwitch /clone ===")
run(["DisplaySwitch.exe", "/clone"], timeout=30)
time.sleep(4)

print("=== 4) 当前拓扑 ===")
mons = S.list_monitors(force=True)
for m in mons:
    print("  #%d %-28s %dx%d @(%d,%d) primary=%s virtual=%s"
          % (m["index"], m["name"] or "?", m["width"], m["height"], m["left"], m["top"],
             m["primary"], m["virtual"]))
print("   拓扑判定:", topology(mons))

print("=== 5) 复测帧率(960/Q10) ===")
measure_fps(960, 10)

print("=== 完成 ===")
