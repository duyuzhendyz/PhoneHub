# -*- coding: utf-8 -*-
"""本地曲库封面自检（2026-10-07）。

验证 `media_library` 能按「曲名+歌手」找到文件、读出内嵌封面，
并且比手机（PowerAMP）上报的那张大得多 —— 这正是替换的意义。

不需要手机、不需要网络，只读本地曲库。
跑：cd F:/PhoneHub/desktop && "F:/Program Files/python38/python.exe" _smoke_media_library.py
"""
import base64
import io
import os
import sys
import time

try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:
    pass

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

fails = []


def check(cond, msg):
    print(('  PASS  ' if cond else '  FAIL  ') + msg)
    if not cond:
        fails.append(msg)


import media_library as ml            # noqa: E402

print('=== 1) 曲库存在且可索引 ===')
print('  曲库目录: %s' % ml.DEFAULT_LIB_DIR)
check(os.path.isdir(ml.DEFAULT_LIB_DIR), '曲库目录存在')
if not os.path.isdir(ml.DEFAULT_LIB_DIR):
    print('\n曲库不存在，后面没法测。')
    sys.exit(1)

t0 = time.time()
n = ml.build_index()
dt = time.time() - t0
check(n > 0, '索引非空：%d 条' % n)
check(dt < 30, '建索引耗时 %.1f 秒（应在后台线程做，别放启动路径）' % dt)

print('\n=== 2) PowerAMP 那首（曾报2744 字节≈60px）现在能拿到大图 ===')
# 这首正是用户实测"依然模糊"的那首
CASES = [
    ('Cry For Me', '文玖言'),
    ('China-E', '徐梦圆'),
    ('Lighting (Phonk Drum)', 'MIRBRO、SEVENOP、XloveSF'),
]
from PIL import Image              # noqa: E402

for title, artist in CASES:
    path = ml._lookup(title, artist)
    check(path is not None, '找到文件: %s / %s -> %s' % (
        title, artist, os.path.basename(path) if path else '未找到'))
    if not path:
        continue
    raw = ml._read_embedded(path)
    if not raw:
        check(False, '%s: 文件里读不到内嵌封面' % title)
        continue
    im = Image.open(io.BytesIO(raw))
    b64 = ml.cover_base64(title, artist)
    out = Image.open(io.BytesIO(base64.b64decode(b64)))
    check(out.width >= 400, '%s: 输出 %dx%d（手机给的是 ~60px，>=400 才算真提升）'
          % (title, out.width, out.height))

print('\n=== 3) 同一首歌的封面比手机上报的大得多 ===')
# 模拟：手机给一张 60px 的图，看最终输出是不是换成了曲库的大图
fake_phone = base64.b64encode(b'\xff\xd8' + b'\x00' * 2400).decode()   # 约 60px
for title, artist in CASES[:1]:
    ml.clear_cache()
    ml.build_index()
    got = ml.cover_base64(title, artist, '', fake_phone)
    check(got != fake_phone, '%s: 已用曲库封面替换手机那张' % title)
    im = Image.open(io.BytesIO(base64.b64decode(got)))
    check(im.width > 100, '%s: 替换后 %dx%d' % (title, im.width, im.height))

print('\n=== 4) 查不到时回退到手机上报（不能弄丢原有功能）===')
ml.clear_cache()
ml.build_index()
fb = ml.cover_base64('绝对不存在的歌xyz', '不存在的歌手abc', '', fake_phone)
check(fb == fake_phone, '库里没有 -> 原样返回 fallback')

print('\n=== 5) 归一化匹配：全角/大小写/多空格差异 ===')
ml.clear_cache()
ml.build_index()
variants = [
    ('cry for me', '文玖言'),        # 大小写不同
    ('  Cry For Me  ', ' 文玖言 '),  # 前后空格
    ('Ｃｒｙ　Ｆｏｒ　Ｍｅ', '文玖言'),   # 全角
]
for t, a in variants:
    p = ml._lookup(t, a)
    check(p is not None, '「%s / %s」也能匹配到文件' % (t, a))

print('\n=== 6) 缓存生效（第二次不再读盘）===')
ml.clear_cache()
ml.build_index()
t0 = time.time()
ml.cover_base64('China-E', '徐梦圆')
first = time.time() - t0
t0 = time.time()
ml.cover_base64('China-E', '徐梦圆')
second = time.time() - t0
check(second < first or second < 0.01,
      '第二次 %.4fs（第一次 %.4fs，缓存命中应更快）' % (second, first))

print('\n=== 7) connection_manager 已接上曲库 ===')
src = open('connection_manager.py', encoding='utf-8').read()
check('from media_library import cover_base64' in src, 'now_playing 走曲库取封面')
check('_warm_music_index' in src, '启动时后台预热索引')
check("threading.Thread(target=self._warm_music_index" in src,
      '预热放在后台线程（别拖慢启动）')

print('\n=== 8) FLAC 封面在 .pictures 而不是 tags（踩过的坑）===')
from mutagen.flac import FLAC        # noqa: E402
fl = os.path.join(ml.DEFAULT_LIB_DIR, 'Cry For Me - 文玖言.flac')
if os.path.exists(fl):
    f = FLAC(fl)
    check(len(f.pictures) > 0, 'FLAC.pictures 有 %d 张图' % len(f.pictures))
    # 反证：用通用 File().tags 查是拿不到的 —— 这就是之前误判"没封面"的原因
    from mutagen import File as MFile
    tag_pics = [v for v in (MFile(fl).tags or {}).values() if getattr(v, 'data', None)]
    check(len(tag_pics) == 0, '通用 File().tags 里确实查不到（证实坑的存在）')

print('\n' + '=' * 60)
if fails:
    print('FAILED %d 项：' % len(fails))
    for f in fails:
        print('  - ' + f)
    sys.exit(1)
print('ALL PASS')