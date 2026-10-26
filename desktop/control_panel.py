"""PhoneHub 控制面板（Qt）—— 手机屏幕投屏时的总控窗口。

## 布局（2026-10-07 按需求重做，替代原来 tkinter 那扇「控制面板」）
```
┌───────────┬──────────────────────────────┬─────────────┐
│ 快捷操作   │  正在播放（封面虚化做背景）     │  应用启动器  │
│ 小按钮网格 │  ┌────┬─────────────────┐    │  [搜索框]   │
│ + 音量     │  │封面│ 歌名             │    │  ─────────  │
│           │  │    │ 歌手 · 专辑       │    │  应用列表   │
│           │  │    ├─────────────────┤    │  (点击启动) │
│           │  │    │  ⏮   ⏯   ⏭      │    │             │
│           │  └────┴─────────────────┘    │             │
│           │  ──────────────────────────   │             │
│           │  通知（超出折叠，展开可滚动）   │             │
└───────────┴──────────────────────────────┴─────────────┘
```

## 几个刻意的决定
- **播放器信息在右、控制键也在右**（歌名在上、⏮⏯⏭ 在下），封面单独在左。
  需求原话：「这仨…在右边，和那些歌曲信息放在一起，让歌曲信息在上，这些在下」。
- **封面虚化背景上必压一层暗色蒙版**：需求明确要求「颜色不要和文字一致防止看不清」——
  光有虚化不够，封面色浅时白字会糊掉，所以叠加半透明黑底 + 文字带阴影。
- **通知为空时整块隐藏**（需求：「没有就啥也不显示吧，别显示"无"了」）。
- 播放器数据来自**手机**上报（`now_playing` 上行），不是电脑自己的媒体会话 ——
  这是控制手机的面板，上一曲/暂停/下一曲也都是下发给手机的。
"""
import base64
import os
import re
import subprocess
import threading
import time

from PyQt5.QtCore import Qt, QSize, QTimer, QRectF, QEvent, pyqtSignal
from PyQt5.QtGui import (QColor, QFont, QImage, QPainter,
                         QPainterPath, QPixmap, QLinearGradient)
from PyQt5.QtWidgets import (QWidget, QVBoxLayout, QHBoxLayout, QGridLayout, QLabel,
                             QSizePolicy, QListWidgetItem, QFrame, QSlider, QMenu,
                             QScrollArea, QGraphicsDropShadowEffect)

from styles import _c
from ui.compat import (BodyLabel, CardWidget, CaptionLabel, LineEdit, ListWidget,
                       PushButton, SearchLineEdit, StrongBodyLabel, SubtitleLabel,
                       TransparentToolButton)

# 手机端「快捷操作」指令（与投屏页、原 tkinter 控制面板同一组）
QUICK_CMDS = [
    ("锁屏", "lock"), ("唤起", "wake"), ("返回", "back"),
    ("主屏", "home"), ("最近任务", "recents"), ("通知栏", "open_notifications_panel"),
    ("控制中心", "control_center"), ("手机截图", "screenshot"),
]

# ---- 指令回执（2026-10-25，#20）------------------------------------------------
# 手机端每条指令执行完会回一条 cmd_result{id,cmd,ok,msg}。
# 面板按 id 关联"最近一次点击"：成功显示绿字、失败显示红字原因、3 秒没回执显示"无响应"。
# 这样「控制面板点了没反应」从此有明确结论，不再靠猜。
CMD_TIMEOUT_MS = 3000

# 手机端 PhoneHub 输入法 id（与 AndroidManifest 的 .PhoneHubIME 对应）
PHONE_IME_ID = "com.phonehub/.PhoneHubIME"

# 子进程一律不弹控制台窗口。
# ⚠️ 2026-10-26（bg-panel P3 审出的 R2）：主程序是 pythonw（无控制台），
#    `subprocess.run` 不指定这个标志就会在屏幕上**闪一个黑色控制台窗口**。
#    `nowin.py` 的全局补丁只在 live_window.py / mirror_server.py 里装，
#    main.py **没有**装（grep 确认），所以这里必须显式给。
try:
    _CREATE_NO_WINDOW = subprocess.CREATE_NO_WINDOW          # Py3.7+ 有
except Exception:                                            # pragma: no cover
    _CREATE_NO_WINDOW = 0x08000000


# 常见输入法包名 → 中文短名。只用于「切换回 <原输入法>」按钮文字（#4），
# 拿不到就退回包名末段，不影响功能。
_IME_LABELS = {
    "com.baidu.input_huawei": "百度输入法（华为）",
    "com.baidu.input": "百度输入法",
    "com.huawei.ohos.inputmethod": "华为输入法",
    "com.sohu.inputmethod.sogou": "搜狗输入法",
    "com.sohu.inputmethod.sogouoem": "搜狗输入法（定制）",
    "com.iflytek.inputmethod": "讯飞输入法",
    "com.tencent.qqpinyin": "QQ 输入法",
    "com.google.android.inputmethod.latin": "Gboard",
    "com.android.inputmethod.latin": "Android 键盘",
}


def _ime_label(ime_id):
    """输入法 id（`com.x.y/.Cls`）→ 中文短名；认不出就退回包名末段。"""
    s = str(ime_id or "").strip()
    if not s:
        return ""
    pkg = s.split("/")[0].strip()
    if pkg in _IME_LABELS:
        return _IME_LABELS[pkg]
    parts = [p for p in pkg.split(".") if p]
    if not parts:
        return s
    tail = parts[-1]
    if tail in ("inputmethod", "ime", "input", "inputmethods") and len(parts) >= 2:
        tail = parts[-2]
    return tail or s

# 指令 → 中文名（只用于面板状态行显示）
CMD_LABELS = {
    "lock": "锁屏", "wake": "唤起", "back": "返回", "home": "主屏",
    "recents": "最近任务", "open_notifications_panel": "通知栏",
    "control_center": "控制中心", "screenshot": "手机截图",
    "set_volume": "设置音量", "vol_up": "音量+", "vol_down": "音量-",
    "vol_mute": "静音切换", "ime_switch": "切换输入法",
    "media_prev": "上一首", "media_play_pause": "播放/暂停", "media_next": "下一首",
    "get_active_notifications": "刷新通知", "request_notif_permission": "通知授权",
    "open_notification": "打开通知", "cancel_notification": "删除通知",
    "open_app": "打开应用", "get_now_playing": "刷新正在播放",
    "key": "输入文字", "get_volume": "读取音量",
}

# 通知折叠时最多显示几条
# ⚠️ 已废弃（2026-10-07）：改成按窗口实际高度动态算，见 NotifPanel._fit_count()。
# 写死条数没法适应「通知正文有长有短」——3 条可能只占半屏，也可能把面板撑爆。
# 保留这个名字只为兼容可能的外部引用，新代码别用。
NOTIF_COLLAPSED_MAX = 3

# ---------------------------------------------------------------- 播放器图标
# ⚠️ 这三份路径**直接搬自手机端的矢量图标**，不是自己画的：
#   app/src/main/res/drawable/ic_ph_prev.xml / ic_ph_pause.xml / ic_ph_next.xml
# 用户要求「改成和手机上一致的图标样式」，所以用同一份 pathData（24x24 viewport），
# 这样两端的图形是像素级一致的，而不是"看起来差不多"。
# 手机端没有 ic_ph_play.xml（暂停态走系统控件），play 按同一套 24x24 网格补的。
_ICON_PATHS = {
    "prev":  ["M6,6 L6,18 L8,18 L8,6 Z", "M18,6 L10,12 L18,18 Z"],
    "pause": ["M7,5 L10,5 L10,19 L7,19 Z", "M14,5 L17,5 L17,19 L14,19 Z"],
    "next":  ["M18,6 L18,18 L16,18 L16,6 Z", "M6,6 L14,12 L6,18 Z"],
    "play":  ["M8,5 L19,12 L8,19 Z"],
}

_TOK = re.compile(r"([MLZmlz])|(-?\d*\.?\d+)")


def _to_qpath(d, s):
    """pathData(只含 M/L/Z) → QPainterPath，按 s 缩放。

    够用就行，不写通用 SVG 解析器 —— 上面这几份路径全是 M/L/Z + 整数坐标。
    """
    p = QPainterPath()
    cmd = None
    nums = []
    for m in _TOK.finditer(d):
        if m.group(1):
            cmd = m.group(1).upper()
            nums = []
            if cmd == "Z":
                p.closeSubpath()
            continue
        nums.append(float(m.group(2)))
        if len(nums) == 2:
            x, y = nums[0] * s, nums[1] * s
            if cmd == "M":
                p.moveTo(x, y)
                cmd = "L"          # M 之后的坐标对按 L 处理（SVG 语义）
            else:
                p.lineTo(x, y)
            nums = []
    return p


def _fit_cover(pm, box_w, box_h):
    """把封面缩放进 box_w x box_h 的方格里，**完整可见 + 不浪费像素**。

    为什么不能用 `KeepAspectRatioByExpanding`：它是"缩到刚好填满方格"，
    横图封面（1000x300）会变成 240x72，再由 QLabel 从中间裁掉左右各一半——
    歌名/人物被切掉，看着就像"糊/不完整"。这里必须用 KeepAspectRatio。

    为什么小图要放大：实测不少流媒体（网易云）下发的 `METADATA_KEY_ALBUM_ART`
    **本身就是 64px 左右的缩略图**（base64 只有 2~4 KB）。这种源如果原样贴在
    72px 的格子里，Qt 会按 devicePixelRatio 再插值一次，反而更糊；
    主动放大到格子尺寸 + SmoothTransformation，插值只做一次，观感更干净。
    """
    if pm is None or pm.isNull():
        return QPixmap()
    box_w, box_h = max(int(box_w), 1), max(int(box_h), 1)
    longest = max(pm.width(), pm.height())
    if longest > max(box_w, box_h):
        # 大图：等比缩到刚好装下（不放大、不裁切）
        return pm.scaled(box_w, box_h, Qt.KeepAspectRatio, Qt.SmoothTransformation)
    # 小图（含刚好等大的情况）：放大到装下为止，一次高质量插值
    scale = max(box_w / float(pm.width()), box_h / float(pm.height()))
    if scale > 1.0:
        return pm.scaled(max(int(pm.width() * scale), 1), max(int(pm.height() * scale), 1),
                         Qt.KeepAspectRatio, Qt.SmoothTransformation)
    return pm


class IconButton(PushButton):
    """画手机同款矢量图标的按钮。

    原来用的是 ⏮ ⏯ ⏭ 文字符号 —— 用户明确说"太难看"。改用手机端的矢量路径后，
    图形、比例、留白都和手机一致（不是找一套"类似"的图标凑）。
    """

    def __init__(self, name, slot=None, parent=None, box=34, size=17, color="#E8E8E8"):
        super().__init__("", parent)
        self._box, self._size, self._color = box, size, color
        self._icon_name = name
        self._paths = [_to_qpath(d, size / 24.0) for d in _ICON_PATHS.get(name, [])]
        self.setFixedSize(box, box)
        self.setCursor(Qt.PointingHandCursor)
        if slot is not None:
            self.clicked.connect(slot)

    def set_icon(self, name):
        self._icon_name = name
        self._paths = [_to_qpath(d, self._size / 24.0) for d in _ICON_PATHS.get(name, [])]
        self.update()

    def icon_name(self):
        """当前图标名（自检/断言用 —— 图标是画出来的，没有文字可断言）。"""
        return self._icon_name

    def paintEvent(self, ev):
        super().paintEvent(ev)              # 底色/边框交给全局 QSS
        if not self._paths:
            return
        p = QPainter(self)
        p.setRenderHint(QPainter.Antialiasing, True)
        p.setPen(Qt.NoPen)
        p.setBrush(QColor(self._color))
        p.translate((self.width() - self._size) / 2.0, (self.height() - self._size) / 2.0)
        for path in self._paths:
            p.drawPath(path)
        p.end()


def _btn(parent, text, slot, height=30, obj=None):
    """统一的小按钮：高度固定、字号小一号，排成网格时不臃肿。"""
    b = PushButton(text, parent)
    b.setFixedHeight(height)
    b.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Fixed)
    if obj:
        b.setObjectName(obj)
    if slot is not None:
        b.clicked.connect(slot)
    return b


# ==================================================================== 左侧：快捷操作
class QuickActions(QWidget):
    """左栏：音量 + 一排小按钮网格。原来每个按钮独占一整行，太长。"""

    # ⚠️ 2026-10-26（bg-panel P3 审出的 R1）：切换输入法要跑 adb（最多 4 次子进程、
    #    上限约 29 秒），**绝不能**在按钮回调（UI 线程）里同步跑，否则点一下控制面板
    #    就"未响应"。工作线程干完活后 emit 这个信号（Qt 自动排队回主线程），
    #    由 `_on_ime_worker_done` 落地 UI —— 工作线程里**不碰任何控件**。
    #    payload = ("ok"|"fallback"|"fail", 状态文本)
    ime_done = pyqtSignal(object)

    def __init__(self, manager, parent=None):
        super().__init__(parent)
        self.manager = manager
        self._ime_busy = False       # adb 兜底线程在跑（防止连点起一堆 adb）
        # ---- #4（2026-10-26）：输入法两态 ----
        # _ime_state：unknown=还没探测 / phonehub=手机当前默认是 PhoneHubIME /
        #             prev=已切回（或本来就不是 PhoneHubIME）
        # _prev_ime：切到 PhoneHub **之前**手机用的输入法 id（手机回执 `prev=` 给，
        #            adb 兜底路径也会自己记）。用来做「⌨ 切换回 <名字>」的文案与切回目标。
        self._ime_state = "unknown"
        self._prev_ime = ""
        self._ime_click_ts = 0.0     # 1.5 秒点击冷却（防连点刷手机）
        self.ime_done.connect(self._on_ime_worker_done)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(8)

        lay.addWidget(SubtitleLabel("快捷操作", self))

        # ---- 音量 ----
        vol_card = CardWidget(self)
        vl = QVBoxLayout(vol_card)
        vl.setContentsMargins(10, 8, 10, 8)
        vl.setSpacing(4)
        row = QHBoxLayout()
        row.addWidget(BodyLabel("音量", vol_card))
        self.vol_slider = QSlider(Qt.Horizontal, vol_card)
        self.vol_slider.setRange(0, 15)
        self.vol_slider.setValue(7)
        row.addWidget(self.vol_slider, 1)
        self.vol_value = CaptionLabel("7", vol_card)
        self.vol_value.setFixedWidth(18)
        row.addWidget(self.vol_value)
        vl.addLayout(row)
        self.mute_btn = _btn(vol_card, "静音", self._toggle_mute, height=28)
        vl.addWidget(self.mute_btn)
        lay.addWidget(vol_card)

        self.vol_slider.valueChanged.connect(
            lambda v: self.vol_value.setText(str(v)))
        self.vol_slider.sliderReleased.connect(self._send_volume)
        self._phone_muted = False

        # ---- 小按钮网格 ----
        # ⚠️ 必须 **2 列**：原来 3 列时每格只有 ~56px，而「最近任务」「控制中心」是 4 个字
        # （9pt 下约 48px + 按钮左右 padding 22px = 70px）→ **文字被截断**。
        # 用户 2026-10-07 反馈「左边的有一些文字显示不全」就是这个。
        grid_card = CardWidget(self)
        g = QGridLayout(grid_card)
        g.setContentsMargins(10, 10, 10, 10)
        g.setSpacing(6)
        g.setColumnStretch(0, 1)
        g.setColumnStretch(1, 1)
        for i, (text, cmd) in enumerate(QUICK_CMDS):
            g.addWidget(_btn(grid_card, text, lambda _=False, c=cmd: self._send(c),
                             height=30), i // 2, i % 2)
        lay.addWidget(grid_card)

        self.ime_btn = _btn(self, "⌨ 切换到 PhoneHub 输入法", self._switch_ime, height=30)
        self.ime_btn.setToolTip("在 PhoneHub 输入法与手机原有输入法之间切换")
        lay.addWidget(self.ime_btn)

        # ---- 输入文字到手机（2026-10-25 新增，#19）----
        # 为什么必须放在面板里：scrcpy 模式下 scrcpy 子窗口拿走焦点，
        # 「手机屏幕」窗口的 keyPressEvent 收不到按键 → 电脑键盘**完全没有输入通道**。
        # 面板里这个输入框把整段文字一次发给手机（cmd "key"），手机端走自研
        # PhoneHub 输入法的 commitText —— 微信/浏览器这类自绘输入框也能进。
        txt_card = CardWidget(self)
        tl = QVBoxLayout(txt_card)
        tl.setContentsMargins(10, 8, 10, 8)
        tl.setSpacing(4)
        tl.addWidget(CaptionLabel("输入文字到手机（走 PhoneHub 输入法）", txt_card))
        self.text_input = LineEdit(txt_card)
        self.text_input.setPlaceholderText("在手机上点好输入框，然后在这里打字")
        self.text_input.setFixedHeight(30)
        self.text_input.returnPressed.connect(self._send_text_to_phone)
        tl.addWidget(self.text_input)
        self.text_send_btn = _btn(txt_card, "发送到手机", self._send_text_to_phone, height=26)
        tl.addWidget(self.text_send_btn)
        lay.addWidget(txt_card)

        # ---- 指令回执状态行（#20）----
        self.cmd_status = CaptionLabel("", self)
        self.cmd_status.setWordWrap(True)
        lay.addWidget(self.cmd_status)

        lay.addStretch(1)

        # 指令回执跟踪：req_id -> cmd（3 秒没回执判"无响应"）
        self._pending = {}
        self._req_seq = 0
        # 已判"无响应"的 req_id -> 判定的时刻（monotonic）。
        # 用途（2026-10-26 bg-panel P3/R4）：手机回执**迟到**时不要退化成普通的
        # "✓ 成功" —— 用户刚看到"⚠ 无响应"，下一秒又变"✓ 成功"，会以为面板在乱跳。
        # 迟到就如实标「（迟到 Ns）」，但结论仍按手机真实回执显示。
        self._timed_out = {}
        self._update_cmd_status("就绪", None)

    # ---------- 指令下发 + 回执（#20 的核心）----------
    def _next_req_id(self):
        self._req_seq += 1
        return self._req_seq

    def _update_cmd_status(self, text, ok):
        """状态行：ok=True 绿、False 红、None 灰（颜色全部取自当前主题）。"""
        try:
            c = _c()
            color = c["text_dim"] if ok is None else (c["success"] if ok else c["error"])
            self.cmd_status.setStyleSheet("color: %s;" % color)
            self.cmd_status.setText(text)
        except Exception:
            pass

    def _send(self, cmd, extra=None):
        """下发一条指令，并跟踪回执（失败/无响应都要让用户看见）。"""
        try:
            rid = self._next_req_id()
            payload = {"req_id": rid}
            if extra:
                payload.update(extra)
            self.manager.send_command(cmd, extra=payload)
            self._pending[rid] = cmd
            label = CMD_LABELS.get(cmd, cmd)
            self._update_cmd_status("已发送：%s …" % label, None)
            QTimer.singleShot(CMD_TIMEOUT_MS, lambda r=rid: self._on_cmd_timeout(r))
        except Exception as e:
            self._update_cmd_status("发送失败：%s" % e, False)

    def _on_cmd_timeout(self, rid):
        cmd = self._pending.pop(rid, None)
        if cmd is None:
            return      # 已经回执过
        # 记住"这条已经判过无响应"，迟到回执要走「迟到」文案（R4）
        self._timed_out[rid] = time.monotonic()
        # 防止极少数情况（手机一直不回）把字典撑大：超过 2 分钟的清掉
        if len(self._timed_out) > 32:
            now = time.monotonic()
            for k in [k for (k, ts) in self._timed_out.items() if now - ts > 120.0]:
                self._timed_out.pop(k, None)
        self._update_cmd_status(
            "⚠ %s 无响应（%d 秒内没收到手机回执）" % (CMD_LABELS.get(cmd, cmd),
                                                CMD_TIMEOUT_MS // 1000), None)

    def on_cmd_result(self, result):
        """手机端回执（cmd_result）：按 id 关联最近一次点击，显示成功/失败原因。

        ⚠️ 2026-10-26（bg-panel P3/R4）：回执**迟到**（已判过无响应）时不退化成普通
        "✓ 成功"，而是标「（迟到 Ns）」—— 否则状态行先红后绿，用户以为面板在乱跳。
        迟到的回执仍然是**真实结论**，只是如实标注它来晚了。
        """
        if not isinstance(result, dict):
            return
        rid = result.get("id")
        cmd = str(result.get("cmd") or "")
        ok = bool(result.get("ok"))
        msg = str(result.get("msg") or "")
        if rid in self._pending:
            self._pending.pop(rid, None)
        # 迟到判定（同一个 rid 只可能命中一次；pop 掉，避免重复标"迟到"）
        late = ""
        t0 = self._timed_out.pop(rid, None) if rid is not None else None
        if t0 is not None:
            late = "（迟到 %.1fs）" % max(time.monotonic() - t0, 0.0)
        # ---- #4：输入法回执走专门的三句话（切换 / 切回 / 没有历史输入法）----
        if cmd == "ime_switch":
            text, good = self._ime_result_text(ok, msg, result, late)
            if text:              # 空串 = 已经由兜底分支自己写过状态行，别清掉
                self._update_cmd_status(text, good)
            return
        # ---- #3：通知授权回执也说人话（手机端 2s 节流会回「已跳过…」）----
        if cmd == "request_notif_permission":
            if ok and "跳过" in msg:
                self._update_cmd_status(
                    "✓ 已请求过：手机端 2 秒内不重复跳设置页%s%s"
                    % (("（%s）" % msg) if msg else "", late), True)
            elif ok:
                self._update_cmd_status(
                    "✓ 已让手机跳到「通知使用权」设置页，请在手机上打开 PhoneHub%s" % late, True)
            else:
                self._update_cmd_status(
                    "✗ 通知授权请求失败%s：%s" % (late, msg or "未知原因"), False)
            return
        label = CMD_LABELS.get(cmd, cmd)
        if ok:
            extra = "" if msg in ("", "already:true") else "（%s）" % msg
            self._update_cmd_status("✓ %s 成功%s%s" % (label, extra, late), True)
        else:
            self._update_cmd_status("✗ %s 失败%s：%s" % (label, late, msg or "未知原因"), False)

    # ---------- #4：输入法两态（按钮文字 + 回执文案）----------
    def _refresh_ime_btn(self):
        """按 `_ime_state` 更新按钮文字（#4：切过去之后要显示「切换回 …」）。"""
        try:
            if self._ime_state == "phonehub":
                label = _ime_label(self._prev_ime)
                self.ime_btn.setText(
                    ("⌨ 切换回 %s" % label) if label else "⌨ 切换回原有输入法")
                self.ime_btn.setToolTip(
                    "切回：%s" % (self._prev_ime or "手机上一款输入法"))
            else:
                self.ime_btn.setText("⌨ 切换到 PhoneHub 输入法")
                self.ime_btn.setToolTip("切到 PhoneHub 输入法（可输入文字到手机）")
        except Exception:
            pass

    @staticmethod
    def _ime_fields(result, msg):
        """从回执里取出 (to, prev)：优先结构化字段，其次从 msg 里解析（兼容老/新格式）。"""
        to = str((result or {}).get("to") or "")
        prev = str((result or {}).get("prev") or "")
        m = re.search(r"to=(phonehub|prev)", msg or "")
        if not to and m:
            to = m.group(1)
        m2 = re.search(r"prev=([^\s;（）()]+)", msg or "")
        if not prev and m2:
            prev = m2.group(1)
        return to, prev

    def _ime_result_text(self, ok, msg, result, late):
        """把 `ime_switch` 回执翻译成用户能懂的一句话（返回 (文本, 是否算成功)）。

        ⚠️ 三种情况**必须分开说**（#4 的明确要求，别混成"切换失败"）：
          `to=phonehub`  → 已切到 PhoneHub（并记住原输入法，按钮变「切换回 …」）
          `to=prev`      → 已切回原输入法
          `no_prev_ime`  → **没有**可切回的历史输入法（引导用户先手动选一次）
        """
        low = (msg or "").lower()
        to, prev = self._ime_fields(result, msg)
        if "no_prev" in low:
            return ("✗ 没有可切回的历史输入法：请先在手机上手动选一次别的输入法，再点本按钮%s"
                    % late, False)
        if to == "phonehub":
            if prev and prev != PHONE_IME_ID:
                self._prev_ime = prev
            self._ime_state = "phonehub"
            self._refresh_ime_btn()
            label = _ime_label(self._prev_ime or prev)
            return ("✓ 已切到 PhoneHub 输入法%s%s"
                    % ("（原：%s）" % label if label else "", late), True)
        if to == "prev":
            if prev:
                self._prev_ime = prev
            label = _ime_label(prev or self._prev_ime)
            self._ime_state = "prev"
            self._refresh_ime_btn()
            return ("✓ 已切回 %s%s" % (label or "原有输入法", late), True)
        # ---- 没有 to 字段（老 APK / 异常）----
        if not ok and "no_permission" in low:
            # 手机端没有 WRITE_SECURE_SETTINGS：文案说清楚，并自动走 adb 兜底
            self._update_cmd_status("手机端没有改输入法的权限 → 改用 adb…%s" % late, None)
            self._ime_adb_fallback()
            return ("", None)          # 状态行已由上面那句接管
        if ok:
            # 手机端只说"成功"（老 APK）：乐观按"切到 PhoneHub"更新按钮
            if self._ime_state in {"unknown", "prev"}:
                self._ime_state = "phonehub"
                self._refresh_ime_btn()
            extra = "" if msg in ("", "already:true") else "（%s）" % msg
            return ("✓ 切换输入法成功%s%s" % (extra, late), True)
        return ("✗ 切换输入法失败%s：%s" % (late, msg or "未知原因"), False)


    def _send_volume(self):
        self._send("set_volume", {"volume": self.vol_slider.value()})

    def _toggle_mute(self):
        # 文字翻转只是乐观显示；真实状态以手机回传的 muted 为准（set_phone_muted）
        self._phone_muted = not self._phone_muted
        self.mute_btn.setText("取消静音" if self._phone_muted else "静音")
        self._send("vol_mute")

    def _send_text_to_phone(self):
        """把输入框里的整段文字发到手机（走 PhoneHub 输入法 commitText）。"""
        text = (self.text_input.text() or "")
        if not text:
            self._update_cmd_status("输入框是空的", False)
            return
        # 整段文本一次下发：手机端 commitText(text, 1) 追加到当前光标处
        self._send("key", {"key": text, "mods": []})
        self.text_input.clear()
        # 让焦点留在输入框，方便连续输入
        try:
            self.text_input.setFocus()
        except Exception:
            pass

    def _switch_ime(self):
        """「切换输入法」按钮 —— **两态**（#4，2026-10-26 用户要求）。

        用户原话：「切到 PhoneHub 输入法后，按钮应变成『切换回原有输入法』」。

        分工（和 phone-ui 在 Round2 定的契约）：
          · **主路 = 手机端**：只发一条 `ime_switch`。手机自己记着"切过来之前是哪个
            输入法"（`ime_prefs/ime_prev_default`），当前是 PhoneHubIME 就切回它、
            否则先记下当前再切到 PhoneHubIME。回执 `msg` 里带
            `to=phonehub|prev;prev=<id>`，本函数按它更新按钮文字。
          · **兜底 = adb**：只有回执明确 `no_permission`（手机端没有
            WRITE_SECURE_SETTINGS、改不了默认输入法）时，才起后台线程用工程内 adb
            去 `ime set`（R1 已线程化，不会卡 UI）。
          · `no_prev_ime`（手机没记录到"原来的输入法"）单独一句话，不和"切换失败"混。
        """
        now = time.monotonic()
        left = 1.5 - (now - getattr(self, "_ime_click_ts", 0.0))
        if left > 0:
            self._update_cmd_status("刚点过，等手机回执…", None)
            return
        self._ime_click_ts = now
        # 状态行的"已发送/成功/失败/无响应"全由回执通道（_send + on_cmd_result）负责
        self._send("ime_switch")

    def _ime_adb_fallback(self):
        """手机端回执 `no_permission` 时的兜底：用 adb 直接改默认输入法（后台线程）。"""
        if self._ime_busy:
            self._update_cmd_status("正在用 adb 切换输入法…（上一次还没结束）", None)
            return
        self._ime_busy = True
        want_back = (self._ime_state == "phonehub")
        self._update_cmd_status(
            "手机端没有权限 → 改用 adb %s…" % ("切回原输入法" if want_back else "切到 PhoneHub 输入法"),
            None)
        threading.Thread(target=self._ime_switch_worker, args=(want_back,), daemon=True).start()

    def _ime_switch_worker(self, want_back=False):
        """后台线程：只做阻塞的 adb 动作，**不碰任何控件**。

        结果通过 `ime_done` 信号交回主线程（Qt 自动 QueuedConnection）。
        """
        try:
            res = self._ime_via_adb(want_back)
        except Exception as e:                                   # pragma: no cover
            res = ("adb_unavailable", "")
            try:
                self.manager.log("[控制面板] adb 切换输入法异常: %r" % (e,))
            except Exception:
                pass
        self.ime_done.emit(res)

    def _on_ime_worker_done(self, payload):
        """主线程：落地 adb 兜底的结果（这里是唯一碰控件的地方）。"""
        self._ime_busy = False
        try:
            kind, arg = payload
        except Exception:                                         # pragma: no cover
            return
        arg = arg or ""
        if kind == "to_phonehub":
            if arg and arg != PHONE_IME_ID:
                self._prev_ime = arg
            self._ime_state = "phonehub"
            self._refresh_ime_btn()
            label = _ime_label(self._prev_ime)
            self._update_cmd_status(
                "✓ 已切到 PhoneHub 输入法（adb）" + ("，原：%s" % label if label else ""), True)
        elif kind == "already_phonehub":
            if arg and arg != PHONE_IME_ID:
                self._prev_ime = arg
            self._ime_state = "phonehub"
            self._refresh_ime_btn()
            self._update_cmd_status("手机当前就是 PhoneHub 输入法（adb 核对）", True)
        elif kind == "to_prev":
            self._ime_state = "prev"
            self._prev_ime = arg or self._prev_ime
            self._refresh_ime_btn()
            self._update_cmd_status("✓ 已切回 %s（adb）" % (_ime_label(arg) or arg), True)
        elif kind == "already_prev":
            self._ime_state = "prev"
            self._update_cmd_status("手机当前就是 %s（adb 核对）" % (_ime_label(arg) or arg), True)
        elif kind == "no_prev":
            # ⚠️ 「没有历史输入法」≠「切换失败」：单独一句话（#4 的明确要求）
            self._update_cmd_status(
                "没有可切回的历史输入法：请先在手机上手动选一次别的输入法，再点本按钮", False)
        elif kind == "failed":
            self._update_cmd_status(
                "✗ adb 切换没生效（当前：%s）" % (_ime_label(arg) or arg or "未知"), False)
        else:                       # adb_unavailable
            self._update_cmd_status(
                "✗ adb 不可用，且手机端没有 WRITE_SECURE_SETTINGS —— 请在手机上手动选输入法", False)

    def _ime_via_adb(self, want_back=False):
        """用工程内 adb 改手机默认输入法（**兜底路径**，只在手机端 no_permission 时用）。

        @param want_back True=切回 `self._prev_ime`；False=切到 PhoneHubIME
        @return (kind, detail)：
            ("to_phonehub", 原输入法id) / ("already_phonehub", 当前id) /
            ("to_prev", 目标id) / ("already_prev", 当前id) /
            ("no_prev", "") / ("failed", 当前id) / ("adb_unavailable", "")

        ⚠️ 本函数是**阻塞**的（最多 4 次子进程，上限约 29s），只能在后台线程调
        —— 见 `_ime_switch_worker`。另外必须带 `creationflags=_CREATE_NO_WINDOW`，
        否则 pythonw 主程序里会闪黑框（R2）。
        """
        try:
            from toolpaths import ADB as adb_exe
        except Exception:
            adb_exe = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                                   "adb", "adb.exe")
        if not adb_exe or not os.path.exists(adb_exe):
            return ("adb_unavailable", "")

        def _sh(*args):
            r = subprocess.run([adb_exe, "shell"] + list(args),
                               capture_output=True, text=True, timeout=8,
                               creationflags=_CREATE_NO_WINDOW)
            return (r.stdout or "").strip()

        try:
            dev = subprocess.run([adb_exe, "devices"], capture_output=True,
                                 text=True, timeout=5,
                                 creationflags=_CREATE_NO_WINDOW).stdout
            dev = dev.replace("offline", "").replace("unauthorized", "")
            if "device" not in dev:
                return ("adb_unavailable", "")
            cur = _sh("settings", "get", "secure", "default_input_method")
            if not want_back:
                if cur == PHONE_IME_ID:
                    return ("already_phonehub", cur)
                _sh("ime", "enable", PHONE_IME_ID)
                _sh("ime", "set", PHONE_IME_ID)
                now = _sh("settings", "get", "secure", "default_input_method")
                if now == PHONE_IME_ID:
                    return ("to_phonehub", cur)      # cur = 切之前那个（可能为空）
                return ("failed", now)
            # ---- 切回原有输入法 ----
            target = (getattr(self, "_prev_ime", "") or "").strip()
            if not target:
                return ("no_prev", "")
            if cur == target:
                return ("already_prev", cur)
            _sh("ime", "enable", target)
            _sh("ime", "set", target)
            now = _sh("settings", "get", "secure", "default_input_method")
            if now == target:
                return ("to_prev", target)
            return ("failed", now)
        except Exception:
            return ("adb_unavailable", "")


    def set_volume_max(self, vmax):
        """手机端上报的媒体音量满格值（有的 ROM 是 15，有的是 25/30）。"""
        try:
            vmax = int(vmax)
        except Exception:
            return
        if vmax <= 0 or vmax == self.vol_slider.maximum():
            return
        self.vol_slider.setRange(0, vmax)
        self.vol_slider.setValue(min(self.vol_slider.value(), vmax))

    def set_phone_volume(self, v):
        """手机端同步过来的音量（拖动中不覆盖用户操作）。"""
        if self.vol_slider.isSliderDown():
            return
        try:
            v = int(v)
            self.vol_slider.setValue(min(v, self.vol_slider.maximum()))
            self.vol_value.setText(str(v))
        except Exception:
            pass

    def set_phone_muted(self, muted):
        self._phone_muted = bool(muted)
        self.mute_btn.setText("取消静音" if muted else "静音")


# ==================================================================== 中上：正在播放
class NowPlayingCard(QWidget):
    """正在播放：封面虚化做背景，封面在左；右侧上半歌曲信息、下半 ⏮⏯⏭。

    背景处理（关键在「看得清」）：
      1. 封面缩到很小再放大回来 → 得到廉价但自然的模糊（比 QGraphicsBlurEffect 快得多）
      2. 上面**必须**再压一层暗色渐变蒙版：封面色浅时白字会糊掉
      3. 文字再加一层黑色阴影，双保险
    """

    def __init__(self, manager, parent=None):
        super().__init__(parent)
        self.manager = manager
        self._cover_src = None        # 原始封面 QPixmap（重新模糊用）
        self._bg_cache = None         # 缓存的模糊背景（尺寸变化才重算）
        self._bg_size = None
        # 固定高度 + 固定竖直策略 → 在中间栏里钉死，通知变多变少都不会挤动它
        self.setFixedHeight(104)
        self.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Fixed)

        lay = QHBoxLayout(self)
        lay.setContentsMargins(12, 10, 12, 10)
        lay.setSpacing(12)

        # ---- 左：封面 ----
        self.cover = QLabel(self)
        self.cover.setFixedSize(72, 72)
        self.cover.setAlignment(Qt.AlignCenter)
        self.cover.setStyleSheet("background: rgba(255,255,255,26); border-radius: 8px;")
        self.cover.setText("♪")
        lay.addWidget(self.cover, 0, Qt.AlignVCenter)

        # ---- 右：上信息 / 下控制键 ----
        right = QVBoxLayout()
        right.setContentsMargins(0, 0, 0, 0)
        right.setSpacing(4)
        right.addStretch(1)

        self.title = StrongBodyLabel("未在播放", self)
        self.title.setWordWrap(False)
        self._shadow(self.title)
        right.addWidget(self.title)

        self.sub = CaptionLabel("", self)
        self._shadow(self.sub)
        right.addWidget(self.sub)

        ctrl = QHBoxLayout()
        ctrl.setContentsMargins(0, 2, 0, 0)
        ctrl.setSpacing(8)
        # 手机同款矢量图标（不再是 ⏮⏯⏭ 文字符号）
        self.btn_prev = IconButton("prev", lambda: self._send("media_prev"), self,
                                   box=32, size=16)
        self.btn_play = IconButton("play", lambda: self._send("media_play_pause"), self,
                                   box=32, size=16)
        self.btn_next = IconButton("next", lambda: self._send("media_next"), self,
                                   box=32, size=16)
        for b in (self.btn_prev, self.btn_play, self.btn_next):
            ctrl.addWidget(b)
        ctrl.addStretch(1)
        right.addLayout(ctrl)
        right.addStretch(1)

        lay.addLayout(right, 1)

    @staticmethod
    def _shadow(w):
        e = QGraphicsDropShadowEffect(w)
        e.setBlurRadius(6)
        e.setOffset(0, 1)
        e.setColor(QColor(0, 0, 0, 220))
        w.setGraphicsEffect(e)

    def _send(self, cmd):
        """下发媒体键。

        2026-10-25（#20）：优先走 ControlPanel 注入的 `status_cb`（带回执/无响应提示），
        这样媒体键也能在左栏状态行看到"成功/失败原因"，不再点了没反应没痕迹。
        """
        try:
            cb = getattr(self, "status_cb", None)
            if cb is not None:
                cb(cmd)
            else:
                self.manager.send_command(cmd)
            # 留一条桌面侧痕迹：手机端日志只在"真的收到并执行"时才有记录，
            # 出问题时要能区分「没发出去」和「发出去手机没执行」。
            try:
                self.manager.log("[控制面板] 下发媒体键: %s" % cmd)
            except Exception:
                pass
        except Exception:
            pass

    # ---------- 数据 ----------
    def set_now_playing(self, info):
        """info: {title, artist, album, thumbnail(base64), playing}"""
        info = info or {}
        title = (info.get("title") or "").strip()
        artist = (info.get("artist") or "").strip()
        album = (info.get("album") or "").strip()
        if not title:
            self.title.setText("未在播放")
            self.sub.setText("")
            self.cover.setPixmap(QPixmap())
            self.cover.setText("♪")
            self._cover_src = None
            self.btn_play.set_icon("play")
            self._rebuild_bg()
            return
        self.title.setText(title)
        bits = [b for b in (artist, album) if b]
        self.sub.setText(" · ".join(bits))
        self.btn_play.set_icon("pause" if info.get("playing") else "play")

        thumb = info.get("thumbnail") or ""
        pm = self._decode_cover(thumb)
        if pm is not None:
            self._cover_src = pm
            self.cover.setText("")
            self.cover.setPixmap(_fit_cover(pm, self.cover.width(), self.cover.height()))
        elif not thumb:
            # 手机只在**换曲目**时才发封面（同曲目的播放/暂停/进度变化不发，省流量）。
            # 所以这里收到空 thumbnail 时**必须保留上一张**，不能清掉 ——
            # 否则每次暂停/继续都会把封面弄没。
            pass
        else:
            # 有 thumbnail 但解不出来 → 当作没有封面
            self._cover_src = None
            self.cover.setPixmap(QPixmap())
            self.cover.setText("♪")
        self._rebuild_bg()

    @staticmethod
    def _decode_cover(b64):
        if not b64:
            return None
        try:
            raw = base64.b64decode(b64)
            img = QImage.fromData(raw)
            return QPixmap.fromImage(img) if not img.isNull() else None
        except Exception:
            return None

    # ---------- 背景：模糊 + 暗色蒙版 ----------
    def _rebuild_bg(self):
        self._bg_cache = None
        self.update()

    def resizeEvent(self, ev):
        super().resizeEvent(ev)
        self._bg_cache = None

    def _make_bg(self):
        w, h = max(self.width(), 1), max(self.height(), 1)
        pm = QPixmap(w, h)
        base = _c().get("card") or "#1C2026"
        pm.fill(QColor(base))
        if self._cover_src is not None:
            p = QPainter(pm)
            # 缩小再放大 = 廉价模糊（CoverFill 铺满，不裁出黑边）
            small = self._cover_src.scaled(max(w // 24, 8), max(h // 24, 8),
                                           Qt.IgnoreAspectRatio, Qt.SmoothTransformation)
            p.drawPixmap(0, 0, small.scaled(w, h, Qt.IgnoreAspectRatio,
                                            Qt.SmoothTransformation))
            p.end()
        # 暗色蒙版：左浓右淡（左上是封面，右侧要放文字，越往右越需要压暗保证可读）
        p = QPainter(pm)
        g = QLinearGradient(0, 0, w, 0)
        g.setColorAt(0.0, QColor(0, 0, 0, 120))
        g.setColorAt(1.0, QColor(0, 0, 0, 205))
        p.fillRect(0, 0, w, h, g)
        p.end()
        return pm

    def paintEvent(self, ev):
        if self._bg_cache is None or self._bg_size != (self.width(), self.height()):
            self._bg_cache = self._make_bg()
            self._bg_size = (self.width(), self.height())
        p = QPainter(self)
        path = QPainterPath()
        path.addRoundedRect(QRectF(0, 0, self.width(), self.height()), 8, 8)
        p.setClipPath(path)
        p.drawPixmap(0, 0, self._bg_cache)
        p.end()


# ==================================================================== 中下：通知
class NotifPanel(QWidget):
    """手机当前通知：**全部显示 + 常驻滚动条，永不折叠**（2026-10-07 用户要求）。

    ## 这之前经历了三代，别再改回去

    1. `NOTIF_COLLAPSED_MAX = 3` 写死 —— 通知正文有长有短，3 条可能只占半屏，
       也可能把面板撑爆（用户反馈"全堆一块"）。
    2. 按窗口高度动态算能放几条 + 「展开（剩 N 条）」按钮 —— 逻辑是一整套
       高度预算 + 布局稳定后二次重算 + 按钮态同步，期间踩过三个坑
       （预算算错只剩 1 条 / 按钮显隐被 `_apply_visibility` 覆盖 /
        resizeEvent 收不到窗口变化）。
    3. **当前**：用户明确要求「永不折叠，也带上滚动条」。
       全部通知都渲染，超出部分由常驻纵向滚动条承担。

    第 3 种最简单的实现反而最稳 —— 前两代那些复杂逻辑全部不需要了。

    没有通知时**整块隐藏**（需求明确不要显示"无"）。
    """

    def __init__(self, manager, parent=None):
        super().__init__(parent)
        self.manager = manager
        self.active = {}                 # key -> notif
        self._notif_access = None        # None=还不知道；False=手机没开通知使用权
        # ---- #3（2026-10-26）：限流 + 状态机 ----
        # 用户原话：「手机端未授权时无法显示任何内容或很慢；点一下刷新闪过去一堆不知名窗口」。
        # 三个真因（都在本类内，已按代码路径核实）：
        #   ① `_notif_access` 初始是 None，而 `_apply_visibility()` 在 None 时把**整块**隐藏
        #      → 面板刚打开（首次创建，还没收到手机的 status 上报）时**连"未授权"提示都没有**，
        #      用户看到的就是"没有内容"；手机的 status 是 5 秒一轮，所以"很慢"。
        #   ② 已知未授权时点「刷新」仍然下发 `get_active_notifications`，白等 3 秒超时 → 更慢。
        #   ③ 「去授予」没有冷却：用户连点 → 手机端反复 `startActivity(通知使用权设置页)`
        #      → 手机上（投屏窗口里）**反复闪系统设置页** = "一堆不知名窗口"。
        self._last_refresh_ts = 0.0      # 上次**手动**点「刷新」下发命令的时刻（30s 节流）
        self._last_auto_ts = 0.0         # 上次**打开面板自动**探测权限的时刻（独立节流）
        self._last_perm_ts = 0.0         # 上次「去授予」的时刻（3s 冷却）
        self._perm_busy_until = 0.0      # 「去授予」按钮禁用截止时刻

        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(6)

        head = QHBoxLayout()
        head.setSpacing(6)
        self.head_label = SubtitleLabel("通知", self)
        head.addWidget(self.head_label)
        # 刷新按钮（2026-10-07 用户要求：放在「通知」文字右边）
        # ⚠️ 必须放 addStretch **之前**，才是紧跟在标题右边；放后面会被
        # stretch 推到最右端去。
        self.refresh_btn = _btn(self, "刷新", self._refresh_notifications, height=24)
        self.refresh_btn.setFixedWidth(52)
        self.refresh_btn.setSizePolicy(QSizePolicy.Fixed, QSizePolicy.Fixed)
        self.refresh_btn.setToolTip("重新拉取手机当前所有通知")
        head.addWidget(self.refresh_btn)
        head.addStretch(1)
        lay.addLayout(head)

        # ---- 权限未授予时的提示条（手机没开通知使用权 → 永远收不到通知）----
        # 用户要求：「通知如果检测到无法获取，就提示授予权限」
        self.perm_row = CardWidget(self)
        pl = QHBoxLayout(self.perm_row)
        pl.setContentsMargins(10, 8, 10, 8)
        pl.setSpacing(8)
        self.perm_label = BodyLabel("未授予通知使用权，收不到手机通知", self.perm_row)
        self.perm_label.setWordWrap(True)
        pl.addWidget(self.perm_label, 1)
        self.perm_btn = _btn(self.perm_row, "去手机授予", self._request_perm, height=26)
        self.perm_btn.setFixedWidth(88)
        # 文案自解释（#3）：用户会把"手机跳设置页"误当成"电脑弹了一堆窗口"
        self.perm_btn.setToolTip("会让手机跳到「通知使用权」设置页，然后在里面开启 PhoneHub")
        pl.addWidget(self.perm_btn)
        self.perm_row.setVisible(False)
        lay.addWidget(self.perm_row)

        self.scroll = QScrollArea(self)
        self.scroll.setWidgetResizable(True)
        self.scroll.setFrameShape(QFrame.NoFrame)
        self.scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarAlwaysOff)
        # ⚠️ 纵向**常驻**滚动条：用户要求「永不折叠，也带上滚动条」。
        # 默认 ScrollBarAsNeeded 只在溢出时才出现 —— 通知少的时候看不到这条，
        # 用户会以为"就这么多"。常驻能明确表达"下面还有，往下滚"。
        self.scroll.setVerticalScrollBarPolicy(Qt.ScrollBarAlwaysOn)
        self.body = QWidget(self.scroll)
        self.body_lay = QVBoxLayout(self.body)
        self.body_lay.setContentsMargins(0, 0, 0, 0)
        self.body_lay.setSpacing(6)
        self.body_lay.addStretch(1)
        self.scroll.setWidget(self.body)
        lay.addWidget(self.scroll, 1)

        # #3（2026-10-26）：构造完先按"状态未知"摆一次 —— 以前这里直接
        # `setVisible(False)`，于是面板刚打开、手机还没上报 notif_access 的那几秒里
        # **整块通知区连提示条都不显示**（用户："未授权时无法显示任何内容"）。
        # 现在未知状态显示「正在检查手机通知权限…」，一旦手机上报就自动切换。
        self._apply_visibility()

    # ---------- 数据 ----------
    def on_notification(self, n):
        """收到一条通知的新增/更新/删除。**增量刷新**（2026-10-07）。

        原来每次都 `_rebuild()` 全量销毁重建所有卡片 —— 实测新增一条时原有卡片的
        Qt 对象 id 全部换新。表现就是：整列闪一下、滚动位置被重置、已展开的
        回复框状态丢失。用户反馈"不会实时添加或删除"就是这个手感。

        现在只动真正变化的那一条：新的建卡片、删的移除卡片、内容变了的重建它，
        **没变的卡片对象原地保留**（滚动位置和展开状态都保住）。
        """
        n = n or {}
        key = self._key_of(n)
        if n.get("cleared"):
            if key in self.active:              # 不在列表里的删除直接忽略
                self.active.pop(key, None)
                self._sync_cards()
        else:
            if self.active.get(key) != n:       # 内容没变就别动界面
                self.active[key] = n
                self._sync_cards(dirty={key})   # 这条要重建（内容变了）

    @staticmethod
    def _key_of(nf):
        """通知的唯一标识：优先用 key，其次 sbn_id，最后退回内容拼。"""
        nf = nf or {}
        return (nf.get("key") or nf.get("sbn_id")
                or "%s|%s|%s" % (nf.get("package", ""), nf.get("title", ""),
                                 nf.get("text", "")))

    def _cards(self):
        """当前列表里所有通知卡片（跳过末尾那个 stretch）。"""
        out = []
        for i in range(self.body_lay.count()):
            w = self.body_lay.itemAt(i).widget()
            if w is not None:
                out.append(w)
        return out

    def _sync_cards(self, dirty=None):
        """把界面刷成 `self.active` 的当前内容，**复用没变的卡片**。

        `dirty` 是本次"内容变了、必须重建"的 key 集合。**不传就全部复用**
        （用于纯增删、或调用方确认内容都没变）。

        算法（保持列表顺序 =通知到达顺序）：
          1. 记下现有卡片及其 key；
          2. 删掉 `active` 里已经没有的 key 对应的卡片；
          3. 按 `active` 的顺序逐个 insertWidget —— Qt 会把已存在的控件搬过去，
             搬动不会重建对象（内部 reparent），所以未变的卡片毫发无损；
          4. 末尾补 stretch。

        注意 step 3 用 `insertWidget` 而不是"先全取出再插回"：后者每插一次
        都会触发一次 relayout，几十条通知时明显卡。前者只搬必要的。
        """
        items = list(self.active.values())
        self.head_label.setText("通知（%d）" % len(items) if items else "通知")

        # 1) 现有卡片：key -> widget
        existing = {}
        for w in self._cards():
            k = getattr(w, "_notif_key", None)
            if k is not None:
                existing[k] = w

        # 2) 该删的删掉（setParent(None) 是必须的，否则 widget 仍算在 layout 里）
        #    ⚠️ 不能一边遍历 existing 一边 pop —— "dictionary changed size during
        #    iteration"。先收集要删的，再统一删。
        wanted = {self._key_of(nf) for nf in items}
        dirty = set(dirty or ())
        # 该删的（key 已不在 active 里）+ 该重建的（内容变了）
        doomed = [(k, w) for k, w in existing.items()
                  if k not in wanted or k in dirty]
        for k, w in doomed:
            existing.pop(k, None)      # 从 existing 移除 → 下面会重新建
            self.body_lay.removeWidget(w)
            w.setParent(None)
            w.deleteLater()

        # 3) 按 active 顺序摆位。insertWidget 会搬运已有控件，不重建对象。
        #    ⚠️ 摆位前必须先把末尾那个 stretch 摘掉 —— 否则 insertWidget(idx, ...)
        #    会把卡片插到 stretch **后面**，列表底部多出一段空白。
        #    （判断要用 itemAt(i) 是不是 QLayoutItem/它的 widget() 为 None，
        #     不能调 it.isWidget() —— QSpacerItem 没有这个方法，会 AttributeError。）
        while self.body_lay.count():
            it = self.body_lay.takeAt(self.body_lay.count() - 1)
            if it.widget() is not None:
                # 误伤：卡片不该在这里（说明上面漏了），放回去
                self.body_lay.addItem(it)
                break
        for idx, nf in enumerate(items):
            key = self._key_of(nf)
            w = existing.get(key)
            if w is None:
                w = self._make_card(nf)
            self.body_lay.insertWidget(idx, w)

        # 4) 末尾补一个 stretch（卡片全部摆好之后再加，别挡在卡片后面）
        self.body_lay.addStretch(1)

        self._apply_visibility()

    def set_notif_access(self, ok):
        """手机上报的通知使用权状态（False → 显示「去授予」提示条）。"""
        self._notif_access = bool(ok)
        self._apply_visibility()

    # ---------- #3：未授权/未知时的空状态 + 限流 ----------
    def _perm_texts(self):
        """按当前已知状态给出（提示文案, 按钮文案）。

        `_notif_access` 三态：
          None  → **还不知道**（面板刚打开、手机还没上报）→ 立刻给"正在检查"，别整块隐藏；
          False → 明确未授权 → 告诉用户点哪儿开；
          True  → 已授权，提示条隐藏（没通知时整块也隐藏，遵循"别显示无"的要求）。
        """
        if self._notif_access is False:
            return ("手机未授予通知使用权 —— 点右边按钮，手机会跳到「通知使用权」设置页，"
                    "在里面把 PhoneHub 打开",
                    "去手机授予")
        return ("正在检查手机通知权限…（也可以点「刷新」立刻检查）", "刷新")

    def ensure_state(self, max_age=30.0):
        """面板打开/切回来时调一次：**只在状态未知时**问一遍手机（30s 节流）。

        为什么不是每次打开都发：手机的 status 上报是 5 秒一轮、本来就带
        `notif_access`；若每次进面板都发一轮 `get_active_notifications`，
        未授权时每条都要等回执（旧实现还会 3 秒超时）→ 用户感觉"很慢/一直在转"。
        这里只在**真的不知道**时发一次，且 30 秒内不重复。
        """
        if self._notif_access is not None:
            return False
        now = time.monotonic()
        # ⚠️ 自动探测用**独立**的时间戳：不能占用手动「刷新」的 30 秒配额，
        #    否则用户一打开面板就点了刷新，会被自己的自动探测节流掉（很突兀）。
        if now - self._last_auto_ts < max_age:
            return False
        self._last_auto_ts = now
        self._log("[通知] 状态未知 → 打开面板时问一次手机（30s 节流）")
        self._send_cmd("get_active_notifications")
        return True

    def _send_cmd(self, cmd):
        """统一出口：优先走带回执的通道（`send_cb`），没有就直接用 manager。"""
        cb = getattr(self, "send_cb", None)
        if cb is not None:
            cb(cmd)
        else:
            self.manager.send_command(cmd)

    def _refresh_notifications(self):
        """点「刷新」：主动向手机要一遍当前所有活动通知。

        为什么需要：手机端平时只在 `onNotificationPosted`（新增/更新）时上报，
        `onNotificationRemoved` 之外的"静默变化"（比如通知在手机里被系统回收、
        App 重启后没重新 post）电脑端永远不知道。手动拉一次能兜住。

        刷新**不清空现有列表**：手机会逐条重发，重复的 key 由 `_sync_cards`
        原地更新（不重建），所以看起来只是内容刷新，不会闪。

        ⚠️ 2026-10-26（#3）加了两道闸：
          ① **已知未授权就直接给结论**，不再白发一条命令等 3 秒超时（"很慢"的一半原因）；
          ② **30 秒节流**：连点刷新不会每次都下发（否则自己把自己刷成"无响应"）。
        """
        now = time.monotonic()
        # 诊断日志（#3）：用户复现"刷新很慢/闪窗口"时，能对齐 PC 发了几次、手机回了几次。
        self._log("[通知] 刷新点击 notif_access=%s（30s 节流）" % self._notif_access)
        if self._notif_access is False:
            # 已知未授权：立刻出结论 + 把「去授予」摆到用户眼前，**不发命令**
            self._apply_visibility()
            self._flash("手机未授予通知使用权")
            try:
                self.perm_btn.setFocus()
            except Exception:
                pass
            return
        left = 30.0 - (now - self._last_refresh_ts)
        if left > 0:
            self._flash("刚刷新过，%.0f 秒后才能再刷" % max(left, 1.0))
            return
        self._last_refresh_ts = now
        self._log("[通知] 手动刷新")
        try:
            # 走带回执的通道：手机端没给通知使用权时会回 ok=false + no_notif_access，
            # 左栏状态行直接显示原因（#20：不再把用户弹到系统设置页）。
            self._send_cmd("get_active_notifications")
            self._flash("已请求刷新")
        except Exception as e:
            self._log("[通知] 刷新下发失败: %s" % e)
            self._flash("刷新失败")

    def _request_perm(self):
        """让手机跳到系统的「通知使用权」设置页。

        手机端已有 `request_notif_permission` 指令做这件事（会 startActivity 到
        ACTION_NOTIFICATION_LISTENER_SETTINGS），这里直接复用，不另造一套。

        ⚠️ 2026-10-26（#3）：**必须冷却**。以前连点几次 → 手机连开好几个设置页，
        在投屏窗口里就是用户说的"闪过去一堆不知名窗口"。现在 3 秒冷却 + 期间按钮禁用，
        并明确提示"请看手机屏幕"。
        """
        now = time.monotonic()
        if now < self._perm_busy_until:
            self._flash("已请求过了，请看手机屏幕")
            return
        self._perm_busy_until = now + 3.0
        self._last_perm_ts = now
        try:
            self.perm_btn.setEnabled(False)
            QTimer.singleShot(3000, lambda: self.perm_btn.setEnabled(True))
        except Exception:
            pass
        try:
            self._send_cmd("request_notif_permission")
            self._flash("已请求：请在手机上打开 PhoneHub")
        except Exception as e:
            self._log("[通知] 授权请求下发失败: %s" % e)
            self._flash("请求失败")

    def _apply_visibility(self):
        denied = self._notif_access is False
        unknown = self._notif_access is None
        n = len(self.active)
        # 提示条：未授权 → 「去授予」；未知 → 「正在检查…」+「刷新」（#3：别整块隐藏）
        show_perm = denied or unknown
        if show_perm:
            text, btn = self._perm_texts()
            try:
                self.perm_label.setText(text)
                self.perm_btn.setText(btn)
            except Exception:
                pass
        self.perm_row.setVisible(show_perm)
        self.scroll.setVisible(not show_perm)
        # ⚠️ 「展开/收起」按钮的显隐**不在这里管**：它取决于「实测折叠后剩几条」，
        #    只有 _rebuild() 算得出来。这里再 setVisible 会把它覆盖掉（曾导致
        #    明明折叠了却不出现按钮）。_rebuild 末尾会调本方法，所以顺序无害。
        # 没权限/未知 → 整块留着（要显示提示条）；已授权但没通知 → 整块隐藏（"别显示无"）
        self.setVisible(show_perm or n > 0)

    def _rebuild(self):
        """全量重建通知列表（保留是为了自检/清空后手动调用）。

        正常路径走 `on_notification` → `_sync_cards`（增量，只动变化的那一条）。
        这个方法给「一次性刷全部」用；同样走 `_sync_cards` 以保证只有一份逻辑。
        """
        self._sync_cards()

    @staticmethod
    def _decode_thumb(b64):
        """通知缩略图 base64 -> QPixmap；取不到/解不开返回 None。"""
        if not b64:
            return None
        try:
            raw = base64.b64decode(b64)
            img = QImage.fromData(raw)
            if img.isNull():
                return None
            return QPixmap.fromImage(img)
        except Exception:
            return None

    def _make_card(self, nf):
        card = CardWidget(self.body)
        # 把通知 key 记在卡片上：`_sync_cards` 靠它认出"这条是原来那条"，
        # 从而复用控件而不是重建（增量更新的关键）。
        card._notif_key = self._key_of(nf)
        cl = QVBoxLayout(card)
        cl.setContentsMargins(10, 8, 10, 8)
        cl.setSpacing(2)
        app = nf.get("app_name") or (nf.get("package", "") or "").split(".")[-1]

        # ---- 缩略图（2026-10-07 新增）----
        # 手机端以前**完全没取**notification.largeIcon，所以每条都是纯文字。
        # 现在手机端压到 96px 上行，这里解码后塞进左侧 32px 的圆角小图。
        thumb_b64 = nf.get("thumbnail") or ""
        head = QHBoxLayout()
        head.setSpacing(8)
        pm_thumb = self._decode_thumb(thumb_b64)
        if pm_thumb is not None:
            ic = QLabel(card)
            ic.setFixedSize(32, 32)
            ic.setScaledContents(True)
            ic.setPixmap(pm_thumb)
            ic.setStyleSheet("background: rgba(255,255,255,26); border-radius: 6px;")
            head.addWidget(ic, 0)
        head.addWidget(CaptionLabel(app, card))
        head.addStretch(1)
        head.addWidget(CaptionLabel(nf.get("time_str") or "", card))
        cl.addLayout(head)
        t = StrongBodyLabel(nf.get("title") or "(无标题)", card)
        t.setWordWrap(True)
        cl.addWidget(t)
        text = nf.get("text") or ""
        if text:
            b = BodyLabel(text, card)
            b.setWordWrap(True)
            cl.addWidget(b)

        # ---- 交互：左键打开、右键删除（2026-10-07 用户要求，对齐手机原生通知）----
        #需求原话：「支持单击进入，右键删除，就和手机上原本的通知一样」。
        # 用 Qt 的标准交互约定（QContextMenuEvent / 右键），不要自造手势。
        card.setCursor(Qt.PointingHandCursor)
        card.setToolTip("左键打开这条通知 · 右键在手机上删除")
        # 整个卡片（含里面的 label）都要能点：label 默认会吃掉鼠标事件
        for child in card.findChildren(QWidget):
            child.setCursor(Qt.PointingHandCursor)
            child.mousePressEvent = self._make_card_click(nf, child)
        card.mousePressEvent = self._make_card_click(nf, card)
        return card

    def _make_card_click(self, nf, target):
        """给卡片（或其子控件）装鼠标处理器：左键打开 / 右键弹菜单。

        返回一个可赋给 `mousePressEvent` 的函数（Qt 只看签名 `ev`），
        闭包带上这条通知的数据。

        ⚠️ 右键**不能直接删**（2026-10-07 用户要求「右键弹出菜单选择删除」）：
        右键是「可能误触」的手势，直接删不可撤销。改成弹标准 Qt 右键菜单，
        菜单项：打开 / 在手机上删除。
        """
        def _on_press(ev):
            btn = ev.button()
            if btn == Qt.RightButton:
                self._show_card_menu(nf, target, ev.globalPos())
                ev.accept()
                return
            if btn == Qt.LeftButton:
                self._open_notification(nf)
                ev.accept()
                return
            ev.accept()      # 中键等：什么都不做，别继续往下传
        return _on_press

    def _log(self, msg):
        """写一条日志（这个类里到处在用，别再 except: pass 把问题吞了）。"""
        try:
            self.manager.log(msg)
        except Exception:
            pass

    def _open_notification(self, nf):
        """打开手机上的这条通知（优先展开通知内容，退回打开应用）。"""
        pkg = nf.get("package") or ""
        key = nf.get("key") or ""
        # ⚠️ 以前这里是 `except: pass`，失败时一点痕迹都不留 ——
        # 用户报"点了没反应"时完全无从查证。凡是发指令都记一条日志。
        self._log("[通知] 点击打开: pkg=%s key=%s" % (pkg, key))
        if not pkg:
            self._flash("这条通知没有包名，无法打开")
            return
        try:
            cb = getattr(self, "send_cb", None)
            if cb is not None:
                cb("open_notification", {"pkg": pkg, "key": key})
            else:
                self.manager.send_command("open_notification", {"pkg": pkg, "key": key})
        except Exception as e:
            self._log("[通知] 打开下发失败: %s" % e)
            self._flash("打开失败")

    def _delete_notification(self, nf):
        """在手机上真的删掉这条通知（不是只删面板里的卡片）。

        只删面板卡片会出现「面板没了、手机上还在」的错觉 —— 用户要的是
        两边都清掉。手机端确认删除后会回一条 cleared 通告，面板随之移除卡片。
        """
        key = nf.get("key") or ""
        pkg = nf.get("package") or ""
        self._log("[通知] 请求删除: pkg=%s key=%s" % (pkg, key))
        if not key and not pkg:
            self._flash("这条通知无法定位")
            return
        try:
            payload = {
                "key": key, "pkg": pkg,
                "tag": nf.get("sbn_tag") or "",
                "id": int(nf.get("sbn_id") or 0),
            }
            cb = getattr(self, "send_cb", None)
            if cb is not None:
                cb("cancel_notification", payload)
            else:
                self.manager.send_command("cancel_notification", payload)
            self._flash("已在手机上删除")
        except Exception as e:
            self._log("[通知] 删除下发失败: %s" % e)
            self._flash("删除失败")

    def _show_card_menu(self, nf, target, global_pos):
        """弹通知卡片的右键菜单（标准 Qt QMenu，跟系统风格一致）。"""
        menu = QMenu(target)
        act_open = menu.addAction("打开")
        act_open.triggered.connect(lambda: self._open_notification(nf))
        menu.addSeparator()
        act_del = menu.addAction("在手机上删除")
        act_del.triggered.connect(lambda: self._delete_notification(nf))
        menu.exec_(global_pos)

    def _flash(self, msg, secs=2.0):
        """在标题行闪一下提示（通知区没有别的提示通道）。

        借用 head_label 显示 N 秒后改回"通知（N）"—— 不引入新的浮层，
        免得为一个提示多写一套生命周期。
        """
        try:
            self.head_label.setText(msg)
            QTimer.singleShot(int(secs * 1000), self._restore_head)
        except Exception:
            pass

    def _restore_head(self):
        try:
            n = len(self.active)
            self.head_label.setText("通知（%d）" % n if n else "通知")
        except Exception:
            pass


# ==================================================================== 右侧：应用启动器
class AppLauncher(QWidget):
    """应用启动器：搜索框在上，下面只列**可启动**的应用，点击直接启动。

    ⚠️ 用 `launchable` 字段过滤：手机上报的 app_list 里包含系统服务（没有启动入口），
    那些点了没反应。需求原话：「只要能启动的应用，别管是不是系统的」。
    """

    def __init__(self, manager, parent=None):
        super().__init__(parent)
        self.manager = manager
        self.apps = []                   # [{name, package, launchable, system}]
        self._loaded = False

        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(8)
        lay.addWidget(SubtitleLabel("应用启动器", self))

        self.search = SearchLineEdit(self)
        self.search.setPlaceholderText("搜索应用…")
        self.search.setFixedHeight(30)
        self.search.textChanged.connect(lambda _: self._fill())
        lay.addWidget(self.search)

        self.list = ListWidget(self)
        self.list.itemDoubleClicked.connect(self._on_item)
        self.list.itemClicked.connect(self._on_item)
        lay.addWidget(self.list, 1)

        self.hint = CaptionLabel("点击「刷新」拉取手机应用列表", self)
        lay.addWidget(self.hint)
        self.refresh_btn = _btn(self, "刷新应用列表", self.request, height=28)
        lay.addWidget(self.refresh_btn)

    def request(self):
        self.hint.setText("正在拉取…")
        try:
            self.manager.send_action("app_list_request", {})
        except Exception:
            self.hint.setText("发送失败（未连接？）")

    def on_app_list(self, apps):
        self.apps = [a for a in (apps or []) if a.get("launchable", True)]
        self._loaded = True
        self.hint.setText("共 %d 个可启动应用" % len(self.apps))
        self._fill()

    def _fill(self):
        kw = (self.search.text() or "").strip().lower()
        self.list.clear()
        shown = 0
        for a in self.apps:
            name = a.get("name") or a.get("package", "")
            pkg = a.get("package", "")
            if kw and kw not in name.lower() and kw not in pkg.lower():
                continue
            it = QListWidgetItem(name)
            it.setData(Qt.UserRole, pkg)
            it.setToolTip(pkg)
            self.list.addItem(it)
            shown += 1
            if shown >= 400:             # 防手滑：列表再长也没必要全塞进去
                break

    def _on_item(self, item):
        pkg = item.data(Qt.UserRole)
        if not pkg:
            return
        try:
            cb = getattr(self, "send_cb", None)
            if cb is not None:
                cb("open_app", {"package": pkg})
            else:
                self.manager.send_command("open_app", {"package": pkg})
        except Exception:
            pass


# ==================================================================== 面板本体
class ControlPanel(QWidget):
    """长方形三栏窗口。从主程序打开（投屏页按钮 / 托盘菜单 / 「手机屏幕」窗口的控制面板键）。"""

    def __init__(self, manager, parent=None):
        super().__init__(parent, Qt.Window)
        self.manager = manager
        self.setWindowTitle("PhoneHub 控制面板")
        # 标题栏/任务栏图标（QApplication 上设过会继承；这里显式一次防构造顺序问题）
        try:
            from styles import apply_app_icon
            apply_app_icon(self)
        except Exception:
            pass
        # 2026-10-07 用户反馈「面板太大了」→ 收小一档，并压缩间距
        self.resize(860, 500)
        self.setMinimumSize(720, 400)

        root = QHBoxLayout(self)
        root.setContentsMargins(10, 10, 10, 10)
        root.setSpacing(10)

        self.quick = QuickActions(manager, self)
        # 220 是算出来的下限，不是拍脑袋：2 列时每格 = (220-20边距-6间距)/2 = 97px，
        # 而最宽的「最近任务」9pt 下 68px + QSS 左右 padding 22px = 90px，留 7px 余量。
        # 200 宽时每格只有 87px < 90 → 会截断（用户反馈「文字显示不全」）。
        self.quick.setFixedWidth(220)
        root.addWidget(self.quick)

        mid = QVBoxLayout()
        mid.setContentsMargins(0, 0, 0, 0)
        mid.setSpacing(8)
        # 播放器**固定高度、钉在最上面**：下面的通知再多、再展开滚动，它都不动
        self.player = NowPlayingCard(manager, self)
        mid.addWidget(self.player, 0)
        # ⚠️ 通知块没通知时会**整块隐藏**（需求）。所以不能直接把它塞进 mid ——
        # 隐藏后这一栏就没有可拉伸的项了，Qt 会把播放器推到垂直中间，
        # 用户看到的正是「没有固定到最上面」。
        # 用一个**始终存在**的宿主容器占住剩余空间，把通知块放在它的顶部。
        notif_host = QWidget(self)
        nh = QVBoxLayout(notif_host)
        nh.setContentsMargins(0, 0, 0, 0)
        nh.setSpacing(0)
        self.notifs = NotifPanel(manager, self)
        # ⚠️ stretch 必须是 1（占满 notif_host），不能是 0。
        # stretch=0 时它只按**内容高度**收缩（7 条通知也只有 92px），
        # 剩下的高度全被下面的 addStretch(1) 吃掉 —— 于是滚动区只有 69px，
        # 塞不下就"看不见可滚"，实测 `verticalScrollBar().maximum() == 0`。
        nh.addWidget(self.notifs, 1)
        nh.addStretch(0)
        mid.addWidget(notif_host, 1)
        root.addLayout(mid, 1)

        self.launcher = AppLauncher(manager, self)
        self.launcher.setFixedWidth(224)
        root.addWidget(self.launcher)

        # 子面板统一走「带回执的下发通道」（#20）：媒体键/通知/应用启动器的结果
        # 都显示到左栏状态行（成功绿、失败红+原因、3 秒无回执提示"无响应"）。
        try:
            self.player.status_cb = self.quick._send
            self.notifs.send_cb = self.quick._send
            self.launcher.send_cb = self.quick._send
        except Exception:
            pass

        self._wire()

    def _wire(self):
        m = self.manager
        try:
            m.notification_received.connect(self.notifs.on_notification)
        except Exception:
            pass
        try:
            m.now_playing_received.connect(self.player.set_now_playing)
        except Exception:
            pass
        try:
            m.app_list_received.connect(self.launcher.on_app_list)
        except Exception:
            pass
        try:
            m.phone_volume_received.connect(self.quick.set_phone_volume)
            m.phone_mute_received.connect(self.quick.set_phone_muted)
        except Exception:
            pass
        # 指令回执（#20）**只走一条**路径：手机把 cmd_result 捎在 phone_status 里
        # （`/api/cmd` 的 phone_status 分支 → phone_status_received → _on_phone_status）。
        # ⚠️ 这里**不要**连 `m.cmd_result_received` —— connection_manager.py 里没有这个信号
        #    （AGENTS.md「已知缺口 13」就是这条悬空连接，2026-10-25 已清掉）。
        #    若将来电脑端真加了该信号，再在这里补 try-connect 即可。
        try:
            m.phone_status_received.connect(self._on_phone_status)
        except Exception:
            pass

    def _on_phone_status(self, body):
        body = body or {}
        try:
            if "notif_access" in body:
                self.notifs.set_notif_access(body.get("notif_access"))
        except Exception:
            pass
        # 媒体音量满格值（#20：滑块量程按手机实际步数走，不再写死 15）
        try:
            if body.get("volume_max") is not None:
                self.quick.set_volume_max(body.get("volume_max"))
        except Exception:
            pass
        # 指令回执（#20）：手机端把 cmd_result 捎在 phone_status 里回传
        try:
            res = body.get("cmd_result")
            if isinstance(res, dict):
                self.quick.on_cmd_result(res)
        except Exception:
            pass

    def resizeEvent(self, ev):
        """窗口尺寸变了。

        原本这里要通知通知区「重算能显示几条」（按高度折叠的方案需要），
        改成永不折叠后**不需要任何重算** —— 滚动条自己会处理。
        保留这个空实现只是因为父类契约，实际不做事。
        """
        super().resizeEvent(ev)

    def showEvent(self, ev):
        super().showEvent(ev)
        # 标题栏跟着主题走（深色主题下要是白底黑字会非常刺眼）。
        # 每次显示都重设一遍：主题可能在面板隐藏期间被改过。
        try:
            from styles import apply_dark_title_bar
            apply_dark_title_bar(self)
        except Exception:
            pass
        # 回填最近一次「正在播放」：面板可能是后打开的，先用手上这份立刻显示
        last = getattr(self.manager, "last_now_playing", None)
        if last:
            try:
                self.player.set_now_playing(last)
            except Exception:
                pass
        # 再主动让手机立刻重报一次（忽略去重）—— 手机只在曲目/播放态变化时上报，
        # 平时可能几十秒都没消息，干等会让面板一直空着。
        try:
            self.manager.send_command("get_now_playing")
        except Exception:
            pass
        # 打开时拉一次应用列表（没连手机就什么也不做，别报错）
        if not self.launcher._loaded:
            QTimer.singleShot(300, self.launcher.request)
        # 通知权限状态：只有**还不知道**时才问手机（内部 30s 节流，见 #3）。
        # 手机的 status 上报 5 秒一轮、本来就带 notif_access，所以绝大多数情况下
        # 这里会直接 return，不会白发命令。
        try:
            self.notifs.ensure_state()
        except Exception:
            pass
