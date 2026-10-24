"""投屏与反向控制（PhoneHub 桌面端）

投屏这一套是从 `cs_apps/Screen_mirroring/` **原样搬进来**的，端口与协议一律不变：
  · `desktop/mirror_server.py`  监听 **5423**（`PHONEHUB_MIRROR_PORT` 可覆盖），路由
    `/upload /audio /audio_start /audio_stop /audio_stream /remote_tap /remote_swipe
     /record/start /record/stop /start /stop /status /stream /frame.jpg /live /output/<f>`
  · `desktop/live_window.py`   「手机屏幕」窗口（**PyQt5**，与主程序同一套主题层）：
    画面、声音、录制开关、两点滑动、方向键校准都在它里面（服务开始录制时自动拉起）

本页只负责三件事：**自动**保证这个服务在跑、打开「手机屏幕」窗口、显示 `/status` 与录制控制。
（2026-10-06 精简：删掉了「启动/停止投屏服务」——服务本来就会自动拉起，单给它一个开关
  等于多一个和「停止手机投屏」看着一样的"停止"；「浏览器打开 /live」也并进了窗口按钮，
  窗口起不来时自动退回浏览器。）
其余保留原有与投屏引擎无关的能力：手机遥控（锁屏/返回/主屏/最近/通知栏/控制中心）、
音量与静音、手机截图、「推流电脑画面到手机」。
（「电脑声音传到手机」已移到手机端媒体控制里自行开关，本页不再提供该按钮。）
"""

import json
import os
import sys
import threading
import time
import webbrowser

from PyQt5.QtCore import Qt, QTimer, pyqtSignal
from PyQt5.QtGui import QFont
from PyQt5.QtWidgets import (QWidget, QVBoxLayout, QHBoxLayout, QMessageBox, QSlider, QSizePolicy)

from styles import dark_msg_box
from ui.compat import (CardWidget, TitleLabel, BodyLabel, SubtitleLabel,
                            PushButton, PrimaryPushButton, setFont, FlowLayout,
                            ComboBox,
                            InfoBar, InfoBarPosition)

try:
    import requests
except Exception:                                    # 理论上必有（requirements 里就有）
    requests = None

# 服务没起来时先用参考工程的默认端口显示，起来后再以服务实际端口为准
DEFAULT_MIRROR_PORT = 5423


def _mirror_token():
    """5423 已加鉴权（原为零鉴权）：这里读 desktop/settings.json 里与主服务同一个
    secret_token。读盘失败就退回默认值，保证不至于因为读配置失败而完全不能投屏。"""
    try:
        desktop_dir = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
        with open(os.path.join(desktop_dir, "settings.json"), "r", encoding="utf-8") as f:
            return (json.load(f) or {}).get("secret_token") or "541881452418845"
    except Exception:
        return "541881452418845"


MIRROR_AUTH = {"Authorization": "Bearer " + _mirror_token()}


def _flat(btn):
    """把一个按钮降级成「文字按钮」：无底色、无描边，只留强调色前景（QSS 里的 `#flat`）。

    本页按钮一度有十几个、全是实心色块，一屏叠下来非常臃肿。改成三级层次：
        实心 = 本页唯一主操作（启动手机投屏）
        文字 = 其余全部（服务开关、录制、窗口、遥控、推流）
    只在 hover 时加下划线，既轻又仍然看得出可点。

    ⚠️ 这里**不设高度**：本页按钮都放在 `FlowLayout` 里，而它 `_do_layout()` 直接按
    `item.sizeHint()` 定位 —— 高度只认 sizeHint。而 QSS 的 `min-height` 会在 polish 时
    覆写 `setMinimumHeight/setFixedHeight`（实测设 27 仍渲染 21），所以高度实际由
    `ui/palette.py` 里 `QPushButton#flat` 的 padding 决定，改那里才有效。
    """
    btn.setObjectName("flat")
    btn.setSizePolicy(QSizePolicy.Preferred, QSizePolicy.Fixed)
    return btn


class ScreenMirrorPage(QWidget):
    """投屏与反向控制：承载 cs_apps/Screen_mirroring 的 PC 端程序"""

    # 后台线程 → UI 线程
    _svc_result = pyqtSignal(bool, str)      # 启动服务结果
    _status_result = pyqtSignal(dict)        # /status 结果（空 dict 表示没拿到）
    _record_result = pyqtSignal(bool, str)   # (是否成功, 说明)
    _cast_result = pyqtSignal(bool, str)     # Miracast 接收启动结果（是否成功, 说明）

    def __init__(self, manager):
        super().__init__()
        self.manager = manager
        self._is_phone_muted = False
        self._svc_module = None              # 延迟 import 的 mirror_server（避免把 cv2 拖进启动路径）
        self._svc_starting = False
        self._svc_ok = False
        self._status_busy = False
        self._auto_started = False
        self._live_window_opened = False
        self._live_suppressed = False          # 用户手动关过窗 → 本轮投屏内不再自动弹
        self._mirror_on = False
        self._recording = False
        self._cast = None                     # CastReceiver 实例（接收手机系统投屏）
        self._cast_on = False

        self._setup_ui()
        self._connect_signals()
        self._update_button_states()

        # 每秒拉一次 /status（网络请求放后台线程，别卡 UI）
        self._poll_timer = QTimer(self)
        self._poll_timer.setInterval(1000)
        self._poll_timer.timeout.connect(self._poll_status)
        self._poll_timer.start()
        self._poll_status()

    # ==================== 界面 ====================

    def _setup_ui(self):
        layout = QVBoxLayout(self)
        layout.setContentsMargins(24, 20, 24, 20)
        layout.setSpacing(14)

        title = TitleLabel("投屏与反向控制")
        title.setObjectName("titleLabel")
        setFont(title, 28, QFont.Bold)
        layout.addWidget(title)

        self.channel_label = SubtitleLabel("当前通道: --")
        layout.addWidget(self.channel_label)

        # ---------- 卡片 1：投屏服务（5423） ----------
        svc_frame = CardWidget()
        svc_layout = QVBoxLayout(svc_frame)
        svc_layout.setContentsMargins(16, 12, 16, 12)
        svc_layout.setSpacing(8)

        svc_layout.addWidget(SubtitleLabel("投屏服务（PC 端 5423 · 手机→电脑）"))

        self.svc_state_label = BodyLabel("服务状态：未启动")
        self.svc_state_label.setWordWrap(True)
        svc_layout.addWidget(self.svc_state_label)

        self.svc_stat_label = BodyLabel("等待画面…")
        self.svc_stat_label.setWordWrap(True)
        svc_layout.addWidget(self.svc_stat_label)

        svc_btn_flow = FlowLayout()
        svc_btn_flow.setSpacing(6)
        # ⚠️ 这里原来还有「启动/停止投屏服务」和「浏览器打开 /live」两个按钮，2026-10-06 精简掉了：
        #   · 服务：5423 是进页面/发起投屏时自动拉起的（_ensure_service），
        #     单给它一个开关等于多一个和「停止手机投屏」看着一样的"停止"。
        #   · /live：和「打开手机屏幕窗口」是同一件事的两个入口，
        #     已合并 —— 窗口打不开时 _open_live_window() 会自动退回浏览器。
        self.btn_live_window = _flat(PushButton("打开手机屏幕窗口"))
        svc_btn_flow.addWidget(self.btn_live_window)


        # 控制面板（Qt 三栏：快捷操作 / 播放器 / 通知 / 应用启动器）
        self.btn_control_panel = _flat(PushButton("控制面板"))
        svc_btn_flow.addWidget(self.btn_control_panel)
        svc_layout.addLayout(svc_btn_flow)

        # Miracast 状态行（默认隐藏，接收时才显示）
        self.cast_stat_label = BodyLabel("")
        self.cast_stat_label.setWordWrap(True)
        self.cast_stat_label.setVisible(False)
        svc_layout.addWidget(self.cast_stat_label)
        layout.addWidget(svc_frame)

        # ---------- 卡片 2：本次投屏 ----------
        run_frame = CardWidget()
        run_layout = QVBoxLayout(run_frame)
        run_layout.setContentsMargins(16, 12, 16, 12)
        run_layout.setSpacing(8)

        run_layout.addWidget(SubtitleLabel("本次投屏"))

        # ── 两个下拉（2026-10-23 新增）────────────────────────────
        # 选项与手机端「投屏」页**完全一致**，顺序也别改：
        #   投屏方式：0=音视频 1=仅音频 2=仅画面
        #   音频质量：0=标准48k 1=高96k 2=很高192k
        # 点「启动手机投屏」时把这两个值随 mirror_start 一起下发，
        # 手机端收到后先写 prefs 再启动，手机上的下拉也会跟着同步。
        cfg_row = QHBoxLayout()
        cfg_row.setSpacing(8)
        cfg_row.addWidget(BodyLabel("投屏方式"))
        self.mode_combo = ComboBox()
        self.mode_combo.addItems(["音视频", "仅音频", "仅画面"])
        self.mode_combo.setFixedWidth(110)
        cfg_row.addWidget(self.mode_combo)
        cfg_row.addSpacing(16)
        cfg_row.addWidget(BodyLabel("音频质量"))
        self.audio_combo = ComboBox()
        self.audio_combo.addItems(["标准 · 48k", "高 · 96k", "很高 · 192k"])
        self.audio_combo.setFixedWidth(130)
        cfg_row.addWidget(self.audio_combo)
        cfg_row.addStretch()
        run_layout.addLayout(cfg_row)

        run_btn_flow = FlowLayout()
        run_btn_flow.setSpacing(6)
        # 本页唯一的主操作：保持实心强调色
        self.phone_to_pc_btn = PrimaryPushButton("启动手机投屏")
        self.rec_btn = _flat(PushButton("● 开始录制"))
        self.btn_open_output = _flat(PushButton("打开录制目录"))
        for b in (self.phone_to_pc_btn, self.rec_btn, self.btn_open_output):
            b.setSizePolicy(QSizePolicy.Preferred, QSizePolicy.Fixed)
        run_btn_flow.addWidget(self.phone_to_pc_btn)
        run_btn_flow.addWidget(self.rec_btn)
        run_btn_flow.addWidget(self.btn_open_output)
        run_layout.addLayout(run_btn_flow)

        self.rec_status_label = BodyLabel("录制：未开始（默认不录制，点「开始录制」或窗口上的录制键）")
        self.rec_status_label.setWordWrap(True)
        run_layout.addWidget(self.rec_status_label)
        layout.addWidget(run_frame)

        # ---------- 卡片 3：快捷控制（与投屏引擎无关，保留原能力）----------
        control_frame = CardWidget()
        control_layout = QVBoxLayout(control_frame)
        control_layout.setContentsMargins(16, 12, 16, 12)
        control_layout.setSpacing(8)
        control_layout.addWidget(SubtitleLabel("快捷控制"))

        vol_row = QHBoxLayout()
        vol_row.addWidget(BodyLabel("音量"))
        self.vol_slider = QSlider(Qt.Horizontal)
        self.vol_slider.setRange(0, 15)
        self.vol_slider.setValue(7)
        self.vol_slider.setFixedWidth(200)
        self._vol_sync_enabled = True
        vol_row.addWidget(self.vol_slider)
        self.vol_value_label = BodyLabel("7")
        self.vol_value_label.setFixedWidth(30)
        vol_row.addWidget(self.vol_value_label)
        self.vol_mute_btn = _flat(PushButton("静音"))
        vol_row.addWidget(self.vol_mute_btn)
        self.mute_indicator = BodyLabel("未静音")
        self.mute_indicator.setObjectName("muteIndicator")
        vol_row.addWidget(self.mute_indicator)
        vol_row.addStretch()
        control_layout.addLayout(vol_row)

        # 快捷控制按钮（2026-10-23 重排）：原来 8 个按钮挤在一个 FlowLayout 里，
        # 宽度参差不齐、换行乱跳，用户原话「文字按钮太多了，太他妈乱了」。
        # 现在固定 4 列等宽网格，每格同样大小，一眼就能找到。
        from PyQt5.QtWidgets import QGridLayout
        grid = QGridLayout()
        grid.setHorizontalSpacing(6)
        grid.setVerticalSpacing(6)
        _acts = [
            ("btn_lock", "锁屏", "lock"),
            ("btn_back", "返回", "back"),
            ("btn_home", "主屏", "home"),
            ("btn_recents", "最近任务", "recents"),
            ("btn_notif_panel", "通知栏", "open_notifications_panel"),
            ("btn_control_center", "控制中心", "control_center"),
            ("btn_phone_screenshot", "手机截图", "__screenshot__"),
            ("btn_wake", "唤起", "wake"),
        ]
        for _i, (_attr, _txt, _cmd) in enumerate(_acts):
            _b = _flat(PushButton(_txt))
            _b.setFixedHeight(34)
            _b.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Fixed)
            if _cmd == "__screenshot__":
                _b.clicked.connect(self._phone_screenshot)
            else:
                _b.clicked.connect(lambda _=False, c=_cmd: self.manager.send_command(c))
            # ⚠️ 属性名必须和原来一致（_connect_signals / _update_button_states 都在按
            #    btn_lock / btn_back ... 取控件）。2026-10-23 第一版这里写成
            #    setattr(self, _kw[...], b)，把名字和命令值搞反了 →
            #    页面一构造就 AttributeError: 'ScreenMirrorPage' object has no attribute 'btn_lock'。
            setattr(self, _attr, _b)
            grid.addWidget(_b, _i // 4, _i % 4)
        control_layout.addLayout(grid)
        layout.addWidget(control_frame)

        # ---------- 卡片 4：反方向（电脑→手机）----------
        pc_frame = CardWidget()
        pc_layout = QVBoxLayout(pc_frame)
        pc_layout.setContentsMargins(16, 12, 16, 12)
        pc_layout.setSpacing(10)
        pc_row = QHBoxLayout()
        pc_row.setSpacing(10)
        self.pc_label = SubtitleLabel("电脑→手机")
        self.pc_label.setSizePolicy(QSizePolicy.Fixed, QSizePolicy.Fixed)
        pc_row.addWidget(self.pc_label)
        pc_layout.addLayout(pc_row)
        # 文字按钮别拉满整行：那样 hover 下划线会横贯一整行，看着很怪
        self.pc_stream_btn = _flat(PushButton("关闭电脑画面推流"))
        pc_row.addWidget(self.pc_stream_btn)
        pc_row.addStretch()
        # 明确的推流状态文本：不用再去猜电脑端到底有没有在推流
        self.pc_stream_state_label = BodyLabel("电脑画面推流：未开启")
        self.pc_stream_state_label.setWordWrap(True)
        pc_layout.addWidget(self.pc_stream_state_label)
        layout.addWidget(pc_frame)

        self.hint_label = BodyLabel(
            "链路：点「启动手机投屏」（或手机端「投屏」页点「启动投屏」）→ 手机把画面与内部声音推到本机 5423。\n"
            "画面与反向控制都在「手机屏幕」窗口里：左键点击/拖拽，长按=返回，右键=两点滑动，方向键微调偏移。"
        )
        self.hint_label.setObjectName("dim")
        self.hint_label.setWordWrap(True)
        layout.addWidget(self.hint_label)
        layout.addStretch()

    # ==================== 信号 ====================

    def _connect_signals(self):
        self.btn_live_window.clicked.connect(self._open_live_window)
        self.btn_control_panel.clicked.connect(self._open_control_panel)
        self.phone_to_pc_btn.clicked.connect(self._toggle_phone_mirror)
        self.rec_btn.clicked.connect(self._toggle_record)
        self.btn_open_output.clicked.connect(self._open_output_dir)

        self.pc_stream_btn.clicked.connect(self._toggle_pc_stream)

        # 每秒刷新推流状态文本（不管是谁开启的推流，这里都显示真实状态）
        self._pc_stream_state_timer = QTimer(self)
        self._pc_stream_state_timer.setInterval(1000)
        self._pc_stream_state_timer.timeout.connect(self._refresh_pc_stream_state)
        self._pc_stream_state_timer.start()
        self._refresh_pc_stream_state()

        self.vol_slider.valueChanged.connect(lambda v: self.vol_value_label.setText(str(v)))
        self.vol_slider.sliderPressed.connect(self._on_vol_pressed)
        self.vol_slider.valueChanged.connect(self._on_vol_changed)
        self.vol_slider.sliderReleased.connect(self._on_vol_released)
        self.vol_mute_btn.clicked.connect(self._toggle_phone_mute)
        self.btn_lock.clicked.connect(lambda: self.manager.send_command("lock"))
        self.btn_back.clicked.connect(lambda: self.manager.send_command("back"))
        self.btn_home.clicked.connect(lambda: self.manager.send_command("home"))
        self.btn_recents.clicked.connect(lambda: self.manager.send_command("recents"))
        self.btn_notif_panel.clicked.connect(lambda: self.manager.send_command("open_notifications_panel"))
        self.btn_control_center.clicked.connect(lambda: self.manager.send_command("control_center"))
        self.btn_phone_screenshot.clicked.connect(self._phone_screenshot)
        self.btn_wake.clicked.connect(lambda: self.manager.send_command("wake"))

        try:
            self.manager.connection_status_changed.connect(
                lambda c, ch: (self._update_button_states(), self._request_phone_volume()))
            self.manager.phone_volume_received.connect(self._on_phone_volume_changed)
            self.manager.phone_mute_received.connect(self._on_phone_mute_changed)
        except Exception:
            pass

        # 后台线程回调
        self._svc_result.connect(self._on_svc_result)
        self._status_result.connect(self._on_status)
        self._record_result.connect(self._on_record_result)
        self._cast_result.connect(self._on_cast_result)

        self._request_phone_volume()

    def showEvent(self, event):
        super().showEvent(event)
        # 首次进页面把服务拉起来：手机上先开始投屏也不会因为服务没起而丢帧
        if not self._auto_started:
            self._auto_started = True
            self._ensure_service()

    def _update_button_states(self):
        try:
            ch = self.manager.current_channel
            self.channel_label.setText(f"当前通道: {self.manager.channel_display(ch)}")
        except Exception:
            pass

    # ==================== 投屏服务（5423）====================

    @property
    def _port(self):
        return getattr(self._svc_module, "PORT", DEFAULT_MIRROR_PORT)

    def _sync_toggle_labels(self):
        """把开关型按钮的文案同步成**实际状态**。

        这些服务不只有本页能启停：开机时 main.py 会自动拉起 5423；
        手机端也能发起"电脑画面推流"。只靠点击时改文案会与实际脱节
        （手机开了推流，电脑这边还写着"启动…"）。所以每秒刷状态时一起校准。
        """
        try:
            self.pc_stream_btn.setText(
                "关闭电脑画面推流" if self.manager._pc_stream_running else "启动电脑画面推流")
        except Exception:
            pass

    def _refresh_pc_stream_state(self):
        """电脑画面推流的准确状态文本：开没开、有没有帧、手机在不在拉。

        整个函数包 try：它挂在 1 秒定时器上，而 Qt 定时器回调里抛出的异常会被
        PyQt5 直接 abort 掉整个进程（"程序自己关了"），一个状态文案不值得这个代价。
        """
        try:
            running = bool(self.manager._pc_stream_running)
            txt = "电脑画面推流：已开启" if running else "电脑画面推流：已关闭"
            if running:
                # 有没有真的在产帧（mss/PIL 缺失会开不起来，此时 running 会被采集线程置回 False）
                txt += " · 正在采集画面" if bool(self.manager._latest_frame) else " · 等待首帧"
            self.pc_stream_state_label.setText(txt)
        except Exception:
            pass

    def _ensure_service(self):
        """启动 5423 服务。延迟 import mirror_server：cv2 只在真要用时才加载。"""
        if self._svc_ok or self._svc_starting:
            return
        self._svc_starting = True
        self.svc_state_label.setText("服务状态：启动中…")

        def work():
            try:
                if self._svc_module is None:
                    import mirror_server
                    self._svc_module = mirror_server
                ok = bool(self._svc_module.start_server_thread())
                msg = f"端口 {self._svc_module.PORT}"
            except Exception as e:
                ok, msg = False, f"{type(e).__name__}: {e}"
            self._svc_result.emit(ok, msg)

        threading.Thread(target=work, daemon=True, name="mirror-svc-start").start()

    def _on_svc_result(self, ok, msg):
        self._svc_starting = False
        self._svc_ok = bool(ok)
        if ok:
            out_dir = getattr(self._svc_module, "OUTPUT_DIR", "") if self._svc_module else ""
            self.svc_state_label.setText(f"服务状态：运行中 · {msg} · 连接地址 0.0.0.0:{self._port}")
            self.rec_status_label.setText(f"录制：未开始（输出目录 {out_dir}）")
        else:
            self.svc_state_label.setText(f"服务状态：启动失败 — {msg}")
            InfoBar.error("投屏服务启动失败",
                          f"{msg}\n若 5423 被占用，可在启动前设置环境变量 PHONEHUB_MIRROR_PORT 换端口。",
                          parent=self, duration=6000, position=InfoBarPosition.TOP)

    def _open_live_window(self):
        """打开「手机屏幕」窗口（PyQt5，独立进程）。

        2026-10-06：合并了原来的「浏览器打开 /live」按钮 —— 窗口起不来就自动退回浏览器，
        界面上只留一个"看画面"的入口。
        """
        # 服务没起就顺手拉起来（原来这里只是提示"先点启动投屏服务"，而那个按钮已经删了）
        if self._svc_module is None or not self._svc_ok:
            self._ensure_service()
            InfoBar.info("投屏服务启动中", "稍等一秒再点一次「打开手机屏幕窗口」。",
                         parent=self, duration=3000, position=InfoBarPosition.TOP)
            return
        try:
            self._svc_module.open_live_window()
            self._live_window_opened = True
            self._live_suppressed = False      # 手动打开 = 解除"用户关过窗"抑制
        except Exception as e:
            # 窗口起不来（缺 tkinter / 进程异常）→ 没有浏览器预览可退了
            # （2026-10-17：/live 网页预览已按要求移除），只报错说明。
            dark_msg_box(self, QMessageBox.Warning, "打开失败",
                         f"手机屏幕窗口没能打开:\n{e}\n\n"
                         "（浏览器预览页 /live 已移除，没有兜底预览。\n"
                         " 请查看 ~/PhoneHub/log.txt 定位真因 —— 常见原因：\n"
                         " 投屏服务未启动、端口被占用、或「手机屏幕」窗口进程拉起失败。）")

    def _open_control_panel(self):
        """打开 Qt 控制面板（三栏：快捷操作 / 播放器 / 通知 / 应用启动器）。

        面板属于主窗口，页面自己开不了，所以向上找 window() 上的方法。
        """
        try:
            win = self.window()
            if win is not None and hasattr(win, "open_control_panel"):
                win.open_control_panel()
            else:
                InfoBar.warning("无法打开控制面板", "主窗口尚未就绪",
                                parent=self, duration=3000, position=InfoBarPosition.TOP)
        except Exception as e:
            InfoBar.error("打开控制面板失败", str(e),
                          parent=self, duration=4000, position=InfoBarPosition.TOP)

    def _open_output_dir(self):
        out_dir = getattr(self._svc_module, "OUTPUT_DIR", "")
        if not out_dir:
            out_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "output")
        out_dir = os.path.abspath(out_dir)
        try:
            os.makedirs(out_dir, exist_ok=True)
            os.startfile(out_dir)                     # Windows
        except Exception as e:
            dark_msg_box(self, QMessageBox.Information, "录制目录", f"{out_dir}\n\n（打开失败: {e}）")

    def _poll_status(self):
        """每秒拉一次 /status；服务没在跑就直接标未运行。"""
        if self._status_busy:
            return
        if not self._svc_ok:
            self._on_status({})
            return
        if requests is None:
            return
        # Miracast 接收状态（1Hz，和 /status 同一个节拍，省一个定时器）
        if self._cast_on:
            self._poll_cast_status()
        self._status_busy = True
        port = self._port

        def work():
            data = {}
            try:
                r = requests.get(f"http://127.0.0.1:{port}/status", timeout=1.5,
                                 headers=MIRROR_AUTH)
                if r.status_code == 200:
                    data = r.json() or {}
            except Exception:
                data = {}
            self._status_result.emit(data)

        threading.Thread(target=work, daemon=True, name="mirror-status").start()

    def _on_status(self, d):
        self._status_busy = False
        self._check_live_window_closed()
        # 以**真实状态**校准开关按钮：服务可能不是在本页启动的
        # （开机时 main.py 会自动拉起 5423；电脑画面推流也可能是手机端发起的）。
        # 能读到 /status 就说明服务在跑；读不到就当没在跑（点按钮即可重新拉起）。
        self._svc_ok = bool(d)
        self._sync_toggle_labels()
        try:
            if not d:
                if not self._svc_ok:
                    self.svc_state_label.setText("服务状态：未启动（首次进本页会自动启动）")
                else:
                    self.svc_state_label.setText(f"服务状态：已启动但无响应（端口 {self._port}）")
                self.svc_stat_label.setText("等待画面…")
                return

            # ★ 2026-10-24：同步手机当前模式到下拉（只显示，不再下发，避免回环）
            #   以前电脑端一直显示"仅音频"，就是因为这个下拉从来没被 /status 校准过。
            try:
                _mm = str(d.get("mirror_mode", ""))
                if _mm in ("0", "1", "2"):
                    _idx = int(_mm)
                    if hasattr(self, "mode_combo") and self.mode_combo.currentIndex() != _idx:
                        self.mode_combo.blockSignals(True)
                        self.mode_combo.setCurrentIndex(_idx)
                        self.mode_combo.blockSignals(False)
            except Exception:
                pass
            client = d.get("active_client") or "无"
            live = d.get("live") or {}
            audio = d.get("audio") or {}
            self.svc_state_label.setText(
                f"服务状态：运行中 · 端口 {self._port} · 投屏手机 {client}")
            self.svc_stat_label.setText(
                f"收到帧 {d.get('received', 0)} · 写入 {d.get('written', 0)} · "
                f"输出 {d.get('out_fps', 0)}fps（实测输入 {d.get('measured_fps') or '-'}） · "
                f"画面 {live.get('w', 0)}x{live.get('h', 0)}（观看端 {live.get('clients', 0)}） · "
                f"音频 {'录' if audio.get('recording') else '待机'}"
                f"{'/' + str(audio.get('rate')) + 'Hz' if audio.get('rate') else ''}")

            # 录制态与窗口联动
            rec = bool(d.get("recording"))
            self._recording = rec
            self.rec_btn.setText("■ 停止录制" if rec else "● 开始录制")
            if rec:
                self.rec_status_label.setText(
                    f"录制：进行中 #{d.get('recording_id') or ''} · {d.get('elapsed', 0)}s / "
                    f"{d.get('written', 0)} 帧")
            else:
                files = d.get("last_files") or []
                if files:
                    f0 = files[0]
                    self.rec_status_label.setText(
                        f"录制：已停止 → {f0.get('filename', '?')} "
                        f"（{f0.get('duration', 0)}s / {f0.get('frames', 0)} 帧 / {f0.get('fps', 0)}fps）")
                else:
                    self.rec_status_label.setText("录制：未开始（默认不录制）")

            # 手机开始推流后，自动把「手机屏幕」窗口弹出来。
            # 「仅音频」模式手机不发画面，active_client 一直为空，所以服务那边
            # 收到 /audio_start、/audio、/mode 也会记一次会话（status.session），
            # 这里一并认，否则仅音频永远不弹窗。
            mirroring = (client != "无") or bool(d.get("session"))
            if not mirroring:
                # 会话结束：清掉抑制，下一轮投屏重新自动弹
                self._live_suppressed = False
            elif not self._live_window_opened and not self._live_suppressed:
                self._live_window_opened = True
                QTimer.singleShot(200, self._open_live_window)

            # 手机端停了投屏（连续 3 秒没有客户端）→ 「手机投屏到电脑」按钮状态回归
            if client == "无" and self._mirror_on:
                self._no_client_polls = getattr(self, "_no_client_polls", 0) + 1
                if self._no_client_polls >= 3:
                    self._no_client_polls = 0
                    self._mirror_on = False
                    self.phone_to_pc_btn.setText("启动手机投屏")
            else:
                self._no_client_polls = 0
        except Exception:
            pass

    def _check_live_window_closed(self):
        """检测「手机屏幕」窗口是否已关闭：关闭且正处于投屏时，自动停止手机端投屏。

        窗口是独立进程（mirror_server._live_window_proc），关闭后进程退出；
        这里每秒轮询一次它的存活状态，避免引入跨进程回调。
        """
        if not self._live_window_opened:
            return
        try:
            alive = bool(self._svc_module and self._svc_module.is_live_window_open())
        except Exception:
            alive = True      # 拿不到状态就当成还开着，避免误停
        if alive:
            return

        # 窗口已退出：收掉"已打开"标记，若正在投屏则自动停止手机端投屏。
        # 同时置抑制位：用户是自己关的窗，这一轮投屏内不要再自动弹回来。
        self._live_window_opened = False
        self._live_suppressed = True
        if self._mirror_on:
            try:
                self.manager.send_action("mirror_stop")
            except Exception:
                pass
            self._mirror_on = False
            self.phone_to_pc_btn.setText("启动手机投屏")
            InfoBar.info("已停止投屏",
                         "手机屏幕窗口已关闭，已自动停止投屏。",
                         parent=self, duration=3000, position=InfoBarPosition.TOP)

    # ==================== 投屏启停（电脑端发起）====================

    def _toggle_phone_mirror(self):
        """手机投屏到电脑：让手机端启动参考工程那套 MirrorService（推到本机 5423）"""
        try:
            if self._mirror_on:
                # 真停：下发 mirror_stop 让手机端停掉 MediaProjection，
                # 不是"电脑端不收了"就算完 —— 手机那边必须真的结束投屏。
                self.manager.send_action("mirror_stop")
                # 顺手收掉「手机屏幕」窗口，停完立刻看得出来
                try:
                    if self._svc_module:
                        self._svc_module.kill_live_window()
                except Exception:
                    pass
                self._mirror_on = False
                self._live_window_opened = False
                self._live_suppressed = True
                self.phone_to_pc_btn.setText("启动手机投屏")
                return

            # 先把服务拉起来，否则手机开始推帧时没人收
            self._ensure_service()

            extra = {"mirror_port": self._port}
            # 2026-10-23：两个下拉的值一起下发（0/1/2，与手机端同序）
            try:
                extra["mode"] = int(self.mode_combo.currentIndex())
                extra["audio"] = int(self.audio_combo.currentIndex())
            except Exception:
                pass
            ip = None
            # Cloudflare 隧道下局域网 IP 到不了手机，必须把隧道地址下发；
            # 手机端会拼成 <隧道根>/<端口> 上传（电脑那侧是本地端口代理）。
            try:
                if getattr(self.manager, "current_channel", "") == "cloudflare":
                    ip = (self.manager.get_tunnel_url() or "").strip() or None
            except Exception:
                ip = None
            if not ip:
                try:
                    self.manager._get_local_ip()
                    ip = getattr(self.manager, "local_ip", None)
                except Exception:
                    ip = None
                if ip == "127.0.0.1":
                    ip = None
            if ip:
                extra["mirror_ip"] = ip

            self.manager.send_action("mirror_start", extra)
            self._mirror_on = True
            self._live_suppressed = False      # 新发起的投屏：允许自动弹窗
            self.phone_to_pc_btn.setText("停止手机投屏")
            # 2026-10-23：用户要求「点启动后自动弹出手机屏幕窗口」。
            # 延迟 1.2s 再弹：先让手机那边把 MediaProjection / mediabridge 拉起来，
            # 否则窗口一开就去找 scrcpy，adb 还没连上会白等一轮。
            self._auto_open_after_start = True
            QTimer.singleShot(1200, self._open_live_window)
            _tgt = extra.get('mirror_ip', '（手机端已配置的地址）')
            _tgt_disp = _tgt if str(_tgt).startswith(('http://', 'https://')) else f"{_tgt}:{self._port}"
            InfoBar.info("已通知手机开始投屏",
                         f"目标 {_tgt_disp}"
                         "；首次会弹一次屏幕录制授权。",
                         parent=self, duration=4000, position=InfoBarPosition.TOP)
        except Exception as e:
            dark_msg_box(self, QMessageBox.Warning, "操作失败", f"手机投屏操作出错: {e}")

    def _toggle_record(self):
        """录制开关：等价于「手机屏幕」窗口上的录制键（都打 5423 的 /record/*）"""
        if requests is None:
            dark_msg_box(self, QMessageBox.Warning, "缺少依赖", "当前环境没有 requests，无法控制录制。")
            return
        if not self._svc_ok:
            InfoBar.warning("服务未启动", "先点「启动投屏服务」。",
                            parent=self, duration=3000, position=InfoBarPosition.TOP)
            return
        want = not self._recording
        url = f"http://127.0.0.1:{self._port}/" + ("record/start" if want else "record/stop")

        def work():
            try:
                r = requests.post(url, timeout=3, headers=MIRROR_AUTH)
                j = r.json() if r.status_code == 200 else {}
                ok = bool(j.get("ok"))
                msg = "开始录制" if want else "停止录制"
                if not ok:
                    msg += f"（服务返回 {r.status_code}）"
            except Exception as e:
                ok, msg = False, f"{type(e).__name__}: {e}"
            self._record_result.emit(ok, msg)

        threading.Thread(target=work, daemon=True, name="mirror-record").start()

    def _on_record_result(self, ok, msg):
        self.rec_status_label.setText(f"录制：{msg}" if ok else f"录制控制失败：{msg}")
        if not ok:
            InfoBar.warning("录制控制失败", msg, parent=self,
                            duration=4000, position=InfoBarPosition.TOP)

    # ==================== 接收手机系统投屏（Miracast）====================

    def _toggle_cast_receive(self):
        """开/关「接收手机系统投屏」。

        走 cast_receive.CastReceiver：
          · start_receiver() 经 explorer 携载拉起 Windows「无线显示器」；
          · 抓屏线程把它的画面送进 mirror_server._ingest_cast_bgr；
          · 音频线程环录系统声音（PCM）送进 mirror_server._push_cast_pcm。
        口画面和音频与手机 App 推流的路径**完全一致**，live_window 不用改。

        ⚠️ 依赖 mss（抓屏）与 pyaudio（环录）。缺依赖时给明确提示，
           不要静默失败 —— 用户会以为按钮没用。
        """
        if self._cast_on:
            self._stop_cast_receive()
            return

        def work():
            try:
                import cast_receive
            except Exception as e:
                self._cast_result.emit(False, f"加载接收模块失败: {e}")
                return
            try:
                # 先确认依赖（缺 mss / pyaudio 会给一句人话）
                miss = []
                for mod, pip in (("mss", "mss"), ("pyaudio", "pyaudio")):
                    try:
                        __import__(mod)
                    except Exception:
                        miss.append(pip)
                if miss:
                    self._cast_result.emit(
                        False, "缺少依赖：%s\n请先 `pip install %s`"
                        % (" ".join(miss), " ".join(miss)))
                    return
                self._ensure_service()
                if not self._svc_ok:
                    self._cast_result.emit(False, "投屏服务(5423)未启动")
                    return
                self._cast = cast_receive.CastReceiver(self._svc_module)
                ok, msg = self._cast.start()
                self._cast_result.emit(ok, msg)
            except Exception as e:
                self._cast_result.emit(False, f"{type(e).__name__}: {e}")

        threading.Thread(target=work, daemon=True, name="miracast-recv").start()

    def _stop_cast_receive(self):
        # 2026-10-23：「接收手机系统投屏」按钮已按用户要求删除，这条路不再有任何入口。
        return
        c = self._cast
        self._cast = None
        self._cast_on = False
        if c is not None:
            try:
                c.stop()
            except Exception:
                pass
        self.btn_cast_receive.setText("接收手机系统投屏")
        self.cast_stat_label.setVisible(False)
        self.cast_stat_label.setText("")

    def _on_cast_result(self, ok, msg):
        if not ok:
            self._cast = None
            self._cast_on = False
            self.btn_cast_receive.setText("接收手机系统投屏")
            self.cast_stat_label.setVisible(False)
            dark_msg_box(self, QMessageBox.Warning, "接收启动失败", msg or "未知错误")
            return
        self._cast_on = True
        self.btn_cast_receive.setText("停止接收")
        self.cast_stat_label.setVisible(True)
        self.cast_stat_label.setText(
            "Miracast 接收中：现在可以在手机上选「无线显示器」投到本机。\n"
            "画面会显示在「手机屏幕」窗口里。")
        InfoBar.success("已开启接收", msg or "接收端已启动",
                        parent=self, duration=4000, position=InfoBarPosition.TOP)
        # 自动打开显示窗口（用户等着看画面；这是本轮新操作，允许自动弹）
        self._live_suppressed = False
        self._open_live_window()

    def _poll_cast_status(self):
        # 2026-10-23：「接收手机系统投屏」已删除，这里直接返回，别再去碰不存在的控件。
        return
        """轮询 Miracast 接收状态（帧率/帧数），1Hz。"""
        c = self._cast
        if c is None:
            return
        try:
            st = c.status()
            if st.get("running"):
                self.cast_stat_label.setText(
                    "Miracast 接收中 · %.1f fps · %d 帧 · %.0fs%s"
                    % (st.get("fps", 0.0), st.get("frames", 0),
                       st.get("seconds", 0.0),
                       ("\n" + st["error"]) if st.get("error") else ""))
            else:
                self._on_cast_result(False, "接收进程已退出")
        except Exception:
            pass

    # ==================== 手机遥控（原有能力，走 58627 通道）====================

    def _request_phone_volume(self):
        """向手机请求当前媒体音量，作为滑块初始值。"""
        try:
            self.manager.send_command("get_volume")
        except Exception:
            pass

    def _on_phone_volume_changed(self, volume):
        """手机端媒体音量变化同步到滑块（电脑拖动期间不覆盖用户操作，且不在静音状态下覆盖）"""
        # 如果手机处于静音状态，收到非零音量时先取消静音
        if volume > 0 and getattr(self, '_is_phone_muted', False):
            self._is_phone_muted = False
            self.mute_indicator.setText("未静音")
            self.vol_mute_btn.setText("静音")

        if not getattr(self, '_vol_sync_enabled', True):
            return
        try:
            clamped = int(max(0, min(15, volume)))
            # 只在当前不是静音操作时更新滑块（避免用户手动调节后被手机覆盖）
            if not getattr(self, '_vol_during_drag', False):
                # Set flag to ignore valueChanged signal from this programmatic update
                self._ignore_volume_update = True
                self.vol_slider.setValue(clamped)
                self.vol_value_label.setText(str(clamped))
                self._ignore_volume_update = False
        except Exception:
            # Ensure flag is cleared even on error
            self._ignore_volume_update = False
            pass

    def _on_vol_pressed(self):
        """首次触碰滑块时立即发送当前值并短暂关闭来自手机的同步，避免回弹。"""
        self._vol_sync_enabled = False
        self._vol_during_drag = True
        value = self.vol_slider.value()
        self.manager.send_command("set_volume", extra={"volume": value})
        self._last_vol_send = time.time()
        QTimer.singleShot(300, lambda: setattr(self, '_vol_sync_enabled', True))
        QTimer.singleShot(100, lambda: setattr(self, '_vol_during_drag', False))

    def _on_vol_changed(self, value):
        """拖动中 50ms 节流发送"""
        # Skip if this update is from phone volume sync (avoid oscillation loop)
        if getattr(self, '_ignore_volume_update', False):
            return
        now = time.time()
        if now - getattr(self, '_last_vol_send', 0) >= 0.05:
            self.manager.send_command("set_volume", extra={"volume": value})
            self._last_vol_send = now

    def _on_vol_released(self):
        """滑块释放时发送最终值兜底"""
        value = self.vol_slider.value()
        self.manager.send_command("set_volume", extra={"volume": value})
        self._last_vol_send = time.time()

    def _on_phone_mute_changed(self, muted: bool):
        """手机静音状态变化，更新UI指示器"""
        try:
            self._is_phone_muted = muted
            if muted:
                self.mute_indicator.setText("🔇 静音")
                self.vol_mute_btn.setText("取消静音")
            else:
                self.mute_indicator.setText("未静音")
                self.vol_mute_btn.setText("静音")
        except Exception:
            pass

    def _toggle_phone_mute(self):
        """切换手机静音状态"""
        try:
            if getattr(self, '_is_phone_muted', False):
                current_vol = self.vol_slider.value() if self.vol_slider.value() > 0 else 7
                self.manager.send_command("vol_mute")
                QTimer.singleShot(100, lambda: self.manager.send_command(
                    "set_volume", extra={"volume": current_vol}))
                self._is_phone_muted = False
            else:
                self.manager.send_command("vol_mute")
                self._is_phone_muted = True
                self.vol_slider.setValue(0)
                self.vol_value_label.setText("0")
        except Exception:
            pass

    def _grab_mirror_frame(self):
        """取「投屏最新一帧」的 JPEG 字节，拿不到返回 (None, 0, 0)。

        优先走进程内的 `mirror_server._live_jpeg`（零拷贝、零延迟）；
        服务不在本进程、或还没出帧，就退回 HTTP `/frame.jpg`。
        """
        # ① 进程内直取
        try:
            m = sys.modules.get("mirror_server")
            if m is not None:
                jpg = getattr(m, "_live_jpeg", None)
                if jpg:
                    return (bytes(jpg),
                            int(getattr(m, "_live_w", 0) or 0),
                            int(getattr(m, "_live_h", 0) or 0))
        except Exception:
            pass
        # ② HTTP 兜底
        if requests is not None:
            try:
                r = requests.get(f"http://127.0.0.1:{self._port}/frame.jpg",
                                 headers=MIRROR_AUTH, timeout=3)
                if r.status_code == 200 and r.content:
                    return r.content, 0, 0
            except Exception:
                pass
        return None, 0, 0

    def _on_screenshot_ok(self, local_path, w=0, h=0, via=""):
        """截图成功：非阻塞提示 + 告知手机端（历史里也能看到）。"""
        try:
            self.manager.send_action("screenshot_saved",
                                     extra={"message": "截图已保存到电脑", "path": local_path})
        except Exception:
            pass
        dim = f"（{w}×{h}）" if (w and h) else ""
        InfoBar.success(
            "截图已保存",
            f"{os.path.basename(local_path)}{dim} · 取图方式：{via}",
            parent=self, duration=4500, position=InfoBarPosition.TOP_RIGHT)

    def _phone_screenshot(self):
        """手机截图 —— 2026-10-21 换实现（用户反馈原来的方式「无法正常使用」）。

        以前只有两条路：ADB `screencap`（要 ADB 连着）、或给手机发个截图请求
        （要手机端配合、还可能没反应）。两条都不稳。

        现在只有两级，**不从手机那边要图**：
          ① **投屏最新帧**：投屏在推流时 PC 手上本来就有整帧 JPEG，直接落盘。
             不依赖 ADB、不用手机配合、点一下就出图 —— 这是主路径。
          ② **ADB screencap**：投屏没开、但 ADB 连着时的兜底。
          拿不到就明确提示「先启动投屏」，**不再发截图请求**（2026-10-21 用户要求）。
        """
        # 截图目录跟随接收目录（自动创建，具备不可用回退），避免硬编码盘符
        screenshot_dir = os.path.join(self.manager.receive_dir, "screenshots")
        try:
            os.makedirs(screenshot_dir, exist_ok=True)
        except Exception as e:
            dark_msg_box(self, QMessageBox.Warning, "创建目录失败",
                         f"无法创建截图保存目录:\n{screenshot_dir}\n错误: {e}")
            return

        timestamp = time.strftime("%Y%m%d_%H%M%S")

        # ① 投屏最新帧（主路径）
        data, fw, fh = self._grab_mirror_frame()
        if data:
            local_path = os.path.join(screenshot_dir, f"phone_{timestamp}.jpg")
            try:
                with open(local_path, "wb") as f:
                    f.write(data)
            except Exception:
                local_path = None
            if local_path:
                self._on_screenshot_ok(local_path, fw, fh, via="投屏最新帧")
                return

        # ② ADB screencap（兜底）
        if getattr(self.manager, "adb_device_id", None):
            local_path = os.path.join(screenshot_dir, f"phone_{timestamp}.png")
            try:
                self.manager.adb_screenshot(local_path)
                if os.path.exists(local_path) and os.path.getsize(local_path) > 0:
                    self._on_screenshot_ok(local_path, 0, 0, via="ADB")
                    return
            except Exception:
                pass

        # ③ 让手机**复用已拿到的投屏授权**抓一帧回传
        #    2026-10-21 用户要求：投屏授权过就复用那个状态来截图，不该逼用户重新开投屏；
        #    没有授权时手机端会自己弹系统授权框。对应实现见
        #    手机端 ScreenshotActivity：优先借 PhoneHubMirrorService.heldProjection。
        try:
            self.manager.send_action("screenshot_request")
            InfoBar.info(
                "已让手机截图",
                "本机没有可用画面，已通知手机用投屏授权抓一帧回传"
                "（若还没授权过，手机上会弹一次授权框）。",
                parent=self, duration=5000, position=InfoBarPosition.TOP_RIGHT)
        except Exception as e:
            dark_msg_box(self, QMessageBox.Warning, "截图失败",
                         f"本机拿不到画面，通知手机截图也发不出去：{e}")

    # ==================== 电脑 → 手机 ====================

    def _toggle_pc_stream(self):
        """电脑画面推流到手机 启停切换

        电脑端只负责把帧缓存到 _latest_frame；必须发 pc_stream_start 通知手机端
        启动轮询拉取（startPcFramePolling），否则手机端永远不会来拉 → 看似"没效果"。
        """
        try:
            if self.manager._pc_stream_running:
                self.manager.stop_pc_stream()
                self.manager.send_action("pc_stream_stop")
                self.pc_stream_btn.setText("启动电脑画面推流")
            else:
                self.manager.start_pc_stream()
                self.manager.send_action("pc_stream_start")
                self.pc_stream_btn.setText("关闭电脑画面推流")
        except Exception as e:
            dark_msg_box(self, QMessageBox.Warning, "操作失败", f"推流操作出错: {e}")
        self._refresh_pc_stream_state()
