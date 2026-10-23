import os
import threading
import time
from PyQt5.QtWidgets import (QWidget, QVBoxLayout, QHBoxLayout,
                               QListWidgetItem,
                               QMessageBox, QMenu, QInputDialog,
                               QTreeWidgetItem, QHeaderView,
                               QFileDialog, QAbstractItemView, QProgressBar)
from PyQt5.QtCore import Qt, QTimer, pyqtSignal
from PyQt5.QtGui import QFont
from ui.compat import (CardWidget, TitleLabel, BodyLabel,
                            PushButton, PrimaryPushButton,
                            LineEdit, TreeWidget,
                            setFont, FluentIcon as FIF)
from styles import get_theme, _c, dark_dialog_style

# 可直接打开的文本文件扩展名
TEXT_FILE_EXTS = {
    'txt', 'log', 'md', 'py', 'pyw', 'js', 'ts', 'jsx', 'tsx', 'java', 'kt',
    'cpp', 'c', 'h', 'hpp', 'cs', 'go', 'rs', 'rb', 'php', 'swift', 'm',
    'xml', 'json', 'yaml', 'yml', 'toml', 'ini', 'cfg', 'conf', 'csv',
    'html', 'htm', 'css', 'scss', 'less', 'sql', 'sh', 'bat', 'ps1',
    'r', 'lua', 'pl', 'dart', 'scala', 'groovy', 'vue', 'svelte',
}


class FileManagerPage(QWidget):
    # 后台线程 → UI 线程的进度通知（**不要用 QTimer.singleShot 跨线程**：
    # 它依赖目标线程的事件循环在跑，离屏自检/初始化早期会静默丢掉，
    # 表现为"进度条一直 0"。信号是 Qt 官方的跨线程方式，队列连接天然安全。）
    _progress_signal = pyqtSignal(int, int, bool)   # written, total, done

    """远程文件管理"""

    def __init__(self, manager):
        super().__init__()
        self.manager = manager
        # 默认打开手机的内部存储根目录（用户要求）。
        # 手机端已加 requestLegacyExternalStorage，Android 10 上可恢复对公共目录的直接访问；
        # 若某些设备仍读不到该目录，手机会自动降级返回 MediaStore 媒体库（图片/视频/音频/下载/文档），
        # 并把实际路径回传，这里会把路径栏更新成真实位置。
        self.current_path = "/storage/emulated/0/"
        self._setup_ui()
        self._connect_signals()
        # Page initialization immediately displays content
        self._refresh()

    def _setup_ui(self):
        layout = QVBoxLayout(self)
        layout.setContentsMargins(24, 20, 24, 20)
        layout.setSpacing(16)

        title = TitleLabel("远程文件管理")
        setFont(title, 28, QFont.Bold)
        layout.addWidget(title)

        self.channel_label = BodyLabel("当前通道: --")
        layout.addWidget(self.channel_label)

        path_frame = CardWidget()
        path_layout = QHBoxLayout(path_frame)
        self.up_btn = PushButton("上级")
        path_layout.addWidget(self.up_btn)
        self.path_input = LineEdit()
        self.path_input.setText(self.current_path)
        path_layout.addWidget(self.path_input, 1)
        self.go_btn = PrimaryPushButton("前往")
        path_layout.addWidget(self.go_btn)
        self.refresh_btn = PushButton("刷新")
        path_layout.addWidget(self.refresh_btn)
        layout.addWidget(path_frame)

        actions_frame = CardWidget()
        actions_layout = QHBoxLayout(actions_frame)
        self.mkdir_btn = PushButton("新建文件夹")
        actions_layout.addWidget(self.mkdir_btn)
        self.upload_btn = PrimaryPushButton("上传文件")
        actions_layout.addWidget(self.upload_btn)
        self.download_btn = PushButton("下载选中")
        actions_layout.addWidget(self.download_btn)
        self.delete_btn = PushButton("删除选中")
        actions_layout.addWidget(self.delete_btn)
        self.rename_btn = PushButton("重命名")
        actions_layout.addWidget(self.rename_btn)
        self.grant_perm_btn = PushButton("授予存储权限")
        self.grant_perm_btn.setVisible(False)  # 仅当手机端未授予存储权限时显示
        actions_layout.addWidget(self.grant_perm_btn)
        actions_layout.addStretch()
        layout.addWidget(actions_frame)

        # 文件列表
        list_frame = CardWidget()
        list_layout = QVBoxLayout(list_frame)
        list_layout.setContentsMargins(8, 8, 8, 8)
        self.tree = TreeWidget()
        self.tree.setHeaderLabels(["名称", "大小", "权限", "修改时间"])
        self.tree.setRootIsDecorated(False)
        self.tree.setContextMenuPolicy(Qt.CustomContextMenu)
        self.tree.setSelectionMode(QAbstractItemView.ExtendedSelection)  # 支持多选（Shift/Ctrl）
        self.tree.header().setSortIndicator(0, Qt.AscendingOrder)  # 默认按名称升序
        # 显示排序指示器（兼容不同 PyQt5 版本）
        if hasattr(self.tree.header(), 'setSortIndicatorVisible'):
            self.tree.header().setSortIndicatorVisible(True)
        self.tree.header().setSectionsClickable(True)  # 允许点击标题栏排序
        self.tree.header().sectionClicked.connect(self._on_header_section_clicked)
        self.tree.header().setSectionResizeMode(0, QHeaderView.Stretch)
        self.tree.header().setSectionResizeMode(1, QHeaderView.ResizeToContents)
        self.tree.header().setSectionResizeMode(2, QHeaderView.ResizeToContents)
        self.tree.header().setSectionResizeMode(3, QHeaderView.ResizeToContents)
        self.tree.itemDoubleClicked.connect(self._on_item_double_clicked)
        # ---- 下载状态条（2026-10-07 替换掉原来的 QProgressDialog）----
        # 为什么换掉：QProgressDialog 是个**独立顶层窗口**，又丑又会抢焦点，
        # 用户反馈"探出难看至极的窗口"。改成页面内嵌的一条细状态条：
        # 不弹窗、不抢焦点，固定在文件列表上方。
        # ⚠️ 必须 add 在 list_frame **之前**，否则会排到列表下面去。
        self._dlg_bar = CardWidget(self)
        _dlg_lay = QVBoxLayout(self._dlg_bar)
        _dlg_lay.setContentsMargins(10, 6, 10, 7)
        _dlg_lay.setSpacing(4)
        # 上行：文件名 + 百分比/速度
        _top = QHBoxLayout()
        _top.setSpacing(8)
        self._dlg_label = BodyLabel("", self._dlg_bar)
        _top.addWidget(self._dlg_label, 1)
        self._dlg_pct = BodyLabel("", self._dlg_bar)
        _top.addWidget(self._dlg_pct, 0)
        _dlg_lay.addLayout(_top)
        # 下行：真实进度条（2026-10-07 加，用户反馈「下载上传都没动画」）
        self._dlg_prog = QProgressBar(self._dlg_bar)
        self._dlg_prog.setFixedHeight(6)
        self._dlg_prog.setTextVisible(False)
        self._dlg_prog.setRange(0, 100)
        _dlg_lay.addWidget(self._dlg_prog)
        self._dlg_bar.setVisible(False)
        layout.addWidget(self._dlg_bar, 0)

        list_layout.addWidget(self.tree)
        layout.addWidget(list_frame, 1)


        # 延迟刷新确保页面完全就绪后再加载文件列表
        QTimer.singleShot(800, self._refresh)

    def _connect_signals(self):
        self.up_btn.clicked.connect(self._go_up)
        self.go_btn.clicked.connect(self._go_path)
        self.refresh_btn.clicked.connect(self._refresh)
        self.mkdir_btn.clicked.connect(self._mkdir)
        self.upload_btn.clicked.connect(self._upload)
        self.download_btn.clicked.connect(self._download_selected)
        self.delete_btn.clicked.connect(self._delete_selected)
        self.rename_btn.clicked.connect(self._rename_selected)
        self.grant_perm_btn.clicked.connect(self._grant_storage_permission)
        self._pending_open_after_download = None
        self._dlg_name = "文件"        # 状态条里显示的文件名
        self._dlg_total = 0           # 总字节数（0 = 未知）
        self._pull_thread = None      # 后台 adb pull 线程（2026-10-07）
        try:
            self._progress_signal.connect(self._on_progress_signal)
        except Exception:
            pass
        self._push_thread = None      # 后台 adb push 线程（2026-10-07）
        self.tree.itemSelectionChanged.connect(self._on_selection_changed)
        self.tree.customContextMenuRequested.connect(self._on_tree_menu)
        try:
            self.manager.connection_status_changed.connect(lambda c, ch: self._update_channel_label())
            self.manager.file_list_received.connect(self._populate_from_json)
            self.manager.file_transfer_complete.connect(self._on_file_transfer_complete)
            # 传输状态变化 → 刷新按钮启用态（上传按钮靠这个才能在传输期间禁用）
            # ⚠️ manager 没有 file_transfer_started 信号（别凭空造），
            # 用实际存在的这几个：开始收=file_receive_started，
            # 结束=complete/cancelled，暂停=paused。
            try:
                self.manager.file_receive_started.connect(self._on_transfer_state_changed)
                self.manager.file_transfer_paused.connect(self._on_transfer_state_changed)
            except Exception:
                pass
            # 下载（手机→电脑）的真实进度：弹窗显示百分比 + 已传/总量。
            # 只是显示，不动静默下载的流程（收到文件仍自动落盘、不需要用户点接收）。
            self.manager.file_receive_started.connect(self._on_receive_started)
            self.manager.file_transfer_progress.connect(self._on_transfer_progress)
            self.manager.file_transfer_cancelled.connect(self._on_transfer_cancelled)
        except Exception:
            pass
        self._update_channel_label()

    def _on_header_section_clicked(self, column):
        """点击表头时进行排序"""
        current_sort_column = self.tree.header().sortIndicatorSection()
        current_sort_order = self.tree.header().sortIndicatorOrder()
        
        # 如果点击的是同一列，切换排序顺序；否则按名称升序排序
        if current_sort_column == column:
            new_order = Qt.DescendingOrder if current_sort_order == Qt.AscendingOrder else Qt.AscendingOrder
        else:
            new_order = Qt.AscendingOrder
        
        self.tree.header().setSortIndicator(column, new_order)
        self._sort_tree_by_column(column, new_order)
    
    def _sort_tree_by_column(self, column: int, order: Qt.SortOrder):
        """按指定列和排序方式排序树形控件"""
        self.tree.setSortingEnabled(False)  # 临时禁用排序避免递归

        def is_dir(item):
            role = item.data(0, Qt.UserRole)
            return bool(role and role.get('is_dir', False))

        def sort_key(item):
            if column == 0:  # 名称
                key = item.text(0).replace('📁', '').replace('📎', '').lower()
            elif column == 1:  # 大小
                try:
                    # 尝试解析大小为数字
                    size_text = item.text(1)
                    key = float(size_text) if size_text.replace('.', '').isdigit() else 0
                except (ValueError, AttributeError):
                    key = 0
            elif column == 3:  # 修改时间
                # 简单处理：按日期字符串排序（假设格式为 YYYY-MM-DD HH:MM）
                key = item.text(3)
            else:
                key = item.text(column)

            return (not is_dir(item), key) if column == 0 else key

        # 对顶级项目进行排序（按显示文本构造 key，目录优先、名称不含图标前缀）
        items = [self.tree.topLevelItem(i) for i in range(self.tree.topLevelItemCount())]

        def custom_compare(a, b):
            a_key = sort_key(a)
            b_key = sort_key(b)
            if isinstance(a_key, tuple) and isinstance(b_key, tuple):
                # 目录优先：is_dir 编码为 not is_dir（False=目录），数值小的（目录）排前面
                if a_key[0] != b_key[0]:
                    return -1 if a_key[0] < b_key[0] else 1
                if a_key[1] < b_key[1]: return -1 if order == Qt.AscendingOrder else 1
                if a_key[1] > b_key[1]: return 1 if order == Qt.AscendingOrder else -1
                return 0
            else:
                if a_key < b_key: return -1 if order == Qt.AscendingOrder else 1
                if a_key > b_key: return 1 if order == Qt.AscendingOrder else -1
                return 0

        n = len(items)
        # 利用 Python list.sort 稳定排序（key 缓存避免重复计算）
        import functools
        items.sort(key=functools.cmp_to_key(custom_compare))

        # 用 takeTopLevelItem 转移所有权后重新插入，避免 clear() 析构 item 导致
        # 后续 addTopLevelItem 复用已删除的 C++ 对象而崩溃
        for i in range(self.tree.topLevelItemCount() - 1, -1, -1):
            self.tree.takeTopLevelItem(i)
        self.tree.addTopLevelItems(items)

        # 保持 sortingEnabled=False：页面经 header.sectionClicked 手动接管排序，
        # 若恢复为 True，Qt 会在下次 set/insert 后按文本内建重排，覆盖上面的目录优先自定义顺序
        # self.tree.setSortingEnabled(True)

    def _update_channel_label(self):
        """更新通道标签，并根据通道禁用/启用操作按钮"""
        try:
            ch = self.manager.current_channel
            if ch == "adb":
                self.channel_label.setText(
                    f"当前通道: {self.manager.channel_display(ch)} (ADB 直接操作)")
            elif self.manager.is_http_channel(ch):
                self.channel_label.setText(
                    f"当前通道: {self.manager.channel_display(ch)} (通过指令远程操作)")
            else:
                self.channel_label.setText(
                    f"当前通道: {self.manager.channel_display(ch)} (未连接)")
        except Exception:
            pass
        # 通道变化时自动刷新文件列表
        self._refresh()

    # ==================== 深色弹窗辅助方法 ====================

    @staticmethod
    def _remove_help_button(dlg):
        """移除 Qt 自动生成的 '?' 帮助按钮（深色模式下尤其碍眼）"""
        try:
            dlg.setWindowFlags(dlg.windowFlags() & ~Qt.WindowContextHelpButtonHint)
        except Exception:
            pass

    def _show_message(self, icon, title, text):
        """显示深色模式兼容的消息弹窗"""
        msg = QMessageBox(self)
        msg.setIcon(icon)
        msg.setWindowTitle(title)
        msg.setText(text)
        msg.setStyleSheet(dark_dialog_style())
        self._remove_help_button(msg)
        try:
            from styles import apply_dark_title_bar
            apply_dark_title_bar(msg)
        except Exception:
            pass
        return msg.exec_()

    def _show_question(self, title, text):
        """显示深色模式的确认弹窗，返回是否点击 Yes"""
        msg = QMessageBox(self)
        msg.setIcon(QMessageBox.Question)
        msg.setWindowTitle(title)
        msg.setText(text)
        msg.setStandardButtons(QMessageBox.Yes | QMessageBox.No)
        msg.setDefaultButton(QMessageBox.No)
        msg.setStyleSheet(dark_dialog_style())
        self._remove_help_button(msg)
        try:
            from styles import apply_dark_title_bar
            apply_dark_title_bar(msg)
        except Exception:
            pass
        return msg.exec_() == QMessageBox.Yes

    def _show_input(self, title, label, text=""):
        """显示深色模式的输入弹窗，返回 (text, ok)"""
        dlg = QInputDialog(self)
        dlg.setWindowTitle(title)
        dlg.setLabelText(label)
        dlg.setTextValue(text)
        dlg.setStyleSheet(dark_dialog_style())
        self._remove_help_button(dlg)
        try:
            from styles import apply_dark_title_bar
            apply_dark_title_bar(dlg)
        except Exception:
            pass
        ok = dlg.exec_() == QInputDialog.Accepted
        return dlg.textValue(), ok

    @staticmethod
    def _fmt_bytes(n):
        """人类可读的字节数（进度弹窗里显示用）"""
        try:
            n = float(n)
        except Exception:
            return "-"
        if n >= 1024 * 1024 * 1024:
            return "%.1f GB" % (n / 1024.0 / 1024.0 / 1024.0)
        if n >= 1024 * 1024:
            return "%.1f MB" % (n / 1024.0 / 1024.0)
        if n >= 1024:
            return "%.0f KB" % (n / 1024.0)
        return "%d B" % int(n)

    def _start_download_progress(self, caption, filename, total=0, indeterminate=False):
        """显示内嵌下载/上传状态条（含真进度条）。

        - `total > 0` 且 `indeterminate=False`：确定进度，显示百分比；
        - 拿不到总量时把进度条设成**忙碌模式**（左右来回滑动的动画），
          至少让用户看到"在动"（用户反馈"没动画"）。

        2026-10-07：原来这里只有一个 QProgressDialog 顶层弹窗（样式不搭 + 抢焦点），
        后来换成纯文字状态条，用户还是反馈"没动画"—— 因为**文字不变**。
        现在：文字 + 真进度条，未知总量时用动画。
        """
        self._dlg_name = str(filename or "文件")
        self._dlg_total = int(total or 0)
        self._dlg_bar.setVisible(True)
        self._dlg_label.setText(caption)
        if self._dlg_total > 0 and not indeterminate:
            self._dlg_prog.setRange(0, 100)
            self._dlg_prog.setValue(0)
            self._dlg_pct.setText("0%")
        else:
            # 总量未知 → 忙碌动画（QProgressBar 0,0 就是那个来回滑的动画条）
            self._dlg_prog.setRange(0, 0)
            self._dlg_pct.setText("")

    def _report_progress(self, written, total=None, done=False):
        """更新进度条 + 文字（主线程）。`written`/`total` 单位是字节。"""
        try:
            if total is None:
                total = self._dlg_total
            total = int(total or 0)
            written = int(written or 0)
            if total > 0:
                pct = max(0, min(100, int(written * 100.0 / total)))
                self._dlg_prog.setRange(0, 100)
                self._dlg_prog.setValue(100 if done else pct)
                self._dlg_pct.setText("%d%%" % pct)
                speed = ""
                dt = time.time() - getattr(self, "_dlg_t0", time.time())
                if dt > 0.4:
                    speed = "  ·  %s/s" % self._fmt_bytes(int(written / dt))
                self._dlg_label.setText("%s  %s / %s%s" % (
                    self._dlg_name, self._fmt_bytes(written),
                    self._fmt_bytes(total), speed))
            else:
                self._dlg_prog.setRange(0, 100)
                self._dlg_prog.setValue(100 if done else 0)
        except Exception:
            pass

    def _on_receive_started(self, name, total, file_id):
        """手机端开始发文件过来 → 确定进度状态条。"""
        self._dlg_t0 = time.time()
        self._start_download_progress("正在下载: " + str(name or "文件"), name, total)

    def _on_progress_signal(self, written, total, done):
        """跨线程进度信号的槽（保证在 UI 线程执行）。"""
        self._report_progress(written, total, done=done)

    def _on_transfer_progress(self, file_id, written, total, _ts):
        """真实进度回调。信号本来就在 UI 线程队列里，直接用即可。"""
        try:
            self._report_progress(written, total)
        except Exception:
            pass

    def _on_download_canceled(self):
        """保留：兼容旧的 canceled 信号。现在没有取消按钮，功能不需要了。"""
        pass

    def _on_download_canceled(self):
        """保留：兼容旧的 canceled 信号。现在没有取消按钮，功能不需要了。"""
        pass

    def _on_transfer_cancelled(self, file_id):
        self._close_download_progress("已取消下载")

    def _close_download_progress(self, final_text=None):
        """隐藏状态条。若给了 final_text，先显示一小会儿再消失。"""
        if final_text:
            self._dlg_label.setText(final_text)
            QTimer.singleShot(2500, self._hide_dl_bar)
        else:
            self._hide_dl_bar()

    def _hide_dl_bar(self):
        try:
            self._dlg_bar.setVisible(False)
            self._dlg_prog.setRange(0, 100)
            self._dlg_prog.setValue(0)
            self._dlg_pct.setText("")
        except Exception:
            pass

    def _on_file_transfer_complete(self, file_id, file_path):
        """WiFi/ADB 通道传输完成后：如用户触发的是“打开”菜单，自动调用系统默认程序打开。"""
        self._update_upload_enabled()      # 传输结束 → 上传按钮恢复
        pending = getattr(self, '_pending_open_after_download', None)
        self._pending_open_after_download = None
        self._close_download_progress()
        if pending and file_path and os.path.basename(file_path) == os.path.basename(pending):
            try:
                os.startfile(file_path)
            except Exception as e:
                self._show_message(QMessageBox.Information, "提示", "文件已保存到:\n{}\n\n打开失败: {}".format(file_path, e))

    # ==================== 文件列表刷新 ====================

    def _show_placeholder(self, message):
        """在树中显示单条占位提示"""
        from PyQt5.QtGui import QColor
        self.tree.clear()
        item = QTreeWidgetItem([message, "", "", ""])
        item.setFlags(Qt.NoItemFlags)  # 不可选中
        # 使用次要颜色区分提示文字
        item.setForeground(0, QColor(_c()['text_secondary']))
        self.tree.addTopLevelItem(item)

    def _refresh(self):
        """Refresh current directory file list"""
        try:
            ch = getattr(self.manager, "current_channel", "none")
            if ch == "adb":
                # ADB channel: directly call adb_list_files to list directory
                try:
                    output = self.manager.adb_list_files(self.current_path)
                    if not output:
                        self._show_placeholder("Empty directory or cannot read")
                        return
                    self._populate_from_ls(output)
                except Exception as e:
                    self._show_message(
                        QMessageBox.Warning,
                        "ADB Error",
                        f"Failed to list files via ADB:\n{str(e)}\n\nCheck device connection and permissions."
                    )
                    self._show_placeholder("Read directory failed: check error above")
            elif self.manager.is_http_channel(ch):
                # WiFi channel: send file_list_request to phone, wait for file_list_received signal
                self._show_placeholder("Requesting directory list...")
                try:
                    self.manager.send_action("file_list_request", {"path": self.current_path})
                except Exception as e:
                    self._show_message(
                        QMessageBox.Warning,
                        "Connection Error",
                        f"Could not send file list request to phone:\n{str(e)}\n\nCheck WiFi connection and phone pairing."
                    )
            else:
                # Not connected: display prompt
                self._show_placeholder("Phone not connected, please connect device first")
        except Exception as e:
            self._show_message(QMessageBox.Warning, "Error", f"Unexpected error refreshing file list: {str(e)}")

    def _parse_ls_la(self, output):
        items = []
        for line in output.splitlines():
            line = line.strip()
            if not line or line.startswith("total"):
                continue
            parts = line.split()
            if len(parts) < 7:
                continue
            perms = parts[0]
            size = parts[3]
            try:
                date_str = " ".join(parts[4:7])
            except Exception:
                date_str = ""
            name = " ".join(parts[7:])
            if name in (".", ".."):
                continue
            is_dir = perms.startswith("d")
            items.append({
                'name': name,
                'perms': perms,
                'size': size,
                'date': date_str,
                'is_dir': is_dir,
            })
        # 排序：目录优先，然后按名称字母排序
        items.sort(key=lambda x: (not x['is_dir'], x['name'].lower()))
        return items

    def _file_icon(self, name, is_dir):
        """根据文件名返回**本程序图标集**里的图标（`FluentIcon`）。

        需求：原来这里是 emoji（📁📦🖼🎬…），跟本程序其它页面的 Fluent 图标风格
        完全不是一套，彩色 emoji 在深浅两种主题下还会各脏一块，用户反馈"太难看，
        不符合我这个程序的 UI 设计"。改成全部走 `FluentIcon`（与侧栏/按钮同源）。
        """
        if is_dir:
            return FIF.FOLDER
        ext = name.rsplit('.', 1)[-1].lower() if '.' in name else ''
        icons = {
            # 安装包 / 压缩包
            'apk': FIF.APPLICATION,
            'zip': FIF.ZIP_FOLDER, 'rar': FIF.ZIP_FOLDER,
            '7z': FIF.ZIP_FOLDER, 'tar': FIF.ZIP_FOLDER, 'gz': FIF.ZIP_FOLDER,
            # 图片
            'jpg': FIF.PHOTO, 'jpeg': FIF.PHOTO, 'png': FIF.PHOTO,
            'gif': FIF.PHOTO, 'bmp': FIF.PHOTO, 'webp': FIF.PHOTO,
            # 视频 / 音频
            'mp4': FIF.VIDEO, 'avi': FIF.VIDEO, 'mkv': FIF.VIDEO, 'mov': FIF.VIDEO,
            'mp3': FIF.MUSIC, 'wav': FIF.MUSIC, 'flac': FIF.MUSIC,
            'aac': FIF.MUSIC, 'ogg': FIF.MUSIC,
            # 文档
            'pdf': FIF.DOCUMENT, 'doc': FIF.DOCUMENT, 'docx': FIF.DOCUMENT,
            'xls': FIF.DOCUMENT, 'xlsx': FIF.DOCUMENT, 'ppt': FIF.DOCUMENT,
            'pptx': FIF.DOCUMENT,
            'txt': FIF.DOCUMENT, 'log': FIF.DOCUMENT, 'md': FIF.DOCUMENT,
            # 代码
            'py': FIF.CODE, 'js': FIF.CODE, 'java': FIF.CODE, 'kt': FIF.CODE,
            'c': FIF.CODE, 'cpp': FIF.CODE, 'json': FIF.CODE, 'xml': FIF.CODE,
            'html': FIF.CODE, 'css': FIF.CODE, 'sh': FIF.CODE,
        }
        return icons.get(ext, FIF.DOCUMENT)

    def _themed_file_icon(self, name, is_dir):
        """把文件图标**按当前主题上色**后返回 QIcon。

        ⚠️ 不能拿 `icon.icon()` 直接塞给 tree item。
        `FluentIcon.X.icon()` 的颜色跟的是 qfluentwidgets 自己的主题，而本项目已经
        不用它的主题管理（`qconfig.theme` 恒为 LIGHT）—— 实测**恒为纯黑 #000000**，
        深色主题下黑图标压在深灰底上几乎看不见（用户报的「要兼容深色模式」）。
        必须走 `ui.icons.themed()`：它按当前调色板的文字色重新着色。
        """
        from ui import icons as ui_icons
        try:
            return ui_icons.themed(self._file_icon(name, is_dir))
        except Exception:
            # 上色失败也不能让列表建不出来，退回原图标（至少浅色主题下是对的）
            ic = self._file_icon(name, is_dir)
            return ic.icon() if ic is not None else None

    def refresh_theme(self):
        """主题切换后重刷本页图标。

        树里的图标是**按当时主题色画好的位图**，不像控件那样会自己重绘；
        主题一变就得逐行重画，否则深色主题下会留着一批黑图标。
        """
        try:
            self._retint_tree_icons(self.tree)
        except Exception:
            pass

    def _retint_tree_icons(self, tree):
        """遍历树里每一行，按 UserRole 里存的条目元信息重画图标。"""
        for i in range(tree.topLevelItemCount()):
            item = tree.topLevelItem(i)
            meta = item.data(0, Qt.UserRole) or {}
            ic = self._themed_file_icon(meta.get('name', ''), bool(meta.get('is_dir', False)))
            if ic is not None:
                item.setIcon(0, ic)

    def _populate_from_ls(self, output):
        """解析 adb ls -la 输出并填充列表"""
        self.tree.clear()
        if not output:
            self._show_placeholder("空目录或无法读取")
            return
        items = self._parse_ls_la(output)
        if not items:
            self._show_placeholder("空目录")
            return
        for it in items:
            name = it['name'] + ("/" if it['is_dir'] else "")
            display = [name, it['size'], it['perms'], it['date']]
            tree_item = QTreeWidgetItem(display)
            tree_item.setData(0, Qt.UserRole, it)
            # 图标走 Qt 的 icon 通道，并**按当前主题上色**（不做的话深色下是黑图标）
            ic = self._themed_file_icon(it['name'], it['is_dir'])
            if ic is not None:
                tree_item.setIcon(0, ic)
            self.tree.addTopLevelItem(tree_item)

    def _populate_from_json(self, resp_path, files, need_perm=False):
        """处理 WiFi 通道返回的文件列表（JSON 格式）
        resp_path: 手机端响应中携带的路径，用于校验是否匹配当前请求路径
        need_perm: 手机端是否缺少「所有文件访问权限」（用于显示授权按钮）
        """
        # 校验响应路径是否匹配当前路径（防止旧响应覆盖新视图）
        if resp_path and resp_path != self.current_path:
            return
        # 手机端未授予存储权限时显示「授予存储权限」按钮（用户手动点击才跳转）
        self.grant_perm_btn.setVisible(bool(need_perm))
        self.tree.clear()
        if not files:
            if need_perm:
                self._show_placeholder(
                    "无法访问手机存储：未授予「所有文件访问权限」。\n"
                    "点击上方「授予存储权限」按钮，在手机端授权后点「刷新」即可浏览全部文件。"
                )
            else:
                self._show_placeholder("空目录")
            return
        import time
        # 排序：目录优先，按名称字母排序
        files.sort(key=lambda x: (not x.get('is_dir', False), x.get('name', '').lower()))
        for f in files:
            name = f.get('name', '')
            is_dir = f.get('is_dir', False)
            display_name = name + ("/" if is_dir else "")
            size = f"{f.get('size', 0)}" if not is_dir else "-"
            try:
                date_str = time.strftime("%Y-%m-%d %H:%M", time.localtime(f.get('modified', 0) / 1000))
            except Exception:
                date_str = ""
            display = [display_name, size, "d" if is_dir else "-", date_str]
            tree_item = QTreeWidgetItem(display)
            tree_item.setData(0, Qt.UserRole, f)
            # 与 _populate_from_ls 一致：图标走 Qt 的 icon 通道并按主题上色
            ic = self._themed_file_icon(name, is_dir)
            if ic is not None:
                tree_item.setIcon(0, ic)
            self.tree.addTopLevelItem(tree_item)

    def _grant_storage_permission(self):
        """请求手机端打开存储权限设置页（用户手动触发，不再每次连接自动跳转）"""
        try:
            self.manager.send_action("open_storage_settings", {})
            self._show_message(
                QMessageBox.Information, "提示",
                "已在手机端打开存储权限设置页。\n请在手机上授予 PhoneHub「所有文件访问权限」"
                "（设置 → 应用 → PhoneHub → 权限 → 所有文件访问权限），\n"
                "返回本页后点击「刷新」即可浏览手机全部文件。"
            )
        except Exception as e:
            self._show_message(QMessageBox.Warning, "错误", f"发送授权请求失败: {e}")

    def _go_up(self):
        cur = self.current_path.rstrip("/")
        if cur in ("", "/", "/sdcard", "ms:"):
            return
        if cur.startswith("ms:"):
            # MediaStore 虚拟目录：ms:image/DCIM → ms:image；ms:image → ms:（虚拟根）
            parent = cur.rsplit("/", 1)[0] if "/" in cur else "ms:"
            self.current_path = parent if parent.startswith("ms:") else "ms:"
            self.path_input.setText(self.current_path)
            self._refresh()
            return
        parts = cur.split("/")
        parts.pop()
        new_path = "/".join(parts) + "/"
        if not new_path.startswith("/"):
            new_path = "/" + new_path
        self.current_path = new_path
        self.path_input.setText(self.current_path)
        self._refresh()

    def _go_path(self):
        new_path = self.path_input.text().strip()
        if new_path:
            if not new_path.endswith("/"):
                new_path += "/"
            self.current_path = new_path
            self._refresh()

    def _on_item_double_clicked(self, item, column):
        data = item.data(0, Qt.UserRole)
        if not data:
            return
        if data.get('is_dir'):
            p = data.get('path') or ''
            if p.startswith('ms:'):
                # MediaStore 虚拟目录：path 字段本身就是完整路径（含 ms: 前缀），直接用它，
                # 否则会把「图片」这类中文虚拟名拼进路径导致手机端解析不出分类。
                self.current_path = p
            elif p.startswith('/'):
                # 手机返回的绝对路径最可靠（避免自己拼出双斜杠或别名路径）
                self.current_path = p if p.endswith('/') else p + '/'
            else:
                self.current_path = self.current_path.rstrip("/") + "/" + data['name'] + "/"
            self.path_input.setText(self.current_path)
            self._refresh()

    # ---------------------------------------------------------------
    # 按钮启用状态：下载看「选中项」，上传看「传输忙」
    #
    # 2026-10-07 用户反馈「上传文件的禁用时机不对」。原来两个按钮共用一套逻辑：
    #   选中文件夹 → 下载和上传**都**禁用；无选中 → 都启用。
    # 但上传是「从电脑选文件传到 current_path」，**压根不看选中项** ——
    # 所以「选中一个文件夹就把上传禁掉」是错的（用户偏要往这个目录里传东西）。
    # 反过来，上传真正该禁用的时机是「正在传文件」，原来完全没判。
    # ---------------------------------------------------------------
    def _on_selection_changed(self):
        """选中项变化 → 只更新**下载**按钮（上传不依赖选中项）。"""
        item = self.tree.currentItem()
        data = item.data(0, Qt.UserRole) if item is not None else None
        # 下载需要一个「选中的文件」：无选中、或选中的是文件夹 → 禁用
        self.download_btn.setEnabled(bool(data) and not data.get('is_dir'))
        self._update_upload_enabled()

    def _busy_transferring(self):
        """当前是否正在传文件（含「上一次传输的残留状态」）。

        残留那两行是照抄 `_download_selected` 的判断：传输引擎在某些路径下
        会留下 `file_transfer_active=True` 但既没有 outgoing 也没有 id 的脏状态，
        不清掉会让上传按钮**永久禁用**，用户只能重启。
        """
        try:
            if (self.manager.file_transfer_active
                    and not self.manager.outgoing_file_path
                    and not self.manager.current_file_id):
                self.manager.file_transfer_active = False
                self.manager.transfer_in_progress = False
            return bool(self.manager.transfer_in_progress or self.manager.file_transfer_active)
        except Exception:
            return False

    def _update_upload_enabled(self):
        """上传按钮只在「正在传文件」时禁用 —— 与选中项无关。"""
        try:
            self.upload_btn.setEnabled(not self._busy_transferring())
        except Exception:
            self.upload_btn.setEnabled(True)

    def _on_transfer_state_changed(self, *_):
        """传输开始/结束时刷新按钮（下载 + 上传）。"""
        try:
            self._update_upload_enabled()
            self.download_btn.setEnabled(not self._busy_transferring()
                                         and bool(self.tree.currentItem())
                                         and not (self.tree.currentItem().data(0, Qt.UserRole) or {}).get('is_dir'))
        except Exception:
            pass

    def _mkdir(self):
        name, ok = self._show_input("新建文件夹", "名称:")
        if not ok or not name:
            return
        new_path = self.current_path.rstrip("/") + "/" + name
        if self.manager.current_channel == "adb":
            self.manager.adb_command('shell', 'mkdir', '-p', new_path)
            self._refresh()
        else:
            self.manager.send_action("file_mkdir", {"path": new_path})
            QTimer.singleShot(1500, self._refresh)

    def _upload(self):
        file_path, _ = QFileDialog.getOpenFileName(self, "选择要上传的文件")
        if not file_path:
            return
        remote = self.current_path.rstrip("/") + "/" + os.path.basename(file_path)
        if self.manager.current_channel == "adb":
            # ⚠️ adb_push 和 adb_pull 一样是 subprocess.run 同步阻塞 ——
            # 放 UI 线程会卡死整个界面（2026-10-07 修）。丢后台线程。
            self._start_download_progress(f"正在上传: {os.path.basename(file_path)}",
                                          os.path.basename(file_path))
            self._push_thread = threading.Thread(
                target=self._adb_push_worker,
                args=(file_path, remote), daemon=True)
            self._push_thread.start()
        else:
            # WiFi/传输引擎发送文件
            self.manager.send_file(file_path)
            self._show_message(QMessageBox.Information, "已发送", "文件已通过传输引擎发送，接收后存放在手机接收目录")

    def _download_selected(self):
        item = self.tree.currentItem()
        if not item:
            self._show_message(QMessageBox.Information, "提示", "请先选择文件")
            return
        data = item.data(0, Qt.UserRole)
        if not data or data.get('is_dir'):
            self._show_message(QMessageBox.Information, "提示", "请选择文件而非文件夹")
            return
        # 优先用手机返回的 path 字段（绝对路径，或 MediaStore 的 ms:uri: 标记），
        # 自己拼接容易在别名路径/尾斜杠上出错
        remote = (data.get('path') or '').strip() or (self.current_path.rstrip("/") + "/" + data['name'])
        if self.manager.current_channel == "adb":
            # ADB 模式：让用户选择保存目录
            target_dir = QFileDialog.getExistingDirectory(self, "选择保存目录")
            if not target_dir:
                return
            local = os.path.join(target_dir, data['name'])
            # ⚠️⚠️ adb_pull **绝不能放在 UI 线程跑**（2026-10-07 修卡死）：
            #   `adb_command` 不传 callback 时走 `subprocess.run(timeout=15)`，
            #   是**同步阻塞**的 —— 下载期间整个 Qt 事件循环停摆（界面全白、
            #   点什么都没反应），而且 15s 超时对大文件必然触发，直接失败。
            # 现在丢到后台线程，UI 线程只管发信号更新状态条。
            self._start_download_progress(f"正在下载: {data['name']}", data['name'])
            self._pull_thread = threading.Thread(
                target=self._adb_pull_worker, args=(remote, local), daemon=True)
            self._pull_thread.start()
        else:
            # WiFi 模式：手机端发送文件
            if self.manager.file_transfer_active and not self.manager.outgoing_file_path and not self.manager.current_file_id:
                self.manager.file_transfer_active = False
                self.manager.transfer_in_progress = False
            if self.manager.transfer_in_progress or self.manager.file_transfer_active:
                self._show_message(QMessageBox.Warning, "忙碌", "当前有文件正在传输，请等待完成后再下载。")
                return
            try:
                self._pending_open_after_download = data['name']
                # request_phone_file：本次接收会自动回 file_accept（重名自动加序号），
                # 因此不再需要自动切到「文件传输」页等用户手动点接受。
                self.manager.request_phone_file(remote)
            except Exception as e:
                self._pending_open_after_download = None
                self._show_message(QMessageBox.Warning, "下载失败", str(e))

    # ==================== ADB 下载（后台线程） ====================

    def _adb_pull_worker(self, remote, local):
        """后台线程里跑 adb pull。

        ⚠️ `adb_pull` 内部是 `subprocess.run(...)` 同步阻塞，而且 adb_command
        给它写死了 `timeout=15` —— 直接放在 UI 线程就是"下载时界面卡死 + 大文件必超时"。
        这里改成后台线程 + 自己算进度：先问文件大小，再边下边报。
        """
        total = self._remote_size(remote)
        name = os.path.basename(local)
        # ⚠️ `adb pull` 只在**结束时**输出一行汇总（实测 29MB / 5.5s 全程只有 1 行），
        # 所以拿不到"进度行"。真正的进度只能**监视目标文件大小**——
        # 实测这样能得到平滑的真进度（0→10%→21%…），不是假动画。
        ok, err, _total = self._run_with_progress(
            lambda: self.manager.adb_pull(remote, local),
            target_file=local, total=total, action_cn="下载", name=name)
        # 回主线程收尾（跨线程直接改控件会崩）
        QTimer.singleShot(0, lambda: self._on_pull_done(ok, local, err))

    def _remote_size(self, remote):
        """问手机端文件大小（字节）。拿不到返回 0。"""
        try:
            out = self.manager.adb_command('shell', 'stat', '-c', '%s', remote)
            return int(str(out or '').strip().split()[0])
        except Exception:
            return 0

    def _run_with_progress(self, action, target_file, total, action_cn, name,
                           indeterminate=False):
        """跑一个阻塞动作，同时按 `target_file` 的大小增长上报进度。

        ⚠️ 进度信号来自这个后台线程，UI 那边统一 `QTimer.singleShot(0, ...)` 回主线程。
        """
        # 进度条的初始状态在主线程设（这里只准备数据）
        QTimer.singleShot(0, lambda: self._start_download_progress(
            "正在%s: %s" % (action_cn, name), name, total,
            indeterminate=(indeterminate or total <= 0)))
        t0 = time.time()
        err = ""
        ok = True
        done_evt = threading.Event()

        def _watch():
            """监视文件大小，每 100ms 上报一次。"""
            while not done_evt.wait(0.1):
                # 没有可监视的目标文件（push 就属于这种）→ 一直是忙碌动画
                if not total or not target_file:
                    continue
                try:
                    written = os.path.getsize(target_file)
                except OSError:
                    written = 0
                try:
                    self._progress_signal.emit(written, total, False)
                except Exception:
                    pass

        watcher = threading.Thread(target=_watch, daemon=True)
        watcher.start()
        try:
            action()
        except Exception as e:
            ok, err = False, str(e)
        finally:
            done_evt.set()
            watcher.join(timeout=0.5)
        if ok and total:
            try:
                self._progress_signal.emit(total, total, True)
            except Exception:
                pass
        return ok, err, total

    def _on_pull_done(self, ok, local, err=""):
        """adb pull 完成（主线程）。"""
        self._pull_thread = None
        if ok:
            self._pending_open_after_download = local
            self._close_download_progress(f"下载完成: {os.path.basename(local)}")
            self._refresh()
        else:
            self._pending_open_after_download = None
            self._close_download_progress("下载失败")
            self._show_message(QMessageBox.Warning, "下载失败", err or "未知错误")

    # ==================== ADB 上传（后台线程） ====================

    def _adb_push_worker(self, local, remote):
        """后台线程里跑 adb push（同 _adb_pull_worker：subprocess 是同步阻塞的）。

        上传的进度同样靠**监视本地源文件被读掉多少**没法做（push 是读源文件，
        源文件大小不变）。所以用手机端落盘后的目标文件大小来近似 ——
        push 写的是远端，本地看不到。折中：拿不到真进度时用忙碌动画。
        """
        name = os.path.basename(local)
        try:
            total = os.path.getsize(local)
        except OSError:
            total = 0
        # ⚠️ push 没有可靠的真进度来源（adb push 同样只在结束时输出一行），
        # 用 indeterminate 忙碌动画 + 完成时 100%，别给假百分比。
        ok, err, _t = self._run_with_progress(
            lambda: self.manager.adb_push(local, remote),
            target_file=None, total=total, action_cn="上传", name=name,
            indeterminate=True)
        QTimer.singleShot(0, lambda: self._on_push_done(ok, remote, err))

    def _on_push_done(self, ok, remote, err=""):
        """adb push 完成（主线程）。"""
        self._push_thread = None
        self._update_upload_enabled()              # 传输结束 → 上传按钮恢复
        if ok:
            self._close_download_progress("上传完成: " + os.path.basename(remote))
            self._refresh()
        else:
            self._close_download_progress("上传失败")
            self._show_message(QMessageBox.Warning, "上传失败", err or "未知错误")

    def _switch_to_transfer_page(self):
        """切换到文件传输页面"""
        try:
            main_win = self.window()
            if hasattr(main_win, 'switchTo') and hasattr(main_win, 'file_transfer_page'):
                main_win.switchTo(main_win.file_transfer_page)
        except Exception:
            pass

    def _delete_selected(self):
        item = self.tree.currentItem()
        if not item:
            return
        data = item.data(0, Qt.UserRole)
        if not data:
            return
        if not self._show_question("确认", f"删除 {data['name']}?"):
            return
        target = self.current_path.rstrip("/") + "/" + data['name']
        if self.manager.current_channel == "adb":
            if data.get('is_dir'):
                self.manager.adb_command('shell', 'rm', '-rf', target)
            else:
                self.manager.adb_command('shell', 'rm', target)
            self._refresh()
        else:
            self.manager.send_action("file_delete", {"path": target, "is_dir": data.get('is_dir', False)})
            QTimer.singleShot(1500, self._refresh)

    def _rename_selected(self):
        item = self.tree.currentItem()
        if not item:
            return
        data = item.data(0, Qt.UserRole)
        if not data:
            return
        new_name, ok = self._show_input("重命名", "新名称:", text=data['name'])
        if not ok or not new_name or new_name == data['name']:
            return
        old_path = self.current_path.rstrip("/") + "/" + data['name']
        new_path = self.current_path.rstrip("/") + "/" + new_name
        if self.manager.current_channel == "adb":
            self.manager.adb_command('shell', 'mv', old_path, new_path)
            self._refresh()
        else:
            self.manager.send_action("file_rename", {"old_path": old_path, "new_path": new_path})
            QTimer.singleShot(1500, self._refresh)

    def _copy_selected(self):
        """复制选中文件/文件夹到指定目录"""
        item = self.tree.currentItem()
        if not item:
            return
        data = item.data(0, Qt.UserRole)
        if not data:
            return
        src = self.current_path.rstrip("/") + "/" + data['name']
        # 弹窗输入目标目录
        target, ok = self._show_input("复制到", "目标路径:", text=self.current_path)
        if not ok or not target:
            return
        target = target.rstrip("/") + "/" + data['name']
        if self.manager.current_channel == "adb":
            try:
                if data.get('is_dir'):
                    self.manager.adb_command('shell', 'cp', '-r', src, target)
                else:
                    self.manager.adb_command('shell', 'cp', src, target)
                self._show_message(QMessageBox.Information, "复制成功", f"已复制到:\n{target}")
                self._refresh()
            except Exception as e:
                self._show_message(QMessageBox.Warning, "复制失败", str(e))
        else:
            self.manager.send_action("file_copy", {"src": src, "dst": target, "is_dir": data.get('is_dir', False)})
            QTimer.singleShot(1500, self._refresh)

    def _on_tree_menu(self, pos):
        item = self.tree.itemAt(pos)
        if not item:
            return
        self.tree.setCurrentItem(item)
        
        # 获取所有选中的项
        selected_items = self.tree.selectedItems()
        if not selected_items:
            selected_items = [item]
        
        data_list = [item.data(0, Qt.UserRole) for item in selected_items if item.data(0, Qt.UserRole)]
        if not data_list:
            return
        
        is_dir_all = all(d.get('is_dir', False) for d in data_list)
        is_file_all = all(not d.get('is_dir', False) for d in data_list)
        # 检查是否有文本文件（仅当单选时适用）
        has_text_files = False
        if len(data_list) == 1:
            ext = data_list[0]['name'].rsplit('.', 1)[-1].lower() if '.' in data_list[0]['name'] else ''
            has_text_files = ext in TEXT_FILE_EXTS
        
        menu = QMenu(self)
        c = _c()
        menu.setStyleSheet(f"""
            QMenu {{
                background-color: {c['surface']};
                color: {c['text']};
                border: 1px solid {c['border']};
                padding: 4px;
            }}
            QMenu::item {{
                padding: 8px 20px;
                border-radius: 2px;
            }}
            QMenu::item:selected {{
                background-color: {c['accent']};
                color: {c['text']};
            }}
        """)

        # "打开(进入)"：目录→进入，文本文件→打开，其他→不显示（多选时禁用）
        act_open = None
        if is_dir_all and len(data_list) == 1:
            act_open = menu.addAction("打开(进入)")
            act_open.setEnabled(True)
        elif is_file_all and len(data_list) == 1 and has_text_files:
            act_open = menu.addAction("打开")
            act_open.setEnabled(True)
        else:
            act_open = menu.addAction("打开(进入)")
            act_open.setEnabled(False)  # 多选或混合类型时禁用
        
        # 下载、复制：仅当选中单个文件时启用
        act_download = menu.addAction("下载")
        act_download.setEnabled(is_file_all and len(data_list) == 1)
        
        act_copy = menu.addAction("复制到...")
        act_copy.setEnabled(is_file_all and len(data_list) == 1)
        
        menu.addSeparator()
        
        act_rename = menu.addAction("重命名")
        act_rename.setEnabled(len(data_list) >= 1)  # 至少选中一项
        
        act_delete = menu.addAction("删除")
        act_delete.setEnabled(True)  # 允许删除多选项目
        
        action = menu.exec_(self.tree.mapToGlobal(pos))
        if action is None:
            return
        if action == act_open:
            if is_dir_all and len(data_list) == 1:
                self._on_item_double_clicked(selected_items[0], 0)
            elif is_file_all and len(data_list) == 1 and has_text_files:
                self._open_text_file(selected_items[0])
        elif action == act_download:
            self._download_selected()
        elif action == act_copy:
            self._copy_selected()
        elif action == act_rename:
            self._rename_selected()
        elif action == act_delete:
            self._delete_selected()

    def _open_text_file(self, item):
        """下载文本文件并在电脑上打开"""
        data = item.data(0, Qt.UserRole)
        if not data:
            return
        remote = self.current_path.rstrip("/") + "/" + data['name']
        if self.manager.current_channel == "adb":
            import tempfile
            local = os.path.join(tempfile.gettempdir(), data['name'])
            self._start_download_progress(f"正在加载: {data['name']}", data['name'])
            self.repaint()
            try:
                self.manager.adb_pull(remote, local)
                self._close_download_progress()
                os.startfile(local)
            except Exception as e:
                self._close_download_progress()
                self._show_message(QMessageBox.Warning, "打开失败", str(e))
        else:
            # WiFi 模式：请求手机发送文件，接收后打开
            if self.manager.file_transfer_active and not self.manager.outgoing_file_path and not self.manager.current_file_id:
                self.manager.file_transfer_active = False
                self.manager.transfer_in_progress = False
            if self.manager.transfer_in_progress or self.manager.file_transfer_active:
                self._show_message(QMessageBox.Warning, "忙碌", "当前有文件正在传输，请等待完成后再打开。")
                return
            self._open_after_download_name = data['name']
            self._pending_open_after_download = data['name']
            try:
                self.manager.send_action("send_file_request", {"path": remote})
                self._switch_to_transfer_page()
            except Exception as e:
                self._pending_open_after_download = None
                self._show_message(QMessageBox.Warning, "打开失败", str(e))
