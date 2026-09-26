#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
LiveMap · 功能4「查看手机移动路线图」—— 电脑端服务（零第三方依赖，Python 3.8+）
================================================================================
只做三件事：**存数据、查数据、删数据**（规格六：电脑端只存数据，不做中转存储）。

存储：
  - SQLite 单文件 `pc/data/livemap.db`，**按天分表** `pts_YYYYMMDD`（规格十二：跨天分表）。
    分表依据是「电脑接收时间 recv_ts」（电脑时间可信，规避手机时间被篡改）。
  - 每张表内一条轨迹点：id / device_ts / recv_ts / lat / lng / speed / accuracy /
    net(是否有网) / mode(move|still) / low_acc(精度>100m 标记) / device。
  - 保留最近 7 天，按整天 DROP TABLE 清理（规格七），启动时清一次 + 每 6 小时清一次。

接口（手机端经 Cloudflare 隧道访问，也可局域网直连）：
  POST /api/push    {"device":"...","points":[{id,lat,lng,t,speed,accuracy,net,mode}, ...]}
  GET  /api/track   ?range=today|yesterday|7d  或  ?start=<ms>&end=<ms>
  GET  /api/days    有数据的日期列表
  POST /api/delete  {"ids":["..."]}       单条/批量删除（手机端同用，双端同步）
  POST /api/clear   {}                    清空全部轨迹
  GET  /api/status  库里有多少天、多少点
  GET  /            地图页（读 ../shared/map.html）

运行：python map_server.py [端口，默认 5678]
"""
import json
import os
import socket
import sqlite3
import sys
import threading
import time
from datetime import date, datetime, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

HERE = os.path.dirname(os.path.abspath(__file__))
# LIVEMAP_DB 只给自检脚本用：跑测试时指向另一个库，不污染正式数据
DB_PATH = os.environ.get("LIVEMAP_DB") or os.path.join(HERE, "data", "livemap.db")
# 地图页：与脚本同目录下的 map.html（由 cs_apps/LiveMap/shared/map.html 拷贝而来）
PAGE_PATH = os.path.join(HERE, "map.html")

DEFAULT_PORT = 5678
HOST = "0.0.0.0"                               # 默认监听所有网卡：同局域网设备都能访问
PORT_NOW = DEFAULT_PORT
KEEP_DAYS = 7                                  # 保留最近 7 天（含今天）
DRIFT_MPS = 500 * 1000.0 / 60.0                # 漂移阈值：500 公里/分钟 ≈ 8333 m/s
ACC_LOW_M = 100.0                              # 精度 > 100 米 → low_acc 标记
MAX_POINTS_PER_PUSH = 2000

_local = threading.local()
_known_tables = set()
_known_tables_lock = threading.Lock()
_SERVER = None                                  # 给桌面端 connection_manager 用：当前运行的 HTTP 服务实例


# 与 connection_manager / audio_web_player 共用同一份落盘日志。
# 手机在外网时只能靠这份文件排查「轨迹到底有没有传上来」；只 print 的话
# 用户在 log_desktop.txt 里一条都看不到（audio_web_player 已经踩过同样的坑）。
_LOG_PATH = os.path.join(os.path.expanduser("~"), "PhoneHub", "log_desktop.txt")


def log(msg):
    print(f"[{datetime.now():%H:%M:%S}] {msg}", flush=True)
    try:
        os.makedirs(os.path.dirname(_LOG_PATH), exist_ok=True)
        with open(_LOG_PATH, "a", encoding="utf-8") as f:
            f.write("%s  [LiveMap] %s\n" % (datetime.now().strftime("%H:%M:%S"), msg))
    except Exception:
        pass


# ============================== 数据库 ==============================

def db():
    """每个线程一条连接（sqlite 连接不跨线程共享）。"""
    conn = getattr(_local, "conn", None)
    if conn is None:
        os.makedirs(os.path.dirname(DB_PATH), exist_ok=True)
        conn = sqlite3.connect(DB_PATH, timeout=15.0, check_same_thread=False)
        conn.execute("PRAGMA journal_mode=WAL")
        conn.execute("PRAGMA synchronous=NORMAL")
        _local.conn = conn
    return conn


def day_str(d):
    return d.strftime("%Y%m%d")


def table_of_day(d):
    return "pts_" + day_str(d)


def list_tables():
    """列出所有轨迹分表（按表名倒序 = 新→旧）。"""
    cur = db().execute(
        "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'pts\\_%' ESCAPE '\\'"
    )
    return sorted([r[0] for r in cur.fetchall()], reverse=True)


def ensure_table(conn, tbl):
    with _known_tables_lock:
        known = tbl in _known_tables
    if known:
        return
    conn.execute(
        f'CREATE TABLE IF NOT EXISTS "{tbl}" ('
        " id TEXT PRIMARY KEY,"
        " device_ts INTEGER, recv_ts INTEGER,"
        " lat REAL, lng REAL, speed REAL, accuracy REAL,"
        " net INTEGER, mode TEXT, low_acc INTEGER, device TEXT)"
    )
    conn.execute(f'CREATE INDEX IF NOT EXISTS "ix_{tbl}_dev" ON "{tbl}"(device_ts)')
    conn.execute(f'CREATE INDEX IF NOT EXISTS "ix_{tbl}_recv" ON "{tbl}"(recv_ts)')
    with _known_tables_lock:
        _known_tables.add(tbl)


def cleanup_old(keep_days=KEEP_DAYS):
    """按天清理：整表 DROP（规格七）。"""
    today = date.today()
    keep = {(today - timedelta(days=i)).strftime("%Y%m%d") for i in range(keep_days)}
    conn = db()
    dropped = 0
    for tbl in list_tables():
        day = tbl[4:]
        if day not in keep:
            try:
                conn.execute(f'DROP TABLE IF EXISTS "{tbl}"')
                with _known_tables_lock:
                    _known_tables.discard(tbl)
                dropped += 1
                log(f"清理过期轨迹表 {tbl}（超过 {keep_days} 天）")
            except Exception as e:
                log(f"清理 {tbl} 失败：{e}")
    if dropped:
        conn.commit()
    return dropped


def _cleanup_loop():
    while True:
        time.sleep(6 * 3600)
        try:
            cleanup_old()
        except Exception as e:
            log(f"定时清理异常：{e}")


# ============================== 写入 ==============================

def handle_push(payload):
    """写入一批轨迹点。返回 {"ok","accepted","dropped","ids"}"""
    device = str(payload.get("device") or "unknown")[:40]
    pts = payload.get("points") or []
    if not isinstance(pts, list):
        return {"ok": False, "error": "points 必须是数组"}
    now = int(time.time() * 1000)
    conn = db()
    accepted, dropped, ids = 0, 0, []

    # 漂移检测用的「上一点」：以本批次内上一个有效点为准
    prev = None
    for p in pts[:MAX_POINTS_PER_PUSH]:
        try:
            lat = float(p["lat"])
            lng = float(p["lng"])
        except Exception:
            dropped += 1
            continue
        if not (-90.0 <= lat <= 90.0 and -180.0 <= lng <= 180.0):
            dropped += 1
            continue
        dts = int(p.get("t") or 0)
        if dts <= 0:
            dts = now
        try:
            acc = float(p.get("accuracy") or 0.0)
        except Exception:
            acc = 0.0
        try:
            spd = float(p.get("speed") or 0.0)
        except Exception:
            spd = 0.0
        # 漂移过滤（规格四）：单段速度 > 500km/min 丢弃。PC 端再兜一层，防脏数据入库
        if prev is not None:
            dt_s = (dts - prev[0]) / 1000.0
            if dt_s > 0:
                d_m = _haversine(prev[1], prev[2], lat, lng)
                if d_m / dt_s > DRIFT_MPS:
                    dropped += 1
                    continue
        pid = str(p.get("id") or f"{device}-{dts}-{accepted}")
        tbl = table_of_day(date.today())          # 按电脑接收时间分天
        ensure_table(conn, tbl)
        conn.execute(
            f'INSERT OR REPLACE INTO "{tbl}" '
            "(id,device_ts,recv_ts,lat,lng,speed,accuracy,net,mode,low_acc,device) "
            "VALUES (?,?,?,?,?,?,?,?,?,?,?)",
            (
                pid, dts, now, round(lat, 7), round(lng, 7), round(spd, 3), round(acc, 1),
                1 if p.get("net") else 0,
                "move" if str(p.get("mode") or "").startswith("move") else "still",
                1 if acc > ACC_LOW_M else 0,
                device,
            ),
        )
        accepted += 1
        ids.append(pid)
        prev = (dts, lat, lng)
    conn.commit()
    if accepted or dropped:
        log(f"收到 {device} 的 {accepted} 点（丢弃 {dropped}）")
    return {"ok": True, "accepted": accepted, "dropped": dropped, "ids": ids}


def _haversine(lat1, lon1, lat2, lon2):
    r = 6371000.0
    p1, p2 = lat1 * 3.141592653589793 / 180.0, lat2 * 3.141592653589793 / 180.0
    dp = p2 - p1
    dl = (lon2 - lon1) * 3.141592653589793 / 180.0
    a = dp / 2.0
    b = dl / 2.0
    import math
    h = math.sin(a) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(b) ** 2
    return 2 * r * math.asin(min(1.0, math.sqrt(h)))


# ============================== 查询 ==============================

ROW_SQL = ("SELECT id,device_ts,recv_ts,lat,lng,speed,accuracy,net,mode,low_acc "
           'FROM "{tbl}" WHERE device_ts>=? AND device_ts<=?')


def query_points(start_ms, end_ms):
    conn = db()
    out = []
    for tbl in list_tables():
        for r in conn.execute(ROW_SQL.format(tbl=tbl), (start_ms, end_ms)):
            out.append({
                "id": r[0], "t": r[1], "recv": r[2],
                "lat": r[3], "lng": r[4], "speed": r[5], "accuracy": r[6],
                "net": 1 if r[7] else 0,
                "mode": r[8],
                "low": 1 if r[9] else 0,
            })
    out.sort(key=lambda p: p["t"])
    return out


def range_to_ms(kind):
    """today / yesterday / 7d → (start_ms, end_ms)，按本地时区。"""
    now = datetime.now()
    end = int(now.timestamp() * 1000)
    if kind == "yesterday":
        y = (now - timedelta(days=1)).replace(hour=0, minute=0, second=0, microsecond=0)
        t = y.replace(hour=23, minute=59, second=59, microsecond=999000)
        return int(y.timestamp() * 1000), int(t.timestamp() * 1000)
    if kind == "7d":
        s = (now - timedelta(days=KEEP_DAYS - 1)).replace(hour=0, minute=0, second=0, microsecond=0)
        return int(s.timestamp() * 1000), end
    # today
    s = now.replace(hour=0, minute=0, second=0, microsecond=0)
    return int(s.timestamp() * 1000), end


def total_points():
    conn = db()
    n = 0
    for tbl in list_tables():
        n += conn.execute(f'SELECT COUNT(*) FROM "{tbl}"').fetchone()[0]
    return n


def delete_ids(ids):
    ids = [str(i) for i in (ids or []) if str(i)]
    if not ids:
        return 0
    conn = db()
    n = 0
    for tbl in list_tables():
        for i in ids:
            cur = conn.execute(f'DELETE FROM "{tbl}" WHERE id=?', (i,))
            n += cur.rowcount or 0
    conn.commit()
    if n:
        log(f"删除轨迹点 {n} 个（请求 {len(ids)} 个）")
    return n


def clear_all():
    conn = db()
    n = 0
    for tbl in list_tables():
        conn.execute(f'DROP TABLE IF EXISTS "{tbl}"')
        with _known_tables_lock:
            _known_tables.discard(tbl)
        n += 1
    conn.commit()
    log("已清空全部轨迹表")
    return n


# ============================== 局域网开放 ==============================

READ_ONLY = False       # --read-only：局域网其他设备只能看，不能删/改数据
SELF_IPS = set()        # 本机所有 IPv4，用来判断请求是不是本机发的


def lan_ips():
    """本机所有非回环 IPv4（多网卡 / 多网段都能列出来）。"""
    ips = set()
    try:                                   # 主机名解析：Windows 上通常一次给出所有网卡
        for ip in socket.gethostbyname_ex(socket.gethostname())[2]:
            ips.add(ip)
    except Exception:
        pass
    try:                                   # 默认出口网卡（UDP connect 只是选路，不发数据包）
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("223.5.5.5", 80))
        ips.add(s.getsockname()[0])
        s.close()
    except Exception:
        pass
    return sorted(
        ip for ip in ips
        if ip and not ip.startswith("127.") and not ip.startswith("169.254.")
    )


def is_self(ip):
    return ip in ("127.0.0.1", "::1", "::ffff:127.0.0.1") or ip in SELF_IPS


def self_reachable(port, ips, timeout=1.5):
    """自己连自己的局域网地址试一下，连不上八成是防火墙拦了。"""
    bad = []
    for ip in ips:
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        s.settimeout(timeout)
        try:
            s.connect((ip, int(port)))
        except Exception:
            bad.append(ip)
        finally:
            s.close()
    return bad


# ============================== HTTP ==============================

def load_page():
    try:
        with open(PAGE_PATH, "r", encoding="utf-8") as f:
            return f.read()
    except Exception as e:
        return (f"<meta charset='utf-8'><body style='background:#111;color:#ddd;font:15px sans-serif'>"
                f"找不到地图页面：{PAGE_PATH}<br>{e}</body>")


def _norm_path(path):
    """兼容「隧道没剥掉端口前缀」的代理：把 /5678/api/push 归一成 /api/push。

    手机端经 Cloudflare 隧道访问时，电脑那侧是「本地端口代理」，地址形如
    <隧道根>/5678/api/push。代理若没把 /5678 前缀剥掉，这里收到的就是 /5678/api/push，
    直接比对路由会全部 404（表现：局域网直连正常，换成隧道就一个点也传不上来）。
    与 audio_web_player 的 /4598 前缀处理保持同一套做法。
    """
    prefix = "/%d" % PORT_NOW
    if path == prefix:
        return "/"
    if path.startswith(prefix + "/"):
        return path[len(prefix):]
    return path


class Handler(BaseHTTPRequestHandler):
    server_version = "LiveMap/2.0"

    # ---- 基础收发 ----
    def _send(self, code, body, ctype="application/json; charset=utf-8"):
        data = body if isinstance(body, bytes) else body.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Headers", "Content-Type,Authorization")
        self.send_header("Access-Control-Allow-Methods", "GET,POST,DELETE,OPTIONS")
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        try:
            self.wfile.write(data)
        except Exception:
            pass

    def _json(self, obj, code=200):
        self._send(code, json.dumps(obj, ensure_ascii=False))

    def _body(self):
        try:
            n = int(self.headers.get("Content-Length") or 0)
        except Exception:
            n = 0
        raw = self.rfile.read(n) if n > 0 else b""
        if not raw:
            return {}
        try:
            return json.loads(raw.decode("utf-8"))
        except Exception:
            return {}

    def do_OPTIONS(self):
        self._send(204, b"")

    # ---- GET ----
    def do_GET(self):
        u = urlparse(self.path)
        path, q = _norm_path(u.path), parse_qs(u.query)

        if path in ("/", "/index.html", "/map"):
            self._send(200, load_page(), "text/html; charset=utf-8")
            return

        if path == "/api/track":
            if "start" in q and "end" in q:
                try:
                    s, e = int(float(q["start"][0])), int(float(q["end"][0]))
                except Exception:
                    self._json({"ok": False, "error": "start/end 非法"}, 400)
                    return
            else:
                s, e = range_to_ms((q.get("range") or ["today"])[0])
            pts = query_points(s, e)
            self._json({"ok": True, "start": s, "end": e, "count": len(pts), "points": pts})
            return

        if path == "/api/days":
            days = [t[4:] for t in list_tables()]
            self._json({"ok": True, "days": sorted(days, reverse=True), "keep_days": KEEP_DAYS})
            return

        if path == "/api/status":
            days = [t[4:] for t in list_tables()]
            self._json({
                "ok": True, "db": DB_PATH, "keep_days": KEEP_DAYS,
                "days": sorted(days, reverse=True), "points": total_points(),
                "now": int(time.time() * 1000),
                "host": HOST, "port": PORT_NOW, "read_only": READ_ONLY,
                "hosts": lan_ips(),          # 给页面「分享」按钮用：局域网可访问地址
                "client": self.client_address[0],
            })
            return

        log(f"未匹配的 GET {self.path} ← {self.client_address[0]}")
        self._send(404, "not found", "text/plain; charset=utf-8")

    # ---- POST ----
    def do_POST(self):
        path = _norm_path(urlparse(self.path).path)
        if READ_ONLY and not is_self(self.client_address[0]):
            self._json({"ok": False, "error": "服务处于只读模式，局域网其他设备只能查看"}, 403)
            return
        body = self._body()

        if path == "/api/push":
            self._json(handle_push(body))
            return

        if path == "/api/delete":
            n = delete_ids(body.get("ids"))
            self._json({"ok": True, "deleted": n})
            return

        if path == "/api/clear":
            n = clear_all()
            self._json({"ok": True, "dropped_tables": n})
            return

        log(f"未匹配的 POST {self.path} ← {self.client_address[0]}")
        self._json({"ok": False, "error": "unknown endpoint"}, 404)

    def log_message(self, fmt, *args):      # 静默默认访问日志（自己按需 print）
        pass


USAGE = """用法： python map_server.py [端口] [选项]

  端口                 默认 5678
  --local              只监听 127.0.0.1（不开放给局域网，默认开放）
  --host=<IP>          只监听指定网卡
  --read-only          只读模式：局域网其他设备只能看，不能删/改数据（本机不受限）

示例：
  python map_server.py                 # 同局域网任何设备都能打开 http://<本机IP>:5678/
  python map_server.py 8080 --read-only
  cloudflared tunnel --url http://127.0.0.1:5678      # 外网/异地访问走隧道
"""


def start_livemap_server(port=DEFAULT_PORT, host="0.0.0.0", read_only=False):
    """给桌面端 connection_manager 调用：在守护线程里拉起 LiveMap 服务（端口保持开放）。

    默认监听 0.0.0.0，同局域网设备都能访问；手机端经局域网或 Cloudflare 隧道把轨迹
    推到本机 5678，电脑端页面（http://127.0.0.1:5678/）直接渲染地图。
    """
    global READ_ONLY, HOST, PORT_NOW, SELF_IPS, _SERVER
    HOST = host
    PORT_NOW = port
    READ_ONLY = read_only
    SELF_IPS = set(lan_ips())

    cleanup_old()
    threading.Thread(target=_cleanup_loop, daemon=True).start()
    srv = ThreadingHTTPServer((HOST, port), Handler)
    _SERVER = srv

    ips = sorted(SELF_IPS)
    log("=" * 64)
    log(f"LiveMap 服务已启动（监听 {HOST}:{port}）")
    log(f"本机访问     http://127.0.0.1:{port}/")
    if ips and HOST in ("0.0.0.0", ""):
        for ip in ips:
            log(f"局域网访问   http://{ip}:{port}/    ← 同一 WiFi/网线的任何设备都能打开")
    else:
        log("只监听本机，局域网其他设备访问不到（要开放请去掉 --local/--host）")
    log(f"数据库       {DB_PATH}")
    log(f"保留策略     最近 {KEEP_DAYS} 天，按天整表清理"
        + ("　【只读模式：其他设备不能删改】" if READ_ONLY else ""))
    log("=" * 64)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv


def stop_livemap_server():
    """停止 LiveMap 服务（桌面端退出时调用）。"""
    global _SERVER
    srv = _SERVER
    if srv is not None:
        try:
            srv.shutdown()
            srv.server_close()
        except Exception:
            pass
        _SERVER = None
        log("LiveMap 服务已停止")


def main():
    global READ_ONLY, HOST, PORT_NOW, SELF_IPS
    port = DEFAULT_PORT
    for a in sys.argv[1:]:
        if a in ("-h", "--help"):
            print(USAGE)
            return
        elif a == "--local":
            HOST = "127.0.0.1"
        elif a == "--read-only":
            READ_ONLY = True
        elif a.startswith("--host="):
            HOST = a.split("=", 1)[1]
        elif a.lstrip("-").isdigit():
            port = int(a)
        else:
            log(f"忽略无法识别的参数：{a}")
    start_livemap_server(port=port)
    try:
        while True:
            time.sleep(3600)
    except KeyboardInterrupt:
        stop_livemap_server()


if __name__ == "__main__":
    main()
