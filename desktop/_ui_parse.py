# -*- coding: utf-8 -*-
"""解析 uiautomator dump 的 XML，列出可点击节点与文字（供 agent 自测定位控件）。

用法：
    python _ui_parse.py <xml路径> [过滤关键字]

输出每行：文字 | resource-id | tap(x,y)
"""
import io
import re
import sys


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 1
    path = sys.argv[1]
    kw = sys.argv[2] if len(sys.argv) > 2 else None
    try:
        xml = io.open(path, encoding="utf-8").read()
    except Exception as e:
        print("读不到 XML:", e)
        return 1

    for n in re.findall(r"<node[^>]*>", xml):
        b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n)
        if not b:
            continue
        x = (int(b.group(1)) + int(b.group(3))) // 2
        y = (int(b.group(2)) + int(b.group(4))) // 2
        t = re.search(r'text="([^"]*)"', n)
        rid = re.search(r'resource-id="([^"]*)"', n)
        cd = re.search(r'content-desc="([^"]*)"', n)
        txt = (t.group(1) if t else "") or (cd.group(1) if cd else "")
        name = rid.group(1).split("/")[-1] if rid else ""
        line = "%-32s | %-26s | tap(%d,%d)" % (txt[:32], name[:26], x, y)
        if not kw or kw in txt or kw in name:
            print(line)
    return 0


if __name__ == "__main__":
    sys.exit(main())
