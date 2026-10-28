# -*- coding: utf-8 -*-
"""写 / 读连投屏档位 prefs（测试用）。

用法：
  python set_tier.py eco           # 省流量档：eco=true, level=0
  python set_tier.py native        # 原生档  ：eco=false, level=4
  python set_tier.py level 2       # 指定 level（eco 关）
  python set_tier.py show          # 只打印当前值

为什么不用 sed：`run-as ... sed -i` 在应用私有目录里静默失败（实测改不动），
所以改成**整份重写** XML（同时验证写回内容）。
"""
import os
import subprocess
import sys

ADB = r"F:\PhoneHub\desktop\adb\adb.exe"
DEV = "192.168.3.60:5555"
REL = "shared_prefs/mirror_prefs.xml"

TEMPLATE = """<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="mirror_eco_tier" value="{eco}" />
    <int name="quality_level" value="{level}" />
    <int name="mirror_mode" value="2" />
    <boolean name="use_h264" value="true" />
    <int name="audio_level" value="0" />
    <boolean name="capture_video" value="true" />
</map>
"""


def sh(*args, **kw):
    return subprocess.run([ADB, "-s", DEV, "shell"] + list(args), capture_output=True,
                          timeout=kw.get("timeout", 25),
                          env={**os.environ, "MSYS_NO_PATHCONV": "1"})


def show():
    r = sh("run-as", "com.phonehub", "cat", REL)
    txt = (r.stdout or b"").decode("utf-8", "replace")
    for line in txt.splitlines():
        s = line.strip()
        if "mirror_eco_tier" in s or "quality_level" in s or "capture_video" in s:
            print("   ", s)


def write(eco, level):
    xml = TEMPLATE.format(eco="true" if eco else "false", level=level)
    cmd = [ADB, "-s", DEV, "shell",
           "run-as com.phonehub sh -c 'cat > %s'" % REL]
    subprocess.run(cmd, input=xml.encode(), capture_output=True, timeout=20,
                   env={**os.environ, "MSYS_NO_PATHCONV": "1"})
    print(f"写入 eco={eco} level={level}")
    show()


if __name__ == "__main__":
    a = sys.argv[1] if len(sys.argv) > 1 else "show"
    if a == "eco":
        write(True, 0)
    elif a == "native":
        write(False, 4)
    elif a == "level":
        write(False, int(sys.argv[2]))
    else:
        show()
