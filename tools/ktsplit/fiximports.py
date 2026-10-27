# -*- coding: utf-8 -*-
"""给拆出来的扩展函数文件补上「外层类嵌套类型」的 import。

搬走的函数里会出现 ChannelType / PcStatus / ConnectionState 这类
原先是外层 object 的嵌套类型，跨文件后必须显式 import
（Kotlin: pkg.Outer.Nested 可 import）。
"""
import io, re, sys, os

def nested_types(orig_path, outer):
    txt = io.open(orig_path, encoding='utf-8').read()
    names = []
    for m in re.finditer(r'^    (?:private |internal |public )?(?:data |sealed |enum |abstract |open )*(?:class|interface|object)\s+([A-Za-z_]\w*)', txt, re.M):
        names.append(m.group(1))
    seen, out = set(), []
    for n in names:
        if n not in seen:
            seen.add(n)
            out.append(n)
    return out


def patch(folder, files, outer, nested):
    for f in files:
        p = os.path.join(folder, f)
        txt = io.open(p, encoding='utf-8').read()
        if 'import com.phonehub.%s.' % outer in txt:
            continue
        add = ''.join('import com.phonehub.%s.%s\n' % (outer, n) for n in nested)
        m = re.search(r'^package com\.phonehub\s*$', txt, re.M)
        if not m:
            print('!! 没有 package 行: ' + f)
            continue
        insert_at = m.end() + 1
        txt = txt[:insert_at] + '\n' + add + txt[insert_at:]
        io.open(p, 'w', encoding='utf-8', newline='\n').write(txt)
        print('patched %s  (+%d imports)' % (f, len(nested)))


if __name__ == '__main__':
    folder = 'F:/PhoneHub/app/src/main/java/com/phonehub'
    outer = sys.argv[1]
    orig = sys.argv[2]
    files = sys.argv[3:]
    nested = nested_types(orig, outer)
    print('嵌套类型 %d 个: %s' % (len(nested), ', '.join(nested)))
    patch(folder, files, outer, nested)
