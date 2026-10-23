# -*- coding: utf-8 -*-
"""压缩文件夹时的进度窗 —— 只含：标题栏 + 进度条 + 「暂停/继续」+「取消」。

【为什么单独一个模块】
    「右键发送文件」是高频轻操作，必须秒开；tkinter 虽然也是标准库，但 import
    和建窗口都有成本。所以把它放这里，**只在真的要压缩文件夹时才 import** ——
    见 send_to_phone.py 里那句懒加载 `from sendto_zip_ui import compress_folder`。

【为什么用 tkinter 而不是 PyQt5】
    这个脚本由 pythonw 单独拉起、进程极短命；PyQt5 会牵进一大串依赖并明显拖慢启动。
    tkinter 是标准库，工程内自带的 Python 里就有（`desktop/python/Lib/tkinter`，
    `_tkinter.pyd` + `tk86t.dll` 都在，实测可用）。

【为什么不用 shutil.make_archive】
    它一次性压完，**报不了进度、也没法暂停/取消**。这里改成自己遍历 + 分块写 zip：
      · 进度按"已写字节 / 总字节"算，大文件内部也有细粒度进度；
      · 每个分块之间检查暂停/取消标志，响应及时。

【界面纪律（用户明确要求）】
    窗口里**只放三样**：进度条、「暂停/继续」、「取消」。
    不多放文件名文本框、百分比标签之类 —— 文件夹名和百分比写在**标题栏**上。
"""
import os
import re
import threading
import time
import tkinter as tk
import zipfile
from tkinter import ttk

#: 写 zip 的分块大小。1MB 在"进度够细"和"标志检查别太频繁"之间比较平衡。
CHUNK = 1024 * 1024

#: 界面刷新间隔（毫秒）
_TICK_MS = 80

#: 暂停时的等待片长（秒）：用 Event.wait 而不是 sleep 空转，取消/继续都能立刻响应
_WAIT = 0.1

_HERE = os.path.dirname(os.path.abspath(__file__))
_ICON = os.path.join(_HERE, "icon.ico")


def _safe_name(name):
    """去掉 Windows 文件名非法字符（压缩包名直接用文件夹名）。"""
    s = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", name or "").strip()
    return s or "folder"


def _zip_name(base):
    """带时间戳的压缩包文件名，同一个文件夹多次发送不会互相覆盖。"""
    return "%s_%s.zip" % (_safe_name(base), time.strftime("%Y%m%d_%H%M%S"))


def _zip_date(ts):
    """zip 条目的时间戳（zip 格式最早只到 1980 年，更早的夹到 1980）。"""
    t = time.localtime(ts)[:6]
    return t if t[0] >= 1980 else (1980, 1, 1, 0, 0, 0)


def _scan(src_dir):
    """遍历目录，返回 (条目表, 总字节数, 顶层目录名)。

    条目表元素是 (源文件绝对路径 或 None, zip 内路径)；
    源路径为 None 表示"空目录"，zip 里也要留个条目（否则解压后目录结构丢失）。
    zip 内路径**保留顶层目录名** —— 解压出来是个文件夹，而不是一堆散文件。
    """
    src_dir = os.path.normpath(src_dir)
    parent = os.path.dirname(src_dir)
    base = os.path.basename(src_dir)
    entries, total = [], 0
    for dirpath, dirnames, filenames in os.walk(src_dir):
        dirnames.sort()
        filenames.sort()
        rel_dir = os.path.relpath(dirpath, parent).replace(os.sep, "/")
        if not dirnames and not filenames:
            entries.append((None, rel_dir + "/"))
        for fn in filenames:
            full = os.path.join(dirpath, fn)
            try:
                total += os.path.getsize(full)
            except OSError:
                continue          # 扫描后消失的文件：跳过，别让整次压缩失败
            entries.append((full, os.path.relpath(full, parent).replace(os.sep, "/")))
    return entries, total, base


class _State:
    """工作线程与界面线程之间共享的进度状态（只读写简单字段，GIL 下足够）。"""

    def __init__(self):
        self.progress = 0.0      # 0.0 ~ 1.0
        self.current = ""        # 当前文件/目录名（给标题栏用）
        self.cancelled = False
        self.finished = False    # 工作线程已结束（无论成功/失败/取消）
        self.ok = False          # 是否真的生成了完整的 zip


def _write_zip(entries, total, zip_path, st, resume_ev):
    """真正的压缩循环（在工作线程里跑）。成功返回 True；取消返回 False。"""
    done = 0
    with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_DEFLATED, allowZip64=True) as zf:
        for full, arc in entries:
            if st.cancelled:
                return False
            if full is None:                       # 空目录：留个条目即可
                zf.writestr(zipfile.ZipInfo(arc, _zip_date(time.time())), b"")
                continue
            try:
                stat = os.stat(full)
                src = open(full, "rb")
            except OSError:
                continue                           # 读不了就跳过，不让整次压缩失败
            st.current = os.path.basename(full)
            zi = zipfile.ZipInfo(arc, _zip_date(stat.st_mtime))
            zi.compress_type = zipfile.ZIP_DEFLATED
            zi.external_attr = (stat.st_mode & 0xFFFF) << 16   # 保留权限位
            try:
                with zf.open(zi, "w") as dst:
                    while True:
                        # 暂停：停在这里等「继续」；等待期间也要能响应「取消」
                        while not resume_ev.wait(_WAIT):
                            if st.cancelled:
                                return False
                        if st.cancelled:
                            return False
                        chunk = src.read(CHUNK)
                        if not chunk:
                            break
                        dst.write(chunk)
                        done += len(chunk)
                        st.progress = (done / total) if total > 0 else 1.0
            finally:
                src.close()
    st.progress = 1.0
    return True


def _run_sync(entries, total, zip_path):
    """无界面压缩（测试环境 / tkinter 起不来时的兜底）。返回 True/False。"""
    st = _State()
    ev = threading.Event()
    ev.set()
    return _write_zip(entries, total, zip_path, st, ev)


def _center(win, w, h):
    """把窗口挪到屏幕中间（右键触发的窗口，出现在中间最自然）。"""
    win.update_idletasks()
    sw = win.winfo_screenwidth()
    sh = win.winfo_screenheight()
    win.geometry("%dx%d+%d+%d" % (w, h, max((sw - w) // 2, 0), max((sh - h) // 3, 0)))


def _run_with_ui(src_dir, base, zip_path, entries, total):
    """带进度窗的压缩。返回 True/False（False = 用户取消）；窗口异常时抛给调用方兜底。"""
    st = _State()
    resume_ev = threading.Event()
    resume_ev.set()

    root = tk.Tk()
    root.title("PhoneHub 正在压缩 %s" % base)
    root.resizable(False, False)
    try:
        root.attributes("-topmost", True)      # 右键触发的窗口，别被资源管理器压在后面
    except tk.TclError:
        pass
    try:
        root.iconbitmap(default=_ICON)         # 标题栏图标（Tk 在 Windows 上支持 .ico）
    except tk.TclError:
        pass

    # ── 界面：只有 进度条 + 暂停/继续 + 取消（用户明确要求）──
    bar = ttk.Progressbar(root, mode="determinate", maximum=1000, length=340)
    bar.grid(row=0, column=0, columnspan=2, padx=18, pady=(18, 12))

    def toggle_pause():
        if resume_ev.is_set():
            resume_ev.clear()
            pause_btn.configure(text="继续")
        else:
            resume_ev.set()
            pause_btn.configure(text="暂停")

    def do_cancel():
        st.cancelled = True
        resume_ev.set()            # 唤醒工作线程，让它看到取消标志
        cancel_btn.configure(state="disabled")
        pause_btn.configure(state="disabled")

    pause_btn = ttk.Button(root, text="暂停", width=10, command=toggle_pause)
    pause_btn.grid(row=1, column=0, padx=(18, 6), pady=(0, 16), sticky="e")
    cancel_btn = ttk.Button(root, text="取消", width=10, command=do_cancel)
    cancel_btn.grid(row=1, column=1, padx=(6, 18), pady=(0, 16), sticky="w")

    root.protocol("WM_DELETE_WINDOW", do_cancel)   # 点右上角 X = 取消，别留下半个 zip
    _center(root, 380, 110)

    def worker():
        try:
            st.ok = _write_zip(entries, total, zip_path, st, resume_ev)
        except Exception:
            # 压缩失败（磁盘满/权限/路径过长）→ 前面已经尽量跳过坏文件，
            # 走到这里说明整体失败，交给下面统一报错
            st.ok = False
        finally:
            st.finished = True
            resume_ev.set()

    def poll():
        if st.finished:
            root.destroy()
            return
        bar["value"] = int(st.progress * 1000)
        pct = int(st.progress * 100)
        # 文件夹名与百分比写在**标题栏**，避免在窗口里加额外控件
        if resume_ev.is_set():
            root.title("PhoneHub 正在压缩 %s — %d%%" % (base, pct))
        else:
            root.title("PhoneHub 已暂停 %s — %d%%" % (base, pct))
        root.after(_TICK_MS, poll)

    threading.Thread(target=worker, daemon=True).start()
    root.after(_TICK_MS, poll)
    root.mainloop()

    if not st.ok:
        # 取消 或 压缩失败：把不完整的 zip 删掉，别留个坏文件在临时目录
        try:
            if os.path.exists(zip_path):
                os.remove(zip_path)
        except OSError:
            pass
    return st.ok


def compress_folder(src_dir, dest_dir, progress=True):
    """把 src_dir 压成 zip 放进 dest_dir，返回 zip 路径；用户取消/失败返回 None。

    @param progress False 时不弹窗（自动化测试用，也避免测试被窗口阻塞）。
    """
    entries, total, base = _scan(src_dir)
    os.makedirs(dest_dir, exist_ok=True)
    zip_path = os.path.join(dest_dir, _zip_name(base))
    if not progress:
        return zip_path if _run_sync(entries, total, zip_path) else None
    try:
        return zip_path if _run_with_ui(src_dir, base, zip_path, entries, total) else None
    except Exception:
        # tkinter 起不来（无显示/缺 Tcl，极罕见）→ 退回无界面压缩，别让功能整个挂掉
        return zip_path if _run_sync(entries, total, zip_path) else None
