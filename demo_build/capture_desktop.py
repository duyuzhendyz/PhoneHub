# -*- coding: utf-8 -*-
"""桌面端演示视频素材抓取。

离屏（移出可见屏幕）渲染真实 MainWindow，注入模拟的「已连接 + 手机数据」，
逐页 switchTo 后 grab 出 PNG。**不启动 Flask 服务器、不碰真机。**

用法：
    cd F:/PhoneHub/desktop && "F:/Program Files/python38/python.exe" ../demo_build/capture_desktop.py
"""
import os
import sys
import time
import json
import traceback

try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:
    pass

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "shots", "desktop")
ASSETS = os.path.join(HERE, "assets")
os.makedirs(OUT, exist_ok=True)

sys.path.insert(0, r"F:/PhoneHub/desktop")

from PyQt5.QtWidgets import (QApplication, QLabel, QListWidgetItem, QTreeWidgetItem,
                             QWidget, QAbstractButton, QLineEdit, QComboBox)
from PyQt5.QtGui import QPixmap
from PyQt5.QtCore import Qt, QPoint

app = QApplication(sys.argv)

# 屏蔽服务器启动：演示素材不需要监听端口（沙箱也会拦 bind）
import connection_manager
connection_manager.ConnectionManager.start_server = lambda self: None


def pump(n=25, dt=0.02):
    for _ in range(n):
        app.processEvents()
        time.sleep(dt)


import main_window

win = main_window.MainWindow()
win.move(-6000, -6000)          # 挪出屏幕外，不打扰用户
win.show()
pump(10)
# 屏幕只有 1366x768，窗口 show 时会被系统压到工作区大小；
# show 之后再 resize 才能突破屏幕尺寸，拿到高分辨率素材。
win.setMinimumSize(1600, 1000)
win.resize(1600, 1000)
pump(20)

mgr = win.manager
NOW = time.time()


def safe(fn, tag):
    try:
        fn()
    except Exception:
        print(f"[warn] {tag} 注入失败:")
        traceback.print_exc()


# ============================================================ 1. 连接状态
def inject_conn():
    mgr.phone_connected = True
    mgr.current_channel = "wifi"
    mgr.connection_status_changed.emit(True, "wifi")
    mgr.connection_message_changed.emit("已连接 — WiFi 直连")


# ============================================================ 2. 手机硬件状态
def inject_phone_status():
    mgr.phone_status_received.emit({
        "storage_total": 128 * 1024 ** 3,
        "storage_free": 38 * 1024 ** 3,
        "battery": 76,
        "temperature": 34.5,
        "network": "wifi",
    })
    mgr.cpu_usage_received.emit(23.0)
    mgr.phone_cpu_received.emit(17.0)


safe(inject_conn, "连接状态")
safe(inject_phone_status, "手机状态")
pump(10)

# ============================================================ 3. 仪表盘网络速率
def inject_dashboard():
    p = win.dashboard_page
    p.pc_net_stat.setRates("128 KB/s", "2.4 MB/s")
    p.net_label.setText("↑128 KB/s  ↓2.4 MB/s")
    p.pc_mem_stat.setValue(45)
    p.pc_disk_stat.setValue(74)
    p.phone_disk_stat.setValue(70)
    p.phone_battery_stat.setValue(76)
    p.phone_temp_stat.value_label.setText("34.5°C")
    p.phone_temp_stat.progress.setValue(69)
    p.phone_net_label.setText("手机网络: WiFi")


safe(inject_dashboard, "仪表盘")

# ============================================================ 4. 文件传输历史
XFER_HISTORY = [
    "[10-06 10:31:07] 上传完成  PhoneHub_Demo.mp4  (312.4 MB · 18.6 MB/s)",
    "[10-06 10:29:52] 上传完成  报告_2026Q4.docx  (2.1 MB · 12.3 MB/s)",
    "[10-06 10:27:14] 下载完成  IMG_20261006_102233.jpg  (4.8 MB · 9.7 MB/s)",
    "[10-06 10:25:03] 上传完成  song_playlist.zip  (86.2 MB · 15.1 MB/s)",
    "[10-06 10:21:40] 下载完成  Screenshot_20261006.png  (1.3 MB · 8.2 MB/s)",
    "[10-06 10:18:22] 上传完成  notes.md  (18 KB · 1.1 MB/s)",
    "[10-06 10:15:55] 下载完成  Voice_1024.m4a  (3.6 MB · 7.4 MB/s)",
    "[10-06 10:11:09] 上传完成  PhoneHub-debug.apk  (24.7 MB · 14.8 MB/s)",
    "[10-06 10:08:31] 下载完成  DCIM_Backup.tar  (128.0 MB · 16.2 MB/s)",
]


def inject_xfer():
    p = win.file_transfer_page
    p.history_list.clear()
    for s in XFER_HISTORY:
        p.history_list.addItem(QListWidgetItem(s))


safe(inject_xfer, "传输历史")

# ============================================================ 5. 通知历史
NOTIFS = [
    ("com.tencent.mm", "微信", "张工", "方案我改完了，你看看第 3 节的数据", 60),
    ("com.tencent.mm", "微信", "项目群", "[图片] 现场测试照片 3 张", 240),
    ("com.android.mms", "信息", "10086", "您本月流量已使用 8.6GB，剩余 11.4GB", 600),
    ("com.eg.android.AlipayGphone", "支付宝", "账单助手", "您有一笔 32.00 元支出", 900),
    ("com.taobao.taobao", "淘宝", "物流助手", "您的包裹已到达【菜鸟驿站】", 1500),
    ("com.netease.cloudmusic", "网易云音乐", "私人雷达", "为你更新了 30 首新歌", 2100),
    ("com.tencent.mobileqq", "QQ", "李工", "服务器日志我传到群里了", 2700),
    ("com.tencent.mm", "微信", "家庭群", "妈妈：今晚回来吃饭吗", 3300),
]


def inject_notifs():
    p = win.notifications_page
    items = []
    for pkg, appname, title, text, ago in NOTIFS:
        items.append({
            "key": f"{pkg}:{title}:{ago}",
            "package": pkg,
            "app_name": appname,
            "title": title,
            "text": text,
            "time": NOW - ago,
        })
    p.history = items
    p.active_notifs = {it["key"]: it for it in items[:3]}
    p._refresh_history_list()
    try:
        p._refresh_active_list()
    except Exception:
        pass
    try:
        p.tab_widget.setCurrentIndex(1)      # 切到「历史记录」页
    except Exception:
        pass


safe(inject_notifs, "通知历史")

# ============================================================ 6. 远程文件列表
PHONE_FILES = [
    {"name": "DCIM", "is_dir": True, "size": 0, "modified": (NOW - 3600) * 1000},
    {"name": "Download", "is_dir": True, "size": 0, "modified": (NOW - 7200) * 1000},
    {"name": "Pictures", "is_dir": True, "size": 0, "modified": (NOW - 86400) * 1000},
    {"name": "PhoneHub", "is_dir": True, "size": 0, "modified": (NOW - 1800) * 1000},
    {"name": "Android", "is_dir": True, "size": 0, "modified": (NOW - 172800) * 1000},
    {"name": "Movies", "is_dir": True, "size": 0, "modified": (NOW - 90000) * 1000},
    {"name": "Music", "is_dir": True, "size": 0, "modified": (NOW - 43200) * 1000},
    {"name": "IMG_20261006_102233.jpg", "is_dir": False, "size": 5033164, "modified": (NOW - 2400) * 1000},
    {"name": "Screenshot_20261006.png", "is_dir": False, "size": 1363148, "modified": (NOW - 4800) * 1000},
    {"name": "PhoneHub_Demo.mp4", "is_dir": False, "size": 327651328, "modified": (NOW - 600) * 1000},
    {"name": "notes.md", "is_dir": False, "size": 18432, "modified": (NOW - 9000) * 1000},
    {"name": "Voice_1024.m4a", "is_dir": False, "size": 3774873, "modified": (NOW - 12000) * 1000},
    {"name": "backup_20261005.tar", "is_dir": False, "size": 134217728, "modified": (NOW - 86400) * 1000},
]


def inject_files():
    p = win.file_manager_page
    path = getattr(p, "current_path", "") or "/sdcard/"
    p._populate_from_json(path, PHONE_FILES, False)


safe(inject_files, "远程文件列表")

# ============================================================ 7. 移动路线图（替换内嵌浏览器）
def inject_map():
    p = win.location_map_page
    try:
        p._ensure_web()
    except Exception:
        pass
    lay = p._container.layout()
    web = getattr(p, "_web", None)
    if web is not None:
        try:
            lay.removeWidget(web)
            web.setParent(None)
            web.hide()
        except Exception:
            pass
    lbl = QLabel()
    lbl.setPixmap(QPixmap(os.path.join(ASSETS, "map.png")))
    lbl.setScaledContents(True)
    lbl.setMinimumHeight(400)
    lbl.setObjectName("demo_map_view")
    lay.addWidget(lbl)


safe(inject_map, "移动路线图")

# ============================================================ 8. 应用管理列表
PHONE_APPS = [
    ("微信", "com.tencent.mm", "8.0.56", 268435456, 720),
    ("QQ", "com.tencent.mobileqq", "9.0.35", 356515840, 1440),
    ("支付宝", "com.eg.android.AlipayGphone", "10.6.30", 312475648, 2160),
    ("淘宝", "com.taobao.taobao", "10.42.10", 289406976, 2880),
    ("网易云音乐", "com.netease.cloudmusic", "9.2.15", 178257920, 4320),
    ("高德地图", "com.autonavi.minimap", "13.8.0", 214748364, 5760),
    ("WPS Office", "cn.wps.moffice_eng", "14.9.2", 165675008, 7200),
    ("哔哩哔哩", "tv.danmaku.bili", "7.68.0", 243269632, 8640),
    ("抖音", "com.ss.android.ugc.aweme", "31.5.0", 398458880, 10080),
    ("Chrome", "com.android.chrome", "131.0.6778", 226492416, 11520),
    ("PhoneHub", "com.phonehub", "2.6.0", 26214400, 1440),
    ("相机", "com.android.camera", "10.0.1", 41943040, 43200),
]


def inject_apps():
    p = win.app_manager_page
    p._apps = [{"name": n, "package": pk, "version": v, "size": s,
                "install_time": int((NOW - t * 3600) * 1000)}
               for (n, pk, v, s, t) in PHONE_APPS]
    p._populate()
    try:
        p.progress_bar.setValue(100)
        p.progress_label.setText(f"加载完成: {len(PHONE_APPS)} 个应用")
    except Exception:
        pass


safe(inject_apps, "应用列表")

# ============================================================ 9. APK 安装历史
APK_HISTORY = [
    "[10:41:22] [成功] PhoneHub-debug.apk 已推送到手机，自动安装完成（24.7 MB · 14.8 MB/s）",
    "[10:33:07] [成功] 哔哩哔哩_7.68.0.apk 安装完成（243.3 MB · 16.1 MB/s）",
    "[10:24:51] [成功] WPS_Office_14.9.2.apk 安装完成（165.7 MB · 15.4 MB/s）",
    "[10:12:40] [成功] 高德地图_13.8.0.apk 安装完成（214.7 MB · 16.8 MB/s）",
    "[09:58:16] [失败] 抖音_31.5.0.apk 签名校验不通过，已跳过安装",
    "[09:47:03] [成功] QQ_9.0.35.apk 安装完成（356.5 MB · 17.2 MB/s）",
]


def inject_apk():
    p = win.apk_install_page
    p.history_list.clear()
    for s in APK_HISTORY:
        p.history_list.addItem(QListWidgetItem(s))
    try:
        p.status_label.setText("就绪 — 拖入 APK 或点「选择 APK」即可推送到手机自动安装")
    except Exception:
        pass


safe(inject_apk, "APK 历史")

pump(10)

# ============================================================ 逐页截图
PAGES = [
    (win.dashboard_page,     "01_dashboard"),
    (win.file_transfer_page, "02_file_transfer"),
    (win.clipboard_page,     "03_clipboard"),
    (win.text_page,          "04_text_share"),
    (win.screen_mirror_page, "05_screen_mirror"),
    (win.camera_page,        "06_camera"),
    (win.notifications_page, "07_notifications"),
    (win.location_map_page,  "08_location_map"),
    (win.file_manager_page,  "09_file_manager"),
    (win.apk_install_page,   "10_apk_install"),
    (win.app_manager_page,   "11_app_manager"),
    (win.push_web_page,      "12_push_web"),
    (win.settings_page,      "13_settings"),
]

CAM_JPEG = os.path.join(ASSETS, "camera.jpg")

def dump_widgets(page, win):
    """导出这一页所有「有文字」的可见控件坐标。

    演示视频要画鼠标光标去点按钮 —— 坐标不能靠肉眼估，让 Qt 自己报。
    坐标是相对窗口客户区的，和 grab() 出来的图一一对应。
    """
    out = []
    for w in page.findChildren(QWidget):
        try:
            if not w.isVisible() or w.width() < 8 or w.height() < 8:
                continue
            txt = ""
            if isinstance(w, QAbstractButton):
                txt = w.text()
            elif isinstance(w, QLineEdit):
                txt = w.placeholderText() or w.text()
            elif isinstance(w, QComboBox):
                txt = w.currentText()
            txt = (txt or "").strip().replace("\n", " ")
            if not txt:
                continue
            p = w.mapTo(win, QPoint(0, 0))
            out.append({
                "text": txt,
                "cls": type(w).__name__,
                "x": p.x(), "y": p.y(),
                "w": w.width(), "h": w.height(),
            })
        except Exception:
            continue
    return out


coords = {}
report = []
for page, name in PAGES:
    try:
        win.switchTo(page)
        pump(30, 0.025)

        # 摄像头页：画面在**独立弹窗**里（页面只有控制按钮），单独截一张
        if name == "06_camera":
            from pages.camera import CameraWindow
            cw = CameraWindow(mgr, mode="phone")
            cw.move(-6000, -6000)
            cw.show()
            cw.resize(1020, 660)
            pump(20)
            with open(CAM_JPEG, "rb") as f:
                cw._on_frame_received(f.read())
            pump(45, 0.03)
            cw.grab().save(os.path.join(OUT, "06b_camera_window.png"))
            cw.close()
            pump(10)

        # 通知页每次进页面会重刷，重新注入一次
        if name == "07_notifications":
            safe(inject_notifs, "通知历史(二次)")
            pump(20, 0.03)

        # 应用管理 / APK 安装：页面首次显示后会重置，进来后再灌一次数据
        if name == "11_app_manager":
            safe(inject_apps, "应用列表(二次)")
            pump(20, 0.03)
        if name == "10_apk_install":
            safe(inject_apk, "APK 历史(二次)")
            pump(20, 0.03)

        px = win.grab()
        path = os.path.join(OUT, name + ".png")
        px.save(path)
        coords[name] = dump_widgets(page, win)
        report.append((name, px.width(), px.height(), os.path.getsize(path)))
    except Exception as e:
        report.append((name, "ERR", str(e), 0))
        traceback.print_exc()

cp = os.path.join(HERE, "coords.json")
with open(cp, "w", encoding="utf-8") as f:
    json.dump(coords, f, ensure_ascii=False, indent=1)

for r in report:
    print(r)
print("控件坐标 ->", cp)
print("DONE ->", OUT)
