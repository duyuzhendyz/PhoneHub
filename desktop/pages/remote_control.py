import os
import sys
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
    def _grab_mirror_frame(self):
        """取「投屏最新一帧」的 JPEG。拿不到返回 (None, 0, 0)。

        与投屏页同一套逻辑：优先进程内 `mirror_server._live_jpeg`，其次 HTTP `/frame.jpg`。
        """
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
        try:
            import json as _json
            import requests
            desktop_dir = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
            token = "541881452418845"
            try:
                with open(os.path.join(desktop_dir, "settings.json"),
                          "r", encoding="utf-8") as f:
                    token = (_json.load(f) or {}).get("secret_token") or token
            except Exception:
                pass
            port = int(os.environ.get("PHONEHUB_MIRROR_PORT") or 5423)
            r = requests.get("http://127.0.0.1:%d/frame.jpg" % port,
                             headers={"Authorization": "Bearer " + token}, timeout=3)
            if r.status_code == 200 and r.content:
                return r.content, 0, 0
        except Exception:
            pass
        return None, 0, 0

    def _notify_screenshot_saved(self, local_path):
        """告诉手机端「截图已存到电脑」（历史里能看到）。失败不影响主流程。"""
        try:
            self.manager.send_action(
                "screenshot_saved",
                extra={"message": "截图已保存到电脑", "path": local_path})
        except Exception:
            pass

    def _phone_screenshot(self):
        """手机截图：**直接取投屏最新帧**，不再向手机要图。

        2026-10-21 用户明确要求：不要再用「给手机发截图请求、让手机自己截了回传」
        那条路 —— 它要手机端配合，还经常毫无反应。
        现在只有两级：
          ① **投屏最新帧**（主路径，不依赖 ADB、手机不用配合，点了就出图）
          ② **ADB screencap**（投屏没开但 ADB 在时的兜底）
        都拿不到就明确提示「先启动投屏」。
        """
        # 截图目录跟随接收目录（自动创建，具备不可用回退），避免硬编码盘符
        save_dir = os.path.join(self.manager.receive_dir, "screenshots")
        try:
            os.makedirs(save_dir, exist_ok=True)
        except Exception as e:
            dark_msg_box(self, QMessageBox.Critical, "创建目录失败",
                         f"无法创建截图保存目录:\n{save_dir}\n错误: {e}")
            return

        timestamp = time.strftime("%Y%m%d_%H%M%S")

        # ① 投屏最新帧（主路径）
        data, fw, fh = self._grab_mirror_frame()
        if data:
            local_path = os.path.join(save_dir, f"phone_{timestamp}.jpg")
            try:
                with open(local_path, "wb") as f:
                    f.write(data)
            except Exception:
                local_path = None
            if local_path:
                self._notify_screenshot_saved(local_path)
                dim = f"（{fw}×{fh}）" if (fw and fh) else ""
                dark_msg_box(self, QMessageBox.Information, "截图成功",
                             f"截图已保存到:\n{local_path}\n\n{dim}取图方式：投屏最新帧")
                return

        # ② ADB screencap（兜底）
        if getattr(self.manager, "adb_device_id", None):
            local_path = os.path.join(save_dir, f"phone_{timestamp}.png")
            try:
                self.manager.adb_screenshot(local_path)
                if os.path.exists(local_path) and os.path.getsize(local_path) > 0:
                    self._notify_screenshot_saved(local_path)
                    dark_msg_box(self, QMessageBox.Information, "截图成功",
                                 f"截图已保存到:\n{local_path}\n\n取图方式：ADB")
                    return
            except Exception:
                pass

        # ③ 让手机**复用已拿到的投屏授权**抓一帧回传（没有授权时手机会弹框）
        #    2026-10-21 用户要求：投屏授权过就复用那个状态来截图。
        try:
            self.manager.send_action("screenshot_request")
            dark_msg_box(
                self, QMessageBox.Information, "已让手机截图",
                "本机没有可用画面，已通知手机用投屏授权抓一帧回传。\n\n"
                "（若还没授权过，手机上会弹一次系统授权框；"
                "授权过一次之后就不会再弹了。）")
        except Exception as e:
            dark_msg_box(self, QMessageBox.Warning, "截图失败",
                         f"本机拿不到画面，通知手机截图也发不出去：{e}")
