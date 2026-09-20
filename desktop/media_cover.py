"""媒体封面压缩与缓存 —— 供 58627 主通道与 4599 音频网页两条链路共用。

为什么需要这个模块
------------------
「电脑声音」功能有两条链路都会推送当前播放媒体信息（含封面）：

* 58627 主通道：`connection_manager._media_monitor_loop` 每秒调用
  `_check_and_send_media_info`，每次都重新读 winsdk 的 thumbnail 并把**原图**编码；
* 4599 音频网页：`audio_web_player.media_thread` 每 2 秒轮询一次，同样重读+重编码。

同一张封面因此被反复读取、反复编码（原图常有几百 KB，个别上千 KB），
既白烧 CPU，又让推送变慢；手机端还要对这张大图做全尺寸解码（通知里甚至解码两次）。

本模块做两件事
--------------
1. **压缩**：最长边缩到 `COVER_MAX_PX`、JPEG 质量 `COVER_QUALITY`。
   封面在通知栏/网页卡片上只显示几十像素，缩完视觉无差别，体积能小一个数量级；
2. **缓存**：按 `(title, artist, album)` 缓存**压缩后的字节**。同一首歌再次查询直接命中，
   零 winsdk 读取、零图像编码；两种输出形态（data URL / 裸 base64）共用这份缓存。

两种输出形态对应两条链路的既有约定，不要混用：

* `cover_data_url()` → `data:image/jpeg;base64,...`，给 4599 网页的 `<img src>`；
* `cover_base64()`   → 裸 base64，58627 的 `media_info.thumbnail` 用这个，
  手机端 `Base64.decode(...)` 直接解。
"""

import base64
import threading

# 封面最长边（像素）。通知栏缩略图与网页卡片都远小于这个尺寸，256 已绰绰有余。
COVER_MAX_PX = 256
# JPEG 质量。80 在 256px 下几乎看不出损失，却比原图小很多。
COVER_QUALITY = 80
# 缓存条目上限（LRU）
_CACHE_MAX = 8

_lock = threading.Lock()
_cache = {}          # key -> 压缩后的图片字节
_cache_order = []    # key 使用顺序，末尾为最新


def _cache_key(title, artist, album):
    return (title or "", artist or "", album or "")


def _cache_get(key):
    with _lock:
        if key in _cache:
            try:
                _cache_order.remove(key)
            except ValueError:
                pass
            _cache_order.append(key)
            return _cache[key]
    return None


def _cache_put(key, value):
    with _lock:
        _cache[key] = value
        try:
            _cache_order.remove(key)
        except ValueError:
            pass
        _cache_order.append(key)
        while len(_cache_order) > _CACHE_MAX:
            old = _cache_order.pop(0)
            _cache.pop(old, None)


def shrink_image(data, max_px=COVER_MAX_PX, quality=COVER_QUALITY):
    """把图片字节缩到最长边不超过 max_px 并重新编码为 JPEG。

    失败（PIL 缺失 / 不是可识别的图片）时原样返回，保证功能不因此中断。
    """
    if not data:
        return data
    try:
        import io
        from PIL import Image
        img = Image.open(io.BytesIO(data))
        w, h = img.size
        longest = max(w, h)
        if longest > max_px:
            scale = max_px / float(longest)
            img = img.resize((max(1, int(w * scale)), max(1, int(h * scale))),
                             Image.LANCZOS)
        if img.mode not in ("RGB", "L"):
            img = img.convert("RGB")
        buf = io.BytesIO()
        img.save(buf, format="JPEG", quality=quality, optimize=True)
        out = buf.getvalue()
        # 缩完反而更大（原图本就是小尺寸高质量）时保留原图
        return out if len(out) < len(data) else data
    except Exception:
        return data


def _compressed(raw_bytes, title, artist, album):
    """取（必要时生成）某首歌的压缩封面字节；命中缓存时不碰 PIL。"""
    key = _cache_key(title, artist, album)
    hit = _cache_get(key)
    if hit is not None:
        return hit
    data = shrink_image(raw_bytes)
    if data:
        _cache_put(key, data)
    return data


def cover_data_url(raw_bytes, title="", artist="", album="", mime=None):
    """压缩后的封面 data URL，给浏览器 `<img src>` / WebView 用。"""
    if not raw_bytes:
        return ""
    data = _compressed(raw_bytes, title, artist, album)
    if not data:
        return ""
    if mime is None:
        mime = "image/jpeg" if data[:2] == b"\xff\xd8" else "image/png"
    return "data:%s;base64,%s" % (mime, base64.b64encode(data).decode("ascii"))


def cover_base64(raw_bytes, title="", artist="", album=""):
    """压缩后的封面**裸 base64**（不带 data: 前缀）。

    58627 主通道的 `media_info.thumbnail` 用的就是这个形态，
    手机端 `android.util.Base64.decode(thumbnail, DEFAULT)` 直接解。
    """
    if not raw_bytes:
        return ""
    data = _compressed(raw_bytes, title, artist, album)
    if not data:
        return ""
    return base64.b64encode(data).decode("ascii")


def clear_cache():
    """清空封面缓存（换歌判断出错或需要强制刷新时使用）。"""
    with _lock:
        _cache.clear()
        _cache_order.clear()
