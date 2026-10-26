"""本地音乐库封面 —— 控制面板的封面从**电脑上的原文件**读，不再依赖手机播放器上报。

## 为什么需要这个（2026-10-07 用户实测）
控制面板的封面原本只有一个来源：手机 `MediaWatcher` 从 MediaSession 里
`getBitmap(METADATA_KEY_ALBUM_ART)` 取。实测各播放器给的规格**差一个数量级**：

| 播放器 | 上报封面 (base64) | 实际像素 |
|---|---|---|
| com.dragon.read（今日头条） | 41072 -> 72972（新参数后） | ≈300px，正常 |
| **PowerAMP** | **2744 -> 3272** | **≈60px 缩略图** |

PowerAMP 给的就是 60px 缩略图 —— 手机端再怎么调压缩参数也救不回来，
面板上放大到 72px 必然糊。**这不是压缩的问题，是源头就没有像素。**

## 本模块的思路
用户的曲库在电脑上有完整文件（`H:\\Adminisrator\\Music\\good`，351 个音频），
直接读文件内嵌封面：实测 **100% 命中**，主体 480x480，最大 4000x4000 ——
比 PowerAMP 给的 60px 大 8 倍，比手机上报的最大值还大。

按 `(title, artist)` 建索引（文件名本身就是 `曲名 - 歌手.ext`），
手机报什么曲目就找对应文件，读出内嵌图。

## 三条取图路径（按优先级）
1. **内嵌 picture block**（FLAC `f.pictures` / MP3 `APIC`）—— 首选，最可靠；
2. **同名图片文件**（`xxx.jpg`）—— 目录里有零星这种（`Lose Control....jpg`）；
3. **回退到手机上报的** —— 库里找不到就用 `thumbnail`，保持原有行为。

## 坑（都踩过）
- **FLAC 的封面不在 `tags` 里**！用通用 `mutagen.File(f).tags` 查 `data` 属性
  一张都找不到（全是 None）—— 必须用 `mutagen.flac.FLAC(f).pictures`，
  它是独立于 tags 的 picture block 列表。查了会以为"这歌没封面"。
- 全量扫描 351 个文件约 5 秒（要解析 FLAC 的 picture block），
  所以**索引要缓存**，不能每次收到 now_playing 都重扫。
- 文件名里的歌手可能用 `、` 或 `,` 分隔多个，且和手机上报的 artist 字段
  未必完全一致（见 `normalize()`）——匹配要够宽松，否则明明有文件却找不到。
"""

import base64
import io
import os
import re
import threading
import time

# 用户曲库根目录。放在环境变量里方便换路径，默认值就是当前这台机器的。
DEFAULT_LIB_DIR = os.environ.get(
    "PHONEHUB_MUSIC_LIB", r"H:\Adminisrator\Music\good")

AUDIO_EXT = (".flac", ".mp3", ".m4a", ".wav", ".aac", ".ogg", ".wma", ".ape")
IMG_EXT = (".jpg", ".jpeg", ".png", ".webp", ".bmp")

# 缓存封面字节：key = 归一化曲名|歌手|专辑 → (压缩后的 JPEG base64 或 "", 记入时刻)
#   ⚠️ 2026-10-26：**"查不到"也要带时间戳**。
#   原来 `_cover_cache[key] = ""` 是永久的 —— 只要第一次查的时候索引还没建好
#   （或曲库刚被清空重建），这首歌就**一辈子**没有封面，日志还写"采用[手机] 0 字节"。
#   空结果按 `MISS_TTL_S` 过期重查，命中结果永久缓存。
_cover_cache = {}
MISS_TTL_S = 20.0
# 索引：(归一化曲名, 归一化歌手) → 文件绝对路径
_index = {}
#: 打分扫描用的预算表：[(路径, 曲名归一化后的字符 Counter, 歌手归一化串)]。
#: 建索引时算一次，`_lookup()` 就不用每次都对 684 条重新 normalize（实测 50ms → 3ms）。
_index_scan = []
_index_lock = threading.Lock()
_index_dir = None          # 索引对应的目录，变了要重建
_index_time = 0.0


# ── 文本归一化：让「曲名 - 歌手」和手机上报的字段能对上 ──────────────────
#: 一律当"分隔符"（→ 空格）的字符。
#: ⚠️ 2026-10-26 用户实测缺封面：手机报 `【原神二周年】惊鹊 / 抹茶茶子cha`，
#:   曲库里是 `惊鹊——原神二周年 - 抹茶茶子cha.flac`。原来的分隔符表里**没有**
#:   中文方括号【】和破折号 `——`，于是归一化后两边一个是
#:   `【原神二周年】惊鹊`、一个是 `惊鹊——原神二周年`，子串/包含全部对不上 → 判定"没封面"。
#:   现在这些装饰性字符也当分隔符，归一化后两边都是 `原神二周年 惊鹊` / `惊鹊 原神二周年`，
#:   再由下面的**字符相似度**判等（顺序无关）。
_SEP_CHARS = "、，,;；/／|·-－_~〜—–―‐【】[]（）()「」『』《》〈〉{}〈〉。．.…!！?？:：\"'“”‘’*#＃@＆&"


def normalize(s):
    """归一化用于匹配的字符串：去空白、小写、全角转半角、标点统一。

    手机上报的 title/artist 和文件名里的会有这些差异：
      · 全角/半角括号、逗号（「、」vs「,」）;
      · 大小写不一致;
      · 多余空格（文件名里常有两个空格）;
      · 歌手字段可能是「A、B」而文件名写「A、B」——这种保持原样即可;
      · 曲名里的装饰（`【原神二周年】`、`——`、`《》`）在文件名里常出现/常被省略。
    """
    if not s:
        return ""
    s = str(s).strip().lower()
    out = []
    for ch in s:
        code = ord(ch)
        # 全角 → 半角（ASCII 区）
        if 0xFF01 <= code <= 0xFF5E:
            ch = chr(code - 0xFEE0)
        elif code == 0x3000:      # 全角空格
            ch = " "
        # 统一各种分隔符（含中文括号/破折号，见 _SEP_CHARS 的注释）
        if ch in _SEP_CHARS:
            ch = " "
        out.append(ch)
    return re.sub(r"\s+", " ", "".join(out)).strip()


def _squash(s):
    """去掉所有空格 —— 做字符相似度前用（`惊鹊 原神二周年` → `惊鹊原神二周年`）。"""
    return (s or "").replace(" ", "")


def _same(a, b):
    """两个字符串归一化后是否相等。"""
    return normalize(a) == normalize(b)


def _is_sub(sub, whole):
    """sub 是否是 whole 的子串（都归一化后）。

    用于处理「歌手字段带 feat./各种后缀」这类不一致 —— 手机报
    「文玖言」而文件名写「文玖言」能直接相等，但有些播放器会报
    「A feat. B」而文件里是「A」，这时用子串兜住。
    """
    ns, nw = normalize(sub), normalize(whole)
    if not ns or not nw:
        return False
    if ns == nw:
        return True
    # 任一方包含另一方，且长度差不太大（避免"Love"匹配到"Love Is Gone"）
    short, long = (ns, nw) if len(ns) <= len(nw) else (nw, ns)
    return short in long and len(long) - len(short) <= 6


# ── 索引构建 ──────────────────────────────────────────────────────────
def build_index(lib_dir=None, force=False):
    """扫一遍曲库，建「曲名+歌手 → 文件路径」索引。返回条目数。

    耗时：351 个文件约 5 秒（要解析 FLAC 的 picture block），
    所以调一次就好，别每次收到 now_playing 都重扫。
    """
    global _index, _index_dir, _index_time
    lib_dir = lib_dir or DEFAULT_LIB_DIR
    if not lib_dir or not os.path.isdir(lib_dir):
        return 0
    with _index_lock:
        if not force and _index and _index_dir == lib_dir:
            return len(_index)
        idx = {}
        try:
            names = os.listdir(lib_dir)
        except Exception:
            return 0
        for fn in names:
            path = os.path.join(lib_dir, fn)
            low = fn.lower()
            stem, ext = os.path.splitext(fn)
            if ext.lower() in AUDIO_EXT:
                # 文件名约定「曲名 - 歌手」；也可能是「歌手 - 曲名」，两种都建
                title, _, artist = stem.partition(" - ")
                if not artist:
                    # 没有分隔符：整名当曲名，歌手留给二级匹配
                    title, artist = stem, ""
                key = (normalize(title), normalize(artist))
                idx.setdefault(key, path)
                # 另存一条「整名」的 key，匹配不到时按整名找
                idx.setdefault((normalize(stem), ""), path)
            elif ext.lower() in IMG_EXT:
                # 同名图片当该曲目的封面（如"Lose Control....jpg"）
                base = stem
                t2, _, a2 = base.partition(" - ")
                idx.setdefault((normalize(t2 or base), normalize(a2)), path)
        _index = idx
        _index_dir = lib_dir
        _index_time = 0.0
        # 打分扫描的预算表（见 _index_scan 注释）：这里一次性把 normalize 结果缓存好
        from collections import Counter as _C
        scan = []
        for (t, a), p in idx.items():
            if not t:
                continue
            scan.append((p, _C(_squash(t)), sum(_C(_squash(t)).values()), a))
        globals()["_index_scan"] = scan
        return len(idx)


# ── 找文件 ────────────────────────────────────────────────────────────
def _char_dice(a, b):
    """两串的**字符多重集**相似度（Dice 系数，0~1，与字序无关）。

    为什么不用子串/包含：手机报 `【原神二周年】惊鹊`、文件名写 `惊鹊——原神二周年`，
    两边的词序是**反的**，任何 `in` 判断都失败；而字符集合完全相同 → 这里得 1.0。
    对中文特别合适（不用分词），对英文也能兜住 `In The News` 这种整串相同的。
    """
    sa, sb = _squash(a), _squash(b)
    if not sa or not sb:
        return 0.0
    from collections import Counter
    ca, cb = Counter(sa), Counter(sb)
    inter = sum((ca & cb).values())
    return 2.0 * inter / float(sum(ca.values()) + sum(cb.values()))


def _artist_score(reported, candidate):
    """歌手字段的相似度（0~1）。一方为空时给中性分 0.4（不奖不罚）。"""
    na, ca = normalize(reported), normalize(candidate)
    if not na or not ca:
        return 0.4
    if na == ca:
        return 1.0
    if _is_sub(na, ca) or _is_sub(ca, na):
        return 0.85
    return _char_dice(na, ca)


#: 打分阈值（见 `_lookup`）：标题字符相似度 / 综合分。调低=更容易配上但更易配错。
LOOKUP_MIN_TITLE = 0.62
LOOKUP_MIN_SCORE = 1.10


def _lookup(title, artist):
    """按曲名/歌手在索引里找文件。**三级**：精确 → 曲名精确 → 字符相似度打分。

    2026-10-26 换掉"包含判定"的原因：曲库里同一首歌常有**好几个版本**
    （实测 `惊鹊` 有 3 个文件：三无Marblue/hanser、枍汀汀_、抹茶茶子cha），
    `in` 判定会命中**第一个**遇到的，可能配到别的歌手那张封面。
    现在给每个候选打分（标题相似度 + 歌手相似度），取最高分且过阈值的那张。
    """
    if not _index:
        return None
    nt, na = normalize(title), normalize(artist)
    # 1) 曲名 + 歌手 都精确
    for key in ((nt, na), (nt, "")):
        p = _index.get(key)
        if p:
            return p
    # 2) 只曲名精确（不同版本歌手字段格式不同）
    for (t, _a), p in _index.items():
        if t == nt and t:
            return p
    if not nt:
        return None
    # 3) 打分扫描：字符相似度（顺序无关）+ 歌手加权
    #    用 build_index() 预存好的 Counter（`_index_scan`），这里不再 normalize 每条索引。
    from collections import Counter
    cr = Counter(_squash(nt))
    nr = sum(cr.values()) or 1
    best_p, best_s, best_td = None, -1.0, 0.0
    for (p, ce, ne, ae) in list(_index_scan):
        if not ne:
            continue
        inter = sum((cr & ce).values())
        td = 2.0 * inter / float(nr + ne)
        if td < LOOKUP_MIN_TITLE:        # 剪枝：标题差太远直接跳过
            continue
        if na and ae:
            if na == ae:
                ad = 1.0
            elif _is_sub(na, ae) or _is_sub(ae, na):
                ad = 0.85
            else:
                ad = _char_dice(na, ae)
        else:
            ad = 0.4                     # 一方缺歌手 → 中性分
        s = td + 1.2 * ad
        if s > best_s:
            best_s, best_p, best_td = s, p, td
    if best_p is not None and best_td >= LOOKUP_MIN_TITLE and best_s >= LOOKUP_MIN_SCORE:
        return best_p
    return None


# ── 读文件内嵌封面 ────────────────────────────────────────────────────
def _read_embedded(path):
    """从音频文件里读内嵌封面字节（原始，未压缩）。读不到返回 None。"""
    ext = os.path.splitext(path)[1].lower()
    try:
        if ext == ".flac":
            from mutagen.flac import FLAC
            # ⚠️ FLAC 的封面在 .pictures，**不在 tags 里** —— 用 File().tags 查是找不到的
            pics = FLAC(path).pictures
            if pics:
                # type=3 是封面正面（front cover）
                front = [p for p in pics if getattr(p, "type", 3) == 3]
                return bytes((front or pics)[0].data)
            return None
        if ext in (".mp3", ".aac"):
            from mutagen.mp3 import MP3
            f = MP3(path)
            if not f.tags:
                return None
            for k, v in f.tags.items():
                if k.startswith("APIC") and getattr(v, "data", None):
                    return bytes(v.data)
            return None
        if ext in (".m4a", ".mp4"):
            from mutagen.mp4 import MP4
            f = MP4(path)
            covs = f.tags.get("covr") if f.tags else None
            if covs:
                return bytes(covs[0])
            return None
        # 其余格式退回通用 API（ogg/ape 之类）
        from mutagen import File as MFile
        f = MFile(path)
        if f and f.tags:
            for v in f.tags.values():
                if getattr(v, "data", None):
                    return bytes(v.data)
    except Exception:
        return None
    return None


def _read_image_file(path):
    """直接读图片文件的内容。"""
    try:
        with open(path, "rb") as fh:
            return fh.read()
    except Exception:
        return None


def _shrink(data, max_px=500, quality=88):
    """把封面缩到最长边 max_px 并重编码。

    缩小用 BOX（面积平均）而不是 LANCZOS：BOX 快 2~4 倍且缩小质量够用
    （和投屏那条链路同一个结论，见 live_window.render 的注释）。
    放大/不缩的情况直接返回原图，不做无意义的重编码。
    """
    if not data:
        return None
    try:
        from PIL import Image
        img = Image.open(io.BytesIO(data))
        w, h = img.size
        longest = max(w, h)
        if longest > max_px:
            s = max_px / float(longest)
            img = img.resize((max(int(w * s), 1), max(int(h * s), 1)), Image.BOX)
        if img.mode not in ("RGB", "L"):
            img = img.convert("RGB")
        buf = io.BytesIO()
        img.save(buf, format="JPEG", quality=quality, optimize=True)
        out = buf.getvalue()
        return out if len(out) < len(data) else data
    except Exception:
        return data          # 缩不了就原样返回，别让功能挂掉


def library_cover(title, artist, album=""):
    """**只查曲库**：命中返回裸 base64，查不到返回 ""（不回退手机那张）。

    区别于 `cover_base64()`：调用方拿它判断"曲库到底有没有这张"，
    好写清楚日志/决定回退策略（2026-10-26 #4：`采用[手机] 0 字节` 就是判不出来的产物）。

    缓存：
      · 命中 → 永久缓存（同一首歌不会重复解析 FLAC 的 picture block）;
      · 查不到 → 只缓存 `MISS_TTL_S` 秒。曲库可能还在建索引/刚放了新文件，
        永久缓存"查不到"会让这首歌**一直**没封面（老 bug）。
    """
    key = (normalize(title), normalize(artist), normalize(album))
    now = time.monotonic()
    hit = _cover_cache.get(key)
    if hit is not None:
        b64, ts = hit
        if b64 or (now - ts) < MISS_TTL_S:
            return b64                     # 命中，或"查不到"还在有效期内

    path = _lookup(title, artist)
    raw = None
    if path:
        if os.path.splitext(path)[1].lower() in IMG_EXT:
            raw = _read_image_file(path)
        else:
            raw = _read_embedded(path)
        if raw:
            raw = _shrink(raw)

    b64 = ""
    if raw:
        b64 = base64.b64encode(raw).decode("ascii")
    _cover_cache[key] = (b64, now)
    return b64


def cover_base64(title, artist, album="", fallback_b64=""):
    """按曲名/歌手取本地曲库的封面，返回**裸 base64**（给 control_panel 用）。

    找不到就返回 `fallback_b64`（手机上报的那张），保持原有行为不倒退。
    """
    return library_cover(title, artist, album) or fallback_b64


def clear_cache():
    """清空封面缓存（换曲库 / 曲库文件更新后调用）。"""
    with _index_lock:
        _cover_cache.clear()
        _index.clear()
        _index_dir = None


def library_info():
    """给设置页/自检用：曲库路径 + 索引条数。"""
    build_index()
    return {"lib_dir": DEFAULT_LIB_DIR, "indexed": len(_index)}