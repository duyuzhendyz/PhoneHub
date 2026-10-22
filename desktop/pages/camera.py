import time
import threading
from PyQt5.QtWidgets import (QWidget, QVBoxLayout, QHBoxLayout,
                               QFrame, QLabel, QMessageBox, QSizePolicy, QFileDialog)
from PyQt5.QtCore import Qt, QTimer
from PyQt5.QtGui import QPainter, QPixmap, QImage, QFont
from styles import get_theme, _c, apply_dark_title_bar, dark_dialog_style, dark_msg_box
from ui.compat import (CardWidget, TitleLabel, BodyLabel, SubtitleLabel,
                            PushButton, PrimaryPushButton, ComboBox, setFont,
                            FluentIcon as FIF, InfoBar, InfoBarPosition)


class CameraCanvas(QFrame):
    """摄像头画面画布：保持宽高比，尽可能放大填充区域"""

    def __init__(self, parent=None):
        super().__init__(parent)
        self._pixmap = None
        self._reused_pix = QPixmap()
        self._cached_scaled = None
        self._cached_size = None
        # 最小尺寸别设太大：手机竖着拿时画面是竖的（如 720x1280），
        # 最小宽度过大会让窗口贴合不了竖屏比例、两侧长期留黑边
        self.setMinimumSize(200, 150)
        self.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Expanding)
        # 纯黑画面底，**不要描边**：画面比例与窗口不一致时两侧会露出这层背景，
        # 原先这里有一圈 1px 的主题色描边，浅色主题下是 #D6D6D6 —— 看起来就是"窗口右边有白边"。
        self.setStyleSheet("background-color: #000000;")

    def load_frame(self, frame_data):
        """直接解码 JPEG 数据到复用的 QPixmap"""
        if self._reused_pix.loadFromData(frame_data, 'JPEG') and not self._reused_pix.isNull():
            self._pixmap = self._reused_pix
            self._cached_scaled = None
            self.update()

    def set_pixmap(self, pix):
        self._pixmap = pix
        self._cached_scaled = None
        self.update()

    def set_qimage(self, img):
        """直接用采集线程转好的 QImage 更新画面。

        比 load_frame(JPEG) 便宜得多：这里只做一次像素拷贝（QPixmap.fromImage，约 2ms），
        而 load_frame 要解码 JPEG（1280x720 实测 25ms，在 UI 线程上就是卡顿主因）。
        """
        try:
            self._pixmap = QPixmap.fromImage(img)
            self._cached_scaled = None
            self.update()
        except Exception:
            pass

    def clear(self):
        self._pixmap = None
        self._cached_scaled = None
        self.update()

    def paintEvent(self, event):
        painter = QPainter(self)
        if self._pixmap:
            if self._cached_scaled is None or self._cached_size != self.size():
                self._cached_scaled = self._pixmap.scaled(
                    self.size(), Qt.KeepAspectRatio, Qt.SmoothTransformation)
                self._cached_size = self.size()
            scaled = self._cached_scaled
            x = (self.width() - scaled.width()) // 2
            y = (self.height() - scaled.height()) // 2
            painter.drawPixmap(x, y, scaled)
        else:
            painter.setPen(Qt.white)
            painter.drawText(self.rect(), Qt.AlignCenter, "等待摄像头画面...")
        painter.end()


class CameraWindow(QWidget):
    """独立摄像头查看窗口：等比缩放，最高60fps显示
    支持手机摄像头画面（来自 camera_frame_received 信号）
    和电脑摄像头预览（从 manager._latest_camera_frame 拉取）

    这是**独立顶层窗口**（不是主窗口的子控件）：有最小化/关闭按钮、独立任务栏项，
    可自由拖动缩放。快捷键：T 切换置顶、Esc 关闭。
    """

    # 连续多久收不到帧就认为推流已停止 → 自动关窗（手机端自己 2 秒无帧也会停推流）
    STREAM_IDLE_CLOSE_SEC = 5.0

    def __init__(self, manager, mode="phone", parent=None):
        """mode: 'phone' = 查看手机摄像头, 'pc' = 电脑摄像头本地预览"""
        # 显式带上窗口按钮标志，确保是带标题栏/最小化/关闭的独立窗口
        super().__init__(parent, Qt.Window
                         | Qt.WindowMinMaxButtonsHint
                         | Qt.WindowCloseButtonHint)
        self.manager = manager
        self.mode = mode
        if mode == "phone":
            self.setWindowTitle("PhoneHub 手机摄像头")
        else:
            self.setWindowTitle("PhoneHub 电脑摄像头预览")
        # 标题栏/任务栏图标（QApplication 上设过会继承；显式一次防构造顺序问题）
        try:
            from styles import apply_app_icon
            apply_app_icon(self)
        except Exception:
            pass
        self._pix = QPixmap()
        self._latest_frame = None
        self._last_pc_frame_ref = None  # 上次解码的电脑摄像头帧引用（判重，避免同帧重复解码）
        self._last_pc_qimage_ref = None  # 上次显示的 QImage 引用（判重）
        self._last_frame_time = 0  # 上次收到帧的时间
        self._aspect_ratio = 16.0 / 9.0
        self._resizing = False
        self._topmost = False       # 默认不置顶（与「手机屏幕」窗口保持一致的偏好），按 T 切换
        self._fps = 0.0
        self._fps_count = 0
        self._fps_window_start = time.time()
        self._frame_size = ""
        self._setup_ui()
        self._display_timer = QTimer(self)
        self._display_timer.setInterval(16)
        self._display_timer.timeout.connect(self._flush_frame)
        self.resize(640, 480)
        self._update_status()

    def _setup_ui(self):
        layout = QVBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.setSpacing(0)
        self.canvas = CameraCanvas()
        layout.addWidget(self.canvas, 1)
        # 底部状态条：分辨率 / 显示帧率 / 置顶状态 + 快捷键提示。
        # 帧率在这里能直接看出"卡不卡"，不用去翻日志。
        self.status = QLabel("")
        self.status.setFixedHeight(20)
        self.status.setStyleSheet(
            "background:#1b1b1b; color:#b0b0b0; padding-left:8px; font-size:11px;")
        layout.addWidget(self.status, 0)

    def keyPressEvent(self, event):
        key = event.key()
        if key == Qt.Key_Escape:
            self.close()
            return
        if key == Qt.Key_T:
            self._set_topmost(not self._topmost)
            return
        super().keyPressEvent(event)

    def _set_topmost(self, on):
        """切换置顶。改窗口标志后必须重新 show 才生效。"""
        self._topmost = bool(on)
        flags = self.windowFlags()
        if self._topmost:
            flags |= Qt.WindowStaysOnTopHint
        else:
            flags &= ~Qt.WindowStaysOnTopHint
        self.setWindowFlags(flags)
        self.show()
        self._update_status()

    def _update_status(self):
        try:
            bits = []
            if self._frame_size:
                bits.append(self._frame_size)
            bits.append("%.1f fps" % self._fps)
            bits.append("置顶: 开" if self._topmost else "置顶: 关")
            bits.append("T 置顶 · Esc 关闭")
            self.status.setText("   ".join(bits))
        except Exception:
            pass

    def _tick_fps(self, w, h):
        """统计显示帧率（每秒刷新一次状态条）。"""
        self._fps_count += 1
        now = time.time()
        elapsed = now - self._fps_window_start
        if elapsed >= 1.0:
            self._fps = self._fps_count / elapsed
            self._fps_count = 0
            self._fps_window_start = now
            if w and h:
                self._frame_size = "%dx%d" % (w, h)
            self._update_status()

    def _fit_window_to_aspect(self):
        """把窗口宽度贴合「画布高度 × 画面比例」，避免两侧留黑边。"""
        try:
            ch = max(120, self.canvas.height())
            target_w = max(200, int(ch * self._aspect_ratio))
            if abs(target_w - self.width()) > 2:
                self._resizing = True
                self.resize(target_w, self.height())
                self._resizing = False
        except Exception:
            pass

    def showEvent(self, event):
        super().showEvent(event)
        try:
            apply_dark_title_bar(self)
        except Exception:
            pass
        if self.mode == "phone":
            try:
                self.manager.camera_frame_received.connect(self._on_frame_received)
            except Exception:
                pass
        self._display_timer.start()

    def hideEvent(self, event):
        """切走页面时停掉 16ms 刷新定时器（原先只在 closeEvent 停，切页不停）。"""
        try:
            self._display_timer.stop()
        except Exception:
            pass
        super().hideEvent(event)

    def closeEvent(self, event):
        if self.mode == "phone":
            try:
                self.manager.camera_frame_received.disconnect(self._on_frame_received)
            except Exception:
                pass
            try:
                self.manager.send_action("camera_stop")
            except Exception:
                pass
        self._display_timer.stop()
        self._latest_frame = None
        self.canvas.clear()
        super().closeEvent(event)

    def _on_frame_received(self, frame_data):
        self._latest_frame = frame_data
        self._last_frame_time = time.time()

    def _flush_frame(self):
        now = time.time()
        if self.mode == "phone":
            if not self._latest_frame:
                # 推流已停止（手机端点了停止 / 摄像头被占用 / 断网）→ 直接关窗，
                # 不要留一个"等待摄像头画面..."的空窗口在那儿。
                if self._last_frame_time > 0 and now - self._last_frame_time > self.STREAM_IDLE_CLOSE_SEC:
                    self._last_frame_time = 0
                    self.close()
                return
            data = self._latest_frame
            self._latest_frame = None
            if self._pix.loadFromData(data) and not self._pix.isNull():
                w = self._pix.width()
                h = self._pix.height()
                if h > 0:
                    new_aspect = w / h
                    if abs(new_aspect - self._aspect_ratio) > 0.01:
                        self._aspect_ratio = new_aspect
                        # 画面比例变了（例如手机从竖屏转横屏）→ 立刻贴合窗口，
                        # 否则窗口与画面比例不一致，两侧会留黑边
                        self._fit_window_to_aspect()
                self.canvas.set_pixmap(self._pix)
                self._tick_fps(w, h)
        else:
            # 电脑摄像头预览：优先用采集线程已经转好的 QImage（无解码），
            # 拿不到时才退回旧路径（解码 JPEG）。
            try:
                qimg = getattr(self.manager, '_latest_camera_qimage', None)
                if qimg is not None and qimg is not self._last_pc_qimage_ref:
                    self._last_pc_qimage_ref = qimg
                    self.canvas.set_qimage(qimg)
                    self._tick_fps(qimg.width(), qimg.height())
                    return
                frame = self.manager._latest_camera_frame
                if frame is not None and frame is not self._last_pc_frame_ref:
                    self._last_pc_frame_ref = frame
                    self.canvas.load_frame(frame)
                    pm = self.canvas._pixmap
                    self._tick_fps(pm.width() if pm else 0, pm.height() if pm else 0)
            except Exception:
                pass

    def resizeEvent(self, event):
        super().resizeEvent(event)
        if self._resizing:
            return
        # 用户拖动缩放时把宽度贴合到「画布高度 × 画面比例」，避免两侧留边
        ch = max(1, self.canvas.height())
        target_w = max(200, int(ch * self._aspect_ratio))
        if abs(target_w - event.size().width()) > 2:
            self._resizing = True
            self.resize(target_w, event.size().height())
            self._resizing = False


class CameraPage(QWidget):
    """共享摄像头 - 手机摄像头由手机端自行管理，电脑端接收显示；
    电脑摄像头可推流给手机查看
    摄像头画面均在独立弹窗中显示，此页面仅提供控制按钮
    """

    def __init__(self, manager):
        super().__init__()
        self.manager = manager
        self._camera_active = False
        self._phone_cam_window = None
        self._pc_cam_window = None
        self._setup_ui()
        self._connect_signals()
        self._update_button_states()
        # 每秒同步一次按钮文案：手机摄像头窗口可能被用户直接关掉（关窗会停推流），
        # 按钮文案必须跟着变，否则会出现「显示可查看但其实窗口开着/已关」的错位。
        self._state_timer = QTimer(self)
        self._state_timer.setInterval(1000)
        self._state_timer.timeout.connect(self._sync_cam_state)
        self._state_timer.start()

    def _sync_cam_state(self):
        try:
            vis = self._phone_cam_window is not None and self._phone_cam_window.isVisible()
            want = "关闭手机摄像头窗口" if vis else "查看手机摄像头"
            if self.view_phone_cam_btn.text() != want:
                self.view_phone_cam_btn.setText(want)
            pc_running = bool(getattr(self.manager, "_pc_camera_running", False))
            pc_want = "停止电脑摄像头" if pc_running else "启动电脑摄像头"
            if self.pc_camera_btn.text() != pc_want:
                self.pc_camera_btn.setText(pc_want)
        except Exception:
            pass

    def _setup_ui(self):
        layout = QVBoxLayout(self)
        layout.setContentsMargins(24, 20, 24, 20)
        layout.setSpacing(16)

        title = TitleLabel("共享摄像头")
        title.setObjectName("titleLabel")
        setFont(title, 28, QFont.Bold)
        layout.addWidget(title)

        self.channel_label = SubtitleLabel("当前通道: --")
        layout.addWidget(self.channel_label)

        ctrl_frame = CardWidget()
        ctrl_layout = QHBoxLayout(ctrl_frame)
        ctrl_layout.setContentsMargins(16, 12, 16, 12)
        ctrl_layout.setSpacing(12)



        # 电脑摄像头推流给手机
        self.pc_camera_btn = PrimaryPushButton("启动电脑摄像头")
        ctrl_layout.addWidget(self.pc_camera_btn)

        # 查看手机摄像头（独立窗口）
        self.view_phone_cam_btn = PushButton("查看手机摄像头")
        ctrl_layout.addWidget(self.view_phone_cam_btn)

        # 切换手机摄像头镜头（前置/后置）
        self.switch_phone_cam_btn = PushButton("切换手机镜头")
        ctrl_layout.addWidget(self.switch_phone_cam_btn)


        ctrl_layout.addStretch()
        layout.addWidget(ctrl_frame)

        # 提示文本
        self.hint_label = BodyLabel('"摄像头画面将在独立窗口中显示。点击"查看手机摄像头"或"启动电脑摄像头"开始推送。')
        self.hint_label.setWordWrap(True)
        layout.addWidget(self.hint_label)
        layout.addStretch()

    def _connect_signals(self):

        self.pc_camera_btn.clicked.connect(self._toggle_pc_camera)

        self.view_phone_cam_btn.clicked.connect(self._open_phone_cam_window)

        self.switch_phone_cam_btn.clicked.connect(self._switch_camera)

        try:

            self.manager.connection_status_changed.connect(lambda c, ch: self._update_button_states())

        except Exception:

            pass

    def _update_button_states(self):
        try:
            ch = self.manager.current_channel
            self.channel_label.setText(f"当前通道: {self.manager.channel_display(ch)}")
        except Exception:
            pass

    def _switch_camera(self):
        """发送切换摄像头指令到手机（前置/后置）"""
        try:
            self.manager.send_action("camera_switch", {})
            self.hint_label.setText("已请求切换手机镜头（前置/后置），稍候画面会重新出现。")
        except Exception as e:
            dark_msg_box(self, QMessageBox.Warning, "操作失败", f"切换手机镜头失败: {e}")

    def _open_phone_cam_window(self):
        """打开独立手机摄像头查看窗口。

        关键：打开窗口时**主动下发 camera_start**，让手机端自动开始推流 ——
        否则必须由用户在手机上手动点「启动推流」才能看到画面。
        手机端收到后会自行切到摄像头页并把预览挂上（不需要用户确认）。
        """
        try:
            # 已经是打开状态 → 再点一次即关闭（关窗会自动下发 camera_stop 停掉手机端推流）
            if self._phone_cam_window is not None and self._phone_cam_window.isVisible():
                self._phone_cam_window.close()
                self.hint_label.setText("已关闭手机摄像头窗口，手机端推流已停止。")
                return
            self.manager.send_action("camera_start", {})
            if self._phone_cam_window is None or not self._phone_cam_window.isVisible():
                self._phone_cam_window = CameraWindow(self.manager, mode="phone")
            self._phone_cam_window.show()
            self._phone_cam_window.raise_()
            self._phone_cam_window.activateWindow()
            self.hint_label.setText("已请求手机开始推送摄像头画面；关闭此窗口会自动停止手机端推流。")
        except Exception as e:
            dark_msg_box(self, QMessageBox.Warning, "操作失败", f"打开手机摄像头窗口出错: {e}")

    def _open_pc_cam_window(self):
        """打开独立电脑摄像头预览窗口"""
        try:
            if self._pc_cam_window is None or not self._pc_cam_window.isVisible():
                self._pc_cam_window = CameraWindow(self.manager, mode="pc")
            self._pc_cam_window.show()
            self._pc_cam_window.raise_()
            self._pc_cam_window.activateWindow()
        except Exception as e:
            dark_msg_box(self, QMessageBox.Warning, "操作失败", f"打开电脑摄像头窗口出错: {e}")

    def _toggle_pc_camera(self):
        """电脑摄像头推流给手机 启停切换"""
        if self.manager._pc_camera_running:
            self.manager.stop_pc_camera()
            self.pc_camera_btn.setText("启动电脑摄像头")
            self._camera_active = False
        else:
            try:
                import cv2
                cap = cv2.VideoCapture(0)
                if not cap.isOpened():
                    cap.release()
                    dark_msg_box(self, QMessageBox.Warning, "错误",
                                 "无法打开电脑摄像头，请检查设备。")
                    return
                cap.release()
            except ImportError:
                dark_msg_box(self, QMessageBox.Warning, "依赖缺失",
                             "请安装 opencv-python: pip install opencv-python")
                return
            self.manager.start_pc_camera()
            self.pc_camera_btn.setText("停止电脑摄像头")
            self._camera_active = True
            # 自动打开电脑摄像头预览窗口
            self._open_pc_cam_window()


