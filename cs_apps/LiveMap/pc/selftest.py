#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""电脑端自检：不接手机也能把接口全跑一遍。

用法：  python selftest.py [端口，默认 5699]
会自己拉起 map_server.py（临时库 data/livemap_test.db 通过环境变量不生效，
直接用同库；跑完可选清空）。为不污染正式数据，先把库挪到 data/livemap_selftest.db：
通过 LIVEMAP_DB 环境变量指定。
"""
import json
import os
import subprocess
import sys
import time
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 5699
BASE = f"http://127.0.0.1:{PORT}"

ok, fail = 0, 0


def check(name, cond, extra=""):
    global ok, fail
    if cond:
        ok += 1
        print(f"  [OK]   {name} {extra}")
    else:
        fail += 1
        print(f"  [FAIL] {name} {extra}")


def req(path, data=None, method=None):
    url = BASE + path
    body = None if data is None else json.dumps(data).encode("utf-8")
    r = urllib.request.Request(url, data=body, method=method or ("POST" if data is not None else "GET"))
    r.add_header("Content-Type", "application/json")
    with urllib.request.urlopen(r, timeout=10) as resp:
        return json.loads(resp.read().decode("utf-8"))


def main():
    env = dict(os.environ)
    env["LIVEMAP_DB"] = os.path.join(HERE, "data", "livemap_selftest.db")
    srv = subprocess.Popen([sys.executable, os.path.join(HERE, "map_server.py"), str(PORT)],
                           env=env, cwd=HERE,
                           stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    try:
        for _ in range(50):
            try:
                req("/api/status")
                break
            except Exception:
                time.sleep(0.2)
        else:
            print("服务没起来"); sys.exit(1)

        now = int(time.time() * 1000)
        print("\n== 1. 推送一批点（含漂移点 / 无网点 / 低精度点）==")
        pts = [
            {"id": "t1", "lat": 36.70459, "lng": 119.165365, "t": now - 9000, "speed": 1.2, "accuracy": 8, "net": 1, "mode": "move"},
            {"id": "t2", "lat": 36.70490, "lng": 119.166000, "t": now - 6000, "speed": 0.9, "accuracy": 12, "net": 1, "mode": "move"},
            # 漂移：1 秒内跳到 1000km 外 → 必须被丢弃
            {"id": "t3", "lat": 45.0, "lng": 130.0, "t": now - 5000, "speed": 0.0, "accuracy": 5, "net": 1, "mode": "move"},
            # 无网：net=0（手机离线时暂存、恢复后补传上来的点）
            {"id": "t4", "lat": 36.70520, "lng": 119.166500, "t": now - 3000, "speed": 0.1, "accuracy": 20, "net": 0, "mode": "still"},
            # 低精度：accuracy > 100 → low_acc=1
            {"id": "t5", "lat": 36.70550, "lng": 119.167000, "t": now - 1000, "speed": 0.05, "accuracy": 150, "net": 1, "mode": "still"},
        ]
        r = req("/api/push", {"device": "selftest", "points": pts})
        check("接受 4 点", r.get("accepted") == 4, str(r.get("accepted")))
        check("丢弃漂移 1 点", r.get("dropped") == 1, str(r.get("dropped")))

        print("\n== 2. 查询今天 ==")
        d = req("/api/track?range=today")
        ids = [p["id"] for p in d["points"]]
        check("返回 4 点", d["count"] == 4, str(d["count"]))
        check("漂移点不在库里", "t3" not in ids, str(ids))
        check("按时间升序", all(d["points"][i]["t"] <= d["points"][i + 1]["t"] for i in range(len(d["points"]) - 1)))
        p4 = [p for p in d["points"] if p["id"] == "t4"][0]
        check("无网点 net=0", p4["net"] == 0)
        p5 = [p for p in d["points"] if p["id"] == "t5"][0]
        check("低精度点 low=1", p5["low"] == 1)
        check("字段完整", all(k in p5 for k in ("id", "t", "recv", "lat", "lng", "speed", "accuracy", "net", "mode", "low")),
              str(sorted(p5.keys())))
        check("双时间戳（手机 t + 电脑 recv）", p5["recv"] > 0 and p5["t"] > 0)

        print("\n== 3. 删除单条 / 批量 ==")
        r = req("/api/delete", {"ids": ["t1"]})
        check("删 1 条", r.get("deleted") == 1, str(r))
        r = req("/api/delete", {"ids": ["t2", "t4"]})
        check("批量删 2 条", r.get("deleted") == 2, str(r))
        d = req("/api/track?range=today")
        check("只剩 1 条", d["count"] == 1, str([p["id"] for p in d["points"]]))

        print("\n== 4. 自定义时间段查询 ==")
        d = req(f"/api/track?start={now - 20000}&end={now}")
        check("按毫秒区间可查", d["count"] == 1, str(d["count"]))
        d = req(f"/api/track?start={now - 2000}&end={now - 1500}")
        check("区间外为 0", d["count"] == 0, str(d["count"]))

        print("\n== 5. 跨天分表 + 7 天清理 ==")
        days = req("/api/days")["days"]
        check("有数据日期列表", len(days) >= 1, str(days))
        # 手工造一张 30 天前的表，然后触发清理
        import sqlite3
        dbp = env["LIVEMAP_DB"]
        conn = sqlite3.connect(dbp)
        conn.execute('CREATE TABLE IF NOT EXISTS "pts_20200101" (id TEXT PRIMARY KEY, device_ts INTEGER, recv_ts INTEGER, lat REAL, lng REAL, speed REAL, accuracy REAL, net INTEGER, mode TEXT, low_acc INTEGER, device TEXT)')
        conn.commit(); conn.close()
        # 直接 import 模块触发（服务进程用的是自己的连接，这里只是为了验证清理逻辑本身）
        sys.path.insert(0, HERE)
        import map_server as ms
        ms.DB_PATH = dbp
        ms._local.conn = None
        dropped = ms.cleanup_old(keep_days=7)
        check("过期整表被清理", dropped >= 1, f"dropped={dropped}")
        conn = sqlite3.connect(dbp)
        left = [r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'pts_%'")]
        conn.close()
        check("20200101 表已不存在", "pts_20200101" not in left, str(left))

        print("\n== 6. 清空全部 ==")
        r = req("/api/clear", {})
        check("清空返回 ok", r.get("ok") is True, str(r))
        d = req("/api/track?range=7d")
        check("清空后查不到点", d["count"] == 0, str(d["count"]))

        print("\n== 7. 局域网开放 ==")
        st = req("/api/status")
        check("监听 0.0.0.0", st.get("host") == "0.0.0.0", str(st.get("host")))
        check("能列出局域网地址", len(st.get("hosts", [])) >= 1, str(st.get("hosts")))
        check("端口回显", st.get("port") == PORT, str(st.get("port")))
        sys.path.insert(0, HERE)
        import map_server as ms
        bad = ms.self_reachable(PORT, st.get("hosts", []))
        if bad:
            print(f"  [提示] 这些地址本机自检连不上（防火墙？）: {bad}")
        else:
            print(f"  [OK]   局域网地址自检可连通 {st.get('hosts')}")
        # 用局域网地址再取一次页面，确认绑的不是 127.0.0.1
        try:
            html2 = urllib.request.urlopen(f"http://{st['hosts'][0]}:{PORT}/", timeout=10).read().decode("utf-8")
            check("通过局域网 IP 能打开页面", "移动路线图" in html2)
        except Exception as e:
            print(f"  [提示] 通过局域网 IP 打开失败（防火墙？）: {e}")

        print("\n== 8. 只读模式的来源判断（--read-only 时其他设备不能删改）==")
        ms.READ_ONLY = True
        ms.SELF_IPS = set(ms.lan_ips())
        check("外部 IP 被判为非本机", ms.is_self("192.168.9.9") is False)
        check("本机 IP 被判为本机", ms.is_self("127.0.0.1") is True and ms.is_self(ms.lan_ips()[0]) is True)
        ms.READ_ONLY = False

        print("\n== 9. 地图页 ==")
        html = urllib.request.urlopen(BASE + "/", timeout=10).read().decode("utf-8")
        check("页面返回", "<canvas" in html and "移动路线图" in html, f"{len(html)} 字节")
        ext = [l for l in html.split("\n") if ("<script src" in l or "stylesheet" in l)]
        check("无外链资源", len(ext) == 0, str(ext))

    finally:
        srv.terminate()
        try:
            srv.wait(timeout=5)
        except Exception:
            srv.kill()

    print(f"\n结果：{ok} 项通过，{fail} 项失败")
    sys.exit(1 if fail else 0)


if __name__ == "__main__":
    main()
