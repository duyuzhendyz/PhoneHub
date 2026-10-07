# -*- coding: utf-8 -*-
"""控制面板构造 + 数据流自检（桩 manager，离屏，不弹窗）。

验的是「逻辑代码没问题」：
  · 面板能否构造（抓 AttributeError / 导入错 / 信号签名错）
  · 三条数据流（通知 / 正在播放 / 应用列表）灌进去会不会炸
  · 通知为空时整块是否真的隐藏
  · 播放器封面（base64）解码路径
  · 应用启动器只列 launchable 的应用

用法：
    cd F:/PhoneHub/desktop && "F:/Program Files/python38/python.exe" _smoke_control_panel.py
"""
import os
import sys

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")   # 只要逻辑，不要窗口
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:
    pass

from PyQt5.QtCore import QObject, pyqtSignal            # noqa: E402
from PyQt5.QtWidgets import QApplication                # noqa: E402

app = QApplication.instance() or QApplication([])

fails = []


def check(cond, msg):
    print(("  PASS  " if cond else "  FAIL  ") + msg)
    if not cond:
        fails.append(msg)


class StubManager(QObject):
    """页面/面板只用到这几个信号和两个方法。"""
    notification_received = pyqtSignal(dict)
    now_playing_received = pyqtSignal(dict)
    app_list_received = pyqtSignal(list)
    phone_volume_received = pyqtSignal(int)
    phone_mute_received = pyqtSignal(bool)
    phone_status_received = pyqtSignal(dict)

    def __init__(self):
        super().__init__()
        self.sent = []
        self.logs = []

    def log(self, msg):
        self.logs.append(msg)

    def send_command(self, cmd, extra=None):
        self.sent.append((cmd, extra))

    def send_action(self, action, extra=None):
        self.sent.append((action, extra))


from control_panel import ControlPanel, NOTIF_COLLAPSED_MAX   # noqa: E402

print("=== 1) 构造 ===")
m = StubManager()
try:
    p = ControlPanel(m)
    check(True, "ControlPanel 构造成功")
except Exception as e:
    check(False, "ControlPanel 构造失败: %r" % (e,))
    raise SystemExit(1)

# ⚠️ 必须 show()：通知区「显示几条」是按窗口实际高度算的，
#    而高度来自 `notif_host`（占剩余空间的容器）—— 面板没 show 时它高度为 0，
#    _avail_height() 返回 0 会走「先全显示」的兜底分支，测不出按高度折叠的行为。
#    （离屏平台下 show() 也能拿到真实布局尺寸，这点和真机一致。）
p.resize(860, 500)
p.show()
app.processEvents()

print("\n=== 2) 通知为空 → 整块隐藏 ===")
p.notifs._rebuild()
# ⚠️ 用 isHidden() 而不是 isVisible()：面板没 show() 时，isVisible() 对整条祖先链
# 都返回 False（Qt 的定义），那样测出来的"隐藏"是假的 —— 第一次就被这个骗过。
check(p.notifs.isHidden(), "无通知时通知块被显式隐藏")

print("\n=== 3) 通知流入 ===")
m.notification_received.emit({"key": "k1", "app_name": "微信", "title": "张工",
                              "text": "方案我改完了", "package": "com.tencent.mm"})
check(len(p.notifs.active) == 1, "收到 1 条通知")
check(p.notifs.head_label.text() == "通知（1）", "标题计数正确：%s" % p.notifs.head_label.text())
check(p.notifs.toggle_btn.isHidden(), "未超阈值时不显示「展开」")

print("\n=== 4) 按高度折叠（不再写死条数） ===")
for i in range(6):
    m.notification_received.emit({"key": "k%d" % (10 + i), "app_name": "App%d" % i,
                                  "title": "T%d" % i, "text": "x" * 200})
n = len(p.notifs.active)
check(n == 7, "共 %d 条通知" % n)


def visible_cards():
    """折叠态**可见**的卡片数（新逻辑是全部建出来、装不下的隐藏）。

    ⚠️ 必须用 `isVisibleTo(parent)` 而不是 `isVisible()`：
    后者在窗口没 show() 时恒为 False（自检全程离屏/未 show），
    会把所有卡片都算成不可见 —— 那不是逻辑错，是测量方式错。
    """
    cnt = 0
    for i in range(p.notifs.body_lay.count()):
        it = p.notifs.body_lay.itemAt(i)
        w = it.widget()
        if w is not None and not w.isHidden() and w.isVisibleTo(p.notifs.body):
            cnt += 1
    return cnt


vis = visible_cards()
check(p.notifs.body_lay.count() - 1 == 7, "全部 7 张卡片都建出来了（实测高度用）")
check(1 <= vis < 7, "折叠态可见 %d 张（按窗口高度算，不是写死的 3）" % vis)
check(not p.notifs.toggle_btn.isHidden(),
      "有折叠 → 「展开」按钮没被隐藏")
check(p.notifs._fit_shown == vis, "_fit_shown(%d) 与实际可见数(%d) 一致"
      % (p.notifs._fit_shown, vis))

# 折叠态不该撑出窗口：可见卡片总高要 ≤ 可用高度（除非只显示1 条）
if vis > 1:
    total = sum(p.notifs.body_lay.itemAt(i).widget().sizeHint().height()
                for i in range(p.notifs.body_lay.count())
                if p.notifs.body_lay.itemAt(i).widget() is not None
                and p.notifs.body_lay.itemAt(i).widget().isVisibleTo(p.notifs.body))
    check(total <= p.notifs._avail_height(),
          "可见卡片总高 %d <= 可用高度 %d（没超出窗口边界）"
          % (total, p.notifs._avail_height()))

p.notifs._toggle()
check(p.notifs._expanded and p.notifs.toggle_btn.text() == "收起", "点开后变成「收起」")
check(visible_cards() == 7, "展开后 7 张全部可见（实际 %d）" % visible_cards())

# 窗口变矮 → 能显示的条数应该变少（这是「按高度算」的核心）
p.notifs._toggle()                # 收回折叠态
p.resize(720, 400)                # 最小尺寸，更矮
app.processEvents()
short = visible_cards()
p.resize(860, 500)
app.processEvents()
tall = visible_cards()
check(short <= tall, "窗口更矮时显示得不多于更高时（矮 %d / 高 %d）" % (short, tall))

print("\n=== 5) 正在播放（含 base64 封面）===")
import base64                                             # noqa: E402
import io                                                 # noqa: E402
from PIL import Image                                     # noqa: E402
buf = io.BytesIO()
Image.new("RGB", (64, 64), (200, 40, 40)).save(buf, format="JPEG")
cover_b64 = base64.b64encode(buf.getvalue()).decode("ascii")
m.now_playing_received.emit({"title": "十年人间", "artist": "盗墓笔记", "album": "十年人间",
                             "playing": True, "thumbnail": cover_b64})
check(p.player.title.text() == "十年人间", "歌名显示：%s" % p.player.title.text())
check("盗墓笔记" in p.player.sub.text(), "歌手显示：%s" % p.player.sub.text())
# 图标是 QPainter 画的，没有文字可断言 → 断言图标名 + 路径非空
check(p.player.btn_play.icon_name() == "pause", "播放中显示「暂停」图标：%s" % p.player.btn_play.icon_name())
check(len(p.player.btn_play._paths) > 0, "暂停图标路径非空")
check(p.player.btn_prev.icon_name() == "prev" and p.player.btn_next.icon_name() == "next",
      "上一曲/下一曲图标正确")
check(p.player._cover_src is not None, "封面解码成功")

print("\n=== 6) 播放器按钮下发的是手机的媒体键 ===")
# ⚠️ 用 .click() 而不是直接调 _send()：要验的是**按钮→信号→槽**这条接线，
# 直接调方法会把"按钮根本没接上"这类问题漏掉。
p.player.btn_prev.click()
p.player.btn_play.click()
p.player.btn_next.click()
got = [c for c, _ in m.sent[-3:]]
check(got == ["media_prev", "media_play_pause", "media_next"], "点击按钮下发指令：%s" % got)

print("\n=== 7) 无歌曲时不留残影 ===")
m.now_playing_received.emit({})
check(p.player.title.text() == "未在播放", "清空后显示「未在播放」")
check(p.player.btn_play.icon_name() == "play", "无歌曲时显示播放图标")
check(p.player._cover_src is None, "封面已清空")

print("\n=== 7b) 通知使用权未授予 → 提示去授予 ===")
check(p.notifs.perm_row.isHidden(), "未知状态时不显示权限提示")
m.phone_status_received.emit({"notif_access": False})
check(not p.notifs.perm_row.isHidden(), "上报未授权 → 显示提示条")
check(not p.notifs.isHidden(), "此时整块要可见（否则提示条也看不见）")
check(p.notifs.scroll.isHidden(), "未授权时隐藏通知列表")
p.notifs._request_perm()
check(m.sent[-1][0] == "request_notif_permission", "「去授予」下发指令：%s" % (m.sent[-1][0],))
m.phone_status_received.emit({"notif_access": True})
check(p.notifs.perm_row.isHidden(), "授权后提示条隐藏")

print("\n=== 7c) 面板尺寸与播放器固定 ===")
check(p.width() <= 900 and p.height() <= 540,
      "面板收小了：%dx%d" % (p.width(), p.height()))
check(p.player.height() == p.player.minimumHeight() == p.player.maximumHeight(),
      "播放器固定高度 %d（不会被通知挤动）" % p.player.height())

print("\n=== 7d) 播放器真的钉在最上面（量 y 坐标，不靠感觉）===")
# 需要真实布局 → 必须 show() + processEvents，否则几何全是 0（前面被这个坑过）
p.resize(860, 500)
p.show()
app.processEvents()
app.processEvents()
# 先清空通知（此前的用例灌了一堆）
p.notifs.active.clear()
p.notifs._rebuild()
app.processEvents()
y_clean = p.player.y()
check(y_clean >= 0 and y_clean < 24, "无通知时播放器贴顶：y=%d" % y_clean)
for i in range(8):
    m.notification_received.emit({"key": "n%d" % i, "app_name": "App%d" % i,
                                  "title": "标题 %d" % i, "text": "内容" * 20})
app.processEvents()
app.processEvents()
y_full = p.player.y()
check(y_full == y_clean, "通知灌满后播放器位置不变：%d → %d" % (y_clean, y_full))
p.notifs._toggle()          # 展开
app.processEvents()
app.processEvents()
check(p.player.y() == y_clean, "展开通知后播放器位置仍不变：y=%d" % p.player.y())

print("\n=== 7e) 左侧按钮文字不会被截断 ===")
# 3 列时每格 ~56px，而「最近任务」9pt 下要 ~70px → 会被省略号截断（用户反馈过）。
# ⚠️ 两个坑：
#   ① 不能用 findChildren(...)[0] —— 可能拿到整宽的输入法按钮，量出来偏大、假 PASS；
#   ② 必须在**窗口可见时**量 —— 7d 结尾 hide() 之后几何会过期（第一版量到 63px 的假值）。
from PyQt5.QtGui import QFontMetrics                # noqa: E402
from control_panel import QUICK_CMDS                # noqa: E402
p.show()
app.processEvents()
app.processEvents()
grid_btns = [b for b in p.quick.findChildren(type(p.quick.ime_btn))
             if b.text() in [t for t, _ in QUICK_CMDS]]
check(len(grid_btns) == len(QUICK_CMDS), "找到 %d 个网格按钮" % len(grid_btns))
worst = None
for b in grid_btns:
    need = QFontMetrics(b.font()).horizontalAdvance(b.text()) + 22   # QSS 左右 padding
    if worst is None or (need - b.width()) > worst[2]:
        worst = (b.text(), b.width(), need - b.width(), need)
check(worst[2] <= 0,
      "最紧的按钮「%s」宽 %dpx / 需要 %dpx（余量 %+d）" % (worst[0], worst[1], worst[3], -worst[2]))
p.hide()

print("\n=== 8) 应用启动器只列可启动的应用 ===")
m.app_list_received.emit([
    {"name": "微信", "package": "com.tencent.mm", "launchable": True},
    {"name": "浏览器", "package": "com.android.browser", "launchable": True},
    {"name": "系统服务", "package": "com.android.foo", "launchable": False},
])
check(len(p.launcher.apps) == 2, "过滤掉不可启动的：剩 %d 个" % len(p.launcher.apps))
check(p.launcher.list.count() == 2, "列表项 %d 个" % p.launcher.list.count())
p.launcher.search.setText("微信")
check(p.launcher.list.count() == 1, "搜索过滤后 %d 个" % p.launcher.list.count())
p.launcher.search.setText("")
p.launcher._on_item(p.launcher.list.item(0))
cmd, extra = m.sent[-1]
check(cmd == "open_app" and extra and extra.get("package"), "点击启动下发 open_app：%s" % (extra,))

print("\n=== 9) 快捷操作下发手机指令 ===")
p.quick._send("lock")
p.quick._send_volume()
check(m.sent[-2][0] == "lock", "锁屏指令 OK")
check(m.sent[-1][0] == "set_volume" and "volume" in (m.sent[-1][1] or {}), "音量指令带 volume 参数")

print("\n=== 10) 手机音量同步不会打断拖动 ===")
p.quick.set_phone_volume(11)
check(p.quick.vol_slider.value() == 11, "同步到滑块：%d" % p.quick.vol_slider.value())
p.quick.set_phone_muted(True)
check(p.quick.mute_btn.text() == "取消静音", "静音态按钮文案：%s" % p.quick.mute_btn.text())

print("\n" + "=" * 60)
if fails:
    print("FAILED %d 项：" % len(fails))
    for f in fails:
        print("  - " + f)
    sys.exit(1)
print("ALL PASS")
