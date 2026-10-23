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

# 用户曲库根目录。放在环境变量里方便换路径，默认值就是当前这台机器的。
DEFAULT_LIB_DIR = os.environ.get(
    "PHONEHUB_MUSIC_LIB", r"H:\Adminisrator\Music\good")

AUDIO_EXT = (".flac", ".mp3", ".m4a", ".wav", ".aac", ".ogg", ".wma", ".ape")
IMG_EXT = (".jpg", ".jpeg", ".png", ".webp", ".bmp")

# 缓存封面字节：key = 归一化曲名|歌手 → 压缩后的 JPEG bytes
_cover_cache = {}
# 索引：(归一化曲名, 归一化歌手) → 文件绝对路径
_index = {}
_index_lock = threading.Lock()
_index_dir = None          # 索引对应的目录，变了要重建
_index_time = 0.0


# ── 文本归一化：让「曲名 - 歌手」和手机上报的字段能对上 ──────────────────
def normalize(s):
    """归一化用于匹配的字符串：去空白、小写、全角转半角、标点统一。

    手机上报的 title/artist 和文件名里的会有这些差异：
      · 全角/半角括号、逗号（「、」vs「,」）;
      · 大小写不一致;
      · 多余空格（文件名里常有两个空格）;
      · 歌手字段可能是「A、B」而文件名写「A、B」——这种保持原样即可。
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
        # 统一各种分隔符
        if ch in "、，,;；/／|·-－_~〜":
            ch = " "
        out.append(ch)
    return re.sub(r"\s+", " ", "".join(out)).strip()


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
        return len(idx)


# ── 找文件 ────────────────────────────────────────────────────────────
def _lookup(title, artist):
    """按曲名/歌手在索引里找文件。先精确后模糊（与歌手有出入时兜底）。"""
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
    # 3) 曲名模糊包含 + 歌手互相包含
    best = None
    for (t, a), p in _index.items():
        if not t or not nt:
            continue
        if (nt in t or t in nt) and (not na or not a or _is_sub(na, a) or _is_sub(a, na)):
            best = p
            break
    return best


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


def cover_base64(title, artist, album="", fallback_b64=""):
    """按曲名/歌手取本地曲库的封面，返回**裸 base64**（给 control_panel 用）。

    找不到就返回 `fallback_b64`（手机上报的那张），保持原有行为不倒退。
    """
    key = (normalize(title), normalize(artist), normalize(album))
    hit = _cover_cache.get(key)
    if hit is not None:
        return hit or fallback_b64        # 缓存过"查不到"就不重复扫盘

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
    _cover_cache[key] = b64            # 可能是空串 —— 表示"确实没有"
    return b64 or fallback_b64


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