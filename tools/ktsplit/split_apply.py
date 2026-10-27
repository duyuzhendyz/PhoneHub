# -*- coding: utf-8 -*-
"""按「分节 + 函数名」两组规则把巨型类的函数搬到独立文件。

groups 用 JSON 列表，每项：
  {"file": "cm_files", "sections": ["文件传输", ...], "funcs": ["sendFile", ...]}
规则优先级：先按 funcs 精确匹配（走完全部 groups），再按 sections 兜底。

只搬 fun；val/var/class 一律留在原文件（扩展属性无 backing field）。
"""
import io, json, os, re, sys
from ktsplit import parse
from ktmove import sections_of, assign, func_receiver_header

HEADER_KEEP = []


def build(path, receiver):
    r = parse(path)
    lines = r['lines']
    secs = sections_of(lines, r['mask'])
    buckets = assign(r['members'], secs)
    all_members = []
    for title, ms in buckets.items():
        for m in ms:
            m = dict(m)
            m['section'] = title
            all_members.append(m)
    return r, secs, all_members


def pick(all_members, groups):
    """给每个 fun 决定目标文件（None=留在原文件）。返回 {file:{member}}、unmapped、skipped"""
    by_name = {}
    for g in groups:
        for fn in g.get('funcs', []):
            by_name.setdefault(fn, g['file'])
    by_sec = {}
    for g in groups:
        for s in g.get('sections', []):
            by_sec[s] = g['file']
    move = {}
    stay = []
    for m in all_members:
        if m['kind'] != 'fun':
            continue
        tgt = by_name.get(m['name']) or by_sec.get(m['section'])
        if tgt:
            move.setdefault(tgt, []).append(m)
        else:
            stay.append(m)
    return move, stay


def header_of(r):
    lines = r['lines']
    pkg = ''
    imports = []
    for ln in lines[:r['body_start'] - 1]:
        s = ln.strip()
        if s.startswith('package '):
            pkg = s
        elif s.startswith('import '):
            imports.append(s)
    return pkg + '\n\n' + '\n'.join(imports) + '\n'


def run(path, receiver, groups, dry=False):
    r, secs, all_members = build(path, receiver)
    lines = r['lines']
    move, stay = pick(all_members, groups)
    pkg_head = header_of(r)
    total_new = 0
    written = []
    failed = []
    for fname, ms in move.items():
        ms = sorted(ms, key=lambda m: m['start'])
        parts = []
        for m in ms:
            chunk = '\n'.join(lines[m['start'] - 1:m['end']])
            new, ok = func_receiver_header(chunk, receiver)
            if not ok:
                failed.append((fname, m['name']))
                continue
            parts.append(new)
        if not parts:
            continue
        text = pkg_head + '\n' + '\n\n'.join(parts) + '\n'
        nlines = text.count('\n')
        total_new += nlines
        written.append((fname, len(parts), nlines))
        if not dry:
            io.open(os.path.join(os.path.dirname(path), fname + '.kt'), 'w',
                    encoding='utf-8', newline='\n').write(text)
    killed = set()
    for ms in move.values():
        for m in ms:
            for i in range(m['start'], m['end'] + 1):
                killed.add(i)
    kept = [ln for i, ln in enumerate(lines, 1) if i not in killed]
    print('原文件 %s: %d 行 → %d 行' % (os.path.basename(path), len(lines), len(kept)))
    for f, n, l in written:
        print('  + %-18s %3d 个函数 %5d 行' % (f + '.kt', n, l))
    print('留在原文件的 fun: %d 个 / %d 行' % (len(stay), sum(m['lines'] for m in stay)))
    if failed:
        print('!! 无法转换（仍留在原文件）: %s' % failed)
        # 把转换失败的成员从「待删除行」里剔掉（否则会重复定义）
        killed2 = set(killed)
        for fname, name in failed:
            for m in move.get(fname, []):
                if m['name'] == name:
                    for i in range(m['start'], m['end'] + 1):
                        killed2.discard(i)
        kept = [ln for i, ln in enumerate(lines, 1) if i not in killed2]
        print('去掉失败成员后原文件: %d 行' % len(kept))
    if not dry:
        io.open(path, 'w', encoding='utf-8', newline='\n').write('\n'.join(kept))
    print('剩余 fun 清单（前 40）：')
    for m in sorted(stay, key=lambda x: -x['lines'])[:40]:
        print('   %-40s %5d  [%s]' % (m['name'], m['lines'], m['section'][:24]))
    return kept


if __name__ == '__main__':
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument('--file', required=True)
    ap.add_argument('--receiver', required=True)
    ap.add_argument('--groups', required=True)
    ap.add_argument('--dry', action='store_true')
    a = ap.parse_args()
    groups = json.load(io.open(a.groups, encoding='utf-8'))
    run(a.file, a.receiver, groups, a.dry)
