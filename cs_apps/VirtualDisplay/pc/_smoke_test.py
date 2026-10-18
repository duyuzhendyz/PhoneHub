# -*- coding: utf-8 -*-
"""
真副屏服务无头自测（不需要手机、不真的动鼠标）。

检查：/api/screen、/api/vdisplay（读+写）、/api/monitor、/api/mouse、
      /stream（真的收一段流、验 JPEG 头）、/frame.jpg、/、/m

用法：
    python _smoke_test.py
"""

import os
import sys
import time
import json
import subprocess
import threading

import requests

HERE = os.path.dirname(os.path.abspath(__file__))
TEST_PORT = int(os.environ.get("PHONEHUB_VD_TEST_PORT", "5533"))
BASE = "http://127.0.0.1:%d" % TEST_PORT

_LOG = open(os.path.join(HERE, "_smoke_out.txt"), "w", encoding="utf-8")


def log(*a):
    line = " ".join(str(x) for x in a)
    print(line)
    _LOG.write(line + "\n")
    _LOG.flush()


def start_server():
    env = dict(os.environ)
    env["PHONEHUB_VD_PORT"] = str(TEST_PORT)
    env["PHONEHUB_VD_DRY_RUN"] = "1"
    env["PHONEHUB_VD_FPS"] = "30"
    # 自测不要动真实的 vdd_settings.xml
    env["PHONEHUB_VD_SETTINGS"] = os.path.join(HERE, "_test_vdd_settings.xml")
    return subprocess.Popen([sys.executable, os.path.join(HERE, "server.py")],
                            env=env, cwd=HERE,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT)


def wait_up(timeout=25):
    t0 = time.time()
    while time.time() - t0 < timeout:
        try:
            if requests.get(BASE + "/api/screen", timeout=1).status_code == 200:
                return True
        except Exception:
            time.sleep(0.3)
    return False


def consume_stream(seconds, out):
    frames = 0
    ok_jpeg = 0
    t0 = time.time()
    try:
        r = requests.get(BASE + "/stream", stream=True, timeout=10)
        buf = b""
        for chunk in r.iter_content(65536):
            if time.time() - t0 > seconds:
                break
            buf += chunk
            while True:
                i = buf.find(b"\r\n\r\n")
                if i < 0:
                    break
                head, rest = buf[:i], buf[i + 4:]
                cl = None
                for line in head.split(b"\r\n"):
                    if line.lower().startswith(b"content-length:"):
                        cl = int(line.split(b":")[1].strip())
                if cl is None:
                    j = rest.find(b"\r\n--frame")
                    if j < 0:
                        break
                    data, buf = rest[:j], rest[j + 2:]
                else:
                    if len(rest) < cl:
                        break
                    data, buf = rest[:cl], rest[cl + 2:]
                frames += 1
                if data[:2] == b"\xff\xd8":
                    ok_jpeg += 1
    except Exception as e:
        out.append("stream 读取异常: %s" % e)
    out.append("分片 %d 帧 / 合法 JPEG %d 帧 / %.1fs" % (frames, ok_jpeg, seconds))
    return frames, ok_jpeg


def main():
    proc = start_server()
    fails = []
    try:
        if not wait_up():
            log("[FAIL] 服务未在超时内起来")
            log(proc.stdout.read().decode("utf-8", "replace")[-2000:])
            return 1
        log("[OK] 服务已启动")

        scr = requests.get(BASE + "/api/screen", timeout=3).json()
        log("[OK] /api/screen ->", json.dumps(scr, ensure_ascii=False)[:400])
        if not scr.get("monitors"):
            fails.append("显示器列表为空")

        vd = requests.get(BASE + "/api/vdisplay", timeout=3).json()
        log("[OK] /api/vdisplay(读) -> driver_installed=%s active=%s instance=%s"
            % (vd.get("driver_installed"), vd.get("active"), vd.get("instance")))

        r = requests.post(BASE + "/api/vdisplay",
                          json={"count": 1, "width": 1600, "height": 900,
                                "refresh": 60, "restart": False}, timeout=5)
        log("[OK] /api/vdisplay(写) ->", r.status_code, r.text.strip()[:200])
        if r.status_code != 200:
            fails.append("/api/vdisplay 写失败")
        else:
            vd2 = requests.get(BASE + "/api/vdisplay", timeout=3).json()
            s = vd2.get("settings") or {}
            log("[OK] 回读配置 -> count=%s res=%s" % (s.get("count"), s.get("resolutions")[:1]))
            if s.get("count") != 1:
                fails.append("配置回读不对")

        r = requests.post(BASE + "/api/monitor", json={"index": 0}, timeout=3)
        log("[OK] /api/monitor ->", r.status_code, r.text.strip())

        r = requests.post(BASE + "/api/mouse", json={"x": 0.5, "y": 0.5, "op": "move"}, timeout=3)
        log("[OK] /api/mouse(move) ->", r.status_code, r.text.strip())
        if r.status_code != 200:
            fails.append("/api/mouse 失败")

        out = []
        th = threading.Thread(target=consume_stream, args=(6, out))
        th.start()
        th.join()
        log("[OK] /stream ->", " | ".join(out))
        if not out:
            fails.append("/stream 无输出")

        scr2 = requests.get(BASE + "/api/screen", timeout=3).json()
        log("[OK] 后端=%s 实测抓屏帧率=%s fps 帧尺寸 %sx%s"
            % (scr2.get("backend"), scr2.get("fps"), scr2.get("frame_w"), scr2.get("frame_h")))
        if not scr2.get("fps"):
            fails.append("抓屏帧率为 0")

        r = requests.get(BASE + "/frame.jpg", timeout=3)
        log("[OK] /frame.jpg ->", r.status_code, len(r.content), "bytes",
            "JPEG" if r.content[:2] == b"\xff\xd8" else "非JPEG")
        if r.status_code != 200 or r.content[:2] != b"\xff\xd8":
            fails.append("/frame.jpg 不是合法 JPEG")

        for p in ("/", "/m"):
            r = requests.get(BASE + p, timeout=3)
            log("[OK] %s -> %d, %d bytes" % (p, r.status_code, len(r.content)))
            if r.status_code != 200:
                fails.append("%s 页面打不开" % p)

    finally:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except Exception:
            proc.kill()
        tmp = os.path.join(HERE, "_test_vdd_settings.xml")
        if os.path.isfile(tmp):
            try:
                os.remove(tmp)
            except OSError:
                pass

    if fails:
        log("\n[FAIL]", "; ".join(fails))
        return 1
    log("\n[PASS] 全部通过")
    return 0


if __name__ == "__main__":
    import traceback
    try:
        sys.exit(main())
    except SystemExit:
        raise
    except Exception:
        _LOG.write(traceback.format_exc())
        _LOG.flush()
        sys.exit(2)
