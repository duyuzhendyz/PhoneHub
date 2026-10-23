# -*- coding: utf-8 -*-
"""PhoneHub 桌面端 —— 外置工具统一路径解析（随工程走，不依赖系统 PATH）

【为什么要有这个文件】
以前 adb / ffmpeg 都是靠系统 PATH 找到的：
    subprocess.run(['adb', 'devices'])          # 系统里装没装 adb、装的是哪一版，全看运气
    FFMPEG = "ffmpeg"                          # 同理
用户换一台电脑就得自己装 adb 和 ffmpeg、还得配好环境变量，否则投屏录制静默失败。

现在这两个程序都**复制进工程**了：
    desktop/adb/adb.exe            （+ AdbWinApi.dll / AdbWinUsbApi.dll 两个配套 DLL）
    desktop/ffmpeg/bin/ffmpeg.exe  （+ 一套 av*.dll / sw*.dll）

本模块只做一件事：给出它们的**绝对路径**，让所有调用点都从这里取。
调用方永远不要再写裸 `'adb'` / `'ffmpeg'`。

【查找顺序】工程内 → 工程内兜底位置 → 系统 PATH（最后兜底，不破坏老环境）
这样「把这台电脑上的工程拷到另一台电脑」也能直接跑，不需要在那里装任何东西。

【注意】返回的路径一定是**绝对路径**。相对路径会随调用方当前工作目录变化，
而 adb/ffmpeg 是子进程，工作目录不一定是 desktop/。
"""
import os
import shutil
import sys

# desktop/ 目录（本文件所在目录）
_HERE = os.path.dirname(os.path.abspath(__file__))
# 工程根目录（desktop 的上一级）
_ROOT = os.path.dirname(_HERE)


def _first_existing(candidates, name_on_path=None):
    """按顺序返回第一个存在的路径；都不存在时退回 `name_on_path`（走系统 PATH）。

    返回 None 表示"工程内没有、系统 PATH 也没有"——调用方据此决定怎么报错。
    """
    for c in candidates:
        if c and os.path.exists(c):
            return os.path.abspath(c)
    if name_on_path:
        found = shutil.which(name_on_path)
        if found:
            return os.path.abspath(found)
    return None


# ── ADB ────────────────────────────────────────────────────────────────
# 工程内主位置：desktop/adb/adb.exe（本次复制进来的）
# 兜底：老位置 android-sdk/platform-tools/adb.exe（工程本来就自带这个 SDK）
ADB = _first_existing([
    os.path.join(_HERE, "adb", "adb.exe"),
    os.path.join(_ROOT, "android-sdk", "platform-tools", "adb.exe"),
], name_on_path="adb")

# 同上，给「linux/mac 下跑源码」留个口子（本工程实际只发 Windows，但别硬编码 .exe）
if ADB is None:
    ADB = _first_existing([
        os.path.join(_HERE, "adb", "adb"),
        os.path.join(_ROOT, "android-sdk", "platform-tools", "adb"),
    ], name_on_path="adb")


# ── FFMPEG ─────────────────────────────────────────────────────────────
# 工程内主位置：desktop/ffmpeg/bin/ffmpeg.exe（本次复制进来的）
FFMPEG = _first_existing([
    os.path.join(_HERE, "ffmpeg", "bin", "ffmpeg.exe"),
    os.path.join(_ROOT, "ffmpeg", "bin", "ffmpeg.exe"),
], name_on_path="ffmpeg")

# ffprobe 与 ffmpeg 同目录（有些诊断要用）
FFPROBE = _first_existing([
    os.path.join(_HERE, "ffmpeg", "bin", "ffprobe.exe"),
    os.path.join(_ROOT, "ffmpeg", "bin", "ffprobe.exe"),
], name_on_path="ffprobe")


# ── SCRCPY ─────────────────────────────────────────────────────────────
# 工程内主位置：desktop/scrcpy/scrcpy.exe（2026-10-23 内嵌，连同 SDL2/avcodec/scrcpy-server）
# 兜底：老的外置目录（本机原来装在 Program Files），最后才走 PATH。
# ⚠️ scrcpy 必须整目录一起用：它要和同目录的 scrcpy-server（推给手机的 jar）、
#    SDL2.dll、av*.dll 在一起，单独拷 exe 是跑不起来的。
SCRCPY = _first_existing([
    os.path.join(_HERE, "scrcpy", "scrcpy.exe"),
    r"F:\Program Files\scrcpy-win64-v3.3.3\scrcpy.exe",
    r"F:\Program Files\scrcpy\scrcpy.exe",
], name_on_path="scrcpy")

# ── Python 解释器 ──────────────────────────────────────────────────────
# 优先用**工程内自带的**那份（desktop/python/python.exe）—— 这样"电脑上没装
# Python 也能跑"，不再依赖系统环境变量。
# 只有当工程内那份不存在时才退回 sys.executable（当前正在跑桌面端的解释器）。
_BUNDLED_PY = os.path.join(_HERE, "python", "python.exe")

PYTHON = _BUNDLED_PY if os.path.exists(_BUNDLED_PY) else os.path.abspath(sys.executable)


def pythonw():
    """不开控制台的解释器（python.exe → pythonw.exe）。不存在就退回 python.exe。"""
    exe = PYTHON
    if exe.lower().endswith("python.exe"):
        pw = exe[: -len("python.exe")] + "pythonw.exe"
        if os.path.exists(pw):
            return os.path.abspath(pw)
    return exe


def adb_argv(*args):
    """拼一条 adb 命令行。ADB 找不到时返回 None（调用方自行跳过）。

    用法：
        cmd = adb_argv("-s", dev, "shell", "ls")
        if cmd:
            subprocess.run(cmd, ...)
    """
    if not ADB:
        return None
    return [ADB] + [str(a) for a in args]


def ffmpeg_argv(*args):
    """拼一条 ffmpeg 命令行。FFMPEG 找不到时返回 None。"""
    if not FFMPEG:
        return None
    return [FFMPEG] + [str(a) for a in args]


def report():
    """自检用：把解析结果打印出来，方便确认到底用了工程内还是系统里的那份。"""
    return {
        "adb": ADB,
        "ffmpeg": FFMPEG,
        "ffprobe": FFPROBE,
        "python": PYTHON,
        "pythonw": pythonw(),
    }


if __name__ == "__main__":
    for k, v in report().items():
        print("%-9s %s" % (k, v or "(未找到)"))
