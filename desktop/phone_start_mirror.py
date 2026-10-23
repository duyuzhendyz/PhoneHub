# -*- coding: utf-8 -*-
"""自动完成「手机端开投屏」全套动作（供 agent 自测用）。

做四件事：
  1. 唤醒屏幕 + 启动 PhoneHub 主界面
  2. 切到「局域网/端口」页并点「连接」（连 B 机 = 192.168.3.40）
  3. 进投屏页（App 通常记住上次页面；找不到就左右滑动找）
  4. 点「启动投屏」，并在系统授权弹窗点「允许」

用法：
    python phone_start_mirror.py
"""
import re
import subprocess
import sys
import time

ADB = r"F:\PhoneHub\desktop\adb\adb.exe"
DEV = "192.168.3.60:5555"
PKG = "com.phonehub"


def sh(*args, timeout=30):
    """跑一条 adb shell 命令，返回输出文本。"""
    cmd = [ADB, "-s", DEV, "shell"] + list(args)
    try:
        r = subprocess.run(cmd, capture_output=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        return ""
    return (r.stdout or b"").decode("utf-8", "replace")


def dump_ui(tag="u"):
    """dump 界面并拉回本地解析，返回 {text/resource-id: (x, y)} 映射。"""
    remote = "/sdcard/%s.xml" % tag
    sh("uiautomator", "dump", remote)
    local = r"F:\PhoneHub\.tmp\%s.xml" % tag
    subprocess.run([ADB, "-s", DEV, "pull", remote, local],
                   capture_output=True, timeout=30)
    try:
        with open(local, encoding="utf-8") as f:
            xml = f.read()
    except Exception:
        return {}
    out = {}
    for n in re.findall(r"<node[^>]*>", xml):
        b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n)
        if not b:
            continue
        x = (int(b.group(1)) + int(b.group(3))) // 2
        y = (int(b.group(2)) + int(b.group(4))) // 2
        t = re.search(r'text="([^"]*)"', n)
        rid = re.search(r'resource-id="([^"]*)"', n)
        if t and t.group(1):
            out[t.group(1)] = (x, y)
        if rid and rid.group(1):
            out[rid.group(1).split("/")[-1]] = (x, y)
    return out


def tap(x, y):
    sh("input", "tap", str(x), str(y))
    time.sleep(0.6)


def swipe(x1, y1, x2, y2, ms=120):
    sh("input", "swipe", str(x1), str(y1), str(x2), str(y2), str(ms))
    time.sleep(0.8)


def connect_adb():
    subprocess.run([ADB, "connect", DEV], capture_output=True, timeout=30)
    time.sleep(2)


def main():
    connect_adb()
    print("[1] 唤醒屏幕")
    sh("input", "keyevent", "KEYCODE_WAKEUP")
    time.sleep(1)

    print("[2] 启动 PhoneHub")
    sh("am", "start", "-n", "%s/.MainActivity" % PKG)
    time.sleep(5)

    # 先确保连接（找 connectBtn；在设置页时它不在，跳过即可）
    ui = dump_ui("a")
    if "connectBtn" in ui:
        print("[3] 点「连接」", ui["connectBtn"])
        tap(*ui["connectBtn"])
        time.sleep(5)

    print("[4] 找投屏页")
    # ⚠️ App 会**记住上次所在页**，所以不能假设从首页开始。
    #    策略：先一路向右滑回到首页（pageContainer 第 0 页，它没有 mirrorTitle），
    #    再向左滑找投屏页。每步都用 uiautomator 确认，不靠猜。
    reach = False
    for i in range(12):
        ui = dump_ui("b")
        if "mirBtnStart" in ui:
            print("    已在投屏页（第 %d 次检查）" % (i + 1))
            reach = True
            break
        # 向右滑 = 上一页/回到更前面的页
        swipe(150, 1170, 900, 1170, 90)
    if not reach:
        # 回到首页后，再向左滑找投屏页
        for i in range(12):
            ui = dump_ui("b")
            if "mirBtnStart" in ui:
                print("    向左滑第 %d 次后到达投屏页" % (i + 1))
                reach = True
                break
            swipe(900, 1170, 150, 1170, 90)
    if not reach:
        print("    !! 未找到投屏页")
        return 1

    # 若显示的是「停止投屏」说明已在投屏，直接返回
    if "停止投屏" in ui:
        print("[5] 已经在投屏中，无需再点")
        return 0

    print("[5] 点「启动投屏」", ui.get("mirBtnStart"))
    tap(*ui["mirBtnStart"])
    time.sleep(4)

    # 处理系统屏幕录制授权弹窗
    ui = dump_ui("c")
    if "允许" in ui:
        print("[6] 授权弹窗 → 点「允许」", ui["允许"])
        tap(*ui["允许"])
        time.sleep(5)
    else:
        print("[6] 未出现授权弹窗（可能已授权过）")

    # 确认结果
    sh("logcat", "-d", "-s", "PhH264")
    ui = dump_ui("d")
    st = ui.get("mirStatus")
    print("[7] 当前 mirStatus 位置:", st)
    txt = sh("grep", "-a", "投屏中", "/sdcard/Android/data/com.phonehub/files/log/PHlog.txt")
    print("[7] 投屏日志:", txt.strip()[-200:] if txt.strip() else "(无)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
