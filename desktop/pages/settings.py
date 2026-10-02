import os
import json
from PyQt5.QtWidgets import (QWidget, QVBoxLayout, QHBoxLayout, QSlider,
                               QMessageBox, QFileDialog, QApplication)
from PyQt5.QtCore import Qt
from PyQt5.QtGui import QFont
import bg_manager
from styles import get_theme, set_theme, apply_dark_title_bar, _c, dark_msg_box
from qfluentwidgets import (CardWidget, TitleLabel, BodyLabel, SubtitleLabel,
                            PushButton, PrimaryPushButton,
                            LineEdit, CheckBox,
                            setFont, FluentIcon as FIF,
                            InfoBar, InfoBarPosition, setThemeColor,
                            SmoothScrollArea)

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

        # ===== 主题设置（Fluent Design）=====
        theme_card = CardWidget()
        theme_layout = QVBoxLayout(theme_card)
        theme_layout.setContentsMargins(16, 16, 16, 16)
        theme_layout.setSpacing(12)

        theme_title = SubtitleLabel("外观")
        theme_layout.addWidget(theme_title)

        theme_desc = BodyLabel("选择 Fluent Design 主题风格，切换后立即生效")
        theme_layout.addWidget(theme_desc)

        theme_btn_layout = QHBoxLayout()
        theme_btn_layout.setSpacing(12)

        self.dark_btn = PushButton(FIF.BRIGHTNESS, "  深色主题")
        self.dark_btn.setFixedHeight(40)
        self.light_btn = PushButton(FIF.BRUSH, "  浅色主题")
        self.light_btn.setFixedHeight(40)

        self.dark_btn.clicked.connect(lambda: self._switch_theme("dark"))
        self.light_btn.clicked.connect(lambda: self._switch_theme("light"))

        theme_btn_layout.addWidget(self.dark_btn)
        theme_btn_layout.addWidget(self.light_btn)
        theme_btn_layout.addStretch()
        theme_layout.addLayout(theme_btn_layout)

        current = get_theme()
        self.theme_status = BodyLabel(f"当前: {'深色' if current == 'dark' else '浅色'}主题")
        theme_layout.addWidget(self.theme_status)

        scroll_layout.addWidget(theme_card)

        # ===== 界面背景（纯色 / 渐变 / 图片 / 图片虚化）=====
        bg_card = CardWidget()
        bg_layout = QVBoxLayout(bg_card)
        bg_layout.setContentsMargins(16, 16, 16, 16)
        bg_layout.setSpacing(12)

        bg_layout.addWidget(SubtitleLabel("界面背景"))
        bg_layout.addWidget(BodyLabel("纯色 / 渐变色 / 选择图片 / 选择图片并虚化（图片铺满窗口）"))

        self._bg_cfg = bg_manager.load_config()

        bg_row = QHBoxLayout()
        bg_row.setSpacing(12)
        self.bg_solid_btn = PushButton("纯色")
        self.bg_grad_btn = PushButton("渐变色")
        self.bg_image_btn = PushButton("选择图片")
        self.bg_blur_btn = PushButton("图片虚化")
        for _b in (self.bg_solid_btn, self.bg_grad_btn, self.bg_image_btn, self.bg_blur_btn):
            _b.setFixedHeight(36)
            bg_row.addWidget(_b)
        bg_row.addStretch()
        bg_layout.addLayout(bg_row)

        dim_row = QHBoxLayout()
        dim_row.setSpacing(12)
        dim_row.addWidget(BodyLabel("图片变暗:"))
        self.bg_dim_slider = QSlider(Qt.Horizontal)
        self.bg_dim_slider.setRange(0, 200)
        self.bg_dim_slider.setValue(int(self._bg_cfg.get("dim", 90)))
        self.bg_dim_slider.setMinimumWidth(180)
        dim_row.addWidget(self.bg_dim_slider)
        dim_row.addStretch()
        bg_layout.addLayout(dim_row)

        self.bg_status = BodyLabel("")
        bg_layout.addWidget(self.bg_status)

        self.bg_solid_btn.clicked.connect(lambda: self._apply_bg(mode="solid"))
        self.bg_grad_btn.clicked.connect(lambda: self._apply_bg(mode="grad"))
        self.bg_image_btn.clicked.connect(lambda: self._pick_bg_image(False))
        self.bg_blur_btn.clicked.connect(lambda: self._pick_bg_image(True))
        self.bg_dim_slider.valueChanged.connect(lambda v: self._apply_bg(dim=int(v)))

        scroll_layout.addWidget(bg_card)

        accent_card = CardWidget()
        accent_layout = QVBoxLayout(accent_card)
        accent_layout.setContentsMargins(16, 16, 16, 16)
        accent_layout.setSpacing(12)
        accent_layout.addWidget(SubtitleLabel("主题色"))
        accent_layout.addWidget(BodyLabel("按钮点击 / 选中反馈的颜色"))
        accent_row = QHBoxLayout()
        accent_row.setSpacing(8)
        self.accent_btns = []
        for _col in bg_manager.ACCENTS:
            _b = PushButton()
            _b.setFixedSize(36, 36)
            _b.setStyleSheet("PushButton { background: %s; border-radius: 18px; }" % _col)
            _b.clicked.connect(lambda _=False, c=_col: self._apply_accent(c))
            self.accent_btns.append(_b)
            accent_row.addWidget(_b)
        accent_row.addStretch()
        accent_layout.addLayout(accent_row)
        scroll_layout.addWidget(accent_card)
        self._refresh_bg_status()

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

        scroll_layout.addWidget(recv_card)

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

    def _apply_bg(self, **kw):
        """保存背景配置并立即应用到主窗口。"""
        try:
            cfg = bg_manager.save_config(kw)
            self._bg_cfg = cfg
            win = self.window()
            bg_manager.apply_background(win, cfg)
            self._refresh_bg_status()
        except Exception as e:
            InfoBar.error("背景设置失败", str(e), duration=3000, parent=self)

    def _pick_bg_image(self, blur):
        """选择图片作为背景（blur=True 时同时开启虚化）。"""
        try:
            path, _ = QFileDialog.getOpenFileName(
                self, "选择背景图片", "", "图片 (*.png *.jpg *.jpeg *.bmp *.webp)")
            if not path:
                return
            cfg = bg_manager.save_config({
                "image": path,
                "mode": "blur" if blur else "image",
            })
            self._bg_cfg = cfg
            bg_manager.apply_background(self.window(), cfg)
            self._refresh_bg_status()
        except Exception as e:
            InfoBar.error("选择图片失败", str(e), duration=3000, parent=self)

    def _apply_accent(self, color):
        try:
            cfg = bg_manager.save_config({"accent": color})
            self._bg_cfg = cfg
            bg_manager.apply_accent(cfg)
            InfoBar.success("主题色已更新", "", duration=1500, parent=self)
        except Exception as e:
            InfoBar.error("主题色设置失败", str(e), duration=3000, parent=self)

    def _refresh_bg_status(self):
        try:
            mode = (self._bg_cfg or {}).get("mode", "solid")
            name = {"solid": "纯色", "grad": "渐变色", "image": "图片", "blur": "图片虚化"}.get(mode, mode)
            img = (self._bg_cfg or {}).get("image", "")
            extra = (" — " + os.path.basename(img)) if (mode in ("image", "blur") and img) else ""
            self.bg_status.setText("当前: %s%s" % (name, extra))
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

    def _switch_theme(self, theme):
        """切换 Fluent Design 主题"""
        if theme == get_theme():
            return

        set_theme(theme)
        self.settings_data["theme"] = theme
        self._save_settings()

        # 重新应用全局样式 + 自定义背景/主题色
        window = self.window()
        if window:
            apply_dark_title_bar(window)
            try:
                bg_manager.apply_background(window, self._bg_cfg)
                bg_manager.apply_accent(self._bg_cfg)
            except Exception:
                pass

        # 关键：让已建好的页面按新主题重算样式，否则旧主题的内联配色会留在界面上
        self._repolish_all()

        # 显示提示
        theme_name = "深色" if theme == "dark" else "浅色"
        InfoBar.success("主题已切换", f"已切换到{theme_name}主题",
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
            self.manager._save_settings_cache(secret_token=paw_token or None)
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

    def _browse_recv_dir(self):
        dir_path = QFileDialog.getExistingDirectory(self, "选择接收文件夹")
        if dir_path:
            self.manager.receive_dir = dir_path
            self.recv_dir_label.setText(dir_path)
