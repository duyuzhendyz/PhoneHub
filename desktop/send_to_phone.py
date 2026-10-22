# -*- coding: utf-8 -*-
"""「发送到手机」右键菜单的**实际执行体**。

资源管理器里右键文件 → 发送到 → PhoneHub 发送到手机 时，Windows 会把选中的
文件路径作为参数追加到快捷方式的 Arguments 后面，最终执行：

    pythonw.exe "F:\\PhoneHub\\desktop\\send_to_phone.py" "D:\\a.pdf" "D:\\b.zip"

本脚本干的事：把这些路径 POST 给**已经在运行的** PhoneHub 主程序
（它自带 Flask 服务，监听 127.0.0.1:<port>），由主程序走已有的
PC→手机 文件传输通道发出去。

【文件夹怎么办】
Windows 的「发送到」可以右键文件夹，但我们的传输通道只传文件，所以：
  选中的内容里有文件夹 → **弹窗问是否压缩成 zip** → 是则压好再发（发 zip）。
  · 压缩时弹**进度窗**（只有：标题栏 / 进度条 / 「暂停·继续」/「取消」），
    实现在 sendto_zip_ui.py —— 那个模块**懒加载**，不压缩就不会牵进 tkinter。
  · zip 放在**临时目录**（`%TEMP%\\PhoneHub_sendto\\`），**不污染原文件夹**；
    每次运行顺手清理 24 小时前的旧包。
  · ⚠️ zip **不能在发完就删**：PC→手机 是异步的，主程序按需分块读取源文件
    （见 connection_manager._send_file_wifi），提前删掉会把传输打断。
    所以策略是"放临时目录 + 过期清理"，而不是"发完即删"。
  · 压缩包发送时 open_after=False：zip 存进手机存储即可，自动"打开"没有意义。

【为什么走 HTTP 而不是直接 import connection_manager】
    右键菜单是**独立进程**，和主程序不共享内存；而且 connection_manager 一 import
    就会牵连 flask/PyQt5 一大串依赖。走本机回环 HTTP 最干净。
    鉴权用和手机端一样的 Bearer 令牌（settings.json 的 secret_token）。

【为什么用 pythonw.exe 跑】
    右键发送不该闪黑框 —— 这个脚本全程没有 print 给用户看。
    需要用户看到的信息走 Win32 `MessageBoxW`（系统弹窗，不需要控制台）。

⛔ 本脚本**只允许 import 标准库**：它由 pythonw 单独拉起，进程极短命，
   牵进 PyQt5/flask 只会拖慢首次响应（冷启动可能要一两秒）。
"""
import ctypes
import json
import os
import shutil
import sys
import tempfile
import time
import urllib.error
import urllib.request

_HERE = os.path.dirname(os.path.abspath(__file__))

#: 主程序监听端口。settings.json 里没有就用它（与 connection_manager.DEFAULT_PORT 一致）。
DEFAULT_PORT = 58627

#: 与 connection_manager.DEFAULT_SECRET_TOKEN 保持一致（settings.json 里没有时才用）。
DEFAULT_SECRET_TOKEN = "541881452418845"

#: 请求本机 Flask 的超时。本机回环，几秒足够；给太长会让人以为程序卡死。
TIMEOUT_SEC = 8.0

#: 压缩包临时目录名（位于 %TEMP% 下）
_ZIP_SUBDIR = "PhoneHub_sendto"

#: 压缩包保留时长：超过这个秒数的旧包在下次运行时清掉
_ZIP_MAX_AGE_SEC = 24 * 3600

# ── Win32 MessageBox 常量 ──────────────────────────────────────────────
_MB_YESNO = 0x00000004
_MB_ICONQUESTION = 0x00000020
_MB_ICONWARNING = 0x00000030
_MB_ICONINFO = 0x00000040
_MB_TOPMOST = 0x00040000          # 资源管理器有焦点时别把弹窗压在后面
_IDYES = 6


def _message_box(text, title="PhoneHub 发送到手机", flags=_MB_ICONINFO):
    """弹一个系统消息框，返回用户点了哪个按钮（拿不到就返回 0）。

    ⚠️ 必须用 Win32 MessageBoxW 而不是 tkinter/PyQt：
        · 解释器是 pythonw.exe，没有控制台，print 出去用户根本看不到；
        · tkinter/PyQt 会让这个短命进程多背一堆依赖和启动开销。
    """
    try:
        return int(ctypes.windll.user32.MessageBoxW(
            None, str(text), str(title), flags | _MB_TOPMOST))
    except Exception:
        # 连弹窗都失败（极罕见）：退回 stderr，至少重定向运行时有记录
        sys.stderr.write("[PhoneHub] %s: %s\n" % (title, text))
        return 0


def _ask_yes_no(text, title="PhoneHub 发送到手机"):
    """问一个是/否。弹窗失败时返回 False（宁可不压缩，也别悄悄生成大文件）。"""
    return _message_box(text, title, _MB_YESNO | _MB_ICONQUESTION) == _IDYES


def _toast(text, ms=2800):
    """一闪而过的**成功提示**：无边框、无按钮、置顶、自动消失（点一下可立即关掉）。

    ⚠️ 为什么必须有它（2026-10-20 实测）：
        之前发送成功是**完全静默**的 —— 主窗口藏在托盘里，它的 InfoBar 根本看不见；
        手机端因为 auto_accept=True 也不会弹确认。结果用户看到的就是"点了没反应、
        鼠标转一下就没了"，以为发送失败。
        而实测（用网卡发送字节数 net_sent 增量确认）文件**其实已经到手机了**。
        所以成功必须给一个**不依赖主窗口是否可见**的反馈。
    """
    try:
        import tkinter as tk
    except Exception:
        return
    try:
        root = tk.Tk()
        root.overrideredirect(True)                 # 无边框：没有标题栏/按钮
        root.attributes("-topmost", True)           # 别被别的窗口压住
        root.configure(bg="#1F1F1F")
        lbl = tk.Label(root, text=text, fg="#FFFFFF", bg="#1F1F1F",
                       font=("Microsoft YaHei UI", 10), padx=20, pady=12)
        lbl.pack()
        lbl.bind("<Button-1>", lambda _e: root.destroy())   # 点一下就关
        root.update_idletasks()
        w = root.winfo_width()
        h = root.winfo_height()
        sw = root.winfo_screenwidth()
        sh = root.winfo_screenheight()
        # 放在屏幕底部中间（不挡视线，也不跟资源管理器右键菜单重叠）
        root.geometry("+%d+%d" % (max((sw - w) // 2, 0), max(sh - h - 96, 0)))
        root.after(ms, root.destroy)
        root.mainloop()
    except Exception:
        pass


#: 右键「发送到手机」的独立日志。
#: 这个脚本是 pythonw **单独拉起的短命进程**——既没有控制台，也没有主程序的 applog，
#: 出问题时用户看到的只有「什么都没发生」。所以必须自己留痕，否则没法排查
#: （2026-10-20 用户报「发不了文件夹」就是这么卡住的：完全没有证据）。
_SENDTO_LOG = os.path.join(os.path.expanduser("~"), "PhoneHub", "sendto.log")


def _log(msg):
    """往 ~/PhoneHub/sendto.log 追加一行。失败一律忽略，绝不能让日志拖垮发送。"""
    try:
        os.makedirs(os.path.dirname(_SENDTO_LOG), exist_ok=True)
        with open(_SENDTO_LOG, "a", encoding="utf-8") as f:
            f.write("%s  %s\n" % (time.strftime("%Y-%m-%d %H:%M:%S"), msg))
    except Exception:
        pass


def _load_settings():
    """读 desktop/settings.json（端口/令牌的唯一权威来源）。读不到就返回空字典。"""
    path = os.path.join(_HERE, "settings.json")
    try:
        with open(path, "r", encoding="utf-8") as f:
            data = json.load(f)
        return data if isinstance(data, dict) else {}
    except (OSError, ValueError):
        return {}


def _zip_root():
    """压缩包临时目录（不存在就建）。

    ⚠️⚠️ 绝不能用裸 `tempfile.gettempdir()`（2026-10-20 实测踩到）：
        它在 `TEMP` / `TMP` 都取不到时会**回退到当前工作目录**。
        而右键快捷方式的「起始位置」是 `desktop\\`，于是压缩包被丢进
        `desktop\\PhoneHub_sendto\\` —— 直接污染工程目录（用户 23:57 那次右键
        就留下了一个 `桌面玻璃_xxx.zip`）。

    这里自己按顺序挑：TEMP → TMP → 用户目录下的 PhoneHub\\temp；
    都不可用就落到 `~/PhoneHub/temp`（**永远绝对路径、永远可写**），
    绝不回退到 CWD。
    """
    cand = (os.environ.get("TEMP") or os.environ.get("TMP") or "").strip()
    if not cand or not os.path.isabs(cand):
        # 环境变量缺失/相对路径 → 用用户目录，别用 CWD
        cand = os.path.join(os.path.expanduser("~"), "PhoneHub", "temp")
    root = os.path.join(cand, _ZIP_SUBDIR)
    try:
        os.makedirs(root, exist_ok=True)
    except OSError:
        # 连它都建不了（极罕见）→ 退到用户目录根下
        root = os.path.join(os.path.expanduser("~"), "PhoneHub", "temp", _ZIP_SUBDIR)
        os.makedirs(root, exist_ok=True)
    return root


def _cleanup_old_zips(root):
    """清掉过期的旧压缩包，避免临时目录无限膨胀。失败一律忽略。"""
    now = time.time()
    try:
        names = os.listdir(root)
    except OSError:
        return
    for name in names:
        path = os.path.join(root, name)
        try:
            if os.path.isfile(path) and now - os.path.getmtime(path) > _ZIP_MAX_AGE_SEC:
                os.remove(path)
        except OSError:
            pass


def _zip_dir(src_dir, progress=True):
    """把一个目录压成 zip，放进临时目录，返回 zip 的绝对路径。

    · 存放位置：`%TEMP%\\PhoneHub_sendto\\<目录名>_<时间戳>.zip`（不污染原目录）
    · 压缩过程会弹进度窗（进度条 + 暂停/继续 + 取消）——
      实现在 sendto_zip_ui.py，**懒加载**：只有真的要压缩时才 import tkinter
    · 用户取消 → 返回 None
    @param progress False 时无界面（自动化测试用）
    """
    root = _zip_root()
    _cleanup_old_zips(root)
    from sendto_zip_ui import compress_folder      # noqa: PLC0415  懒加载，见模块说明
    return compress_folder(src_dir, root, progress=progress)


def _post_json(url, payload, token):
    """POST 一个 JSON，返回解析后的字典。异常交给调用方处理。"""
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        url,
        data=body,
        method="POST",
        headers={
            "Content-Type": "application/json",
            "Authorization": "Bearer " + str(token),
        },
    )
    with urllib.request.urlopen(req, timeout=TIMEOUT_SEC) as resp:
        raw = resp.read().decode("utf-8", "replace")
    return json.loads(raw) if raw.strip() else {}


def _collect(argv):
    """把命令行参数分成 (普通文件, 文件夹)。返回 (files, dirs)。"""
    files, dirs = [], []
    for raw in argv:
        p = os.path.abspath(raw)
        if os.path.isdir(p):
            dirs.append(p)
        elif os.path.isfile(p):
            files.append(p)
    return files, dirs


def main(argv):
    files, dirs = _collect(argv[1:])
    _log("===== 启动 argv=%r" % (argv[1:],))
    _log("收集到 files=%r dirs=%r" % (files, dirs))

    if not files and not dirs:
        _message_box("没有找到可发送的文件。", flags=_MB_ICONWARNING)
        return 2

    # 文件夹：先问要不要压缩，压好当成普通文件一起发
    declined = False
    if dirs:
        n = len(dirs)
        msg = ("选中的内容里有 %d 个文件夹。\n\n"
               "是否先压缩成 zip 再发送？\n\n"
               "· 压缩包会保存到手机存储（不自动打开）\n"
               "· 临时文件放在系统临时目录，不动原文件夹\n"
               "· 选「否」则跳过文件夹，只发送普通文件" % n)
        if _ask_yes_no(msg):
            _log("用户选择：压缩")
            for d in dirs:
                try:
                    z = _zip_dir(d)
                except (OSError, shutil.Error) as e:
                    _log("压缩失败 %s: %s: %s" % (d, type(e).__name__, e))
                    _message_box("压缩失败：\n%s\n\n%s" % (d, e), flags=_MB_ICONWARNING)
                    continue
                if z is None:
                    # 用户在进度窗点了「取消」（或关掉了窗口）→ 整次发送就此打住。
                    # 明确点了取消就别再弹窗问东问西。
                    _log("用户取消压缩: %s" % d)
                    return 0
                _log("压缩成功: %s -> %s (%d 字节)" % (d, z, os.path.getsize(z)))
                files.append(z)
        else:
            _log("用户选择：不压缩（文件夹被跳过）")
            declined = True

    # 文件夹被跳过、又没有普通文件 → 用户已经明确说了"不要"，静默收工
    if not files:
        if declined:
            return 0
        _message_box("没有找到可发送的文件。", flags=_MB_ICONWARNING)
        return 2

    cfg = _load_settings()
    try:
        port = int(cfg.get("port") or DEFAULT_PORT)
    except (TypeError, ValueError):
        port = DEFAULT_PORT
    token = cfg.get("secret_token") or DEFAULT_SECRET_TOKEN

    url = "http://127.0.0.1:%d/api/local_send_file" % port
    _log("POST %s paths=%r token=%s" % (url, files, "有" if token else "无"))
    try:
        # open_after=False：一律存进手机存储，不自动打开
        res = _post_json(url, {"paths": files, "open_after": False}, token)
        _log("HTTP 200 响应: %r" % (res,))
    except urllib.error.HTTPError as e:
        if e.code in (401, 403):
            _message_box("发送失败：连接令牌不匹配。\n\n"
                         "请打开 PhoneHub「设置 → 连接设置」重新保存一次，再试。",
                         flags=_MB_ICONWARNING)
        elif e.code == 409:
            detail = ""
            try:
                detail = (json.loads(e.read().decode("utf-8", "replace")) or {}).get("error", "")
            except (OSError, ValueError):
                detail = ""
            _message_box("手机还没有连上，文件没法发送。\n\n"
                         "请先在 PhoneHub 里连接手机，然后重新发送。%s"
                         % (("\n\n" + detail) if detail else ""),
                         flags=_MB_ICONWARNING)
        elif e.code == 404:
            _message_box("主程序版本较旧（没有右键发送接口）。\n\n"
                         "请重启 PhoneHub 后重试。", flags=_MB_ICONWARNING)
        else:
            _message_box("发送失败：主程序返回 HTTP %d。" % e.code, flags=_MB_ICONWARNING)
        return 3
    except urllib.error.URLError:
        # ⚠️ 主程序没在运行 —— 按用户要求**静默退出**，不弹窗打扰。
        #    （跳转到这里也会是"端口不对/被防火墙拦"，同样不打扰用户。）
        return 4
    except ValueError:
        _message_box("发送失败：主程序返回了无法解析的内容。", flags=_MB_ICONWARNING)
        return 5

    if not res.get("ok"):
        _message_box("发送失败：%s" % (res.get("error") or "未知原因"), flags=_MB_ICONWARNING)
        return 6

    # ⚠️ 成功**必须给反馈**（2026-10-20 用户反馈"点了没反应"）：
    #    主窗口藏在托盘里，它的 InfoBar 看不见；手机端 auto_accept 也不弹确认。
    #    所以这里自己弹一个短提示（约 2.8 秒自动消失）。
    started = int(res.get("started") or 0)
    queued = int(res.get("queued") or 0)
    n = started + queued
    msg = "PhoneHub · 已开始发送 %d 个文件到手机" % n
    if queued:
        msg += "（%d 个排队中）" % queued
    if len(files) == 1:
        msg = "PhoneHub · 已开始发送「%s」到手机" % os.path.basename(files[0])
    _toast(msg)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
