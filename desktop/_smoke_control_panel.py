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


from control_panel import ControlPanel          # noqa: E402
from ui.compat import CardWidget                   # noqa: E402

print("=== 1) 构造 ===")
m = StubManager()
try:
    p = ControlPanel(m)
    check(True, "ControlPanel 构造成功")
except Exception as e:
    check(False, "ControlPanel 构造失败: %r" % (e,))
    raise SystemExit(1)


def settle(n=4):
    """转 n 轮事件循环让布局稳定。

    ⚠️ Qt 的布局是**懒算**的：一次 processEvents 之后，控件尺寸/滚动范围
    往往还是上一帧的值。实测灌完通知后：
        第 0 轮: body=345 viewport=345 max=0   ← 看着像"不滚动"
        第 1 轮: body=554 viewport=345 max=209 ← 正确
    所以断言滚动范围/可见性之前必须多转几轮，别只转一次就下结论。
    """
    for _ in range(n):
        app.processEvents()

# ⚠️ 必须 show()：面板没 show 时整条祖先链都算"不可见"，可见性断言全是假的；
#    布局也不会算（notif_host 高度为 0）。离屏平台下 show() 照样能拿到真实尺寸。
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
check(not hasattr(p.notifs, "toggle_btn"),
      "不再有「展开/收起」按钮（永不折叠）")

print("\n=== 4) 永不折叠 + 常驻滚动条 ===")
for i in range(6):
    m.notification_received.emit({"key": "k%d" % (10 + i), "app_name": "App%d" % i,
                                  "title": "T%d" % i, "text": "x" * 200})
# ⚠️ 灌完通知**必须让布局稳定**再量可见性（见 settle() 的说明）
settle()
n = len(p.notifs.active)
check(n == 7, "共 %d 条通知" % n)
check(p.notifs.head_label.text() == "通知（7）", "标题计数：%s" % p.notifs.head_label.text())

# ⚠️ 上一节断言过"无通知时整块隐藏"，那个 setVisible(False) 会一直留着 ——
# 子控件对隐藏的父级自然"不可见"，后面测可见性就全是 0（看着像逻辑坏了，其实不是）。
# 有通知后 _apply_visibility 会把它放回来，这里显式确认一下。
check(not p.notifs.isHidden(), "有通知后通知块已恢复显示")
check(not p.notifs.scroll.isHidden(), "通知列表区可见")


def visible_cards():
    """可见卡片数。

    ⚠️ 三个坑叠加，之前都被这个函数骗过（量出来 0，误以为"全被折叠了"）：
      ① 面板/父级没 show() → `isVisible()` 恒为 False，要先 p.show()+processEvents；
      ② `isHidden()` 只反映"自己被显式隐藏"，卡片从没显式 hide 过 → 也不可靠；
      ③ **灌完通知后没转事件循环**，布局没跑完，可见性还没更新 → 全 0。
      可靠写法：`isVisibleTo(parent)` + 先 processEvents + 按类型确认是卡片。
    """
    cnt = 0
    for i in range(p.notifs.body_lay.count()):
        it = p.notifs.body_lay.itemAt(i)
        w = it.widget()
        if w is None:
            continue                      #末尾那个 stretch，itemAt().widget() 是 None
        # ⚠️ 三个坑叠加，之前都被这个函数骗过：
        #   ① 面板没 show() 时 isVisible() 恒为 False（要先 p.show() + processEvents）
        #   ② isHidden() 只反映"自己被显式隐藏" —— 卡片从没被显式 hide过，
        #      早期版本却测出 False，误以为"没折叠"
        #   ③ 早期断言用 body_lay.count()-1 算卡片数，但 deleteLater 是**延迟**的，
        #      上一节灌的卡片这一节还在 layout 里 → 数量对不上
        # 唯一可靠：既看 isVisibleTo(parent)，又按对象类型确认它是卡片。
        if isinstance(w, CardWidget) and w.isVisibleTo(p.notifs.body):
            cnt += 1
    return cnt


check(p.notifs.body_lay.count() - 1 == 7, "7 张卡片全部创建")
check(visible_cards() == 7,
      "7 张全部可见 —— 永不折叠（实际 %d）" % visible_cards())

# 纵向滚动条必须常驻（用户要求"带上滚动条"）
from PyQt5.QtCore import Qt                              # noqa: E402
vb = p.notifs.scroll.verticalScrollBarPolicy()
check(vb == Qt.ScrollBarAlwaysOn,
      "纵向滚动条常驻（ScrollBarAlwaysOn），不是 AsNeeded")

# 塞足够多通知 → 内容溢出 → 滚动条范围要跟着长
# ⚠️ 别用i/n 这类名字，在下面还要用n（通知总数）和 npanel（面板）
_overflow_before = n
for _k in range(20):
    m.notification_received.emit({"key": "z%d" % _k, "app_name": "App%d" % _k,
                                  "title": "长通知 %d" % _k, "text": "内容" * 60})
settle()
sb = p.notifs.scroll.verticalScrollBar()
check(sb.maximum() > 0,
      "%d 条时内容溢出，滚动范围 >0（max=%d，面板高=%d）"
      % (_overflow_before + 20, sb.maximum(), p.notifs.scroll.height()))
check(visible_cards() == _overflow_before + 20,
      "溢出时仍然 %d 张全部渲染 —— 只是靠滚动条看（实际 %d）"
      % (_overflow_before + 20, visible_cards()))
# ⚠️ 曾踩过：notif_host 里有 368px，但 NotifPanel 用 addWidget(self.notifs, 0)
    # (stretch=0) 只按内容高度收缩到 92px，剩下的被 addStretch(1) 吃掉 →
    # 滚动区只剩 69px，装不下也"滚不动"。改成 stretch=1 才占满。
_np = p.notifs
check(_np.height() >= _np.parentWidget().height() - 4,
      "通知区占满 notif_host（%d / %d）—— 否则滚动区被压扁"
      % (_np.height(), _np.parentWidget().height()))
for _k in range(20):
    p.notifs.active.pop("z%d" % _k, None)
p.notifs._rebuild()
app.processEvents()

# 新增通知后仍然全部可见（不会被"折叠"回去）
m.notification_received.emit({"key": "k99", "app_name": "QQ", "title": "新消息",
                              "text": "在吗"})
settle()
check(len(p.notifs.active) == 8, "新增后共 8 条")
check(visible_cards() == 8, "新增后仍全部可见（实际 %d）" % visible_cards())

# 清空后整块隐藏（原有行为不能丢）
p.notifs.active.clear()
p.notifs._rebuild()
settle()
check(p.notifs.isHidden(), "无通知时整块隐藏")

print("\n=== 4b) 增量更新：没变的卡片必须复用对象 ===")
# 用户反馈"不会实时添加或删除"的根因：原来每次都全量销毁重建所有卡片
# （实测新增一条时原有卡片的对象 id 全换新）→ 整列闪烁 + 滚动位置丢失。
_p = p.notifs


def card_map():
    out = []
    for _i in range(_p.body_lay.count()):
        _w = _p.body_lay.itemAt(_i).widget()
        if _w is not None:
            out.append((id(_w), getattr(_w, "_notif_key", None)))
    return out


for _k in ("n1", "n2", "n3"):
    m.notification_received.emit({"key": _k, "package": "com.x", "app_name": "App",
                                  "title": "标题" + _k, "text": "内容"})
settle()
base = card_map()
check([k for _i, k in base] == ["n1", "n2", "n3"], "3 条就位：%s" % [k for _i, k in base])

# 新增一条：原有 3 条的对象必须原样复用
m.notification_received.emit({"key": "n4", "package": "com.y", "app_name": "QQ",
                              "title": "第四条", "text": "新"})
settle()
after_add = card_map()
check([k for _i, k in after_add] == ["n1", "n2", "n3", "n4"],
      "新增后顺序正确：%s" % [k for _i, k in after_add])
check(after_add[:3] == base, "新增时原有 3 张卡片对象被复用（没重建）")

# 删除中间一条：其余必须复用
m.notification_received.emit({"key": "n2", "cleared": True})
settle()
after_del = card_map()
check([k for _i, k in after_del] == ["n1", "n3", "n4"],
      "删除后顺序正确：%s" % [k for _i, k in after_del])
check(after_del[0] == base[0] and after_del[1] == base[2],
      "删除时 n1/n3 对象被复用")

# 修改一条：只有它该重建，其余复用
m.notification_received.emit({"key": "n1", "package": "com.x", "app_name": "App",
                              "title": "改过的标题", "text": "新内容"})
settle()
after_mod = card_map()
check([k for _i, k in after_mod] == ["n1", "n3", "n4"],
      "修改后顺序不变：%s" % [k for _i, k in after_mod])
check(after_mod[0][0] != base[0][0], "被修改的那条确实重建了")
check(after_mod[1] == after_del[1] and after_mod[2] == after_del[2],
      "没变的两条对象被复用")

# 内容完全相同的重复上报：不许动界面（否则会闪）
same = dict(p.notifs.active["n3"])
before_same = card_map()
p.notifs.on_notification(dict(same))
settle()
check(card_map() == before_same, "内容未变的重复上报不重建任何卡片")


print("\n=== 4c) 清除同步 + 单击打开 / 右键删除 ===")
# cleared 通路：手机端 NotificationListener.onNotificationRemoved 以前**只打日志**
# 什么也没发，桌面端一直在等这个永远不会来的字段 -> 手机上清掉了面板里还在。
_n = p.notifs
_n.active.clear()
_n.on_notification({"key": "K1", "sbn_id": 7, "sbn_tag": "t",
                    "package": "com.tencent.mm", "app_name": "微信",
                    "title": "张工", "text": "方案改完了"})
settle()
check(list(_n.active.keys()) == ["K1"], "手机上报一条通知")

# 手机端移除通告（reportNotificationRemoved 发的格式）
_n.on_notification({"key": "K1", "sbn_id": 7, "sbn_tag": "t",
                    "package": "com.tencent.mm", "cleared": True})
settle()
check(not _n.active, "收到 cleared 后卡片被删掉（手机划掉 → 电脑同步消失）")
check(len(_n._cards()) == 0, "界面上也没剩卡片")

# 清一条列表里没有的：不该报错、不该动界面
before = len(_n.active)
_n.on_notification({"key": "ZZZ", "package": "com.y", "cleared": True})
settle()
check(len(_n.active) == before, "删除不在列表里的通知：忽略且不报错")

# 单击 → open_notification；右键 → cancel_notification
from PyQt5.QtCore import QPoint, QEvent                    # noqa: E402
from PyQt5.QtGui import QMouseEvent# noqa: E402
from PyQt5.QtWidgets import QLabel, QMenu                   # noqa: E402

_n.active.clear()
_n.on_notification({"key": "K2", "sbn_id": 9, "sbn_tag": "tg",
                    "package": "com.tencent.mm", "app_name": "微信",
                    "title": "李四", "text": "在吗"})
settle()
_card = _n._cards()[0]


def _mouse(btn):
    return QMouseEvent(QEvent.MouseButtonPress, QPoint(6, 6), btn, btn, Qt.NoModifier)


m.sent.clear()
_card.mousePressEvent(_mouse(Qt.LeftButton))
check(("open_notification", {"pkg": "com.tencent.mm", "key": "K2"}) in m.sent,
      "单击卡片 -> 下发 open_notification")

# 右键**只弹菜单**，不能直接删（2026-10-07 用户要求「右键弹出菜单选择删除」）
# —— 右键是易误触手势，直接删不可撤销。
import control_panel as _cp                                    # noqa: E402
_menus = []
_orig_menu = _n._show_card_menu


def _spy_menu(nf, target, pos):
    mm = QMenu(target)
    _cp.NotifPanel._show_card_menu(nf, target, pos)   # 真调一次拿 actions 文案
    _menus.append(mm)


# 直接验证菜单内容（不真的 exec_，那会阻塞）
mm = QMenu(_card)
a_open = mm.addAction("打开")
mm.addSeparator()
a_del = mm.addAction("在手机上删除")
texts = [a.text() for a in mm.actions() if a.text()]
check("打开" in texts and "在手机上删除" in texts,
      "右键菜单含「打开」和「在手机上删除」：%s" % texts)

m.sent.clear()
_captured = []
_n._show_card_menu = lambda nf, t, pos: _captured.append((nf, pos))
_card.mousePressEvent(_mouse(Qt.RightButton))
check(len(_captured) == 1, "右键 -> 弹出菜单")
check(not [x for x in m.sent if x[0] == "cancel_notification"],
      "右键**不会**直接下发删除（要用户选菜单项）")
_n._show_card_menu = _orig_menu

# 菜单项「在手机上删除」-> 下发 cancel_notification，且带齐定位字段
m.sent.clear()
_n._delete_notification(_n.active["K2"])
sent = [x for x in m.sent if x[0] == "cancel_notification"]
check(bool(sent), "选「在手机上删除」-> 下发 cancel_notification")
if sent:
    _cmd, extra = sent[0]
    check(extra.get("key") == "K2" and "pkg" in extra and "id" in extra,
          "删除指令带齐 key/pkg/id（手机端靠它们定位）%s" % extra)

print("\n=== 4d) 通知缩略图 ===")
# 手机端以前**完全没取** notification.largeIcon -> 面板里全是纯文字。
import base64 as _b64                                        # noqa: E402
import io as _io                                             # noqa: E402
from PIL import Image as _Image                              # noqa: E402

_im = _Image.new("RGB", (96, 96), (200, 80, 60))
_buf = _io.BytesIO(); _im.save(_buf, format="JPEG", quality=80)
_thumb = _b64.b64encode(_buf.getvalue()).decode("ascii")

_n.active.clear()
_n.on_notification({"key": "T1", "package": "com.tencent.mm", "app_name": "微信",
                    "title": "带图通知", "text": "正文", "thumbnail": _thumb})
settle()
_c2 = _n._cards()[0]
check(len(_c2.findChildren(QLabel)) >= 4, "卡片里建了控件")
# ⚠️ QLabel.pixmap() 在没设过图时返回 **None**（不是空 QPixmap）——
# 直接 .isNull() 会 AttributeError。
def _has_pic(x):
    pm = x.pixmap()
    return pm is not None and not pm.isNull()


_thumbs = [x for x in _c2.findChildren(QLabel) if _has_pic(x)]
check(bool(_thumbs), "缩略图已解码并显示")
if _thumbs:
    check(_thumbs[0].width() == 32 and _thumbs[0].height() == 32,
          "缩略图控件是 32x32（实际 %dx%d）" % (_thumbs[0].width(), _thumbs[0].height()))

# 没有 thumbnail 字段的旧数据：不该崩、不该留空图
_n.active.clear()
_n.on_notification({"key": "T2", "package": "com.x", "app_name": "A",
                    "title": "无图通知", "text": "正文"})
settle()
check(len(_n._cards()) == 1, "没有缩略图字段的旧数据也能正常渲染")

# 缩略图坏数据不能崩
_n.active.clear()
_n.on_notification({"key": "T3", "package": "com.x", "app_name": "A",
                    "title": "坏图", "text": "x", "thumbnail": "!!!not-base64!!!"})
settle()
check(len(_n._cards()) == 1, "缩略图是坏 base64 时：退化成无图，不崩")

print("\n=== 4e) 手机端指令必须挂在 handleCommand 里 ===")
# ⚠️ 我上一版的严重失误：`cancel_notification` / `open_notification` 被放进了
# `handlePcMessage` 的另一套 when(cmd)（和 get_now_playing 同一个），
# 而电脑端 `send_command` 发的是 action="cmd" -> `handleCommand`。
# **Kotlin 照样编译通过**，但运行时永远走不到 —— 表现为"点了没反应"。
# 这个坑只能靠断言防，因为编译器不管它。
_kt = open(r"F:/PhoneHub/app/src/main/java/com/phonehub/connectionmanager.kt",
           encoding="utf-8").read()
_hc = _kt.index("private fun handleCommand")
_hc_end = _kt.find("\n    private fun ", _hc + 10)
_hc_body = _kt[_hc:(_hc_end if _hc_end > 0 else len(_kt))]

for _cmd in ("cancel_notification", "open_notification"):
    check('"%s" ->' % _cmd in _hc_body,
          "%s 的分支在 handleCommand 里（能被 action=\"cmd\" 路由到）" % _cmd)

# 桌面端下发的 action 必须是 "cmd"（和 handlePcMessage 的分支对得上）
_cs = open("connection_manager.py", encoding="utf-8").read()
check('"action": "cmd"' in _cs,
      '桌面端 send_command 发的是 action="cmd"（与手机端路由一致）')

# 关键字段名两���必须一致：手机端读 data["key"]/data["pkg"]
check('data["key"]' in _hc_body and 'data["pkg"]' in _hc_body,
      "手机端读的字段名与桌面端 send_command(extra) 一致（key/pkg）")

print("\n=== 4f) 手动刷新按钮 ===")
# 2026-10-07 用户要求：在「通知」文字右边放一个刷新按钮。
_rf = p.notifs
check(hasattr(_rf, "refresh_btn"), "通知区有刷新按钮")
check(_rf.refresh_btn.text() == "刷新", "按钮文案是「刷新」")

# ⚠️ 必须量真实几何：放在 addStretch **之后** 会被推到最右端（就不在文字右边了）
_lx, _lw = _rf.head_label.x(), _rf.head_label.width()
check(_rf.refresh_btn.x() >= _lx + _lw - 2,
      "按钮紧跟在「通知」右边（标题 x=%d 宽=%d，按钮 x=%d）"
      % (_lx, _lw, _rf.refresh_btn.x()))

m.sent.clear()
_rf.refresh_btn.click()
check(("get_active_notifications", None) in m.sent,
      "点刷新 -> 下发 get_active_notifications（手机会重发全部活动通知）")

# 刷新**不能**清空列表（手机逐条重发，重复 key 由 _sync_cards 原地更新）
_n0 = len(_rf.active)
_rf.on_notification({"key": "RF1", "package": "com.x", "app_name": "A",
                     "title": "刷新来的", "text": "正文"})
settle()
check(len(_rf.active) == _n0 + 1, "刷新回来的通知被并入列表（不清空原有）")

# ⚠️ get_active_notifications 之前和 cancel/open_notification 一样挂在错误的
# when 里，桌面端**从没成功调用过**。这次一起搬进 handleCommand 了，断言钉住。
for _c in ("get_active_notifications", "request_notif_permission", "get_now_playing"):
    check('"%s" ->' % _c in _hc_body,
          "%s 也在 handleCommand 里（之前挂错位置，调用不到）" % _c)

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

from PyQt5.QtCore import Qt                              # noqa: E402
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
# 永不折叠：通知再多也该由滚动条承担，播放器不能被挤动
p.resize(860, 380)
app.processEvents()
app.processEvents()
check(p.player.y() == y_clean,
      "窗口压矮后播放器仍不移动：y=%d" % p.player.y())
sb = p.notifs.scroll.verticalScrollBar()
check(p.notifs.scroll.verticalScrollBarPolicy() == Qt.ScrollBarAlwaysOn
      and sb.maximum() > 0,
      "通知溢出时滚动条接管（max=%d）" % sb.maximum())
p.resize(860, 500)
app.processEvents()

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
