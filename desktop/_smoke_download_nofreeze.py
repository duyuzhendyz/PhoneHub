# -*- coding: utf-8 -*-
"""文件下载「卡死 + 难看弹窗」自检（2026-10-07）。

用户反馈：「电脑通过文件管理下载文件会卡死，且探出难看至极的窗口直到下载完成」。
两个独立缺陷：
  1. `adb_pull` 在 **UI 线程同步跑** `subprocess.run` → 事件循环停摆、界面全白；
  2. 进度用 `QProgressDialog`（独立顶层窗口）→ 样式不搭 + 抢焦点。

不开真设备：用假 manager 量「UI 线程有没有被阻塞」+「有没有顶层弹窗」。
跑：cd F:/PhoneHub/desktop && "F:/Program Files/python38/python.exe" _smoke_download_nofreeze.py
"""
import os
import sys
import time


sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

fails = []


def check(cond, msg):
    print(('  PASS  ' if cond else '  FAIL  ') + msg)
    if not cond:
        fails.append(msg)


import threading                                   # noqa: E402
from PyQt5.QtCore import QObject, Qt, QTimer, pyqtSignal   # noqa: E402
from PyQt5.QtWidgets import QApplication, QLabel, QProgressDialog  # noqa: E402

app = QApplication.instance() or QApplication([])

print("=== 1) adb_pull 不再卡 UI 线程 ===")
# 造一个"下载要 1.2 秒"的假 manager；_adb_pull_worker 跑它时，
# 主线程必须还能持续响应（Qt 定时器每 100ms 跳一下，计次数）。
DOWNLOAD_SECONDS = 1.2


class FakeManager(QObject):
    notification_received = pyqtSignal(dict)
    file_list_received = pyqtSignal(list)
    connection_status_changed = pyqtSignal(str, str)
    file_transfer_complete = pyqtSignal(str, str)
    file_receive_started = pyqtSignal(str, int, str)
    file_transfer_progress = pyqtSignal(str, int, int, int)
    file_transfer_cancelled = pyqtSignal(str)

    def __init__(self):
        super().__init__()
        self.adb_device_id = "test"
        self.current_channel = "adb"
        self.file_transfer_active = False
        self.transfer_in_progress = False
        self.outgoing_file_path = None
        self.current_file_id = None
        self.pull_thread_name = None

    def log(self, m):
        pass

    def adb_list_files(self, path):
        # ⚠️ 必须实现：FileManagerPage.__init__ 末尾会调 _refresh()，
        #    ADB 通道下它直接调 adb_list_files。桩缺这个方法 → 段错误。
        return ""

    def is_http_channel(self, ch):
        return ch in ("wifi", "http", "https")

    def adb_command(self, *a, **kw):
        if a and a[0] == 'shell' and 'stat' in a:
            return "123456789"
        if a and a[0] == 'pull':
            self.pull_thread_name = threading.current_thread().name
            time.sleep(DOWNLOAD_SECONDS)          # 模拟慢速下载
            return "done"
        return ""

    def adb_pull(self, remote, local):
        return self.adb_command('pull', remote, local)

    def send_command(self, *a, **k):
        pass

    def send_action(self, *a, **k):
        pass


from pages.file_manager import FileManagerPage      # noqa: E402

m = FakeManager()
page = FileManagerPage(m)
page.resize(900, 600)
page.show()
app.processEvents()
# 关掉 _refresh 触发的弹窗（离屏下弹窗会阻塞/段错误）
page._show_message = lambda *a, **k: None
page._show_placeholder = lambda *a, **k: None

# 触发后台下载（走真实代码路径）
page._start_download_progress("正在下载: big.mp4", "big.mp4")
page._pull_thread = threading.Thread(
    target=page._adb_pull_worker, args=("/sdcard/big.mp4", r"F:\tmp\big.mp4"), daemon=True)
page._pull_thread.start()

# 主线程心跳：UI 线程被阻塞的话，这个计数器就停了
beats = {"n": 0, "max_gap": 0.0, "last": time.time()}
hb = QTimer()
hb.timeout.connect(lambda: (beats.__setitem__("n", beats["n"] + 1),
                             beats.__setitem__("max_gap",
                                              max(beats["max_gap"], time.time() - beats["last"])),
                             beats.__setitem__("last", time.time())))
hb.start(100)

t_end = time.time() + DOWNLOAD_SECONDS + 0.6
while time.time() < t_end:
    app.processEvents()
    time.sleep(0.005)
hb.stop()

check(m.pull_thread_name is not None and m.pull_thread_name != threading.current_thread().name,
      "adb_pull 跑在后台线程（%s），不在 UI 线程" % m.pull_thread_name)
# 下载期间 UI 线程必须持续响应：心跳至少 8 次，且最大间隔不超过 0.4s
check(beats["n"] >= 8,
      "下载期间 UI 线程仍在跑（心跳 %d 次 / 1.2s）—— 没卡死" % beats["n"])
check(beats["max_gap"] < 0.4,
      "下载期间最大心跳间隔 %.3fs（<0.4s 说明事件循环畅通）" % beats["max_gap"])

print("\n=== 2) 不再有顶层进度弹窗 ===")
check(not hasattr(page, "_download_progress_dlg"),
      "不再创建 QProgressDialog（顶层窗口）")
src = open("pages/file_manager.py", encoding="utf-8").read()
# 判据要精确：**构造调用** `QProgressDialog(` 才算真在用；
# 注释/docstring 里提到它只是说明历史，不算。
check("QProgressDialog(" not in src,
      "没有再实例化 QProgressDialog（只有注释里提到它）")
check("QFileDialog," in src and "QProgressDialog," not in src,
      "导入里已清掉 QProgressDialog")
check("_download_progress_dlg" not in src, "旧弹窗的成员变量也删干净了")
# 内嵌状态条必须存在，且是页面自己的子控件（不是顶层窗口）
check(hasattr(page, "_dlg_bar"), "有内嵌状态条 _dlg_bar")
check(not page._dlg_bar.isWindow(), "状态条不是顶层窗口（挂在页面里）")
check(page._dlg_bar.parentWidget() is page,
      "状态条直接挂在页面里（父级是 FileManagerPage，不是独立窗口）")

print("\n=== 3) 状态条在下载时可见、完成后收起 ===")
page._start_download_progress("正在下载: x.mp4", "x.mp4", 1000)
app.processEvents()
check(not page._dlg_bar.isHidden(), "下载中状态条可见")
check("x.mp4" in page._dlg_label.text(), "状态条显示文件名：%r" % page._dlg_label.text())
page._close_download_progress()
app.processEvents()
check(page._dlg_bar.isHidden(), "完成后状态条收起")

print("\n=== 4) adb pull 不再受 15s 超时限制 ===")
import connection_manager as cm                     # noqa: E402
check(cm._ADB_DEFAULT_TIMEOUT == 15, "其他 adb 命令仍保持 15s 上限")
import inspect                                     # noqa: E402
sig = inspect.signature(cm.ConnectionManager.adb_pull)
check("timeout" not in sig.parameters,
      "adb_pull 签名里没有 timeout 参数（内部固定不限时）")
_src = inspect.getsource(cm.ConnectionManager.adb_pull)
check("timeout=0" in _src,
      "adb_pull 显式传 timeout=0（不限时）—— 15s 前的 bug 就是这里")
_asrc = inspect.getsource(cm.ConnectionManager.adb_command)
check("(timeout or None)" in _asrc,
      "adb_command 用 `timeout or None`：传 0 时才真的不限时，其他命令仍 15s")

print("\n=== 5) 上传按钮的禁用时机 ===")
# 用户反馈「上传文件的禁用时机不对」。原来两个按钮共用一套逻辑：
#   选中文件夹 → 下载和上传都禁用。但上传是「从电脑选文件传到 current_path」，
#   **压根不看选中项**，所以选中文件夹就把上传禁掉是错的。
from PyQt5.QtCore import Qt# noqa: E402
from PyQt5.QtGui import QIcon# noqa: E402
from PyQt5.QtWidgets import QTreeWidgetItem                # noqa: E402


def _set_sel(kind):
    """kind: None=无选中 / 'dir'=选中文件夹 / 'file'=选中文件"""
    page.tree.clear()
    if kind is None:
        page.tree.setCurrentItem(None)
    else:
        it = QTreeWidgetItem(["名字", "", "", ""])
        it.setData(0, Qt.UserRole, {"name": "名字", "is_dir": (kind == "dir"), "path": "/x/名字"})
        page.tree.addTopLevelItem(it)
        page.tree.setCurrentItem(it)
    page._on_selection_changed()
    app.processEvents()


# 上传：任何选中状态下都该可用（它不依赖选中项）
for kind, label in ((None, "无选中"), ("dir", "选中文件夹"), ("file", "选中文件")):
    m.transfer_in_progress = False
    m.file_transfer_active = False
    _set_sel(kind)
    check(page.upload_btn.isEnabled(),
          "上传按钮可用（%s）—— 上传不依赖选中项" % label)

# 下载：按选中项类型
m.transfer_in_progress = False
m.file_transfer_active = False
_set_sel(None)
check(not page.download_btn.isEnabled(), "下载禁用（无选中）")
_set_sel("dir")
check(not page.download_btn.isEnabled(), "下载禁用（选中文件夹）")
_set_sel("file")
check(page.download_btn.isEnabled(), "下载可用（选中文件）")

# 上传：只在「正在传输」时禁用
print()
_set_sel("file")
m.transfer_in_progress = True
page._update_upload_enabled()
check(not page.upload_btn.isEnabled(), "正在传输 -> 上传禁用")
m.transfer_in_progress = False
m.file_transfer_active = True
# ⚠️ 必须给 outgoing/id 一个非空值，否则 _busy_transferring 会把它当"脏状态"清掉
# （那正是下一条要测的东西）。这里要测的是"真实的活动传输"。
m.outgoing_file_path = r"F:////x.mp4"
m.current_file_id = "tid-1"
page._update_upload_enabled()
check(not page.upload_btn.isEnabled(), "file_transfer_active（真实传输中）-> 上传禁用")
m.file_transfer_active = False
m.outgoing_file_path = None
m.current_file_id = None
page._update_upload_enabled()
check(page.upload_btn.isEnabled(), "传输结束 -> 上传恢复可用")

# 脏状态（active=True 但既没 outgoing 也没 id）不能让按钮永久禁用
print()
m.file_transfer_active = True
m.outgoing_file_path = None
m.current_file_id = None
_set_sel("file")
check(page.upload_btn.isEnabled(),
      "残留脏状态（active 但无 outgoing/id）会被清掉，不会永久禁用上传")

# 上传按钮从不因选中项而禁用 —— 静态确认没有"文件夹 -> 上传禁用"的分支
_src = open("pages/file_manager.py", encoding="utf-8").read()
check("_update_upload_enabled" in _src, "有独立的 _update_upload_enabled")
check("is_dir" not in _src.split("def _update_upload_enabled")[1].split("def ")[0],
      "_update_upload_enabled 里不看 is_dir（上传与选中项无关）")

print("\n=== 6) 上传也不再卡 UI 线程 + 不受 15s 超时 ===")
_asrc = __import__("inspect").getsource(cm.ConnectionManager.adb_push)
check("timeout=0" in _asrc, "adb_push 也传timeout=0（不限时）")
check("def _adb_push_worker" in _src, "上传有后台线程 worker")
check("target=self._adb_push_worker" in _src, "_upload 起后台线程而不是直接 push")

print("\n" + "=" * 60)
if fails:
    print('FAILED %d 项：' % len(fails))
    for f in fails:
        print('  - ' + f)
    sys.exit(1)
print('ALL PASS')