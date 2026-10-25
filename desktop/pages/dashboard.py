import os
import time
import psutil
from PyQt5.QtWidgets import (QWidget, QVBoxLayout, QHBoxLayout, QGridLayout,
                               QFrame, QSizePolicy, QProgressBar)
from PyQt5.QtCore import Qt, QTimer, QSize
from PyQt5.QtGui import QFont, QColor, QPainter
from styles import _c
from ui.compat import (CardWidget, TitleLabel, BodyLabel, SubtitleLabel,
                            PushButton, PrimaryPushButton,
                            setFont, FluentIcon as FIF,
                            InfoBar, InfoBarPosition)


def _rate_text(bps):
    """网卡速率（字节/秒）→ 人类可读文本。

    单位与精度**跟手机端 `mainactivity.kt` 的 `netRateText()` 保持一致**
    （1 KB = 1024 B；KB 档取整、MB 档一位小数），这样两端显示同一个速率时
    不会出现「一个 12 KB/s、一个 11.7 KB/s」的错位。
    """
    if bps < 0:
        bps = 0
    if bps >= 1024 * 1024:
        return f"{bps / (1024 * 1024):.1f} MB/s"
    if bps >= 1024:
        return f"{bps / 1024:.0f} KB/s"
    return f"{bps:.0f} B/s"


class StatProgressBar(QWidget):
    """带进度条的统计卡片"""

    def __init__(self, title, parent=None):
        super().__init__(parent)
        self._title = title
        self.setMinimumSize(160, 80)
        self.setSizePolicy(QSizePolicy.Preferred, QSizePolicy.Preferred)
        self._setup_ui()

    def _setup_ui(self):
        layout = QVBoxLayout(self)
        layout.setContentsMargins(12, 10, 12, 10)
        layout.setSpacing(6)
        top_row = QHBoxLayout()
        t = BodyLabel(self._title)
        setFont(t, 11)
        top_row.addWidget(t)
        top_row.addStretch()
        self.value_label = BodyLabel("--")
        setFont(self.value_label, 11, QFont.Bold)
        top_row.addWidget(self.value_label)
        layout.addLayout(top_row)
        self.progress = QProgressBar()
        self.progress.setRange(0, 100)
        self.progress.setValue(0)
        self.progress.setFixedHeight(6)
        self.progress.setTextVisible(False)
        self._apply_color("#60CDFF", "#4FC3F7")
        layout.addWidget(self.progress)

    def _apply_color(self, c1=None, c2=None):
        # 进度条配色统一交给全局 QSS（ttk 绿 #06B025 / 槽 #E6E6E6）。
        # 原来这里写死了蓝渐变 + 半透明白槽，是深色 Fluent 主题的遗留，浅色主题下不成立。
        self.progress.setStyleSheet("")

    def setValue(self, pct):
        self.value_label.setText(f"{pct:.0f}%")
        self.progress.setValue(int(pct))


class StatDualValue(QWidget):
    """两个数据并列的统计卡片（**不带进度条**）

    需求：「电脑端的电脑网络显示不要用条，就用两个数据表示上传下载」。
    网卡速率是有界的「当前速度」，跟内存/磁盘那种「占用百分比」性质不同 ——
    画成进度条没有可映射的 0~100 百分比，条的长度只会误导人看。
    所以这里只放两个数值：上行 / 下行。
    """
    def __init__(self, title, parent=None):
        super().__init__(parent)
        self._title = title
        self.setMinimumSize(160, 80)
        self.setSizePolicy(QSizePolicy.Preferred, QSizePolicy.Preferred)
        self._setup_ui()

    def _setup_ui(self):
        layout = QVBoxLayout(self)
        layout.setContentsMargins(12, 10, 12, 10)
        layout.setSpacing(6)
        t = BodyLabel(self._title)
        setFont(t, 11)
        layout.addWidget(t)

        # 上行 / 下行**横向并排**；用 ↑ ↓ 前缀区分方向，颜色跟随主题文字色
        # 需求：原来上下两行堆着排，用户要求改成横向排列 —— 两个数字并排一行更紧凑，
        # 也跟这一格的高度更配（纵向两行会把卡片撑高、和旁边的进度条卡片不齐）。
        rate_row = QHBoxLayout()
        rate_row.setSpacing(10)
        self.up_label = BodyLabel("↑ --")
        setFont(self.up_label, 11, QFont.Bold)
        self.down_label = BodyLabel("↓ --")
        setFont(self.down_label, 11, QFont.Bold)
        rate_row.addWidget(self.up_label)
        rate_row.addWidget(self.down_label)
        rate_row.addStretch()
        layout.addLayout(rate_row)
        self._apply_color()

    def _apply_color(self):
        c = _c()
        color = c['text_secondary']
        self.up_label.setStyleSheet(f"color:{color};")
        self.down_label.setStyleSheet(f"color:{color};")

    def refresh_theme(self):
        """主题切换后重设文字颜色。"""
        try:
            self._apply_color()
        except Exception:
            pass

    def setRates(self, up_text, down_text):
        """更新上行/下行文本（调用方负责拼好单位）。"""
        self.up_label.setText(f"↑ {up_text}")
        self.down_label.setText(f"↓ {down_text}")


class ConnectionDot(QWidget):
    """连接状态圆点指示器"""
    def __init__(self, parent=None):
        super().__init__(parent)
        self._connected = False
        self.setFixedSize(12, 12)

    def setConnected(self, connected):
        self._connected = connected
        self.update()

    def paintEvent(self, event):
        painter = QPainter(self)
        painter.setRenderHint(QPainter.Antialiasing)
        color = QColor(_c()["success"] if self._connected else _c()["error"])
        painter.setPen(Qt.NoPen)
        glow = QColor(color); glow.setAlpha(60)
        painter.setBrush(glow)
        painter.drawEllipse(0, 0, 12, 12)
        painter.setBrush(color)
        painter.drawEllipse(2, 2, 8, 8)


class DashboardPage(QWidget):
    def __init__(self, manager):
        super().__init__()
        self.manager = manager
        self._last_connected = False
        self._setup_ui()
        self._connect_signals()
        # 初始化连接状态
        self._on_connection_changed(self.manager.phone_connected, self.manager.current_channel)
        # 1秒定时器刷新本地统计（仅页面可见时运行）
        self._timer = QTimer(self)
        self._timer.timeout.connect(self._refresh_local_stats)
        self._timer.setInterval(1000)
        self._refresh_local_stats()

    def showEvent(self, event):
        super().showEvent(event)
        self._timer.start()

    def hideEvent(self, event):
        super().hideEvent(event)
        self._timer.stop()

    def _setup_ui(self):
        layout = QVBoxLayout(self)
        layout.setContentsMargins(24, 20, 24, 20)
        layout.setSpacing(16)

        # 标题栏
        header = QHBoxLayout()
        header.setSpacing(12)
        title = TitleLabel("仪表盘")
        setFont(title, 26, QFont.Bold)
        header.addWidget(title)
        header.addStretch()
        self.conn_dot = ConnectionDot()
        header.addWidget(self.conn_dot)
        self.conn_status_label = BodyLabel("未连接")
        setFont(self.conn_status_label, 12)
        header.addWidget(self.conn_status_label)
        layout.addLayout(header)

        # 上半部分：状态卡片 + 统计网格
        top_row = QHBoxLayout()
        top_row.setSpacing(12)

        # 连接信息卡片
        status_card = CardWidget()
        status_card.setFixedWidth(240)
        sl = QVBoxLayout(status_card)
        sl.setContentsMargins(16, 16, 16, 16)
        sl.setSpacing(10)
        sl.addWidget(SubtitleLabel("连接信息"))
        for key, attr, default in [
            ("通    道", "channel_label", "无"),
            ("本机 IP", "pc_ip_label", self.manager.local_ip),
            ("监听端口", "pc_port_label", str(self.manager.port)),
            ("网络速率", "net_label", "--"),
        ]:
            row = QHBoxLayout()
            k = BodyLabel(key); setFont(k, 11)
            self._key_labels = getattr(self, "_key_labels", [])
            self._key_labels.append(k)
            k.setStyleSheet("color:%s;" % _c()['text_secondary'])
            k.setFixedWidth(72)
            row.addWidget(k)
            v = BodyLabel(default); setFont(v, 11)
            row.addWidget(v)
            row.addStretch()
            sl.addLayout(row)
            setattr(self, attr, v)
        sl.addStretch()
        top_row.addWidget(status_card)

        # 统计网格
        stats_card = CardWidget()
        stats_card.setMinimumWidth(380)
        sg = QGridLayout(stats_card)
        sg.setSpacing(4); sg.setContentsMargins(8, 8, 8, 8)
        sg.setColumnStretch(0, 1); sg.setColumnStretch(1, 1)
        self.pc_mem_stat = StatProgressBar("电脑内存"); sg.addWidget(self.pc_mem_stat, 0, 0)
        # 需求：停止获取手机运行内存，电脑端不再展示「手机内存」
        # 需求：「电脑网络显示不要用条，就用两个数据表示上传下载」
        # → 用 StatDualValue（上行/下行两个数字），不用 StatProgressBar
        self.pc_net_stat = StatDualValue("电脑网络"); sg.addWidget(self.pc_net_stat, 0, 1)
        self.pc_disk_stat = StatProgressBar("电脑磁盘"); sg.addWidget(self.pc_disk_stat, 1, 0)
        self.phone_disk_stat = StatProgressBar("手机磁盘"); sg.addWidget(self.phone_disk_stat, 1, 1)
        self.phone_battery_stat = StatProgressBar("手机电量"); sg.addWidget(self.phone_battery_stat, 2, 0)
        self.phone_temp_stat = StatProgressBar("手机温度"); sg.addWidget(self.phone_temp_stat, 2, 1)
        top_row.addWidget(stats_card, 1)
        layout.addLayout(top_row)

        # 快捷操作栏
        actions_card = CardWidget()
        al = QHBoxLayout(actions_card)
        al.setContentsMargins(12, 8, 12, 8); al.setSpacing(8)
        self.send_clip_btn = PushButton("推送剪贴板"); self.send_clip_btn.setIcon(FIF.COPY)
        al.addWidget(self.send_clip_btn)
        self.send_text_btn = PushButton("发送文字"); self.send_text_btn.setIcon(FIF.CHAT)
        al.addWidget(self.send_text_btn)
        self.open_recv_btn = PrimaryPushButton("打开接收文件夹"); self.open_recv_btn.setIcon(FIF.FOLDER)
        al.addWidget(self.open_recv_btn)
        al.addStretch()
        self.phone_net_label = BodyLabel("--")
        setFont(self.phone_net_label, 11)
        self.phone_net_label.setStyleSheet("color:%s;" % _c()["text_secondary"])
        al.addWidget(self.phone_net_label)
        layout.addWidget(actions_card)
        layout.addStretch()

    def refresh_theme(self):
        """主题切换后重设卡片键名标签的灰度（浅色主题下白色 45% 会看不见）。"""
        try:
            c = _c()
            for k in getattr(self, "_key_labels", []):
                k.setStyleSheet(f"color:{c['text_secondary']};")
            # 「电脑网络」卡片的 ↑↓ 文字也要跟着换色
            self.pc_net_stat.refresh_theme()
        except Exception:
            pass

    def _connect_signals(self):
        self.manager.connection_status_changed.connect(self._on_connection_changed)
        self.manager.phone_status_received.connect(self._on_phone_status)
        self.open_recv_btn.clicked.connect(self._open_recv_folder)
        self.send_clip_btn.clicked.connect(self._send_clipboard)
        self.send_text_btn.clicked.connect(self._send_text)

    def _on_connection_changed(self, connected, channel):
        c = _c()
        if connected:
            self.conn_status_label.setText("已连接")
            self.conn_status_label.setStyleSheet(f"color:{c['success']};font-weight:500;")
            self.conn_dot.setConnected(True)
            # 用户 #14：通道显示一律「adb通道」（也可能是无线 adb，叫 USB 会误导）
            names = {"wifi": "WiFi 直连", "cloudflare": "Cloudflare 隧道", "adb": "adb通道"}
            self.channel_label.setText(names.get(channel, channel))
        else:
            self.conn_status_label.setText("未连接")
            self.conn_status_label.setStyleSheet(f"color:{c['error']};")
            self.conn_dot.setConnected(False)
            self.channel_label.setText("无")
            # 仅在状态变化时重置手机数据，避免闪烁
            if self._last_connected:
                for w in (self.phone_disk_stat, self.phone_battery_stat):
                    w.setValue(0)
                self.phone_temp_stat.value_label.setText("--")
                self.phone_temp_stat.progress.setValue(0)
                self.phone_net_label.setText("--")
        self._last_connected = connected

    def _refresh_local_stats(self):
        """每秒刷新本机统计（内存/磁盘/网络速率）"""
        try:
            mem = psutil.virtual_memory()
            self.pc_mem_stat.setValue(mem.percent)
        except Exception:
            pass
        try:
            try:
                disk = psutil.disk_usage(os.path.expanduser('~'))
            except Exception:
                disk = psutil.disk_usage('C:\\')
            self.pc_disk_stat.setValue(int(disk.used * 100 / disk.total))
        except Exception:
            pass
        try:
            net = psutil.net_io_counters()
            now_s, now_r = net.bytes_sent, net.bytes_recv
            if not hasattr(self, '_net_prev_s'):
                self._net_prev_s, self._net_prev_r, self._net_prev_t = now_s, now_r, time.time()
            else:
                dt = time.time() - self._net_prev_t
                if dt > 0:
                    up = (now_s - self._net_prev_s) / dt
                    down = (now_r - self._net_prev_r) / dt
                    self.pc_net_stat.setRates(_rate_text(up), _rate_text(down))
                    # 「连接信息」里那一行「网络速率」同步（同一个数据源，别留一个写死的 --）
                    self.net_label.setText(f"↑{_rate_text(up)}  ↓{_rate_text(down)}")
                self._net_prev_s, self._net_prev_r, self._net_prev_t = now_s, now_r, time.time()
        except Exception:
            pass

    def _on_phone_status(self, status):
        """手机端上报的状态数据"""
        try:
            st = status.get('storage_total', 0)
            sf = status.get('storage_free', 0)
            if st and st > 0:
                self.phone_disk_stat.setValue(int((1 - sf / st) * 100))
            bat = status.get('battery')
            if bat is not None:
                self.phone_battery_stat.setValue(int(bat))
            temp = status.get('temperature')
            if temp is not None:
                self.phone_temp_stat.value_label.setText(f"{float(temp):.1f}°C")
                self.phone_temp_stat.progress.setValue(min(int(float(temp) / 50 * 100), 100))
            net = status.get('network')
            if net:
                nm = {"wifi": "WiFi", "mobile": "移动数据", "ethernet": "以太网", "none": "无网络", "unknown": "未知"}
                self.phone_net_label.setText(f"手机网络: {nm.get(net, net)}")
        except Exception:
            pass

    def _open_recv_folder(self):
        import subprocess
        path = self.manager.receive_dir
        os.makedirs(path, exist_ok=True)
        subprocess.Popen(f'explorer "{path}"')

    def _send_clipboard(self):
        try:
            import pyperclip
            text = pyperclip.paste()
            if text:
                self.manager.send_clipboard(text)
                InfoBar.success("已推送", "剪贴板内容已发送到手机", parent=self,
                                duration=2000, position=InfoBarPosition.TOP)
        except Exception:
            pass

    def _send_text(self):
        from PyQt5.QtWidgets import QInputDialog, QLineEdit
        text, ok = QInputDialog.getText(self, "发送文字", "请输入要发送到手机的文字:", QLineEdit.Normal)
        if ok and text:
            self.manager.send_text(text)
            InfoBar.success("已发送", "文字已发送到手机", parent=self,
                            duration=2000, position=InfoBarPosition.TOP)
