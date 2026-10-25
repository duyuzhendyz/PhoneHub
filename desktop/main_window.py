from PyQt5.QtWidgets import QWidget, QVBoxLayout, QHBoxLayout, QLabel, QDialog, QProgressBar, QFrame, QApplication
from PyQt5.QtCore import Qt, QTimer, QSize
from PyQt5.QtGui import QFont, QPixmap, QImage, QClipboard

# 主题层：原生 Qt 控件 + 全局 QSS（复刻本机 tkinter/ttk 实测值），见 desktop/ui/
# 不再用 qfluentwidgets 的控件 —— 它的标题栏/侧栏/卡片阴影/提示条动画都是 QPainter 手绘，
# QSS 压不动，而且绘制开销正是「这台电脑带不动」的来源。
from ui.compat import (NavigationItemPosition, FluentIcon as FIF,
                       PushButton, BodyLabel, TitleLabel, SubtitleLabel,
                       setFont, InfoBar, InfoBarPosition)
from ui.window_shell import PhoneHubWindow

from styles import apply_dark_title_bar, _c, get_theme
from connection_manager import ConnectionManager

# 页面导入
from pages.dashboard import DashboardPage
from pages.file_transfer import FileTransferPage
from pages.clipboard_sync import ClipboardSyncPage
from pages.text_share import TextSharePage
# 手机→电脑投屏与反向控制页面（web_pcscreen.py 是反方向的「电脑→手机/浏览器」）
from pages.screen_mirror import ScreenMirrorPage
from pages.camera import CameraPage
from pages.notifications import NotificationsPage
from pages.location_map import LocationMapPage
from pages.file_manager import FileManagerPage
from pages.apk_install import ApkInstallPage
from pages.app_manager import AppManagerPage
from pages.push_web import PushWebPage
from pages.settings import SettingsPage


class MainWindow(PhoneHubWindow):
    def __init__(self):
        # 先完成 QObject/QWidget 初始化再创建 ConnectionManager，
        # 避免其后台线程在对象构造完成前就开始发射信号
        super().__init__("PhoneHub 电脑端")
        self.manager = ConnectionManager()
        # ⚠️ 让 manager 能反向找到主窗口：角标提示窗要判断"主窗口是否可见且在前台"
        #    （在前台就不必弹角标，主界面自己会显示进度）。
        self.manager.main_window = self
        self.resize(1000, 680)
        self.setMinimumSize(960, 640)

        # 创建页面
        self._create_pages()

        # 状态栏（侧栏底部）
        self._create_status_widget()

        # 连接信号
        self._connect_signals()

        # 文件传输的角落提示窗（2026-10-20）：
        #   接收 → 屏幕右下角（任务栏上方）；发送 → 左下角。主窗口在托盘里时也看得见。
        try:
            from transfer_toast import TransferToastController
            self.transfer_toasts = TransferToastController(self.manager)
        except Exception as _e:
            self.transfer_toasts = None
            try:
                self.manager.log(f"角落提示窗初始化失败（不影响传输）: {_e}")
            except Exception:
                pass

        # 标题栏明暗跟随主题
        apply_dark_title_bar(self)

        # ⚠️ 原来这里会 bg_manager.apply_background(self) / apply_accent()
        # 按「用户之前保存的配置」套用自定义背景与主题色。
        # 该功能已按需求移除，所以这两行去掉了 —— 否则用户以前设的图片背景 /
        # 自定义主题色会一直生效，功能"去掉"了却还在显示，等于没去掉。
        # 现在外观统一走 AppBackground / 主题的默认值。

        # 启动服务器
        self.manager.start_server()

        # 控制面板（Qt 三栏）：单例，第一次打开才创建
        self._control_panel = None
        try:
            self.manager.ui_command.connect(self._on_ui_command)
        except Exception:
            pass

        # F3 截图热键监听（已禁用，保留代码不做删除）
        # self._f3_thread = None
        # self._f3_running = False
        # self._start_f3_listener()

    # ==================== 控制面板 ====================

    def open_control_panel(self):
        """打开 Qt 控制面板（单例：已开着就前置，不重复创建）。"""
        try:
            if self._control_panel is None:
                from control_panel import ControlPanel
                self._control_panel = ControlPanel(self.manager)
            self._control_panel.show()
            self._control_panel.raise_()
            self._control_panel.activateWindow()
        except Exception as e:
            try:
                InfoBar.error("打开控制面板失败", str(e), parent=self,
                              duration=5000, position=InfoBarPosition.TOP)
            except Exception:
                pass

    def is_showing_file_transfer(self):
        """当前显示的页面是不是「文件传输」页。

        角标提示窗用它决定要不要弹（2026-10-20 用户补充要求）：
        **只有**主窗口可见 + 在前台 + 正看着文件传输页时才不弹；
        在前台但看的是别的页面，照样要弹（否则用户在别的页面就完全看不到传输动静）。
        """
        try:
            return self.currentWidget() is self.file_transfer_page
        except Exception:
            return False

    def _on_ui_command(self, action):
        """本机其它进程（「手机屏幕」窗口 / 右键「发送到」脚本）请求主程序做事。

        通道：/api/local_ui（开界面）与 /api/local_send_file（右键发文件的提示）。
        """
        if action == "open_control_panel":
            self.open_control_panel()
            return
        # 右键「发送到手机」发送完成 → 主窗口右上角给一条提示
        # （脚本是 pythonw 无控制台，用户需要在这里看到"确实发出去了"）
        if action.startswith("toast:"):
            try:
                InfoBar.success("PhoneHub", action[len("toast:"):], parent=self,
                                duration=4000, position=InfoBarPosition.TOP)
            except Exception:
                pass

    def _create_pages(self):
        """创建所有页面并添加到导航"""
        self.dashboard_page = DashboardPage(self.manager)
        self.file_transfer_page = FileTransferPage(self.manager)
        self.clipboard_page = ClipboardSyncPage(self.manager)
        self.text_page = TextSharePage(self.manager)
        self.screen_mirror_page = ScreenMirrorPage(self.manager)  # 手机→电脑投屏与反向控制
        self.camera_page = CameraPage(self.manager)
        self.notifications_page = NotificationsPage(self.manager)
        self.location_map_page = LocationMapPage(self.manager)
        self.file_manager_page = FileManagerPage(self.manager)
        self.apk_install_page = ApkInstallPage(self.manager)
        self.app_manager_page = AppManagerPage(self.manager)
        self.push_web_page = PushWebPage(self.manager)
        self.settings_page = SettingsPage(self.manager)

        # 导航项列表：(页面实例, 图标, 标题, 位置)
        nav_items = [
            (self.dashboard_page,     FIF.HOME,      "仪表盘"),
            (self.file_transfer_page,  FIF.SHARE,     "文件传输"),
            (self.clipboard_page,     FIF.COPY,      "剪贴板同步"),
            (self.text_page,          FIF.CHAT,      "文字互传"),
            (self.screen_mirror_page,  FIF.VIDEO,     "投屏与反向控制"),
            (self.camera_page,        FIF.CAMERA,    "共享摄像头"),
            (self.notifications_page,  FIF.MESSAGE,   "通知读取"),
            (self.location_map_page,   FIF.DATE_TIME, "移动路线图"),
            (self.file_manager_page,   FIF.FOLDER,    "远程文件管理"),
            (self.apk_install_page,    FIF.DOWNLOAD,  "APK安装"),
            (self.app_manager_page,    FIF.ALBUM,     "应用管理"),
            (self.push_web_page,       FIF.LINK,      "推送网页"),
            (self.settings_page,       FIF.SETTING,   "设置", NavigationItemPosition.BOTTOM),
        ]

        for item in nav_items:
            page = item[0]
            icon = item[1]
            title = item[2]
            position = item[3] if len(item) > 3 else NavigationItemPosition.SCROLL
            page.setObjectName(title)
            self.addSubInterface(page, icon, title, position)

        # 默认选中仪表盘
        self.switchTo(self.dashboard_page)

        # 记录「进入页面」——属于关键操作日志（回看用户都去了哪些界面）。
        # 放在 switchTo 之后连接，避免启动时把默认页也记一条。
        try:
            self.stackedWidget.currentChanged.connect(self._on_page_changed)
        except Exception:
            pass

    def _on_page_changed(self, index):
        """切页时记一条「进入页面：X」"""
        try:
            w = self.stackedWidget.widget(index)
            name = w.objectName() if w is not None else ""
            if name:
                self.manager.log(f"进入页面：{name}")
        except Exception:
            pass

    def _create_status_widget(self):
        """侧栏底部的连接状态。
        原来这两个标签建了却从来没挂到界面上（FluentWindow 迁移时漏了），现在挂到侧栏底部。"""
        self.status_label = BodyLabel("等待连接...")
        setFont(self.status_label, 12)
        self.status_label.setWordWrap(True)
        self.ip_label = BodyLabel(f"IP: {self.manager.local_ip}:{self.manager.port}")
        setFont(self.ip_label, 11)
        self.ip_label.setObjectName('cap')
        try:
            self.set_status_widget(self.status_label, self.ip_label)
        except Exception:
            pass

    def _connect_signals(self):
        self.manager.connection_status_changed.connect(self._on_connection_changed)
        self.manager.connection_message_changed.connect(self._on_connection_message)
        self.manager.power_action_received.connect(self._on_power_action)

    def _on_connection_changed(self, connected, channel):
        c = _c()
        if connected:
            # 用户 #14：旧文案「USB 线」→「adb通道」（也可能是无线 adb，叫 USB 会误导）
            channel_names = {"wifi": "WiFi直连", "cloudflare": "Cloudflare 隧道", "adb": "adb通道"}
            self.status_label.setText(f"已连接 — {channel_names.get(channel, channel)}")
            self.status_label.setStyleSheet(f"color:{c['success']}; font-size: 12px; font-weight: 500;")
        else:
            self.status_label.setText("未连接")
            self.status_label.setStyleSheet(f"color:{c['error']}; font-size: 12px;")

    def _on_connection_message(self, message):
        c = _c()
        if not self.manager.phone_connected:
            self.status_label.setText(message)
            self.status_label.setStyleSheet(f"color:{c['warning']}; font-size: 12px;")

    def _on_power_action(self, action_type):
        if action_type in ('shutdown', 'reboot'):
            label_text = "关机" if action_type == "shutdown" else "重启"
            dlg = QDialog(self)
            dlg.setWindowTitle(f"远程{label_text}")
            dlg.setWindowFlags(dlg.windowFlags() | Qt.WindowStaysOnTopHint)
            dlg.setFixedSize(320, 160)
            layout = QVBoxLayout(dlg)

            title = TitleLabel(f"电脑即将{label_text}")
            title.setAlignment(Qt.AlignCenter)
            layout.addWidget(title)

            countdown_label = TitleLabel("30")
            countdown_label.setAlignment(Qt.AlignCenter)
            countdown_label.setStyleSheet("color: %s; font-size: 36px;" % _c()['accent'])
            layout.addWidget(countdown_label)

            progress = QProgressBar()
            progress.setRange(0, 30)
            progress.setValue(30)
            layout.addWidget(progress)

            cancel_btn = PushButton("取消")
            layout.addWidget(cancel_btn)

            remaining = [30]

            def on_tick():
                remaining[0] -= 1
                if remaining[0] <= 0:
                    timer.stop()
                    dlg.accept()
                    self._release_power_dlg(dlg)
                else:
                    countdown_label.setText(str(remaining[0]))
                    progress.setValue(remaining[0])

            timer = QTimer(dlg)
            timer.timeout.connect(on_tick)
            timer.start(1000)

            def on_cancel():
                timer.stop()
                try:
                    import subprocess
                    subprocess.Popen(['shutdown', '/a'], shell=False)
                except Exception:
                    pass
                dlg.reject()
                self._release_power_dlg(dlg)

            cancel_btn.clicked.connect(on_cancel)
            # 非阻塞显示，避免 exec_() 阻塞主事件循环（30s 倒计时期间 UI 仍可响应）
            self._power_dlg = dlg
            dlg.setWindowModality(Qt.ApplicationModal)
            dlg.show()

    def _release_power_dlg(self, dlg):
        """关闭后释放电源弹窗，避免 self._power_dlg 持有引用造成内存泄漏"""
        if getattr(self, '_power_dlg', None) is dlg:
            self._power_dlg = None
            dlg.deleteLater()

    def _start_f3_listener(self):
        """启动 F3 全局热键监听线程"""
        import threading
        import ctypes
        import time

        VK_F3 = 0x72
        self._f3_running = True

        def f3_monitor():
            was_pressed = False
            while self._f3_running:
                try:
                    state = ctypes.windll.user32.GetAsyncKeyState(VK_F3)
                    if state & 0x8000:
                        if not was_pressed:
                            was_pressed = True
                            # 检测到 F3 按下，等 2 秒后弹窗
                            time.sleep(2)
                            if self._f3_running:
                                # 在主线程弹出粘贴窗口
                                QTimer.singleShot(0, self._show_paste_screenshot_dialog)
                    else:
                        was_pressed = False
                except Exception:
                    pass
                time.sleep(0.05)

        self._f3_thread = threading.Thread(target=f3_monitor, daemon=True)
        self._f3_thread.start()

    def _show_paste_screenshot_dialog(self):
        """弹出粘贴截图窗口，接收用户 Ctrl+V 粘贴的图片"""
        dlg = QDialog(self)
        dlg.setWindowTitle("粘贴截图 — 按 Ctrl+V 粘贴图片")
        dlg.setWindowFlags(dlg.windowFlags() | Qt.WindowStaysOnTopHint)
        dlg.setFixedSize(500, 420)

        layout = QVBoxLayout(dlg)
        layout.setContentsMargins(16, 16, 16, 16)
        layout.setSpacing(10)

        title = SubtitleLabel("粘贴截图")
        layout.addWidget(title)

        hint = BodyLabel("按 Ctrl+V 粘贴你刚截的图片，粘贴后会自动发送到手机")
        hint.setStyleSheet("color: %s;" % _c()['text_secondary'])
        hint.setWordWrap(True)
        layout.addWidget(hint)

        # 图片预览区域
        from PyQt5.QtWidgets import QLabel
        preview_label = QLabel()
        preview_label.setAlignment(Qt.AlignCenter)
        preview_label.setMinimumHeight(250)
        preview_label.setStyleSheet(
            "background-color: %s; border: 1px solid %s; color: %s;"
            % (_c()['field'], _c()['frame_border'], _c()['text_secondary']))
        preview_label.setText("等待粘贴图片...")
        layout.addWidget(preview_label, 1)

        btn_row = QHBoxLayout()
        send_btn = PushButton("发送到手机")
        send_btn.setEnabled(False)
        cancel_btn = PushButton("关闭")
        btn_row.addStretch()
        btn_row.addWidget(send_btn)
        btn_row.addWidget(cancel_btn)
        layout.addLayout(btn_row)

        # 保存的图片路径
        saved_path = [None]

        def handle_paste():
            clipboard = QApplication.clipboard()
            mime = clipboard.mimeData()
            if mime.hasImage():
                img = clipboard.image()
                if img and not img.isNull():
                    # 显示预览
                    pixmap = QPixmap.fromImage(img)
                    scaled = pixmap.scaled(460, 240, Qt.KeepAspectRatio, Qt.SmoothTransformation)
                    preview_label.setPixmap(scaled)
                    preview_label.setStyleSheet("background-color: %s; border: 1px solid %s;" % (_c()['field'], _c()['frame_border']))
                    # 保存到临时文件
                    import os
                    import time as _time
                    path = os.path.join(self.manager.receive_dir, f"pc_screenshot_{int(_time.time())}.png")
                    img.save(path, "PNG")
                    saved_path[0] = path
                    send_btn.setEnabled(True)
            elif mime.hasUrls():
                urls = mime.urls()
                if urls:
                    file_path = urls[0].toLocalFile()
                    if file_path.lower().endswith(('.png', '.jpg', '.jpeg', '.bmp')):
                        pixmap = QPixmap(file_path)
                        if not pixmap.isNull():
                            scaled = pixmap.scaled(460, 240, Qt.KeepAspectRatio, Qt.SmoothTransformation)
                            preview_label.setPixmap(scaled)
                            preview_label.setStyleSheet("background-color: %s; border: 1px solid %s;" % (_c()['field'], _c()['frame_border']))
                            saved_path[0] = file_path
                            send_btn.setEnabled(True)

        def on_send():
            if saved_path[0]:
                self.manager.send_file(saved_path[0])
                self.manager.send_action("screenshot_saved", extra={"message": "电脑截图已发送"})
                InfoBar.success("已发送", "截图已发送到手机", parent=self,
                                duration=2000, position=InfoBarPosition.TOP)
            dlg.accept()

        send_btn.clicked.connect(on_send)
        cancel_btn.clicked.connect(dlg.reject)

        # 安装事件过滤器监听 Ctrl+V
        dlg.installEventFilter(dlg)
        dlg._handle_paste = handle_paste

        # 重写 keyPressEvent
        def key_press_event(event):
            if event.key() == Qt.Key_V and event.modifiers() == Qt.ControlModifier:
                handle_paste()
            else:
                QDialog.keyPressEvent(dlg, event)

        dlg.keyPressEvent = key_press_event

        # 弹窗后自动聚焦，方便直接粘贴
        dlg.show()
        dlg.raise_()
        dlg.activateWindow()
        dlg.setFocus()

    def closeEvent(self, event):
        # 最小化到托盘而不是退出
        event.ignore()
        self.hide()
