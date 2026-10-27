# -*- coding: utf-8 -*-
"""Kotlin 源文件成员切分工具（只读分析，不改文件）。

用途：把一个巨型 object / class 的类体按「成员」切开，输出每个成员的
名字、种类、可见性、起止行，供人工/脚本挑选要搬走的块。

用法：
    python ktsplit.py <file.kt> [--json out.json]
    python ktsplit.py <file.kt> --list            # 只打印清单
    python ktsplit.py <file.kt> --dump <name>     # 打印某成员源码
"""
import sys, json, io, re

def strip_mask(text):
    """返回与 text 等长的掩码：代码位置保留原字符，注释/字符串内容替换成空格。
    换行符一律保留，保证行号一致。"""
    out = list(text)
    n = len(text)
    i = 0
    state = None  # None | 'line' | 'block' | 'str' | 'raw' | 'char'
    depth_block = 0
    while i < n:
        c = text[i]
        nxt = text[i + 1] if i + 1 < n else ''
        if state is None:
            if c == '/' and nxt == '/':
                state = 'line'; out[i] = ' '; out[i+1] = ' '; i += 2; continue
            if c == '/' and nxt == '*':
                state = 'block'; depth_block = 1
                out[i] = ' '; out[i+1] = ' '; i += 2; continue
            if c == '"' and text[i:i+3] == '"""':
                state = 'raw'; out[i] = out[i+1] = out[i+2] = ' '
                i += 3; continue
            if c == '"':
                state = 'str'; out[i] = ' '; i += 1; continue
            if c == "'":
                state = 'char'; out[i] = ' '; i += 1; continue
            i += 1; continue
        if state == 'line':
            if c == '\n':
                state = None
            else:
                out[i] = ' '
            i += 1; continue
        if state == 'block':
            if c == '/' and nxt == '*':
                depth_block += 1; out[i] = out[i+1] = ' '; i += 2; continue
            if c == '*' and nxt == '/':
                depth_block -= 1; out[i] = out[i+1] = ' '; i += 2
                if depth_block == 0:
                    state = None
                continue
            if c != '\n':
                out[i] = ' '
            i += 1; continue
        if state == 'raw':
            if text[i:i+3] == '"""':
                out[i] = out[i+1] = out[i+2] = ' '
                i += 3; state = None; continue
            if c != '\n':
                out[i] = ' '
            i += 1; continue
        if state in ('str', 'char'):
            if c == '\\':
                out[i] = ' '; 
                if i + 1 < n and text[i+1] != '\n':
                    out[i+1] = ' '
                i += 2; continue
            if (state == 'str' and c == '"') or (state == 'char' and c == "'"):
                out[i] = ' '; i += 1; state = None; continue
            if c != '\n':
                out[i] = ' '
            i += 1; continue
    return ''.join(out)


DECL_RE = re.compile(
    r'^(?P<indent>[ \t]*)(?P<mods>(?:(?:public|private|internal|protected|open|final|abstract|sealed|data|inner|enum|annotation|override|suspend|inline|operator|infix|external|tailrec|lateinit|const|vararg|noinline|crossinline|expect|actual)\s+)*)'
    r'(?P<kind>class|interface|object|fun|val|var|constructor|init|companion|typealias)\b'
)


def parse(path):
    text = io.open(path, encoding='utf-8').read()
    mask = strip_mask(text)
    lines = text.split('\n')
    mlines = mask.split('\n')
    depth = 0
    depth_per_line = []
    for ln in mlines:
        depth_per_line.append(depth)
        depth += ln.count('{') - ln.count('}')
    # 找类体起点：第一条 depth==0 且含 class/object/interface 的行，其后的第一个 '{'
    body_start_line = None
    for idx, ln in enumerate(mlines):
        if depth_per_line[idx] == 0 and re.search(r'\b(class|object|interface)\b', ln) and '{' in ln:
            body_start_line = idx
            break
    if body_start_line is None:
        raise SystemExit('找不到类体起点')
    members = []
    i = body_start_line
    n = len(lines)
    # 类体结束行（depth 由 1 回到 0 的那一行）
    body_end = n - 1
    for idx in range(body_start_line + 1, n):
        if depth_per_line[idx] == 1 and mlines[idx].strip().startswith('}'):
            body_end = idx
            break
    while i < n:
        # 只看 depth==1 的行（类体直接成员层）
        if depth_per_line[i] == 1:
            m = DECL_RE.match(mlines[i])
            if m:
                start = i
                # 往上吞注解 / KDoc / 行注释
                j = start - 1
                while j >= 0 and depth_per_line[j] == 1:
                    s = lines[j].strip()
                    if s.startswith('@') or s.startswith('*') or s.startswith('/*') or s.startswith('//') or s.endswith('*/'):
                        start = j; j -= 1; continue
                    break
                name = None
                body_line = mlines[i]
                nm = re.search(r'\b(fun|val|var|class|object|interface)\s+(?:<[^>]*>\s*)?(?:[\w.]+\.)?([A-Za-z_]\w*|`[^`]+`)', body_line)
                if nm:
                    name = nm.group(2).strip('`')
                # 成员结束 = 下一个成员的 start - 1（注释已归到下一个成员，边界最可靠）
                rec = {'name': name, 'kind': m.group('kind'), 'mods': m.group('mods').strip(),
                       'start': start + 1, 'kind_line': i + 1}
                members.append(rec)
                i += 1
                continue
        i += 1
    # 回填 end
    for idx, rec in enumerate(members):
        if idx + 1 < len(members):
            end = members[idx + 1]['start'] - 1
        else:
            end = body_end
        while end > rec['start'] and lines[end - 1].strip() == '':
            end -= 1
        rec['end'] = end
        rec['lines'] = end - rec['start'] + 1
    return {'file': path, 'total_lines': len(lines), 'body_start': body_start_line + 1,
            'members': members, 'lines': lines, 'mask': mlines}


if __name__ == '__main__':
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument('file')
    ap.add_argument('--json')
    ap.add_argument('--list', action='store_true')
    ap.add_argument('--dump')
    ap.add_argument('--top', type=int, default=0)
    a = ap.parse_args()
    r = parse(a.file)
    ms = r['members']
    if a.dump:
        for m in ms:
            if m['name'] == a.dump:
                print('\n'.join(r['lines'][m['start']-1:m['end']]))
                break
        else:
            print('未找到成员', a.dump, file=sys.stderr)
        raise SystemExit(0)
    if a.json:
        with io.open(a.json, 'w', encoding='utf-8') as f:
            json.dump({'file': r['file'], 'total_lines': r['total_lines'],
                       'body_start': r['body_start'], 'members': ms}, f, ensure_ascii=False, indent=1)
    big = sorted(ms, key=lambda m: -m['lines'])
    if a.top:
        big = big[:a.top]
    covered = sum(m['lines'] for m in ms)
    print('文件 %s  总行 %d  类体起 %d  成员数 %d  成员覆盖 %d 行 (%.1f%%)'
          % (r['file'], r['total_lines'], r['body_start'], len(ms), covered,
             100.0 * covered / r['total_lines']))
    for m in big:
        print('%6d-%-6d %5d  %-10s %-28s %s' % (m['start'], m['end'], m['lines'],
              m['kind'], (m['name'] or '?')[:28], m['mods'][:40]))
