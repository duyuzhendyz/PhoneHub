import os
import json
import sys

# ⚠️ QSlider / Qt / bg_manager 随「界面背景」功能一起移除了（桌面端不再提供自定义外观），
# 这里相应去掉它们的 import。QFileDialog 还在用（选接收文件夹）。
from PyQt5.QtWidgets import (QWidget, QVBoxLayout, QHBoxLayout,
                               QMessageBox, QFileDialog, QApplication)
from PyQt5.QtGui import QFont
from styles import get_theme, set_theme, apply_dark_title_bar, _c, dark_msg_box
from ui import palette
from ui.compat import (CardWidget, TitleLabel, BodyLabel, SubtitleLabel,
                            PushButton, PrimaryPushButton,
                            LineEdit, CheckBox, ComboBox,
                            setFont, FluentIcon as FIF,
                            InfoBar, InfoBarPosition, setThemeColor,
                            SmoothScrollArea)

# 「右键 → 发送到 → 发送到手机」的安装/卸载逻辑（该模块不 import PyQt5）
_DESKTOP_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if _DESKTOP_DIR not in sys.path:
    sys.path.insert(0, _DESKTOP_DIR)
import sendto_menu  # noqa: E402

SETTINGS_FILE = os.path.join(os.path.expanduser("~"), "PhoneHub", "data", "settings.json")


class SettingsPage(QWidget):
    def __init__(self, manager):
        super().__init__()
        self.manager = manager
        self.settings_data = {}
        self._last_connected = False  # 跟踪连接状态，用于 phone_status_label
        self._load_settings()
        self._setup_ui()

    def _load_settings(self):
        try:
            os.makedirs(os.path.dirname(SETTINGS_FILE), exist_ok=True)
            if os.path.exists(SETTINGS_FILE):
                with open(SETTINGS_FILE, 'r', encoding='utf-8') as f:
                    self.settings_data = json.load(f)
        except Exception:
            self.settings_data = {}

    def _save_settings(self):
        try:
            os.makedirs(os.path.dirname(SETTINGS_FILE), exist_ok=True)
            with open(SETTINGS_FILE, 'w', encoding='utf-8') as f:
                json.dump(self.settings_data, f, ensure_ascii=False, indent=2)
        except Exception:
            pass

    def _setup_ui(self):
        layout = QVBoxLayout(self)
        layout.setContentsMargins(24, 20, 24, 20)
        layout.setSpacing(16)

        title = TitleLabel("设置")
        setFont(title, 24, QFont.Bold)
        layout.addWidget(title)

        subtitle = BodyLabel("自定义 PhoneHub 的外观和行为")
        layout.addWidget(subtitle)

        scroll_area = SmoothScrollArea()
        scroll_area.setWidgetResizable(True)
        scroll_area.setFrameShape(SmoothScrollArea.NoFrame)
        scroll_area.setStyleSheet("background: transparent;")

        scroll_content = QWidget()
        scroll_layout = QVBoxLayout(scroll_content)
        scroll_layout.setContentsMargins(0, 0, 0, 0)
        scroll_layout.setSpacing(12)

        # ===== 外观 / 主题 =====
        theme_card = CardWidget()
        theme_layout = QVBoxLayout(theme_card)
        theme_layout.setContentsMargins(16, 16, 16, 16)
        theme_layout.setSpacing(12)

        theme_title = SubtitleLabel("外观")
        theme_layout.addWidget(theme_title)

        theme_desc = BodyLabel("选一个界面风格，切换后立即生效，重启程序也保持")
        theme_layout.addWidget(theme_desc)

        theme_btn_layout = QHBoxLayout()
        theme_btn_layout.setSpacing(10)

        self.theme_combo = ComboBox()
        self.theme_combo.setFixedWidth(260)
        self._theme_keys = []
        for key, label in palette.theme_items():
            self.theme_combo.addItem(label, userData=key)
            self._theme_keys.append(key)
        self.theme_combo.currentIndexChanged.connect(self._on_theme_combo)

        theme_btn_layout.addWidget(BodyLabel("界面风格"))
        theme_btn_layout.addWidget(self.theme_combo)
        theme_btn_layout.addStretch()
        theme_layout.addLayout(theme_btn_layout)

        self.theme_status = BodyLabel("")
        theme_layout.addWidget(self.theme_status)
        self._sync_theme_widgets()            # 初始化文案与下拉选中项

        scroll_layout.addWidget(theme_card)

        # ⚠️ 「界面背景」与「主题色」两块卡片已按需求移除（桌面端不再提供自定义外观）。
        # 外观统一由 AppBackground 的默认值决定。

        # ===== 连接设置 =====
        conn_card = CardWidget()
        conn_layout = QVBoxLayout(conn_card)
        conn_layout.setContentsMargins(16, 16, 16, 16)
        conn_layout.setSpacing(12)

        conn_title = SubtitleLabel("连接设置")
        conn_layout.addWidget(conn_title)

        port_row = QHBoxLayout()
        port_row.addWidget(BodyLabel("监听端口:"))
        self.port_input = LineEdit()
        self.port_input.setText(str(self.manager.port))
        self.port_input.setMinimumWidth(200)
        port_row.addWidget(self.port_input)
        port_row.addStretch()
        conn_layout.addLayout(port_row)

        token_row = QHBoxLayout()
        token_row.addWidget(BodyLabel("连接令牌:"))
        self.paw_token_input = LineEdit()
        # 令牌只有一个权威来源：ConnectionManager（读 desktop/settings.json 的 secret_token）。
        # 旧版这里读的是 paw_token 这个已废弃的副本键，会出现"界面显示 A、实际用 B"。
        self.paw_token_input.setText(self.manager.secret_token or self.manager.DEFAULT_SECRET_TOKEN)
        self.paw_token_input.setEchoMode(LineEdit.Password)
        self.paw_token_input.setMinimumWidth(200)
        token_row.addWidget(self.paw_token_input)
        token_row.addStretch()
        conn_layout.addLayout(token_row)

        self.auto_start_cb = CheckBox("开机自动启动")
        conn_layout.addWidget(self.auto_start_cb)

        self.save_conn_btn = PrimaryPushButton("保存连接设置")
        self.save_conn_btn.clicked.connect(self._save_conn_settings)
        conn_layout.addWidget(self.save_conn_btn)

        scroll_layout.addWidget(conn_card)

        # ===== 公网地址（Cloudflare 隧道）=====
        tunnel_card = CardWidget()
        tl = QVBoxLayout(tunnel_card)
        tl.setContentsMargins(16, 16, 16, 16)
        tl.setSpacing(10)

        tl.addWidget(SubtitleLabel("公网地址（Cloudflare 隧道）"))
        tunnel_desc = BodyLabel(
            "由你自己填写电脑当前的公网地址（例如 https://xxx.trycloudflare.com），填好点下方\n"
            "「保存连接设置」保存。本程序不会去任何地方自动获取地址。\n"
            "访问规则：<公网地址>/<端口>/  →  本机该端口，所以手机端填「公网地址」即可，端口由 App 拼接。\n"
            "主服务（58627）、电脑声音（4598 + 音频 4599）与投屏（5423）都能走隧道；\n"
            "投屏需要在 cloudflared 的 ingress 里同样加一条 <公网地址>/5423 → 本机 5423 的转发规则。"
        )
        tunnel_desc.setWordWrap(True)
        tl.addWidget(tunnel_desc)

        tunnel_url_row = QHBoxLayout()
        tunnel_url_row.addWidget(BodyLabel("公网地址:"))
        self.tunnel_url_input = LineEdit()
        self.tunnel_url_input.setText(self.manager.get_tunnel_url())
        self.tunnel_url_input.setPlaceholderText("https://xxx.trycloudflare.com")
        self.tunnel_url_input.setMinimumWidth(320)
        tunnel_url_row.addWidget(self.tunnel_url_input, 1)
        tl.addLayout(tunnel_url_row)

        self.tunnel_effective = BodyLabel("手机端实际访问：--")
        tl.addWidget(self.tunnel_effective)

        self.tunnel_copy_btn = PushButton("复制公网地址")
        self.tunnel_copy_btn.setFixedHeight(36)
        tl.addWidget(self.tunnel_copy_btn)

        scroll_layout.addWidget(tunnel_card)

        self.tunnel_copy_btn.clicked.connect(self._copy_tunnel_url)
        self.tunnel_url_input.textChanged.connect(self._update_effective_tunnel)
        self._update_effective_tunnel()

        # ===== 手机端设置 =====
        phone_card = CardWidget()
        phone_layout = QVBoxLayout(phone_card)
        phone_layout.setContentsMargins(16, 16, 16, 16)
        phone_layout.setSpacing(12)

        phone_title = SubtitleLabel("手机端设置")
        phone_layout.addWidget(phone_title)

        self.never_sleep_cb = CheckBox("永不休眠 (发送到手机)")
        self.never_sleep_cb.setChecked(self.settings_data.get("never_sleep", False))
        self.never_sleep_cb.toggled.connect(self._on_never_sleep_toggled)
        phone_layout.addWidget(self.never_sleep_cb)

        self.phone_status_label = BodyLabel("")
        phone_layout.addWidget(self.phone_status_label)

        scroll_layout.addWidget(phone_card)

        # ===== 投屏设置（「手机屏幕」窗口）=====
        # ⚠️ 这两个键写在 ~/PhoneHub/data/settings.json —— 「手机屏幕」窗口(live_window.py)
        # 是**独立进程**，它每 2 秒 stat 一次这个文件（live_window._poll_cfg），
        # 所以改完**不用重启投屏窗口**，也不用重启桌面 app。键名与那边一一对应：
        #   · mirror_top_bar (bool, 默认 true)                     —— #18 顶部状态栏开关
        #   · scrcpy_clarity ("sd"/"hd"/"native", 默认 hd)          —— #13 scrcpy 清晰度档
        mirror_card = CardWidget()
        mirror_layout = QVBoxLayout(mirror_card)
        mirror_layout.setContentsMargins(16, 16, 16, 16)
        mirror_layout.setSpacing(12)

        mirror_layout.addWidget(SubtitleLabel("投屏设置（「手机屏幕」窗口）"))

        self.mirror_top_bar_cb = CheckBox("显示顶部状态栏")
        self.mirror_top_bar_cb.setChecked(
            bool(self.settings_data.get("mirror_top_bar", True)))
        self.mirror_top_bar_cb.stateChanged.connect(self._on_mirror_top_bar_changed)
        mirror_layout.addWidget(self.mirror_top_bar_cb)

        _tb_desc = BodyLabel(
            "关掉后「手机屏幕」窗口只保留底部按钮栏，画面区更大。默认开（重启也不影响）。")
        _tb_desc.setWordWrap(True)
        mirror_layout.addWidget(_tb_desc)

        clarity_row = QHBoxLayout()
        clarity_row.addWidget(BodyLabel("scrcpy 清晰度:"))
        self.clarity_combo = ComboBox()
        self.clarity_combo.setFixedWidth(220)
        # 值的键名必须和 live_window.SCRCPY_CLARITY_TIERS 一致，别自己改字符串。
        # 2026-10-28（用户给定三档命令行）：
        #   sd     → scrcpy -m 1080 -b 4M --video-codec=h264
        #   hd     → scrcpy -m 1920 -b 8M --video-codec=h264
        #   native → scrcpy -m 2340 -b 8M --video-encoder=c2.android.avc.encoder（软件编码器）
        self._clarity_keys = []
        for _key, _label in (("sd", "标清（1080p，省流量）"),
                             ("hd", "高清（1920p，默认）"),
                             ("native", "原生（2340p，最清晰）")):
            self.clarity_combo.addItem(_label, userData=_key)
            self._clarity_keys.append(_key)
        _cur = str(self.settings_data.get("scrcpy_clarity") or "hd").lower()
        # 老键名（low/medium/high）迁移到新键名
        _cur = {"low": "sd", "medium": "sd", "high": "hd"}.get(_cur, _cur)
        if _cur not in self._clarity_keys:
            _cur = "hd"
        self.clarity_combo.setCurrentIndex(self._clarity_keys.index(_cur))
        self.clarity_combo.currentIndexChanged.connect(self._on_clarity_changed)
        clarity_row.addWidget(self.clarity_combo)
        clarity_row.addStretch(1)
        mirror_layout.addLayout(clarity_row)

        _cl_desc = BodyLabel(
            "标清/高清走手机硬件编码器；原生档要 1080×2340 全分辨率，必须用软件编码器"
            "（硬件编码器长边上限 1920），所以原生档更吃手机 CPU。\n"
            "切换后「手机屏幕」窗口会自动重启 scrcpy 生效，画面/音频不断（不用重启程序）。")
        _cl_desc.setWordWrap(True)
        mirror_layout.addWidget(_cl_desc)

        scroll_layout.addWidget(mirror_card)

        # ===== 剪贴板设置 =====
        clip_card = CardWidget()
        clip_layout = QVBoxLayout(clip_card)
        clip_layout.setContentsMargins(16, 16, 16, 16)
        clip_layout.setSpacing(12)

        clip_title = SubtitleLabel("剪贴板设置")
        clip_layout.addWidget(clip_title)

        self.auto_sync_cb = CheckBox("自动同步剪贴板")
        self.auto_sync_cb.setChecked(self.settings_data.get("auto_sync", True))
        clip_layout.addWidget(self.auto_sync_cb)

        history_row = QHBoxLayout()
        history_row.addWidget(BodyLabel("历史记录上限:"))
        self.clip_history_limit = LineEdit()
        self.clip_history_limit.setText(str(self.settings_data.get("clip_history_limit", 500)))
        self.clip_history_limit.setMaximumWidth(120)
        history_row.addWidget(self.clip_history_limit)
        history_row.addStretch()
        clip_layout.addLayout(history_row)

        scroll_layout.addWidget(clip_card)

        # ===== 接收设置 =====
        recv_card = CardWidget()
        recv_layout = QVBoxLayout(recv_card)
        recv_layout.setContentsMargins(16, 16, 16, 16)
        recv_layout.setSpacing(12)

        recv_title = SubtitleLabel("接收设置")
        recv_layout.addWidget(recv_title)

        recv_dir_row = QHBoxLayout()
        recv_dir_row.addWidget(BodyLabel("接收文件夹:"))
        self.recv_dir_label = BodyLabel(self.manager.receive_dir)
        self.recv_dir_label.setWordWrap(True)
        recv_dir_row.addWidget(self.recv_dir_label, 1)
        recv_layout.addLayout(recv_dir_row)

        self.browse_recv_btn = PushButton("选择文件夹")
        self.browse_recv_btn.clicked.connect(self._browse_recv_dir)
        recv_layout.addWidget(self.browse_recv_btn)

        self.auto_open_cb = CheckBox("接收完成后打开文件夹")
        self.auto_open_cb.setChecked(self.settings_data.get("auto_open", False))
        recv_layout.addWidget(self.auto_open_cb)

        # 「自动接收」（2026-10-20 用户要求挪到设置页）：手机发来的文件直接接收，
        # 不用切到「文件传输」页点「接受」；关着就必须点一下才开始（默认关）。
        # ⚠️ 手机端也有一个同名开关，管它收电脑发过去的文件 —— 两端各自独立。
        self.auto_accept_cb = CheckBox("自动接收（手机发来文件时直接接收，不再询问）")
        self.auto_accept_cb.setChecked(bool(getattr(self.manager, "auto_accept_receive", False)))
        self.auto_accept_cb.stateChanged.connect(self._on_auto_accept_changed)
        recv_layout.addWidget(self.auto_accept_cb)

        scroll_layout.addWidget(recv_card)

        # ===== 右键菜单（发送到手机）=====
        # 往 Windows 的「发送到」文件夹放一个 .lnk，资源管理器右键就能直接发文件给手机。
        # 逻辑全在 sendto_menu.py（那个模块不 import PyQt5，命令行也能单独用）。
        sendto_card = CardWidget()
        sendto_layout = QVBoxLayout(sendto_card)
        sendto_layout.setContentsMargins(16, 16, 16, 16)
        sendto_layout.setSpacing(12)

        sendto_title = SubtitleLabel("右键菜单")
        sendto_layout.addWidget(sendto_title)

        sendto_desc = BodyLabel(
            "把「发送到手机」加进资源管理器的右键「发送到」菜单：\n"
            "右键文件 → 发送到 → " + sendto_menu.MENU_NAME)
        sendto_desc.setWordWrap(True)
        sendto_layout.addWidget(sendto_desc)

        self.sendto_status = BodyLabel(sendto_menu.status())
        sendto_layout.addWidget(self.sendto_status)

        sendto_row = QHBoxLayout()
        sendto_row.setSpacing(10)
        self.sendto_install_btn = PrimaryPushButton("添加到右键菜单")
        self.sendto_install_btn.clicked.connect(self._install_sendto)
        sendto_row.addWidget(self.sendto_install_btn)
        self.sendto_remove_btn = PushButton("从右键菜单移除")
        self.sendto_remove_btn.clicked.connect(self._uninstall_sendto)
        sendto_row.addWidget(self.sendto_remove_btn)
        sendto_row.addStretch(1)
        sendto_layout.addLayout(sendto_row)

        scroll_layout.addWidget(sendto_card)

        # ===== 关于 =====
        about_card = CardWidget()
        about_layout = QVBoxLayout(about_card)
        about_layout.setContentsMargins(16, 16, 16, 16)
        about_layout.setSpacing(12)

        about_title = SubtitleLabel("关于")
        about_layout.addWidget(about_title)
        about_layout.addWidget(BodyLabel("PhoneHub 电脑端"))
        about_layout.addWidget(BodyLabel("版本: 1.0.0"))
        ip_label = BodyLabel("电脑IP: " + self.manager.local_ip)
        about_layout.addWidget(ip_label)
        dev_label = BodyLabel("设备ID: " + self.manager.device_id[:8] + "...")
        about_layout.addWidget(dev_label)

        scroll_layout.addWidget(about_card)

        scroll_layout.addStretch()
        scroll_area.setWidget(scroll_content)
        layout.addWidget(scroll_area)

        # 连接手机状态信号以更新显示
        try:
            self.manager.phone_status_received.connect(self._on_phone_status)
            self.manager.connection_status_changed.connect(self._on_connection_changed)
        except Exception:
            pass
    
    # ============================== 界面背景 ==============================

    def _repolish_all(self):
        """主题切换后让所有已建好的页面重新套用样式。

        各页面的内联样式（QGroupBox / QTabWidget / 卡片 / 列表项…）都是构造时
        用当时的 _c() 拼死的；切主题只是换了 qfluentwidgets 的全局主题，
        已经建好的控件不会自己重算 —— 这就是「切了主题，前一个主题的部分组件没变」。
        unpolish/polish 强制 Qt 重新解析样式表，页面不用重建。
        """
        try:
            win = self.window()
            if win is None:
                return
            for w in win.findChildren(QWidget):
                try:
                    w.style().unpolish(w)
                    w.style().polish(w)
                    w.update()
                except Exception:
                    pass
            # 内联样式表是按旧配色**拼成字符串**设置的，unpolish/polish 换不掉字符串本身；
            # 有 refresh_theme() 的页面自己重拼一遍（各页面按需实现，没有就跳过）。
            try:
                stacked = getattr(win, "stackedWidget", None)
                pages = []
                if stacked is not None:
                    for i in range(stacked.count()):
                        pages.append(stacked.widget(i))
                for p in pages:
                    fn = getattr(p, "refresh_theme", None)
                    if callable(fn):
                        try:
                            fn()
                        except Exception:
                            pass
            except Exception:
                pass
        except Exception:
            pass

    def _on_connection_changed(self, connected, channel):
        """根据连接状态更新手机状态标签显示"""
        self._last_connected = connected
        try:
            if not connected:
                self.phone_status_label.setText("未连接")
            else:
                # 如果已连接但尚未收到状态，显示等待中
                if self.phone_status_label.text() == "" or self.phone_status_label.text() == "(未知)":
                    self.phone_status_label.setText("等待状态...")
        except Exception:
            pass

    def _sync_theme_widgets(self):
        """让状态文案和下拉选中项跟随真实主题。"""
        try:
            cur = palette.current_name()
            self.theme_status.setText("当前：%s" % palette.THEME_LABELS.get(cur, cur))
            idx = self._theme_keys.index(cur) if cur in self._theme_keys else 0
            self.theme_combo.blockSignals(True)
            self.theme_combo.setCurrentIndex(idx)
            self.theme_combo.blockSignals(False)
        except Exception:
            pass

    def _on_theme_combo(self, index):
        try:
            key = self.theme_combo.itemData(index)
        except Exception:
            key = None
        if key:
            self._switch_theme(key)

    def _switch_theme(self, theme):
        """切换界面风格（theme 是主题键，见 ui/palette.THEMES）"""
        if theme == palette.current_name():
            # 已经在这个风格上：不静默 return（那样用户点了没反应会以为坏了），
            # 给一条提示并把控件状态同步一次
            self._sync_theme_widgets()
            InfoBar.info("已是这个风格", palette.THEME_LABELS.get(theme, theme),
                         parent=self, duration=1500, position=InfoBarPosition.TOP)
            return

        set_theme(theme)
        self.settings_data["theme"] = theme
        self._save_settings()

        window = self.window()
        if window:
            apply_dark_title_bar(window)
        # ⚠️ 还要刷**所有顶层窗口**：控制面板等是独立的顶层窗口，不跟着主窗口走。
        # 只刷主窗口的话，主题切到深色时控制面板的标题栏还是白底黑字（用户 2026-10-07 提的）。
        try:
            from PyQt5.QtWidgets import QApplication
            for w in QApplication.topLevelWidgets():
                if w is not window and w.isWindow() and w.isVisible():
                    apply_dark_title_bar(w)
        except Exception:
            pass

        # 关键：让已建好的页面按新主题重算样式，否则旧主题的内联配色会留在界面上
        self._repolish_all()
        self._sync_theme_widgets()

        InfoBar.success("风格已切换", palette.THEME_LABELS.get(theme, theme),
                        parent=self, duration=2000, position=InfoBarPosition.TOP)

    # ==================== 公网地址（Cloudflare 隧道）====================

    def _update_effective_tunnel(self):
        """显示手机端真正要访问的地址（隧道根 + 本机端口）。"""
        root = self.tunnel_url_input.text().strip().rstrip("/")
        if root:
            self.tunnel_effective.setText(f"手机端实际访问：{root}/{self.manager.port}/")
        else:
            self.tunnel_effective.setText("手机端实际访问：--")

    def _copy_tunnel_url(self):
        """只是把你填的地址复制到剪贴板，便于粘到手机端；不做任何获取。"""
        url = self.tunnel_url_input.text().strip()
        if not url:
            InfoBar.warning("没有地址", "请先在上面填写公网地址。",
                            parent=self, duration=3000, position=InfoBarPosition.TOP)
            return
        QApplication.clipboard().setText(url)
        self.manager.set_tunnel_url(url)
        InfoBar.success("已复制", url, parent=self,
                        duration=3000, position=InfoBarPosition.TOP)

    def _save_conn_settings(self):
        try:
            port_text = self.port_input.text().strip()
            if port_text:
                port = int(port_text)
                if not (1 <= port <= 65535):
                    dark_msg_box(self, QMessageBox.Warning, "端口无效", "端口必须在 1-65535 之间。")
                    return
                self.manager.port = port
            paw_token = self.paw_token_input.text().strip()
            if paw_token:
                self.manager.secret_token = paw_token
            # 令牌只存一处（desktop/settings.json 的 secret_token），不再另存 paw_token 副本，
            # 避免两个键不同步导致"界面显示 A、实际用 B"。
            self.manager._save_settings_cache(secret_token=paw_token or None,
                                              port=self.manager.port)
            # 隧道地址：由「刷新公网地址」自动填入，也可以手动粘贴
            self.manager.set_tunnel_url(self.tunnel_url_input.text())
            self.settings_data["auto_start"] = self.auto_start_cb.isChecked()
            self.settings_data["auto_sync"] = self.auto_sync_cb.isChecked()
            self.settings_data["auto_open"] = self.auto_open_cb.isChecked()
            try:
                self.settings_data["clip_history_limit"] = int(self.clip_history_limit.text())
            except Exception:
                pass
            self._save_settings()
            dark_msg_box(self, QMessageBox.Information, "已保存", "设置已保存。端口变更需重启生效。")
        except Exception as e:
            dark_msg_box(self, QMessageBox.Warning, "保存失败", str(e))

    def _on_never_sleep_toggled(self, checked):
        self.settings_data["never_sleep"] = checked
        self._save_settings()
        # 通过当前通道下发指令
        try:
            self.manager.send_command("never_sleep", extra={"enabled": checked})
        except Exception:
            pass

    def _on_phone_status(self, status):
        """手机端上报的状态数据"""
        try:
            # 首先检查连接状态，如果未连接则显示未知
            if not getattr(self, '_last_connected', False):
                self.phone_status_label.setText("(未知)")
                return
                
            never = status.get("never_sleep")
            if never is None:
                # 无休眠设置信息，显示默认状态
                self.phone_status_label.setText("(未知)")
            elif never:
                self.phone_status_label.setText("永不休眠 (已启用)")
            else:
                self.phone_status_label.setText("默认休眠策略")
        except Exception:
            pass

    # ── 右键「发送到」菜单 ────────────────────────────────────────────

    def _install_sendto(self):
        """把菜单项装进 Windows「发送到」（成功/失败都告诉用户）。"""
        ok, msg = sendto_menu.install()
        self._refresh_sendto_status()
        if ok:
            dark_msg_box(self, QMessageBox.Information, "已添加", msg)
        else:
            dark_msg_box(self, QMessageBox.Warning, "添加失败", msg)

    def _uninstall_sendto(self):
        ok, msg = sendto_menu.uninstall()
        self._refresh_sendto_status()
        if ok:
            dark_msg_box(self, QMessageBox.Information, "已移除", msg)
        else:
            dark_msg_box(self, QMessageBox.Warning, "移除失败", msg)

    def _refresh_sendto_status(self):
        try:
            self.sendto_status.setText(sendto_menu.status())
        except Exception:
            pass

    def _on_auto_accept_changed(self, state):
        """「自动接收」开关：立刻生效并落盘（desktop/settings.json）。"""
        on = bool(state)
        try:
            self.manager.set_auto_accept_receive(on)
        except Exception as e:
            dark_msg_box(self, QMessageBox.Warning, "保存失败", "「自动接收」设置没保存成功：%s" % e)
            return
        msg = ("已开启自动接收：手机发来的文件会直接接收" if on
               else "已关闭自动接收：手机发来的文件需要你点「接受」")
        InfoBar.success("自动接收", msg, parent=self, duration=3000,
                        position=InfoBarPosition.TOP)

    # ── 投屏设置（「手机屏幕」窗口）────────────────────────────────────
    # 两个 handler 都只做「改 self.settings_data + 立刻落盘」，
    # 真正的生效由 live_window.py 自己的 mtime 轮询完成（独立进程，没法直接调函数）。

    def _on_mirror_top_bar_changed(self, state):
        """#18：投屏窗口顶部状态栏开关（默认开）。"""
        on = bool(state)
        self.settings_data["mirror_top_bar"] = on
        self._save_settings()
        try:
            InfoBar.success(
                "投屏顶部状态栏",
                "已开启：投屏窗口显示顶部状态栏" if on else
                "已关闭：投屏窗口只保留底部按钮栏",
                parent=self, duration=2500, position=InfoBarPosition.TOP)
        except Exception:
            pass

    def _on_clarity_changed(self, index):
        """#13：scrcpy 清晰度档（sd/hd/native）—— 窗口那边会静默重启 scrcpy 生效。"""
        try:
            key = self.clarity_combo.itemData(index) or "hd"
        except Exception:
            key = "hd"
        self.settings_data["scrcpy_clarity"] = key
        self._save_settings()
        try:
            InfoBar.success(
                "scrcpy 清晰度",
                "已切换到 %s，投屏窗口会自动重连生效"
                % {"sd": "标清 1080p", "hd": "高清 1920p",
                   "native": "原生 2340p"}.get(key, key),
                parent=self, duration=3000, position=InfoBarPosition.TOP)
        except Exception:
            pass

    def _browse_recv_dir(self):
        dir_path = QFileDialog.getExistingDirectory(self, "选择接收文件夹")
        if dir_path:
            self.manager.receive_dir = dir_path
            self.recv_dir_label.setText(dir_path)
