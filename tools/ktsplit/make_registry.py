# -*- coding: utf-8 -*-
"""把 handlePcMessage 里 41 个 action 分支从巨型 when 改成注册表。

语义等价性：
  · when 在函数末尾，分支里的 `return` 只表示「本条消息处理完」；
    搬进独立函数后 return 语义完全一致。
  · 分支体逐字搬运；data/source 由参数传入（原来就是局部变量）；
    this 仍是 ConnectionManager（同包扩展函数）。
  · 分支之间的分节注释保留为下一个 handler 的抬头注释。

边界判定用**花括号配平**，不靠缩进猜 —— 分支体里出现同缩进的注释是常态。
"""
import io, re, sys
from ktsplit import strip_mask

PATH = 'F:/PhoneHub/app/src/main/java/com/phonehub/cm_dispatch.kt'
OUT = 'F:/PhoneHub/app/src/main/java/com/phonehub/cm_actions.kt'
HDR = re.compile(r'^\s{12}((?:"[A-Za-z0-9_]+"\s*,\s*)*"[A-Za-z0-9_]+")\s*->\s*(.*)$')


def build(apply=False):
    text = io.open(PATH, encoding='utf-8').read()
    lines = text.split('\n')
    mask = strip_mask(text).split('\n')

    fs = next(i for i, l in enumerate(mask) if 'fun ConnectionManager.handlePcMessage' in l)
    ws = next(i for i in range(fs, len(mask)) if re.match(r'^\s{8}when \(action\) \{', mask[i]))
    we = next(i for i in range(ws + 1, len(mask)) if re.match(r'^\s{8}\}\s*$', mask[i]))

    # 分支头位置
    heads = [i for i in range(ws + 1, we) if HDR.match(lines[i])]
    branches = []
    pending = []                      # 待归属给下一个分支的抬头注释
    for idx, h in enumerate(heads):
        m = HDR.match(lines[h])
        labels = re.findall(r'"([A-Za-z0-9_]+)"', m.group(1))
        rest = m.group(2).strip()
        nxt = heads[idx + 1] if idx + 1 < len(heads) else we
        if rest.startswith('{'):
            bal = 1
            k = h + 1
            body = []
            while k < nxt:
                bal += mask[k].count('{') - mask[k].count('}')
                if bal == 0:
                    break
                body.append(lines[k])
                k += 1
            # k 处是分支收尾 `}`；k+1..nxt-1 是下一个分支的抬头注释
            tail = [l for l in lines[k + 1:nxt] if l.strip()]
        else:
            body = ['    ' + rest] if rest else []
            tail = []
        branches.append({'labels': labels, 'body': body,
                         'lead': [l for l in pending if l.strip()], 'line': h + 1})
        pending = tail
    if pending:
        # 最后一个分支之后的注释（when 收尾前）丢弃前先挂到最后一个 handler
        branches[-1]['body'].extend(pending)

    total = sum(len(b['labels']) for b in branches)
    print('when %d..%d，分支 %d 个 / action 标签 %d 个' % (ws + 1, we + 1, len(branches), total))

    # 生成
    pkg, imps = '', []
    for ln in lines:
        s = ln.strip()
        if s.startswith('package '):
            pkg = s
        elif s.startswith('import '):
            imps.append(s)
        elif pkg and imps and s and not s.startswith('import '):
            break
    header = (pkg + '\n\n' + '\n'.join(imps) + '\n\n' + '''/**
 * 电脑端 action → 处理函数（由 cm_dispatch.kt 的 handlePcMessage 分支**原样**搬出）。
 * ==================================================================
 * 每个 action 一个独立函数，靠底部 PC_ACTIONS 表分发。
 * 以后新增一条电脑端指令：加一个函数 + 在表里加一行，
 * 不用再往一个 500 行的 when 中间插分支（那是拆分 connectionmanager.kt
 * 时最容易冲突的地方）。
 *
 * 函数体没有改写逻辑；data / source 就是原来 when 外层那两个局部变量。
 */

''')
    out, reg, used = [], [], set()
    for b in branches:
        base = 'pcAct_' + b['labels'][0]
        name, k = base, 2
        while name in used:
            name = '%s_%d' % (base, k)
            k += 1
        used.add(name)
        body = [ln[12:] if ln.startswith(' ' * 12) else ln for ln in b['body']]
        # 原分支里的 `return@handlePcMessage`（在嵌套 lambda 里非局部返回）要指向新函数
        body = [ln.replace('return@handlePcMessage', 'return@' + name) for ln in body]
        for lead in b['lead']:
            out.append(lead[12:] if lead.startswith(' ' * 12) else lead)
        out.append('internal fun ConnectionManager.%s(msg: JsonObject, data: JsonObject, source: String) {'
                   % name)
        out.extend(body)
        out.append('}')
        out.append('')
        for lb in b['labels']:
            reg.append('    "%s" to { msg, data, source -> pcAct_%s(msg, data, source) },' % (lb, name.replace('pcAct_', '')))

    registry = ('/** action → 处理函数。前三个参数是局部变量的原样转发，接收者固定是 ConnectionManager。 */\n'
                'private val PC_ACTIONS: Map<String, ConnectionManager.(JsonObject, JsonObject, String) -> Unit> = mapOf(\n'
                + '\n'.join(reg) + '\n)\n\n'
                'internal fun ConnectionManager.dispatchPcAction(msg: JsonObject) {\n'
                '    val data = msg["data"]?.jsonObject ?: return\n'
                '    val action = data["action"]?.jsonPrimitive?.contentOrNull ?: return\n'
                '    val source = msg["source"]?.jsonPrimitive?.contentOrNull ?: ""\n'
                '    PC_ACTIONS[action]?.invoke(this, msg, data, source)\n'
                '}\n')

    new_file = header + registry + '\n' + '\n'.join(out)
    new_fn = ['    internal fun ConnectionManager.handlePcMessage(msg: JsonObject) {',
              '        // 分发已改到 cm_actions.kt 的 PC_ACTIONS 表，这里只做转发。',
              '        dispatchPcAction(msg)',
              '    }']
    new_lines = lines[:fs] + new_fn + lines[we + 2:]
    print('cm_actions.kt %d 行 / cm_dispatch.kt %d → %d 行'
          % (new_file.count('\n'), len(lines), len(new_lines)))
    if apply:
        io.open(OUT, 'w', encoding='utf-8', newline='\n').write(new_file)
        io.open(PATH, 'w', encoding='utf-8', newline='\n').write('\n'.join(new_lines))


if __name__ == '__main__':
    build('--apply' in sys.argv)
