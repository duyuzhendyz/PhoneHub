# -*- coding: utf-8 -*-
"""给扩展函数文件补「外层类 companion object 成员」的 import。

类（不是 object）的 companion 成员，在扩展函数里不能裸引用 —— 接收者是外层类，
companion 不是。必须 import com.phonehub.Outer.Companion.X。
"""
import io, re, os, sys


def companion_names(orig_text):
    """在源文件里定位 companion object 块，取出其中的成员名。"""
    lines = orig_text.split('\n')
    start = None
    for i, ln in enumerate(lines):
        if re.match(r'^\s*companion object\b', ln):
            start = i
            break
    if start is None:
        return []
    bal = 0
    started = False
    names = []
    for i in range(start, len(lines)):
        ln = lines[i]
        bal += ln.count('{') - ln.count('}')
        if '{' in ln:
            started = True
        m = re.match(r'^\s*(?:@\w+(?:\([^)]*\))?\s+)*(?:(?:public|private|internal|protected|const|lateinit|override|inline|suspend)\s+)*(?:val|var|fun)\s+(?:<[^>]*>\s*)?([A-Za-z_]\w*)', ln)
        if m:
            names.append(m.group(1))
        if started and bal == 0:
            break
    seen, out = set(), []
    for n in names:
        if n not in seen:
            seen.add(n)
            out.append(n)
    return out


def patch(folder, files, outer, names, extra_imports=()):
    for f in files:
        p = os.path.join(folder, f)
        txt = io.open(p, encoding='utf-8').read()
        used = [n for n in names if re.search(r'(?<![\w.@])%s\b' % re.escape(n), txt)]
        adds = ['import com.phonehub.%s.Companion.%s' % (outer, n) for n in used]
        adds += ['import %s' % e for e in extra_imports]
        if not adds:
            continue
        m = re.search(r'^package com\.phonehub\s*$', txt, re.M)
        txt = txt[:m.end() + 1] + '\n' + '\n'.join(adds) + '\n' + txt[m.end() + 1:]
        io.open(p, 'w', encoding='utf-8', newline='\n').write(txt)
        print('%-22s +%d companion imports: %s' % (f, len(used), ', '.join(used)))


if __name__ == '__main__':
    folder = 'F:/PhoneHub/app/src/main/java/com/phonehub'
    outer = sys.argv[1]
    orig = sys.argv[2]
    files = sys.argv[3:]
    names = companion_names(io.open(orig, encoding='utf-8').read())
    print('companion 成员 %d 个: %s' % (len(names), ', '.join(names[:14])))
    patch(folder, files, outer, names)
