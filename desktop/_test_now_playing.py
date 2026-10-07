# -*- coding: utf-8 -*-
"""不用 adb，验证「手机正在播放的信息 + 封面」能不能被电脑端拿到。

原理：直接问**运行中的桌面程序**（58627）——
  1. 看它当前持有的 now_playing（手机有没有上报、电脑有没有解析到）
  2. 主动让手机立刻重报一次（忽略去重）
  3. 再看一次，对比是否更新

这样把链路切成三段，一眼看出卡在哪：
    手机没上报  → 第 1、3 步都拿不到
    上报了没收  → 第 3 步仍拿不到（但手机日志里会有"上报正在播放"）
    收到了没显示 → 第 3 步拿到了，那就是面板渲染的问题

用法（**必须用项目解释器**，且桌面程序要在运行）：
    "F:/Program Files/python38/python.exe" desktop/_test_now_playing.py
"""
import json
import os
import sys
import time

try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:
    pass

try:
    import requests
except Exception:
    print("缺少 requests")
    sys.exit(1)

HERE = os.path.dirname(os.path.abspath(__file__))
BASE = "http://127.0.0.1:58627"


def token():
    try:
        with open(os.path.join(HERE, "settings.json"), encoding="utf-8") as f:
            return (json.load(f) or {}).get("secret_token") or "541881452418845"
    except Exception:
        return "541881452418845"


HDR = {"Authorization": "Bearer " + token()}


def show(tag, d):
    np = (d or {}).get("now_playing") or {}
    if not np:
        print("  %-14s （电脑端当前没有数据）" % tag)
        return False
    print("  %-14s 曲名=%r" % (tag, np.get("title", "")))
    print("  %-14s 歌手=%r  专辑=%r" % ("", np.get("artist", ""), np.get("album", "")))
    print("  %-14s 播放中=%s  封面=%s" % ("", np.get("playing"), np.get("thumbnail") or "无"))
    return bool(np.get("title"))


def main():
    print("=" * 70)
    print("不用 adb 验证：电脑端能否拿到手机的「正在播放」")
    print("=" * 70)

    # 0) 程序在跑吗
    try:
        r = requests.get(BASE + "/api/status", timeout=3, headers=HDR)
        print("桌面程序：在运行（HTTP %d）" % r.status_code)
    except Exception as e:
        print("❌ 桌面程序没在运行（%s）\n   先双击 F:\\PhoneHub\\restart_phonehub.bat" % e)
        return 2

    # 1) 现状
    print("\n[1] 电脑端当前持有的数据")
    try:
        d1 = requests.get(BASE + "/api/debug/now_playing", timeout=3, headers=HDR).json()
    except Exception as e:
        print("  ❌ 取不到（%s）—— 说明这个调试接口还没生效，**需要重启桌面程序**" % e)
        return 3
    had = show("现在", d1)

    # 2) 主动拉一次
    print("\n[2] 让手机立刻重报一次（忽略去重）")
    try:
        requests.post(BASE + "/api/debug/request_now_playing", timeout=3, headers=HDR)
        print("  已下发 get_now_playing")
    except Exception as e:
        print("  ❌ 下发失败: %s" % e)

    # 3) 等一下再看
    print("\n[3] 等 2.5 秒后重新读取")
    time.sleep(2.5)
    try:
        d2 = requests.get(BASE + "/api/debug/now_playing", timeout=3, headers=HDR).json()
    except Exception as e:
        print("  ❌ 取不到: %s" % e)
        return 4
    now = show("现在", d2)

    print("\n" + "=" * 70)
    if now:
        print("✅ 电脑端**拿到了**手机的正在播放（含封面）")
        print("   → 如果控制面板还是不显示，那就是面板渲染/接线的问题，往桌面端查")
    elif had:
        print("⚠️ 之前有数据，重拉之后反而空了（可能是手机那边刚清空）")
    else:
        print("❌ 电脑端拿不到手机的正在播放。可能原因（按概率）：")
        print("   1. 手机没在播放音乐 → 先让手机放首歌")
        print("   2. 手机端 PhoneHub 的通知使用权被重装 APK 清掉了 →")
        print("      手机上重新打开「通知使用权」（设置→通知→通知使用权→PhoneHub）")
        print("   3. 手机端采集没起来 → 看手机 PHlog.txt 里有没有 [MEDIA] 开头的记录")
    print("=" * 70)
    return 0 if now else 1


if __name__ == "__main__":
    sys.exit(main())
