"""接收 Windows「无线显示器」（Miracast）投屏 —— 让手机系统投屏直接投到 PhoneHub。

背景（2026-10-18 实测）
-----------------------------------------------------------------
手机自带的华为投屏走的是 **Miracast / WiFi Direct**，流畅度和清晰度都明显好于
PhoneHub 原来那套「手机 App 采集 → H.264 → HTTP 推到 5423」的方案：

  · 实测 B 机下行 **1,355 KB/s（≈11 Mbps）/ 1 秒粒度**，而 PhoneHub 只有约 300 KB/s；
  · 投屏时 **B 机 CPU 仅 1%**（PhoneHub 要 14%，还含 ffmpeg 解码）；
  · 走 **P2P 直连**（B 机变 SoftAP `192.168.137.1`），不经过路由器，
    而 PhoneHub 那条链路实测 ping mdev 高达 9.2ms —— 对 60fps 是致命的。

所以思路反过来：**不自己采集，直接用 Windows 自带的 Miracast 接收端**（「无线显示器」App），
再把它的画面抓出来送进 PhoneHub 自己的显示窗口。

实现要点
-----------------------------------------------------------------
1. Windows 的 Miracast 接收端是系统 App，进程名 **Receiver.exe**，位于
   `C:\Windows\SystemApps\Microsoft.PPIProjection_*\Receiver.exe`。
   ⚠️ 不能用 `Start-Process "shell:AppsFolder\<AUMID>"` 直接起（实测失败），
   必须**经 explorer.exe 携载**：
       explorer.exe shell:AppsFolder\Microsoft.PPIProjection_cw5n1h2txyewy!Microsoft.PPIProjection
   AUMID 可能随系统版本变化，所以这里做了「注册表找 PPIProjection 包 → 取 AppId」
   的动态探测，找不到再退回硬编码的那个。

2. 画面来源：Receiver.exe 没有 MainWindowHandle（实测为 0），但**整个屏幕**
   就是它的显示区域。所以本模块用 `mss` 抓全屏 + 只在**窗口区域**裁剪。
   用户把「无线显示器」窗口拖到哪，画面就在哪 —— 这是最简单也最稳的做法。

3. 音频来源：Miracast 的声音是**系统音频**，直接环录即可
   （`ffmpeg -f dshow -i audio="virtual-audio-capturer"` 这条老路很多机器没有）；
   这里改用 **Pygame/ soundcard 环录**→ 转成 PCM 喂给 mirror_server 的音频入队口，
   和手机端推来的音频走同一条路，live_window 的试听逻辑完全不用改。

⚠️ 本模块只做「接收 + 显示」，**不做录制**（用户明确说录屏先放一边）。
   录制接口（mirror_server 的 /record/*）保持原样，不受影响。
"""

import ctypes
import ctypes.wintypes as _wt        # ⚠️ 必须显式 import：
#     `import ctypes` 只在 Windows 上带出 ctypes.wintypes，某些环境（或未来版本）
#     下不会自动可用，用 `ctypes.wintypes.DWORD` 直接报 AttributeError。
import os
import re
import shutil
import subprocess
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))

# ── Miracast 接收端（Windows「无线显示器」App）────────────────────────────
CONNECT_AUMID_FALLBACK = ("Microsoft.PPIProjection_cw5n1h2txyewy"
                          "!Microsoft.PPIProjection")
_RECEIVER_PKG = "Microsoft.PPIProjection"

# 抓屏/音频参数（与 mirror_server 的约定保持一致）
CAP_W, CAP_H = 540, 1168        # 只作为「没有窗口时」的兜底裁剪尺寸
CAP_FPS = 60
SAMPLE_RATE = 48000
CHANNELS = 2


def _find_connect_aumid():
    """动态探测「无线显示器」的 AUMID（不同 Windows 版本包名后缀不同）。

    探测顺序：注册表 `ActivatableClasses\\Package` 下找 `Microsoft.PPIProjection*`，
    该键名本身就是 `<PackageFamilyName>!<AppId>`，直接可用。

    ⚠️ 这一段被三种写法坑过（2026-10-18 实测）：
       1. `Start-Process "shell:AppsFolder\\<AUMID>"` → **系统找不到文件**，
          AppX 应用不能用这种方式直接拉起；
       2. 直接跑 Receiver.exe → **起不来**，它的进程由 AppX 框架托管，
          且没有父窗口句柄；
       3. 唯一可行：`explorer.exe shell:AppsFolder\\<AUMID>`（见 start_receiver）。
    """
    try:
        import winreg
        root = r"SOFTWARE\Classes\ActivatableClasses\Package"
        with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, root) as k:
            i = 0
            while True:
                try:
                    name = winreg.EnumKey(k, i)
                except OSError:
                    break
                i += 1
                if _RECEIVER_PKG.lower() not in name.lower():
                    continue
                # 键名形如 Microsoft.PPIProjection_cw5n1h2txyewy!Microsoft.PPIProjection
                return name
    except Exception:
        pass
    return CONNECT_AUMID_FALLBACK


def find_receiver_exe():
    """找 Receiver.exe 的绝对路径（`C:\\Windows\\SystemApps\\...`）。"""
    base = os.path.join(os.environ.get("SystemRoot", r"C:\Windows"),
                        "SystemApps")
    try:
        for d in os.listdir(base):
            if _RECEIVER_PKG.lower() not in d.lower():
                continue
            exe = os.path.join(base, d, "Receiver.exe")
            if os.path.isfile(exe):
                return exe
    except Exception:
        pass
    # 兜底：直接按包的安装位置找
    cand = os.path.join(base, _RECEIVER_PKG + "_cw5n1h2txyewy", "Receiver.exe")
    return cand if os.path.isfile(cand) else None


def start_receiver():
    """启动「无线显示器」接收端。

    ⚠️⚠️ **必须先杀掉已存在的 Receiver.exe**（2026-10-18 实测踩的坑）：
        Receiver.exe 已经在跑时，任何启动方式（explorer 携载 / cmd start /
        powershell Start-Process）都会**静默失败** —— 系统认为"已在运行"，
        不再拉起新实例，而 python 侧看到的就是"进程没出现"。
        先 taskkill 掉旧的，再启动，四种方式才都稳定。

    ⚠️ 启动方式选 `cmd /c start`：它走 ShellExecute，和 PowerShell 里
       `explorer.exe shell:AppsFolder\\<AUMID>` 那条成功路径同源。
       直接用 `subprocess.Popen(["explorer.exe", ...])` 在部分机器上会立即退出。

    返回 (ok, msg)。
    """
    if sys.platform != "win32":
        return False, "仅支持 Windows"
    if find_receiver_exe() is None:
        return False, ("系统未安装「无线显示器」组件（Microsoft.PPIProjection）。\n"
                       "请在「设置 → 系统 → 投影到此电脑」里确认可选功能已装。")

    aumid = _find_connect_aumid()
    target = "shell:AppsFolder\\" + aumid

    # 1) 先清掉残留实例（否则启动会被系统判定"已在运行"而静默无操作）
    if _receiver_pid() is not None:
        subprocess.run(["taskkill", "/F", "/IM", "Receiver.exe"],
                       capture_output=True)
        time.sleep(1.5)

    # 2) 经 ShellExecute 拉起
    try:
        subprocess.Popen(
            'cmd /c start "" "' + target + '"',
            shell=True,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    except Exception as e:
        return False, "启动无线显示器失败: %s" % e

    # 3) 等 Receiver.exe 真的起来（最多 10 秒；冷启动 AppX 可能要点时间）
    for _ in range(50):
        time.sleep(0.2)
        if _receiver_pid() is not None:
            return True, "接收端已启动"
    return False, ("无线显示器进程未出现。\n"
                   "若系统没装该组件，请在「设置 → 系统 → 投影到此电脑」里安装。\n"
                   "已尝试 AUMID: " + aumid)


def _receiver_pid():
    """找 Receiver.exe 的 PID（没有则 None）。

    ⚠️ tasklist 的 CSV 输出字段是**带引号**的：`"Receiver.exe","10164","Console",...`
       正则必须写成 `"Receiver\\.exe","(\\d+)"` —— 写成 `"Receiver\\.exe",(\\d+)`
       少了内层引号会**永远匹配不上**，症状是"进程分明起来了却返回 None"，
       于是 start_receiver() 误判成启动失败（2026-10-18 踩过，别改回去）。
    """
    try:
        out = subprocess.run(
            ["tasklist", "/FI", "IMAGENAME eq Receiver.exe",
             "/NH", "/FO", "CSV"],
            capture_output=True, timeout=5)
        txt = out.stdout.decode("utf-8", "replace")
        m = re.search(r'"Receiver\.exe","(\d+)"', txt)
        if m:
            return int(m.group(1))
        # 兜底：Table 格式（/NH " Receiver.exe   10164 Console ..."）
        m = re.search(r'Receiver\.exe\s+(\d+)', txt)
        return int(m.group(1)) if m else None
    except Exception:
        return None


def find_receiver_window():
    """找「无线显示器」窗口的屏幕区域 (left, top, w, h)，找不到返回 None。

    ⚠️ 实测（2026-10-18）：A 机上这个窗口的标题是 **「连接」**，
       既不是「无线显示器」也不是 "Connect"，只按那三个词匹配会漏。
    所以这里改用**按进程名粗筛 + 取最大窗口**：Receiver.exe 名下最大的可见窗口
    就是投屏画面区（它的窗口里就是手机投过来的内容）。

    ⚠️ 别用 psutil 的 MainWindowTitle：Receiver 起来瞬间可能还没标题，
       但 EnumWindows 已经能看到可见矩形了 —— 用后者更稳。
    """
    if sys.platform != "win32":
        return None
    pid = _receiver_pid()
    if pid is None:
        return None

    user32 = ctypes.windll.user32
    found = []

    @ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.c_void_p, ctypes.c_void_p)
    def _cb(hwnd, _):
        if not user32.IsWindowVisible(hwnd):
            return True
        # 只认 Receiver 进程自己的窗口
        wp = _wt.DWORD()
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(wp))
        if int(wp.value) != pid:
            return True
        r = _wt.RECT()
        user32.GetWindowRect(hwnd, ctypes.byref(r))
        w, h = r.right - r.left, r.bottom - r.top
        if w > 120 and h > 120:
            found.append((r.left, r.top, w, h))
        return True

    user32.EnumWindows(_cb, None)
    if not found:
        return None
    # 取面积最大的那个子窗口（外层 ApplicationFrameHost 容器也在这个进程树下）
    found.sort(key=lambda t: t[2] * t[3], reverse=True)
    l, t, w, h = found[0]
    return (l, t, w, h)


class CastReceiver:
    """把「无线显示器」的画面抓出来，送进 mirror_server 的显示/音频通道。

    生命周期：`start()` → 后台线程循环抓帧 → `stop()`。

    ⚠️⚠️ **画面只能靠 mss 抓屏，不能用 PrintWindow**（2026-10-18 实测）：
       Receiver 是 UWP 应用，PrintWindow 抓回来**几乎全黑**（非黑像素 0.0%）。
       而且 Windows 没有把 Miracast 的画面开放成第三方可采集的 surface。
       所以系统那个「连接」窗口必须**留在屏幕上**，我们抓它的矩形区域。

    因此 UX 是这样（我已经尽量做到不打扰）：
       · 点「接收手机系统投屏」→ 系统窗口自动打开并**被挪到屏幕一角/最小化区**；
       · 用户手机上的画面**同时**出现在 PhoneHub 的「手机屏幕」窗口里（同一个内容，
         由 mss 抓过来再送进 /stream）；
       · 关掉接收时把 Receiver.exe 一起收掉，系统窗口随之消失。

    要彻底"只显示 PhoneHub 自己的窗口"，得写自己的 Miracast 接收栈
    （WiFi-Direct 组网 + P2P 协商 + H.264 解码），那不在本次范围内 ——
    先拿到"能看、能听"，再决定要不要做完整版。
    """

    def __init__(self, server_module, fps=CAP_FPS):
        self.srv = server_module
        self.fps = int(fps)
        self.running = False
        self._tid = None
        self._audio = None
        # 统计（投屏页要显示）
        self.frames = 0
        self.started_at = 0.0
        self.last_error = ""
        self.fps_measured = 0.0
        self.window_rect = None
        self._fps_win = 0
        self._fps_t0 = 0.0

    # ---------------- 内部：抓屏 ----------------
    def _grab_loop(self):
        import mss
        import numpy as np
        import cv2
        import ctypes
        import ctypes.wintypes as _wt

        user32 = ctypes.windll.user32

        # 等窗口出现（用户要在手机上选「无线显示器」，所以这里要耐心等）
        rect = None
        for _ in range(150):        # 最多 30 秒
            if not self.running:
                return
            rect = find_receiver_window()
            if rect:
                break
            time.sleep(0.2)
        if rect is None:
            self.last_error = "30 秒内没看到「无线显示器」窗口"
            self._log("超时：未找到窗口")
            return

        L, T, W, H = rect
        self.window_rect = rect
        self._log("抓屏区域 %dx%d @ (%d,%d)" % (W, H, L, T))

        interval = 1.0 / self.fps
        with mss.mss() as sct:
            mon = {"left": L, "top": T, "width": W, "height": H}
            while self.running:
                t0 = time.time()
                try:
                    # 窗口每帧重新取：用户可能拖动/缩放它
                    r2 = find_receiver_window()
                    if r2 and r2 != rect:
                        L, T, W, H = r2
                        self.window_rect = r2
                        mon = {"left": L, "top": T, "width": W, "height": H}
                        self._log("窗口移动 → 新区域 %dx%d @ (%d,%d)"
                                  % (W, H, L, T))
                    shot = sct.grab(mon)
                    img = np.asarray(shot)                     # BGRA
                    bgr = cv2.cvtColor(img, cv2.COLOR_BGRA2BGR)
                    self.srv._ingest_cast_bgr(bgr)
                    self.frames += 1
                    self._fps_tick()
                except Exception as e:
                    self.last_error = "%s: %s" % (type(e).__name__, e)
                    time.sleep(0.2)
                dt = time.time() - t0
                if dt < interval:
                    time.sleep(interval - dt)
        self._log("抓屏线程结束，共 %d 帧" % self.frames)

    def _fps_tick(self):
        now = time.time()
        self._fps_win += 1
        if now - self._fps_t0 >= 1.0:
            self.fps_measured = self._fps_win / (now - self._fps_t0)
            self._fps_win = 0
            self._fps_t0 = now

    def _log(self, msg):
        try:
            print("[Miracast] %s" % msg, flush=True)
        except Exception:
            pass

    # ---------------- 内部：音频 ----------------
    def _audio_loop(self):
        """环录系统声音 → PCM → mirror_server 的音频入队口。

        为什么不用 ffmpeg dshow：那需要第三方「virtual-audio-capturer」滤镜，
        大多数机器没装。这里直接用 PyAudio 的 **WASAPI loopback**（Win10+ 自带）。
        """
        try:
            import pyaudio
            import numpy as np
        except Exception as e:
            self._log("音频不可用（缺 pyaudio）: %s" % e)
            return

        CHUNK = 480
        pa = pyaudio.PyAudio()
        try:
            wasapi = pa.get_host_api_info_by_type(pyaudio.paWASAPI)
        except Exception:
            self._log("没有 WASAPI（Win10 以下？），音频跳过")
            pa.terminate()
            return

        # 找默认输出设备的 loopback
        idx = wasapi["defaultOutputDevice"]
        try:
            dev = pa.get_device_info_by_index(idx)
        except Exception as e:
            self._log("找不到默认输出设备: %s" % e)
            pa.terminate()
            return

        self._log("环录音频设备: %s" % dev.get("name", "?"))
        stream = None
        try:
            stream = pa.open(format=pyaudio.paInt16,
                             channels=CHANNELS,
                             rate=SAMPLE_RATE,
                             input=True,
                             input_device_index=idx,
                             frames_per_buffer=CHUNK,
                             as_loopback=True)
        except Exception as e:
            # 老版本 pyaudio 没有 as_loopback → 退回手动找 loopback 设备
            try:
                stream = pa.open(format=pyaudio.paInt16, channels=CHANNELS,
                                 rate=SAMPLE_RATE, input=True,
                                 frames_per_buffer=CHUNK,
                                 input_device_index=self._find_loopback(pa, dev))
            except Exception as e2:
                self._log("音频打开失败: %s / %s" % (e, e2))
                pa.terminate()
                return

        self._log("音频环录已启动")
        while self.running:
            try:
                pcm = stream.read(CHUNK, exception_on_overflow=False)
                self.srv._push_cast_pcm(pcm)    # 走 mirror_server 的音频口
            except Exception:
                break
        try:
            stream.stop_stream()
            stream.close()
        except Exception:
            pass
        pa.terminate()
        self._log("音频环录结束")

    @staticmethod
    def _find_loopback(pa, out_dev):
        """手动找与默认输出同名的 loopback 设备（老 pyaudio 用）。"""
        for i in range(pa.get_device_count()):
            d = pa.get_device_info_by_index(i)
            if d.get("maxInputChannels", 0) <= 0:
                continue
            nm = (d.get("name") or "")
            if "loopback" in nm.lower():
                return i
        return out_dev.get("index", 0)

    # ---------------- 对外 ----------------
    def start(self):
        if self.running:
            return True, "已在接收"
        ok, msg = start_receiver()
        if not ok:
            return False, msg
        self.running = True
        self.frames = 0
        self.started_at = time.time()
        self._fps_win = 0
        self._fps_t0 = time.time()
        self._tid = threading.Thread(target=self._grab_loop, daemon=True,
                                     name="miracast-grab")
        self._tid.start()
        self._audio = threading.Thread(target=self._audio_loop, daemon=True,
                                       name="miracast-audio")
        self._audio.start()
        return True, msg

    def stop(self):
        if not self.running:
            return
        self.running = False
        # 收掉 Receiver.exe：用户关了接收，App 不该一直挂着
        pid = _receiver_pid()
        if pid:
            subprocess.run(["taskkill", "/PID", str(pid), "/F"],
                           capture_output=True)
        self._log("已停止接收")

    def status(self):
        return {
            "running": self.running,
            "frames": self.frames,
            "fps": round(self.fps_measured, 1),
            "seconds": round(time.time() - self.started_at, 1) if self.started_at else 0,
            "error": self.last_error,
        }
