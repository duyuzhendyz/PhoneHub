# -*- coding: utf-8 -*-
"""依赖扫描：列出桌面端运行时真正加载了哪些第三方包。

【用途】重建 desktop/python/（工程内置 Python 运行时）时，用它决定
"该把 site-packages 里的哪些包复制进去"。全量 site-packages 有 4.6 GB
（torch / PySide6 / frida / mediapipe 等本工程用不到），实际需要的只有 ~600 MB。

【原理】把 desktop/ 下所有功能模块 import 一遍，再遍历 sys.modules，
按模块文件的路径反查它属于 site-packages 的哪个顶层包。

【用法】
    desktop\\python\\python.exe desktop\\_scan_deps.py

注意：**只在函数内部 lazy import 的包扫不到**（例如 winsdk 只在取媒体信息时导入、
waitress 只在起服务时导入）。历史上就这么漏过 winsdk / waitress / mss / PyQtWebEngine，
所以重建后除了跑本脚本，还要照 desktop/requirements.txt 逐个补检一遍：

    desktop\\python\\python.exe -c "import waitress, mss, winsdk, PyQt5.QtWebEngineWidgets"

详见 desktop/python_requirements.txt。
"""
import collections
import os
import sys

DESKTOP = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, DESKTOP)
os.chdir(DESKTOP)

MODULES = [
    "toolpaths", "connection_manager", "mirror_server", "media_library",
    "media_cover", "screengrab", "wasapi_loopback", "web_pcscreen", "styles",
    "main_window", "control_panel", "live_window", "ui.compat", "ui.palette",
    "ui.window_shell", "pages.dashboard", "pages.file_transfer",
    "pages.clipboard_sync", "pages.text_share", "pages.screen_mirror",
    "pages.camera", "pages.notifications", "pages.location_map",
    "pages.file_manager", "pages.apk_install", "pages.app_manager",
    "pages.push_web", "pages.settings", "pages.remote_control",
    "pages.receive_popup", "livemap.livemap_server",
]

ok, failed = [], []
for m in MODULES:
    try:
        __import__(m)
        ok.append(m)
    except Exception as e:
        failed.append((m, "%s: %s" % (type(e).__name__, e)))

site_roots = [p for p in sys.path if p.endswith("site-packages")]


def top_pkg(path):
    for root in site_roots:
        try:
            rel = os.path.relpath(path, root)
        except ValueError:
            continue
        if rel.startswith(".."):
            continue
        first = rel.replace("\\", "/").split("/")[0]
        for suffix in (".py", ".pyd", ".so"):
            if first.endswith(suffix):
                return first[: -len(suffix)]
        return first
    return None


used = collections.defaultdict(set)
for name, mod in list(sys.modules.items()):
    f = getattr(mod, "__file__", None)
    if not f:
        continue
    pkg = top_pkg(os.path.abspath(f))
    if pkg:
        used[pkg].add(name)

print("=" * 70)
print("成功 import: %d / %d" % (len(ok), len(MODULES)))
if failed:
    print("-- 失败（不影响结论，多是缺显示环境/可选依赖）--")
    for m, e in failed:
        print("   %-32s %s" % (m, e[:90]))

print()
print("=" * 70)
print("运行时实际用到的 site-packages 顶层包：")
rows = []
for pkg, mods in sorted(used.items()):
    size = 0
    for root in site_roots:
        cand = os.path.join(root, pkg)
        if os.path.isdir(cand):
            for dp, _dn, fn in os.walk(cand):
                for x in fn:
                    try:
                        size += os.path.getsize(os.path.join(dp, x))
                    except OSError:
                        pass
            break
        for suf in (".py", ".pyd", ".so"):
            f = os.path.join(root, pkg + suf)
            if os.path.exists(f):
                size += os.path.getsize(f)
                break
    rows.append((size, pkg, len(mods)))
rows.sort(reverse=True)
total = 0
for size, pkg, n in rows:
    total += size
    print("  %-28s %8.1f MB  (%d modules)" % (pkg, size / 1048576.0, n))
print()
print("合计: %.1f MB" % (total / 1048576.0))
print()
print("!! 别忘了手动补检只在函数内 lazy import 的包（本脚本扫不到）：")
print("   waitress / mss / winsdk / PyQt5.QtWebEngineWidgets")
