# -*- coding: utf-8 -*-
"""把 VirtualDisplay 里的脚本转成 Windows 能正确读的编码（可重复运行）：
   .ps1 -> UTF-8 with BOM（PS 5.1 认 BOM，否则按 ANSI 读会乱码）
   .bat -> GBK/cp936（cmd 用系统代码页读批处理；同时去掉 chcp 65001）
"""
import os

ROOT = r"F:\PhoneHub\cs_apps\VirtualDisplay"
report = []


def read_any(p):
    d = open(p, "rb").read()
    for enc in ("utf-8-sig", "utf-8", "gbk"):
        try:
            return d.decode(enc), enc
        except UnicodeDecodeError:
            continue
    return d.decode("gbk", "replace"), "gbk?"


for dirpath, dirnames, filenames in os.walk(ROOT):
    for fn in filenames:
        p = os.path.join(dirpath, fn)
        ext = fn.lower().rsplit(".", 1)[-1] if "." in fn else ""
        if ext == "ps1":
            src, enc = read_any(p)
            with open(p, "w", encoding="utf-8-sig", newline="\r\n") as f:
                f.write(src)
            report.append("PS1 <- %-5s -> UTF8-BOM  %s" % (enc, os.path.relpath(p, ROOT)))
        elif ext == "bat":
            src, enc = read_any(p)
            lines = [l for l in src.splitlines()
                     if not l.strip().lower().startswith("chcp ")]
            with open(p, "w", encoding="gbk", newline="\r\n") as f:
                f.write("\n".join(lines) + "\n")
            report.append("BAT <- %-5s -> GBK       %s" % (enc, os.path.relpath(p, ROOT)))

print("\n".join(report))
