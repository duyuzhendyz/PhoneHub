# -*- coding: utf-8 -*-
"""
把一个文件夹打包成 .ptim（本质就是 ZIP 改后缀）。

用法：
    python pack_ptim.py <源文件夹> <输出.ptim>

例：
    python pack_ptim.py example_app example.ptim

要求：manifest.json 必须在**压缩包根目录**（本脚本按「源文件夹的相对路径」写条目，
所以 example_app/manifest.json 会变成包内的 manifest.json）。
"""
import os
import sys
import zipfile


def pack(src_dir, out_path):
    if not os.path.isdir(src_dir):
        raise SystemExit("源文件夹不存在：%s" % src_dir)
    if not os.path.isfile(os.path.join(src_dir, "manifest.json")):
        raise SystemExit("源文件夹根目录下没有 manifest.json：%s" % src_dir)

    count = 0
    with zipfile.ZipFile(out_path, "w", zipfile.ZIP_DEFLATED) as z:
        for root, _dirs, files in os.walk(src_dir):
            for name in sorted(files):
                full = os.path.join(root, name)
                arc = os.path.relpath(full, src_dir).replace("\\", "/")
                z.write(full, arc)
                count += 1

    print("已生成 %s（%d 个文件，%d 字节）" % (out_path, count, os.path.getsize(out_path)))
    with zipfile.ZipFile(out_path) as z:
        for info in z.infolist():
            print("  %-28s %8d B" % (info.filename, info.file_size))


if __name__ == "__main__":
    if len(sys.argv) != 3:
        raise SystemExit(__doc__)
    pack(sys.argv[1], sys.argv[2])
