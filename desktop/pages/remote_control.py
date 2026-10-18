import os
import time
from PyQt5.QtWidgets import (QWidget, QVBoxLayout, QHBoxLayout, QGridLayout,
                               QGroupBox, QMessageBox, QLineEdit, QSizePolicy)
from PyQt5.QtCore import Qt
from PyQt5.QtGui import QFont
from styles import get_theme, _c, dark_msg_box
from ui.compat import (CardWidget, TitleLabel, BodyLabel, SubtitleLabel,
                            PushButton, PrimaryPushButton, ToolButton, ToggleButton,
                            LineEdit, CheckBox, ComboBox, setFont, FluentIcon as FIF,
                            InfoBar, InfoBarPosition, ListWidget)


# 截图保存目录（电脑端，自动创建；优先使用接收目录，避免硬编码盘符导致无法使用）
# 默认保存目录：本机 F:\desk 不存在时（换电脑）自动回退到 ~/PhoneHub/截图
_RC_DEFAULT_DIR = r"F:\desk\手机上传\截图"
if not os.path.isdir(_RC_DEFAULT_DIR) and not os.path.isdir(os.path.dirname(_RC_DEFAULT_DIR)):
    _RC_DEFAULT_DIR = os.path.join(os.path.expanduser("~"), "PhoneHub", "截图")
SCREENSHOT_SAVE_DIR = _RC_DEFAULT_DIR

# 功能键布局：(显示文字, 手机端 key 名, 占几列)
# key 名必须与手机端 phonehubaccessibilityservice.kt performKeyInput 的
# special 表 / F1-F12 解析一致，发错名字手机端会打日志「无法识别的输入」并丢弃。
FUNCTION_KEYS = [
    ("←", "left", 1), ("↓", "down", 1), ("↑", "up", 1), ("→", "right", 1),
    ("Enter", "enter", 1), ("Backspace", "backspace", 1), ("Delete", "delete", 1),
    ("Tab", "tab", 1), ("Esc", "esc", 1), ("Space", "space", 1),
    ("Home", "home", 1), ("End", "end", 1),
]


# ==================== 主控制页 ====================
class RemoteControlPage(QWidget):
    """远程控制页：手机截图"""

    def __init__(self, manager):
        super().__init__()
        self.manager = manager
        self._setup_ui()
        self._connect_signals()

    def _setup_ui(self):
        layout = QVBoxLayout(self)
        layout.setContentsMargins(24, 20, 24, 20)
        layout.setSpacing(16)

        title = TitleLabel("远程控制")
        title.setObjectName("titleLabel")
        setFont(title, 28, QFont.Bold)
        layout.addWidget(title)

        # ===== 截图 =====
        func_group = QGroupBox("截图")
        self.func_group = func_group
        func_group.setStyleSheet(self._group_style())
        ss_layout = QHBoxLayout(func_group)

        self.ss_phone_btn = PrimaryPushButton("手机截图")
        ss_layout.addWidget(self.ss_phone_btn)

        ss_layout.addStretch()
        layout.addWidget(func_group)

        # ===== 键盘输入 =====
        # 手机端协议：send_action("key", {"key": ..., "mods": [...]})，
        # 接收端 connectionmanager.kt "key" -> PhoneHubAccessibilityService.performKeyInput。
        # 特殊键（enter/方向键/f1-f12…）走 KeyEvent 注入；普通字符/整段文本走
        # ACTION_SET_TEXT 直写焦点输入框（中文也能进，不经过输入法）。
        kb_group = QGroupBox("键盘输入")
        self.kb_group = kb_group
        kb_group.setStyleSheet(self._group_style())
        kb_v = QVBoxLayout(kb_group)
        kb_v.setSpacing(8)

        # --- 文本框：整段发送（支持中文，一次 SET_TEXT 追加到手机焦点输入框）---
        txt_row = QHBoxLayout()
        self.text_input = LineEdit()
        self.text_input.setPlaceholderText(
            "输入要发送到手机的文字（追加到手机当前焦点输入框，支持中文）…")
        self.text_input.returnPressed.connect(self._send_text)
        txt_row.addWidget(self.text_input, 1)

        self.send_text_btn = PrimaryPushButton("发送文本")
        self.send_text_btn.setFixedWidth(90)
        txt_row.addWidget(self.send_text_btn)
        kb_v.addLayout(txt_row)

        # --- 功能键网格 ---
        grid = QGridLayout()
        grid.setSpacing(6)
        self._key_buttons = []
        for i, (label, key, _span) in enumerate(FUNCTION_KEYS):
            btn = PushButton(label)
            btn.setToolTip(key)
            btn.setFixedHeight(28)
            btn.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Fixed)
            btn.clicked.connect(lambda _=False, k=key: self._send_key(k))
            grid.addWidget(btn, i // 6, i % 6)
            self._key_buttons.append(btn)
        kb_v.addLayout(grid)

        hint = BodyLabel("方向/编辑键发给手机焦点窗口；文字需手机端先点中输入框。")
        hint.setObjectName("cap")
        kb_v.addWidget(hint)

        layout.addWidget(kb_group)
        layout.addStretch(1)

    # ====== 键盘输入 ======
    def _send_key(self, key, mods=None):
        """发一个键给手机。key 名与手机端 performKeyInput 的约定一致。

        ⚠️ 必须用 send_command（发 {"action":"cmd","cmd":"key",...}），
        手机端 handleCommand 的 "key" 分支只认这种编码；
        send_action 发的是顶层 action:"key"，手机端顶层 when 里**没有**这个分支，
        会被静默丢弃（2026-10-05 核对手机端 1390-1520 行全部分支确认）。
        """
        if not getattr(self.manager, "phone_connected", False):
            InfoBar.warning("手机未连接", "请先连接手机再发送按键",
                            parent=self, duration=2000, position=InfoBarPosition.TOP)
            return
        try:
            self.manager.send_command("key", {"key": key, "mods": mods or []})
        except Exception as e:
            InfoBar.error("发送失败", str(e), parent=self,
                          duration=2500, position=InfoBarPosition.TOP)

    def _send_text(self):
        """把文本框里的整段文字发给手机（手机端一次 SET_TEXT 追加）。

        发完不清空输入框 —— 用户常需要重复发同一段；要清空手动 Ctrl+A 删。
        """
        text = self.text_input.text()
        if not text:
            return
        if not getattr(self.manager, "phone_connected", False):
            InfoBar.warning("手机未连接", "请先连接手机再发送文字",
                            parent=self, duration=2000, position=InfoBarPosition.TOP)
            return
        try:
            self.manager.send_command("key", {"key": text, "mods": []})
            InfoBar.success("已发送", "文字已追加到手机焦点输入框",
                            parent=self, duration=1500, position=InfoBarPosition.TOP)
        except Exception as e:
            InfoBar.error("发送失败", str(e), parent=self,
                          duration=2500, position=InfoBarPosition.TOP)

    def refresh_theme(self):
        """主题切换后重拼内联样式。"""
        try:
            self.func_group.setStyleSheet(self._group_style())
            self.kb_group.setStyleSheet(self._group_style())
        except Exception:
            pass

    def _group_style(self):
        # 每次调用都重取 _c()：主题切换后页面不会重建，缓存下来的样式会一直用旧配色
        # （这正是「切换主题后前一个主题的部分组件没变」的来源）。
        c = _c()
        return f"""
            QGroupBox {{
                color: {c['text_secondary']};
                background-color: {c['card']};
                border: 1px solid {c['card_border']};
                border-radius: 8px;
                margin-top: 14px;
                font-weight: 600;
                padding-top: 8px;
            }}
            QGroupBox::title {{
                subcontrol-origin: margin;
                subcontrol-position: top left;
                left: 12px;
                padding: 0 6px;
                color: {c['text_secondary']};
                background-color: transparent;
            }}
        """

    def _connect_signals(self):
        self.ss_phone_btn.clicked.connect(self._phone_screenshot)
        self.send_text_btn.clicked.connect(self._send_text)

    # ====== 手机截图 ======
    def _phone_screenshot(self):
        """手机截图：支持 WiFi 和 ADB 两种方式，保存到电脑并回传手机"""
        # 截图目录跟随接收目录（自动创建，具备不可用回退），避免硬编码盘符
        save_dir = os.path.join(self.manager.receive_dir, "screenshots")
        # 自动创建保存目录
        try:
            os.makedirs(save_dir, exist_ok=True)
        except Exception as e:
            dark_msg_box(self, QMessageBox.Critical, "创建目录失败",
                         f"无法创建截图保存目录:\n{save_dir}\n错误: {e}")
            return

        timestamp = time.strftime("%Y%m%d_%H%M%S")
        local_path = os.path.join(save_dir, f"phone_{timestamp}.png")

        if self.manager.adb_device_id:
            # ADB 模式：直接 ADB 截图
            try:
                self.manager.adb_screenshot(local_path)
            except Exception as e:
                dark_msg_box(self, QMessageBox.Warning, "截图失败", f"ADB 截图失败: {e}")
                return

            if not os.path.exists(local_path) or os.path.getsize(local_path) == 0:
                dark_msg_box(self, QMessageBox.Warning, "截图失败",
                             "截图文件未生成，请检查 ADB 连接。")
                return

            # 通知手机截图已完成
            try:
                self.manager.send_action(
                    "screenshot_saved",
                    extra={"message": "截图已保存到电脑", "path": local_path})
            except Exception as e:
                print(f"通知手机失败: {e}")

            tip = f"截图已保存到:\n{local_path}"
            dark_msg_box(self, QMessageBox.Information, "截图成功", tip)
        else:
            # WiFi 模式：发送截图请求到手机，手机截图后通过 sendFile 回传
            try:
                self.manager.send_action("screenshot_request")
                dark_msg_box(self, QMessageBox.Information, "已发送截图请求",
                             "已请求手机截图，截图完成后将自动回传至电脑。")
            except Exception as e:
                dark_msg_box(self, QMessageBox.Warning, "请求失败", f"发送截图请求失败: {e}")
