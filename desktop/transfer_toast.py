# -*- coding: utf-8 -*-
"""左下/右下角的小提示窗 —— 文件传输的"角标通知"（2026-10-20 用户要求）。

【为什么要有它】
    主窗口平时是**藏在托盘里**的（`main.py` 启动后就 hide()），所以
    「文件传输」页里的进度条、InfoBar 用户根本看不到：
      · 手机发来文件、电脑在接收 → 用户完全不知道；
      · 右键「发送到手机」发出去 → 也没有任何反馈（用户报过"点了没反应"）。
    所以要在屏幕角落弹一个**不依赖主窗口**的小窗：
      · **接收** → 右下角（任务栏上方）
      · **发送** → 左下角
    只在主窗口**没显示 或 没在焦点上**时才弹（用户正在用主程序时不必打扰）。

【行为（用户明确要求）】
    · 自动匹配：自动接收就直接显示进度；需要确认就先给「接收 / 拒绝」两个按钮；
    · 传完后**等 30 秒再自动关闭**；
    · 这 30 秒里显示三个按钮：打开当前文件 / 打开保存文件夹 / 复制保存文件目录；
    · 保存目录**带括号**显示出来；
    · 要小。

【实现要点】
    · 无边框 + 置顶 + `WA_ShowWithoutActivating`：**不抢焦点**（否则会打断用户打字）；
    · 用 `availableGeometry()` 定位 —— 它已经排除了任务栏，天然就是"任务栏上方"；
    · 颜色全部走 `styles._c()`，跟随深浅主题；取不到的键有兜底，绝不 KeyError；
    · 倒计时用 1 秒一跳的 QTimer；鼠标移进窗内会**重置**倒计时（正在看就别关）；
    · 点三个动作按钮任意一个都会立刻关掉（动作已达成，留着挡视线）。
"""
import os
import subprocess
import sys

from PyQt5.QtCore import Qt, QTimer, QRect
from PyQt5.QtWidgets import (QWidget, QVBoxLayout, QHBoxLayout, QLabel,
                             QProgressBar, QPushButton, QApplication,
                             QSizePolicy)

try:
    from styles import _c as _palette
except Exception:                                    # 极端情况：没有样式模块也别崩
    def _palette():
        return {}


def _col(*names, **kw):
    """按顺序取第一个存在的主题色；都取不到就用 default。绝不抛 KeyError。"""
    default = kw.get("default", "#888888")
    try:
        c = _palette() or {}
        for n in names:
            v = c.get(n)
            if v:
                return v
    except Exception:
        pass
    return default


def _elide(text, limit=34):
    """中间省略，避免长文件名把窗口撑宽（要小）。"""
    text = text or ""
    if len(text) <= limit:
        return text
    keep = (limit - 1) // 2
    return text[:keep] + "…" + text[-(limit - 1 - keep):]


def open_in_explorer(path):
    """打开文件或文件夹（Windows）。失败静默 —— 只是提示，不该再弹错误框。"""
    try:
        if not path:
            return
        if os.name == "nt":
            os.startfile(path)                       # noqa: S606  平台专用，Windows 才走
        elif sys.platform == "darwin":
            subprocess.Popen(["open", path])
        else:
            subprocess.Popen(["xdg-open", path])
    except Exception:
        pass


def _should_show(manager):
    """该不该弹角标提示窗？

    **不弹的唯一情况**：主窗口「可见 + 在前台 + 正显示文件传输页」——
    那时主界面自己就有进度条和三个按钮，再弹一个纯属重复。

    下面**都会弹**（2026-10-20 用户逐条明确过）：
      · 主窗口藏在托盘里（不可见）；
      · 主窗口可见但没焦点（用户在别的程序里）；
      · 主窗口在前台、但**当前显示的不是文件传输页**（用户补充要求：
        在仪表盘/设置/投屏页…也要能看到传输动静）。
    """
    w = getattr(manager, "main_window", None)
    if w is None:
        return True                       # 连主窗口都不存在（异常情况）→ 弹，别让用户瞎等
    try:
        if not w.isVisible():
            return True
        if not w.isActiveWindow():
            return True
        checker = getattr(w, "is_showing_file_transfer", None)
        if checker is None:
            return False                  # 拿不到页面信息 → 保守：不打扰（老窗口壳）
        return not bool(checker())
    except Exception:
        return True


class TransferToast(QWidget):
    """一个角标提示窗。side: "recv"（右下）| "send"（左下）。"""

    #: 传完后停留多久自动关闭（用户要求 30 秒）
    LINGER_SEC = 30
    #: 距屏幕边缘的留白
    MARGIN = 12
    #: 宽度：要小，但三个中文按钮得放得下
    WIDTH = 330
    #: 进度条高度
    BAR_H = 6

    def __init__(self, side="recv", manager=None):
        super().__init__(None,
                         Qt.Tool | Qt.FramelessWindowHint | Qt.WindowStaysOnTopHint)
        self.side = side
        self.manager = manager
        # 不抢焦点：置顶小提示抢焦点会打断用户正在打的字
        self.setAttribute(Qt.WA_ShowWithoutActivating, True)
        self.setFixedWidth(self.WIDTH)
        self.setSizePolicy(QSizePolicy.Fixed, QSizePolicy.Minimum)

        self._file_id = None
        self._name = ""
        self._path = ""            # 本地文件完整路径（接收=保存位置；发送=源文件）
        self._linger_ms = self.LINGER_SEC * 1000
        self._remain = 0

        self._build_ui()

        # 倒计时：1 秒一跳，只在"已完成"状态下跑
        self._tick = QTimer(self)
        self._tick.setInterval(1000)
        self._tick.timeout.connect(self._on_tick)

        # 传完后的自动关闭定时器（单发）
        self._linger = QTimer(self)
        self._linger.setSingleShot(True)
        self._linger.timeout.connect(self.close)

    # ───────────────────────── 界面 ─────────────────────────

    def _build_ui(self):
        lay = QVBoxLayout(self)
        lay.setContentsMargins(12, 10, 12, 10)
        lay.setSpacing(6)

        head = QHBoxLayout()
        head.setSpacing(6)
        self.title_lbl = QLabel("文件传输")
        f = self.title_lbl.font()
        f.setBold(True)
        f.setPointSize(10)
        self.title_lbl.setFont(f)
        head.addWidget(self.title_lbl)
        head.addStretch(1)
        self.close_btn = QPushButton("✕")
        self.close_btn.setFixedSize(18, 18)
        self.close_btn.setCursor(Qt.PointingHandCursor)
        self.close_btn.clicked.connect(self.close)
        head.addWidget(self.close_btn)
        lay.addLayout(head)

        self.name_lbl = QLabel("")
        nf = self.name_lbl.font()
        nf.setPointSize(9)
        self.name_lbl.setFont(nf)
        lay.addWidget(self.name_lbl)

        self.bar = QProgressBar()
        self.bar.setFixedHeight(self.BAR_H)
        self.bar.setTextVisible(False)
        self.bar.setRange(0, 100)
        self.bar.setValue(0)
        lay.addWidget(self.bar)

        self.status_lbl = QLabel("")
        sf = self.status_lbl.font()
        sf.setPointSize(8)
        self.status_lbl.setFont(sf)
        lay.addWidget(self.status_lbl)

        # 保存目录（**带括号**显示，用户明确要求）
        self.dir_lbl = QLabel("")
        df = self.dir_lbl.font()
        df.setPointSize(8)
        self.dir_lbl.setFont(df)
        self.dir_lbl.setWordWrap(False)
        lay.addWidget(self.dir_lbl)

        # 三个动作按钮（传完后才显示）
        self.btn_row = QHBoxLayout()
        self.btn_row.setSpacing(4)
        self.open_file_btn = QPushButton("打开当前文件")
        self.open_dir_btn = QPushButton("打开保存文件夹")
        self.copy_dir_btn = QPushButton("复制保存文件目录")
        for b in (self.open_file_btn, self.open_dir_btn, self.copy_dir_btn):
            bf = b.font()
            bf.setPointSize(8)
            b.setFont(bf)
            b.setCursor(Qt.PointingHandCursor)
            b.setFixedHeight(22)
            self.btn_row.addWidget(b)
        lay.addLayout(self.btn_row)

        self.open_file_btn.clicked.connect(lambda: self._open_file())
        self.open_dir_btn.clicked.connect(lambda: self._open_dir())
        self.copy_dir_btn.clicked.connect(lambda: self._copy_dir())

        self._apply_theme()

    def _apply_theme(self):
        """跟随主题上色（深/浅色都要好看）。"""
        bg = _col("card", "surface", "flyout", "bg", default="#2C2C2C")
        fg = _col("text", default="#FFFFFF")
        dim = _col("text_secondary", "text_disabled", default="#9E9E9E")
        border = _col("card_border", "border_subtle", "border", default="#3A3A3A")
        accent = _col("accent", default="#4A9EFF")
        self.setStyleSheet("""
QWidget#toastRoot { background: %(bg)s; border: 1px solid %(border)s; border-radius: 8px; }
QLabel { color: %(fg)s; background: transparent; }
QLabel#dimLabel { color: %(dim)s; }
QPushButton { color: %(fg)s; background: transparent; border: 1px solid %(border)s;
              border-radius: 4px; padding: 0 6px; }
QPushButton:hover { border-color: %(accent)s; }
QPushButton#closeBtn { border: none; color: %(dim)s; }
QPushButton#closeBtn:hover { color: %(fg)s; }
QProgressBar { background: %(border)s; border: none; border-radius: 3px; }
QProgressBar::chunk { background: %(accent)s; border-radius: 3px; }
""" % {"bg": bg, "fg": fg, "dim": dim, "border": border, "accent": accent})
        self.setObjectName("toastRoot")
        self.status_lbl.setObjectName("dimLabel")
        self.dir_lbl.setObjectName("dimLabel")
        self.close_btn.setObjectName("closeBtn")
        # 让 QSS 重新生效（改过 objectName/样式后必须 unpolish+polish）
        for w in (self, self.status_lbl, self.dir_lbl, self.close_btn):
            w.style().unpolish(w)
            w.style().polish(w)

    # ───────────────────────── 定位 / 显隐 ─────────────────────────

    def _reposition(self):
        """贴到屏幕角落：接收=右下、发送=左下。

        用 availableGeometry()（已排除任务栏）→ 天然落在"任务栏上方"。
        """
        scr = QApplication.primaryScreen()
        geo = scr.availableGeometry() if scr else QRect(0, 0, 1920, 1080)
        self.adjustSize()
        w = self.width()
        h = self.height()
        if self.side == "recv":
            x = geo.right() - w - self.MARGIN
        else:
            x = geo.left() + self.MARGIN
        y = geo.bottom() - h - self.MARGIN
        self.move(max(x, geo.left()), max(y, geo.top()))

    def _pop(self):
        self._reposition()
        self.show()
        self.raise_()

    def showEvent(self, ev):
        super().showEvent(ev)
        self._reposition()

    def enterEvent(self, ev):
        """鼠标移进来 → 重置倒计时（用户正在看，别把它关掉）。"""
        if self._linger.isActive():
            self._linger.start(self._linger_ms)
            self._remain = self.LINGER_SEC
        super().enterEvent(ev)

    # ───────────────────────── 对外状态接口 ─────────────────────────

    def _set_status(self, text):
        self.status_lbl.setText(text)

    def matches(self, file_id):
        """这笔事件是不是**当前窗正在显示的那一笔**？

        ⚠️ 必须有这个判定（2026-10-20 自测抓到）：上一笔迟到的 progress/complete
        可能在下一笔开始之后才到，只按"file_id 见过"来路由会把旧进度串到新窗上
        （实测进度条从 0 直接跳到 90）。
        """
        return bool(file_id) and file_id == self._file_id

    def _set_dir(self, path):
        """显示保存目录（**带括号**）。"""
        d = os.path.dirname(path) if path else ""
        self.dir_lbl.setText("（%s）" % d if d else "")
        self.dir_lbl.setToolTip(d)

    def _reset_buttons(self):
        self.open_file_btn.setVisible(False)
        self.open_dir_btn.setVisible(False)
        self.copy_dir_btn.setVisible(False)
        self.open_file_btn.setEnabled(True)

    def start(self, title, name, file_id=None, path=""):
        """开始一笔传输：弹窗 + 归零。自动接收/发送都走这里（直接显示进度）。"""
        self._tick.stop()
        self._linger.stop()
        self._file_id = file_id
        self._name = name or ""
        self._path = path or ""
        self.title_lbl.setText(title)
        self.name_lbl.setText(_elide(self._name))
        self.name_lbl.setToolTip(self._name)
        self.bar.setVisible(True)
        self.bar.setValue(0)
        self._set_status("0%")
        self._reset_buttons()
        self._set_dir("")
        if _should_show(self.manager):
            self._pop()

    def update_progress(self, sent, total):
        total = max(int(total or 0), 1)
        pct = int(max(0, min(100, sent * 100 // total)))
        self.bar.setValue(pct)
        self._set_status("%d%%" % pct)

    def waiting_confirm(self, title, name, file_id, on_accept, on_reject):
        """需要用户点一下才开始（自动接收关着）。"""
        self.start(title, name, file_id)
        self.title_lbl.setText(title)
        self.bar.setVisible(False)
        self._set_status("需要点击「接收」才开始")
        self._reject_cb = on_reject
        # 复用三个动作按钮的位置显示「接收 / 拒绝」
        self.open_file_btn.setText("接收")
        self.open_dir_btn.setText("拒绝")
        self.copy_dir_btn.setVisible(False)
        try:
            self.open_file_btn.clicked.disconnect()
        except TypeError:
            pass
        try:
            self.open_dir_btn.clicked.disconnect()
        except TypeError:
            pass
        self.open_file_btn.setVisible(True)
        self.open_dir_btn.setVisible(True)
        self.open_file_btn.clicked.connect(lambda: self._accept(on_accept))
        self.open_dir_btn.clicked.connect(lambda: self._reject(on_reject))

    def _accept(self, on_accept):
        # 还原按钮语义，切到"正在接收"
        self._restore_action_buttons()
        self.bar.setVisible(True)
        self._set_status("正在接收…")
        try:
            if on_accept:
                on_accept()
        except Exception:
            pass

    def _reject(self, on_reject):
        try:
            if on_reject:
                on_reject()
        except Exception:
            pass
        self.close()

    def _restore_action_buttons(self):
        """把按钮从「接收/拒绝」还原成三个动作，并重新绑定。"""
        for b, txt in ((self.open_file_btn, "打开当前文件"),
                       (self.open_dir_btn, "打开保存文件夹"),
                       (self.copy_dir_btn, "复制保存文件目录")):
            try:
                b.clicked.disconnect()
            except TypeError:
                pass
            b.setText(txt)
        self.open_file_btn.clicked.connect(self._open_file)
        self.open_dir_btn.clicked.connect(self._open_dir)
        self.copy_dir_btn.clicked.connect(self._copy_dir)

    #: 发送方向完成态只等 5 秒（2026-10-20 用户要求）：发送没有「打开当前文件」
    #: 那一套**本地**动作，完成就是完成了，别一直占着屏幕角。
    SEND_LINGER_SEC = 5

    def finish(self, title, name, path, note="", with_actions=True):
        """传输完成：切到"完成态"。

        接收方向（默认）：三个动作按钮 + 30 秒后自动关闭。
        发送方向（with_actions=False）：只显示"完成"，5 秒后自动关闭，不给按钮。
        """
        self._restore_action_buttons()
        self._path = path or self._path
        self.title_lbl.setText(title)
        if name:
            self._name = name
            self.name_lbl.setText(_elide(name))
            self.name_lbl.setToolTip(name)
        self.bar.setVisible(False)
        self._set_dir(self._path)
        self._reset_buttons()
        if with_actions:
            self.open_file_btn.setVisible(True)
            self.open_dir_btn.setVisible(True)
            self.copy_dir_btn.setVisible(True)
            self.open_file_btn.setEnabled(bool(self._path) and os.path.exists(self._path))
            self._remain = self.LINGER_SEC
        else:
            for _b in (self.open_file_btn, self.open_dir_btn, self.copy_dir_btn):
                _b.setVisible(False)
            self._remain = self.SEND_LINGER_SEC
        self._set_status("%s%d 秒后自动关闭" % ((note + " · ") if note else "", self._remain))
        if _should_show(self.manager):
            self._pop()
        self._linger.start(self._linger_ms)
        self._tick.start()

    def fail(self, title, name, msg):
        """失败：显示原因，也给 30 秒 + 关闭按钮（不自动重试）。"""
        self._restore_action_buttons()
        self.title_lbl.setText(title)
        if name:
            self.name_lbl.setText(_elide(name))
        self.bar.setVisible(False)
        self._reset_buttons()
        self._remain = self.LINGER_SEC
        self._set_status(msg or "传输失败")
        if _should_show(self.manager):
            self._pop()
        self._linger.start(self._linger_ms)
        self._tick.start()

    def _on_tick(self):
        self._remain -= 1
        if self._remain <= 0:
            self._tick.stop()
            self.close()
            return
        cur = self.status_lbl.text()
        if "秒后自动关闭" in cur:
            head = cur.split("·")[0] + "· " if "·" in cur else ""
            self._set_status("%s%d 秒后自动关闭" % (head, self._remain))

    # ───────────────────────── 三个动作 ─────────────────────────

    def _open_file(self):
        open_in_explorer(self._path)
        self.close()

    def _open_dir(self):
        d = os.path.dirname(self._path) if self._path else ""
        if d and os.path.isdir(d):
            open_in_explorer(d)
        elif self.manager is not None:
            open_in_explorer(getattr(self.manager, "receive_dir", ""))
        self.close()

    def _copy_dir(self):
        d = os.path.dirname(self._path) if self._path else ""
        if not d and self.manager is not None:
            d = getattr(self.manager, "receive_dir", "")
        try:
            QApplication.clipboard().setText(d or "")
            self._set_status("已复制目录：%s" % (d or ""))
            self._remain = max(self._remain, 3)      # 让用户看得到"已复制"
        except Exception:
            pass


class TransferToastController:
    """把 ConnectionManager 的信号接到两个角标提示窗上（接收=右下，发送=左下）。

    用法（在 MainWindow.__init__ 里一行）：
        from transfer_toast import TransferToastController
        self.transfer_toasts = TransferToastController(self.manager)
    """

    def __init__(self, manager):
        self.manager = manager
        self.recv = TransferToast("recv", manager)
        self.send = TransferToast("send", manager)
        # file_id → (name, size)，用来判断一笔 progress/complete 属于哪个方向、叫什么
        self._recv_ids = {}
        self._send_ids = {}
        self._wire()

    def _wire(self):
        m = self.manager
        for sig, slot in (
            ("file_receive_started", self._on_recv_started),
            ("file_receive_waiting", self._on_recv_waiting),
            ("file_send_started", self._on_send_started),
            ("file_transfer_progress", self._on_progress),
            ("file_transfer_complete", self._on_complete),
            ("file_transfer_cancelled", self._on_cancelled),
            ("file_transfer_paused", self._on_paused),
        ):
            try:
                getattr(m, sig).connect(slot)
            except Exception:
                pass                                  # legacy 副本可能没有某个新信号

    # ── 接收 ──
    def _on_recv_started(self, name, size, file_id):
        # ⚠️ 整表替换而不是累加：同时只可能有一笔接收在跑，
        #    留旧 id 会让"迟到的旧进度"被误判成本笔（见 TransferToast.matches）。
        self._recv_ids = {file_id: (name, size)}
        path = os.path.join(getattr(self.manager, "receive_dir", "") or "", name or "")
        self.recv.start("收到文件", name, file_id, path=path)

    def _on_recv_waiting(self, file_id, name, size):
        """自动接收关着 → 切成「接收 / 拒绝」，等用户点。"""
        self._recv_ids[file_id] = (name, size)
        mgr = self.manager
        self.recv.waiting_confirm(
            "收到文件（待确认）", name, file_id,
            on_accept=lambda: mgr.send_file_accept(file_id, name),
            on_reject=lambda: mgr.send_file_reject(file_id, "用户拒绝"),
        )

    # ── 发送 ──
    def _on_send_started(self, file_id, name, size):
        self._send_ids = {file_id: (name, size)}
        self.send.start("发送文件", name, file_id, path=name)

    # ── 公共 ──
    def _on_progress(self, file_id, sent, total, ts):
        if self.recv.matches(file_id):
            self.recv.update_progress(sent, total)
        elif self.send.matches(file_id):
            self.send.update_progress(sent, total)

    def _on_complete(self, file_id, path):
        if self.recv.matches(file_id):
            name = self._recv_ids.get(file_id, (self.recv._name, 0))[0]
            self.recv.finish("接收完成", name, path or "",
                             note="已保存到电脑")
        elif self.send.matches(file_id):
            name = self._send_ids.get(file_id, (self.send._name, 0))[0]
            # 发送方向：path 是**本地源文件**。完成态只显示"完成"、5 秒后自动关
            # （2026-10-20 用户要求：发送没有那三个本地动作按钮，也别等 30 秒）。
            self.send.finish("发送完成", name, path or name, note="已发送到手机",
                             with_actions=False)

    def _on_cancelled(self, file_id):
        if self.recv.matches(file_id):
            name = self._recv_ids.get(file_id, (self.recv._name, 0))[0]
            self.recv.fail("接收已取消", name, "对端取消了这次传输")
        elif self.send.matches(file_id):
            name = self._send_ids.get(file_id, (self.send._name, 0))[0]
            self.send.fail("发送已取消", name, "对端取消了这次传输")

    def _on_paused(self, paused):
        for t in (self.recv, self.send):
            try:
                if t.isVisible() and t.bar.isVisible():
                    t._set_status("已暂停（对端）" if paused else "继续传输中…")
            except Exception:
                pass
