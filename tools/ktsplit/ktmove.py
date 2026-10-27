# -*- coding: utf-8 -*-
"""把巨型 object/class 里的**函数**按分节注释搬到独立文件，改写成扩展函数。

核心约束（刻意的）：
  * 只搬 fun，**不搬 val/var/class** —— Kotlin 扩展属性不能有 backing field，
    状态必须留在原类里。
  * 搬走的函数改成 `internal fun Receiver.name(...)`，与原类同包 ⇒ 调用点
    零改动、零 import。
  * 原类成员 `private` → `internal`，否则扩展函数看不见它们。

用法：
  python ktmove.py --file X.kt --receiver ConnectionManager --plan plan.json
  python ktmove.py --file X.kt --receiver ConnectionManager --apply plan.json
  python ktmove.py --file X.kt --promote          # 仅做 private→internal
"""
import io, json, re, sys, os
from ktsplit import parse

SEC_RE = re.compile(r'^\s*//\s*[=\-#*]{3,}\s*(.+?)\s*[=\-#*]{0,}\s*$')

def depth_map(mask_lines):
    d = 0
    out = []
    for ln in mask_lines:
        out.append(d)
        d += ln.count('{') - ln.count('}')
    return out


def sections_of(lines, mask):
    """返回 [(line_no_1based, title)]，只认**类体直接成员层**的分节注释。
    函数体内部的 `// ---- xxx` 不算分节，否则会把成员切错桶。"""
    dm = depth_map(mask)
    out = []
    for i, s in enumerate(lines):
        t = s.strip()
        if not t.startswith('//'):
            continue
        if dm[i] != 1:
            continue
        m = SEC_RE.match(s)
        if m and m.group(1):
            out.append((i + 1, m.group(1).strip()))
    return out


def assign(members, secs):
    """按「最近的前一个分节」给成员归桶。"""
    buckets = {}
    for m in members:
        title = None
        for ln, t in secs:
            if ln <= m['start']:
                title = t
            else:
                break
        buckets.setdefault(title or '(文件头)', []).append(m)
    return buckets


def func_receiver_header(chunk, receiver):
    """给函数签名插入接收者。返回 (新文本, 是否成功)。

    三种情况：
      fun foo(...)            → fun Receiver.foo(...)
      fun <T> foo(...)        → fun <T> Receiver.foo(...)
      fun Bar.baz(...)        → 保持 fun Bar.baz(...)（本来就是成员扩展，改成顶层扩展）
    """
    lines = chunk.split('\n')
    for idx, ln in enumerate(lines):
        s = ln.strip()
        # 跳过 KDoc / 行注释 / 注释块 / 空行 / 注解行，找到真正的签名行
        if (not s or s.startswith('@') or s.startswith('//')
                or s.startswith('/*') or s.startswith('*') or s.startswith('*/')):
            continue
        m = re.match(r'^(?P<pre>[ \t]*(?:(?:public|private|internal|protected|suspend|inline|operator|infix|tailrec|external|override|open|final)\s+)*)fun\s+', ln)
        if not m:
            return chunk, False
        pre = m.group('pre')
        if 'override' in pre:
            return chunk, False
        head_end = m.end()
        rest = ln[head_end:]
        # 剥掉泛型参数 <T>
        gm = re.match(r'^(?P<gen><[^(]*?>)?\s*(?P<tail>.*)$', rest)
        gen = gm.group('gen') or ''
        tail = gm.group('tail')
        em = re.match(r'^(?P<recv>[\w.<>?, ]+?)\.(?P<name>[A-Za-z_]\w*)', tail)
        if em:
            new_head = ln[:head_end] + gen + (' ' if gen else '') + tail      # 成员扩展：不动接收者
        else:
            nm = re.match(r'^(?P<name>[A-Za-z_]\w*|`[^`]+`)', tail)
            if not nm:
                return chunk, False
            new_head = ln[:head_end] + gen + (' ' if gen else '') + receiver + '.' + tail
        new_head = re.sub(r'^([ \t]*)private\s+', r'\1internal ', new_head)
        lines[idx] = new_head
        return '\n'.join(lines), True
    return chunk, False


def plan(path, receiver):
    r = parse(path)
    lines, mask = r['lines'], r['mask']
    secs = sections_of(lines, mask)
    buckets = assign(r['members'], secs)
    return r, secs, buckets


def show(r, secs, buckets):
    print('== 文件 %s 总行 %d 成员 %d 分节 %d ==' % (os.path.basename(r['file']),
          r['total_lines'], len(r['members']), len(secs)))
    for (title, ms) in buckets.items():
        nfun = [m for m in ms if m['kind'] == 'fun']
        nprop = [m for m in ms if m['kind'] in ('val', 'var')]
        lines = sum(m['lines'] for m in ms)
        print('  [%s] 成员 %d（fun %d / prop %d） 行数 %d'
              % (title[:38], len(ms), len(nfun), len(nprop), lines))


def apply_plan(path, receiver, groups, header_lines=None, dry=False):
    """groups: {target_basename_without_ext: [section_title, ...]}"""
    r, secs, buckets = plan(path, receiver)
    lines = r['lines']
    header = '\n'.join(lines[:r['body_start'] - 1])   # package + imports（含类声明之前的注解）
    # 真正的文件头 = package + imports（到第一个 import 结束/第一个非 import 行为止）
    pkg = ''
    imports = []
    for ln in lines[:r['body_start'] - 1]:
        s = ln.strip()
        if s.startswith('package '):
            pkg = s
        elif s.startswith('import '):
            imports.append(s)
    head = pkg + '\n\n' + '\n'.join(imports) + '\n'

    sections_to_file = {}
    for fname, titles in groups.items():
        for t in titles:
            sections_to_file[t] = fname

    # 收集要搬的成员
    move = {}       # fname -> [member]
    unmapped = []
    for title, ms in buckets.items():
        fname = sections_to_file.get(title)
        for m in ms:
            if m['kind'] != 'fun':
                continue
            if fname is None:
                unmapped.append((title, m))
            else:
                move.setdefault(fname, []).append(m)

    report = []
    # 生成新文件
    for fname, ms in move.items():
        ms = sorted(ms, key=lambda m: m['start'])
        bodies = []
        ok = 0
        for m in ms:
            chunk = '\n'.join(lines[m['start'] - 1:m['end']])
            new, converted = func_receiver_header(chunk, receiver)
            if converted:
                ok += 1
            else:
                report.append('!! %s 无法改成扩展函数（保持原位）: %s' % (fname, m['name']))
                continue
            bodies.append(new)
        if not bodies:
            continue
        text = head + '\n' + ('\n\n'.join(bodies)) + '\n'
        outpath = os.path.join(os.path.dirname(path), fname + '.kt')
        report.append('=> 写 %s : %d 个函数 / %d 行' % (fname + '.kt', ok, text.count('\n') + 1))
        if not dry:
            io.open(outpath, 'w', encoding='utf-8', newline='\n').write(text)
        with io.open(os.path.join(r'F:\refactor_work', fname + '.members.txt'), 'w', encoding='utf-8') as f:
            for m in ms:
                f.write('%s\t%d\n' % (m['name'], m['lines']))

    # 从原文件删掉这些行
    kill = set()
    for ms in move.values():
        for m in ms:
            for i in range(m['start'], m['end'] + 1):
                kill.add(i)
    kept = [ln for i, ln in enumerate(lines, 1) if i not in kill]
    report.append('原文件 %d 行 → %d 行（删 %d 行）' % (len(lines), len(kept), len(kill)))
    if not dry:
        io.open(path, 'w', encoding='utf-8', newline='\n').write('\n'.join(kept))
    for line in report:
        print(line)
    if unmapped:
        print('未映射函数 %d 个（留在原文件）：' % len(unmapped))
        for t, m in unmapped[:30]:
            print('   [%s] %s (%d 行)' % (t[:30], m['name'], m['lines']))
    return len(unmapped)


def promote(path):
    """类体内 private → internal（含 companion），只为让扩展函数能访问。"""
    r = parse(path)
    lines = r['lines']
    n = 0
    ann = r'^([ \t]*(?:@\w+(?:\([^)]*\))?\s+)*)private\s+'
    for i, ln in enumerate(lines):
        if i + 1 >= r['body_start']:
            if re.match(ann, ln):
                lines[i] = re.sub(ann, r'\1internal ', ln)
                n += 1
    io.open(path, 'w', encoding='utf-8', newline='\n').write('\n'.join(lines))
    print('private→internal: %d 处' % n)


if __name__ == '__main__':
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument('--file', required=True)
    ap.add_argument('--receiver')
    ap.add_argument('--plan', action='store_true')
    ap.add_argument('--groups')
    ap.add_argument('--apply', action='store_true')
    ap.add_argument('--promote', action='store_true')
    ap.add_argument('--dump-secs', action='store_true')
    a = ap.parse_args()
    if a.promote:
        promote(a.file)
        raise SystemExit(0)
    r, secs, buckets = plan(a.file, a.receiver or 'X')
    if a.dump_secs:
        for ln, t in secs:
            print('%6d  %s' % (ln, t))
        raise SystemExit(0)
    if a.plan:
        show(r, secs, buckets)
        # 把分节名打到文件，便于写 groups
        with io.open('F:\\refactor_work\\secs.txt', 'w', encoding='utf-8') as f:
            for t in buckets:
                f.write(t + '\n')
        print('\n分节名已写 F:\\refactor_work\\secs.txt')
        raise SystemExit(0)
    if a.apply:
        groups = json.load(io.open(a.groups, encoding='utf-8'))
        apply_plan(a.file, a.receiver, groups)
