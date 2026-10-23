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

⚠️ 结果会**同时写一份到 `~/PhoneHub/now_playing_test.txt`** —— 屏幕上的输出关掉窗口就没了，
落盘之后直接看文件就行（也不用复制粘贴给谁）。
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
OUT_PATH = os.path.join(os.path.expanduser("~"), "PhoneHub", "now_playing_test.txt")

_LINES = []


def emit(s=""):
    """同时打到屏幕和落盘 —— 屏幕上的东西关掉窗口就没了。"""
    print(s)
    _LINES.append(s)


def flush_out():
    try:
        os.makedirs(os.path.dirname(OUT_PATH), exist_ok=True)
        with open(OUT_PATH, "w", encoding="utf-8") as f:
            f.write("\n".join(_LINES) + "\n")
        print("\n（已落盘：%s）" % OUT_PATH)
    except Exception as e:
        print("（落盘失败：%s）" % e)


def token():
    try:
        with open(os.path.join(HERE, "settings.json"), encoding="utf-8") as f:
            return (json.load(f) or {}).get("secret_token") or "541881452418845"
    except Exception:
        return "541881452418845"


HDR = {"Authorization": "Bearer " + token()}


def get_now_playing():
    """取电脑端持有的数据。

    ⚠️ 必须同时看 **HTTP 状态码**：本项目的 Flask 有 JSON 404 处理，
    接口不存在时也返回合法 JSON → 只 `.json()` 会把"接口还没有（需重启）"
    误报成"没有数据"，把排查方向带偏（第一版就是这样）。
    """
    r = requests.get(BASE + "/api/debug/now_playing", timeout=3, headers=HDR)
    if r.status_code == 404:
        return None, "接口不存在"
    if r.status_code != 200:
        return None, "HTTP %d" % r.status_code
    d = r.json() or {}
    if not d.get("ok"):
        return None, "返回内容异常: %r" % (d,)
    return d, None


def show(tag, d):
    np = (d or {}).get("now_playing") or {}
    if not np:
        emit("  %-14s （电脑端当前没有数据）" % tag)
        return False
    emit("  %-14s 曲名=%r" % (tag, np.get("title", "")))
    emit("  %-14s 歌手=%r  专辑=%r" % ("", np.get("artist", ""), np.get("album", "")))
    emit("  %-14s 播放中=%s  封面=%s" % ("", np.get("playing"), np.get("thumbnail") or "无"))
    return bool(np.get("title"))


def main():
    emit("=" * 70)
    emit("不用 adb 验证：电脑端能否拿到手机的「正在播放」")
    emit("=" * 70)

    # 0) 程序在跑吗
    try:
        r = requests.get(BASE + "/api/status", timeout=3, headers=HDR)
        emit("桌面程序：在运行（HTTP %d）" % r.status_code)
    except Exception as e:
        emit("❌ 桌面程序没在运行（%s）\n   先双击 F:\\PhoneHub\\restart_phonehub.bat" % e)
        return 2

    # 1) 现状
    emit("\n[1] 电脑端当前持有的数据")
    try:
        d1, err = get_now_playing()
    except Exception as e:
        emit("  ❌ 请求失败: %s" % e)
        return 3
    if err:
        emit("  ❌ %s —— **桌面程序还没重启，新调试接口未生效**" % err)
        emit("     先重启：taskkill 掉旧的 main.py，再 python desktop\\main.py")
        return 3
    had = show("现在", d1)

    # 2) 主动拉一次
    emit("\n[2] 让手机立刻重报一次（忽略去重）")
    try:
        r = requests.post(BASE + "/api/debug/request_now_playing", timeout=3, headers=HDR)
        emit("  已下发 get_now_playing（HTTP %d）" % r.status_code)
    except Exception as e:
        emit("  ❌ 下发失败: %s" % e)

    # 3) 等一下再看
    emit("\n[3] 等 2.5 秒后重新读取")
    time.sleep(2.5)
    try:
        d2, err = get_now_playing()
    except Exception as e:
        emit("  ❌ 取不到: %s" % e)
        return 4
    if err:
        emit("  ❌ %s" % err)
        return 4
    now = show("现在", d2)

    emit("\n" + "=" * 70)
    if now:
        has_cover = bool(((d2 or {}).get("now_playing") or {}).get("thumbnail"))
        if has_cover:
            emit("✅ 电脑端拿到了手机的正在播放（含封面）")
            emit("   → 面板还不显示的话，就是面板渲染/接线的问题，往桌面端查")
        else:
            # 封面只在**换曲目**时由手机发一次（省流量）；同一首歌反复重报不会带封面。
            # 所以"没封面"不一定是故障 —— 让它切一首歌再看。
            emit("⚠️ 拿到了曲目，但**没有封面**。注意：封面只在换曲目时发一次，")
            emit("   同一首歌重报不会带 —— 在手机上切一首歌再看。若仍没有，")
            emit("   看手机 PHlog.txt 里对应那条 `[MEDIA] 上报正在播放` 的 `封面=` 是 true 还是 false。")
    elif had:
        emit("⚠️ 之前有数据，重拉之后反而空了（可能是手机那边刚清空）")
    else:
        emit("❌ 电脑端拿不到手机的正在播放。可能原因（按概率）：")
        emit("   1. 手机没在播放音乐 → 先让手机放首歌")
        emit("   2. 手机端 PhoneHub 的通知使用权被重装 APK 清掉了 →")
        emit("      手机上重新打开「通知使用权」（设置→通知→通知权限→PhoneHub）")
        emit("   3. 手机端采集没起来 → 看手机 PHlog.txt 里有没有 [MEDIA] 开头的记录")
    emit("=" * 70)
    return 0 if now else 1


if __name__ == "__main__":
    try:
        _rc = main()
    finally:
        flush_out()
    sys.exit(_rc)
