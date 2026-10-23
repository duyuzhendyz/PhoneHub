# -*- coding: utf-8 -*-
"""回归测试：文件传输的角落提示窗（右下接收 / 左下发送）。

**不依赖手机** —— 直接驱动 ConnectionManager 的真实信号，验证角标窗的行为：
可见性、自动/待确认两种形态、进度、完成态三个按钮、30 秒自动关闭、
目录带括号、复制目录、左右定位、主窗口在前台时不打扰。

用法：
    "F:/Program Files/python38/python.exe" desktop/test_transfer_toast.py
"""
import os
import sys
import tempfile
import time

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
DESKTOP = sys.argv[1] if len(sys.argv) > 1 else os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, DESKTOP)
print("=== 测试目标: %s ===" % DESKTOP)

from PyQt5.QtWidgets import QApplication  # noqa: E402

app = QApplication.instance() or QApplication([])

import connection_manager as cm  # noqa: E402
cm.ConnectionManager.start_server = lambda self: None      # 不真起 Flask

from transfer_toast import TransferToastController, TransferToast  # noqa: E402

fails = []


def check(name, cond, detail=""):
    print(("  [OK] " if cond else "  [FAIL] ") + name + (("  <- " + str(detail)) if detail else ""))
    if not cond:
        fails.append(name)


def pump(seconds=0.25):
    end = time.time() + seconds
    while time.time() < end:
        app.processEvents()
        time.sleep(0.01)


class _FakeMainWindow:
    """用来模拟主窗口的可见/焦点/当前页面三态。"""

    def __init__(self, visible, active, on_file_transfer_page=True):
        self._v, self._a, self._ftp = visible, active, on_file_transfer_page

    def isVisible(self):
        return self._v

    def isActiveWindow(self):
        return self._a

    def is_showing_file_transfer(self):
        return self._ftp


m = cm.ConnectionManager()
ctrl = TransferToastController(m)
recv, send = ctrl.recv, ctrl.send

print("1) 新信号存在且能用文档里的参数个数发射")
check("有 file_receive_waiting", hasattr(m, "file_receive_waiting"))
check("有 file_send_started", hasattr(m, "file_send_started"))
try:
    m.file_receive_waiting.emit("id-x", "n.txt", 10)
    m.file_send_started.emit("id-y", "n.txt", 10)
    check("发射两个新信号不抛异常", True)
except Exception as e:
    check("发射两个新信号不抛异常", False, e)

print("2) 接收：自动接收 → 直接显示进度")
m.main_window = None                      # 主窗口不可见 → 应该弹角标
recv.close(); send.close()
pump(0.05)
m.file_receive_started.emit("photo.jpg", 2048, "rid1")
pump(0.1)
check("右下角窗可见", recv.isVisible(), recv.isVisible())
check("标题=收到文件", recv.title_lbl.text() == "收到文件", recv.title_lbl.text())
check("显示文件名", "photo.jpg" in recv.name_lbl.text(), recv.name_lbl.text())
check("进度条可见（自动接收直接进）", recv.bar.isVisible(), recv.bar.isVisible())
check("三个动作按钮此时不显示",
      not recv.open_file_btn.isVisible() and not recv.copy_dir_btn.isVisible())

m.file_transfer_progress.emit("rid1", 1024, 2048, time.time())
pump(0.05)
check("进度到 50%", recv.bar.value() == 50, recv.bar.value())

print("3) 接收完成 → 三个按钮 + 目录带括号 + 30 秒倒计时")
recv_dir = getattr(m, "receive_dir", "") or tempfile.gettempdir()
saved = os.path.join(recv_dir, "photo.jpg")
m.file_transfer_complete.emit("rid1", saved)
pump(0.1)
check("标题=接收完成", recv.title_lbl.text() == "接收完成", recv.title_lbl.text())
check("三个动作按钮都出现",
      recv.open_file_btn.isVisible() and recv.open_dir_btn.isVisible()
      and recv.copy_dir_btn.isVisible())
check("按钮文案就是用户要的那三个",
      (recv.open_file_btn.text(), recv.open_dir_btn.text(), recv.copy_dir_btn.text())
      == ("打开当前文件", "打开保存文件夹", "复制保存文件目录"),
      (recv.open_file_btn.text(), recv.open_dir_btn.text(), recv.copy_dir_btn.text()))
check("目录**带括号**显示", recv.dir_lbl.text().startswith("（")
      and recv.dir_lbl.text().endswith("）"), recv.dir_lbl.text())
check("括号里就是保存目录", recv.dir_lbl.text().strip("（）") == os.path.dirname(saved),
      recv.dir_lbl.text())
check("停留时长=30 秒", TransferToast.LINGER_SEC == 30, TransferToast.LINGER_SEC)
check("自动关闭定时器已启动", recv._linger.isActive(), recv._linger.isActive())
check("倒计时定时器已启动", recv._tick.isActive(), recv._tick.isActive())
check("状态行显示倒计时", "秒后自动关闭" in recv.status_lbl.text(), recv.status_lbl.text())

print("4) 倒计时会走")
_before = recv._remain
recv._on_tick()
check("剩余秒数 -1", recv._remain == _before - 1, (recv._remain, _before))
check("状态行跟着更新", ("%d 秒后自动关闭" % recv._remain) in recv.status_lbl.text(),
      recv.status_lbl.text())

print("5) 复制保存文件目录")
app.clipboard().setText("__cleared__")
recv._copy_dir()
check("剪贴板=保存目录", app.clipboard().text() == os.path.dirname(saved),
      app.clipboard().text())

print("6) 30 秒到点自动关闭（把停留时间改短来验，不真等 30 秒）")
recv._linger_ms = 300
recv._linger.start(300)
pump(0.8)
check("自动关闭了", not recv.isVisible(), recv.isVisible())

print("7) 关闭自动接收 → 待确认形态（接收/拒绝）")
accepted = []
m.send_file_accept = lambda fid, name="": accepted.append((fid, name))
m.send_file_reject = lambda fid, reason="": accepted.append(("reject", fid))
recv.close()
pump(0.05)
m.file_receive_started.emit("report.pdf", 4096, "rid2")
m.file_receive_waiting.emit("rid2", "report.pdf", 4096)
pump(0.1)
check("窗可见", recv.isVisible())
check("状态=需要点击「接收」才开始", "需要点击" in recv.status_lbl.text(), recv.status_lbl.text())
check("进度条隐藏（还没开始）", not recv.bar.isVisible())
check("按钮变成 接收/拒绝",
      recv.open_file_btn.text() == "接收" and recv.open_dir_btn.text() == "拒绝",
      (recv.open_file_btn.text(), recv.open_dir_btn.text()))
recv.open_file_btn.click()
pump(0.1)
check("点「接收」调了 send_file_accept", accepted and accepted[0] == ("rid2", "report.pdf"), accepted)
check("切回进度形态", recv.bar.isVisible(), recv.bar.isVisible())

print("8) 拒绝 → 调 send_file_reject 并关窗")
recv.close(); pump(0.05)
m.file_receive_started.emit("no.txt", 10, "rid3")
m.file_receive_waiting.emit("rid3", "no.txt", 10)
pump(0.05)
recv.open_dir_btn.click()          # 拒绝
pump(0.1)
check("调了 send_file_reject", ("reject", "rid3") in accepted, accepted)
check("窗关了", not recv.isVisible())

print("9) 发送：左下角 + 进度 + 完成态对着**本地文件**")
src = os.path.join(tempfile.gettempdir(), "sendme.bin")
with open(src, "wb") as f:
    f.write(b"x" * 1000)
m.file_send_started.emit("sid1", src, 1000)
pump(0.1)
check("左下角窗可见", send.isVisible(), send.isVisible())
check("标题=发送文件", send.title_lbl.text() == "发送文件", send.title_lbl.text())
geo = app.primaryScreen().availableGeometry()
check("发送窗在屏幕**左**半边", send.x() + send.width() // 2 < geo.center().x(),
      (send.x(), geo.center().x()))
recv.close(); m.main_window = None
m.file_receive_started.emit("right.jpg", 100, "rid9")
pump(0.1)
check("接收窗在屏幕**右**半边", recv.x() + recv.width() // 2 > geo.center().x(),
      (recv.x(), geo.center().x()))

m.file_transfer_progress.emit("sid1", 500, 1000, time.time())
pump(0.05)
check("发送进度 50%", send.bar.value() == 50, send.bar.value())
m.file_transfer_complete.emit("sid1", src)
pump(0.1)
check("标题=发送完成", send.title_lbl.text() == "发送完成", send.title_lbl.text())
check("**发送**完成态不给那三个按钮（2026-10-20 用户要求）",
      not send.open_file_btn.isVisible() and not send.open_dir_btn.isVisible()
      and not send.copy_dir_btn.isVisible())
check("**发送**完成态只等 5 秒", send._remain == send.SEND_LINGER_SEC, send._remain)
check("停留时长：接收=30 秒 / 发送=5 秒",
      TransferToast.LINGER_SEC == 30 and TransferToast.SEND_LINGER_SEC == 5,
      (TransferToast.LINGER_SEC, TransferToast.SEND_LINGER_SEC))
send._copy_dir()   # 按钮虽隐藏，复制逻辑仍要能用
check("复制到的是源文件所在目录", app.clipboard().text() == os.path.dirname(src),
      app.clipboard().text())

print("10) 主窗口「可见+在前台+正看文件传输页」时**不打扰**")
recv.close(); send.close()
pump(0.05)
m.main_window = _FakeMainWindow(visible=True, active=True, on_file_transfer_page=True)
m.file_receive_started.emit("quiet.jpg", 10, "rid10")
m.file_send_started.emit("sid10", src, 10)
pump(0.1)
check("前台且就在文件传输页 → 接收窗不弹", not recv.isVisible())
check("前台且就在文件传输页 → 发送窗不弹", not send.isVisible())

print("10b) 前台、但当前**不是**文件传输页 → 还是要弹（用户补充要求）")
recv.close(); send.close()
pump(0.05)
m.main_window = _FakeMainWindow(visible=True, active=True, on_file_transfer_page=False)
m.file_receive_started.emit("otherpage.jpg", 10, "rid10b")
pump(0.1)
check("前台但在别的页面 → 接收窗要弹", recv.isVisible())
send.close(); pump(0.05)
m.file_send_started.emit("sid10b", src, 10)
pump(0.1)
check("前台但在别的页面 → 发送窗要弹", send.isVisible())

print("10c) 窗口壳没有 is_showing_file_transfer()（老壳）→ 保守不打扰")
recv.close(); pump(0.05)
m.main_window = _FakeMainWindow(visible=True, active=True)
del _FakeMainWindow.is_showing_file_transfer      # 模拟老窗口壳没有这个方法
m.file_receive_started.emit("old.jpg", 10, "rid10c")
pump(0.1)
check("拿不到页面信息 → 不弹（保守）", not recv.isVisible())
_FakeMainWindow.is_showing_file_transfer = (
    lambda self: self._ftp)                       # 还原，别影响后面用例

m.main_window = _FakeMainWindow(visible=True, active=False)
m.file_receive_started.emit("unfocused.jpg", 10, "rid11")
pump(0.1)
check("主窗口可见但**没焦点** → 还是要弹", recv.isVisible())

print("11) 主窗口在托盘（不可见）→ 要弹")
recv.close(); pump(0.05)
m.main_window = _FakeMainWindow(visible=False, active=False)
m.file_receive_started.emit("tray.jpg", 10, "rid12")
pump(0.1)
check("不可见 → 弹", recv.isVisible())

print("12) 取消 / 主题换色（真换，不只是「不报错」）")
m.file_transfer_cancelled.emit("rid12")
pump(0.1)
check("取消后显示取消态", "取消" in recv.title_lbl.text(), recv.title_lbl.text())

import transfer_toast as tt  # noqa: E402

_orig_palette = tt._palette
try:
    # 用两套假色板，验证 `_apply_theme` 真的按主题换色（不碰用户的真实主题设置）
    tt._palette = lambda: {"card": "#101010", "text": "#EEEEEE", "text_secondary": "#888888",
                           "card_border": "#202020", "accent": "#00A0FF"}
    recv._apply_theme()
    dark_css = recv.styleSheet()
    tt._palette = lambda: {"card": "#FAFAFA", "text": "#111111", "text_secondary": "#666666",
                           "card_border": "#DDDDDD", "accent": "#0066CC"}
    recv._apply_theme()
    light_css = recv.styleSheet()
finally:
    tt._palette = _orig_palette
    recv._apply_theme()

check("样式表非空", len(dark_css) > 100, len(dark_css))
check("样式表里没有未替换的占位符", "%(" not in dark_css and "%(" not in light_css)
check("深/浅两套色板产生的样式**确实不同**", dark_css != light_css)
check("深色板用到了深色值", "#101010" in dark_css, dark_css[:80])
check("浅色板用到了浅色值", "#FAFAFA" in light_css, light_css[:80])
check("取不到键时有兜底（不会 KeyError）",
      tt._col("根本不存在的键", default="#123456") == "#123456")
send._apply_theme()
check("发送窗也能套主题", "%(" not in send.styleSheet())

print("13) 三个动作按钮真的指向正确路径（把「打开」替换成记录，避免真弹资源管理器）")
recv.close(); pump(0.05)
opened = []
_orig_open = tt.open_in_explorer
tt.open_in_explorer = lambda p: opened.append(p)
try:
    # 接收方向：动作应指向"保存位置"
    recv_dir2 = tempfile.mkdtemp(prefix="ph_toast_")
    saved2 = os.path.join(recv_dir2, "doc.pdf")
    with open(saved2, "wb") as f:
        f.write(b"pdf")
    m.main_window = _FakeMainWindow(visible=False, active=False)
    m.file_receive_started.emit("doc.pdf", 3, "rid13")
    m.file_transfer_complete.emit("rid13", saved2)
    pump(0.1)
    recv.open_file_btn.click()
    pump(0.05)
    check("「打开当前文件」打开的是收到的文件", opened[-1] == saved2, opened)
    check("点完自动关窗", not recv.isVisible())

    m.file_receive_started.emit("doc2.pdf", 3, "rid14")
    m.file_transfer_complete.emit("rid14", os.path.join(recv_dir2, "doc2.pdf"))
    pump(0.1)
    recv.open_dir_btn.click()
    pump(0.05)
    check("「打开保存文件夹」打开的是所在目录", opened[-1] == recv_dir2, opened)
finally:
    tt.open_in_explorer = _orig_open

print("14) 鼠标移进窗内会重置倒计时（正在看就别关）")
recv.close(); pump(0.05)
m.file_receive_started.emit("hover.jpg", 3, "rid15")
m.file_transfer_complete.emit("rid15", os.path.join(recv_dir2, "hover.jpg"))
pump(0.1)
recv._on_tick(); recv._on_tick()          # 先走掉 2 秒
_low = recv._remain
from PyQt5.QtCore import QEvent  # noqa: E402
recv.enterEvent(QEvent(QEvent.Enter))
check("移入后剩余秒数回到 30", recv._remain == 30, (_low, recv._remain))
check("自动关闭定时器被重新计时", recv._linger.isActive())

print("15) 连续两笔传输：后一笔干净地接管前一笔")
recv.close(); pump(0.05)
m.file_receive_started.emit("first.bin", 100, "ridA")
m.file_transfer_progress.emit("ridA", 50, 100, time.time())
pump(0.05)
check("第一笔显示中", recv.isVisible() and recv.bar.value() == 50, recv.bar.value())
m.file_receive_started.emit("second.bin", 200, "ridB")
pump(0.05)
check("第二笔接管：文件名换新", "second.bin" in recv.name_lbl.text(), recv.name_lbl.text())
check("第二笔进度归零", recv.bar.value() == 0, recv.bar.value())
m.file_transfer_progress.emit("ridA", 90, 100, time.time())
pump(0.05)
check("旧 file_id 的进度**不会**串到新一笔上", recv.bar.value() == 0, recv.bar.value())

for w in (recv, send):
    w.close()
pump(0.05)

print()
if fails:
    print("FAILED: %d 项 -> %s" % (len(fails), fails))
    sys.exit(1)
print("ALL PASS")
