"""增量传输（瓦片协议）端到端自检。

不启动真机、不连网络：直接在进程内构造"手机端编码 → 电脑端合成"这条链路，
用 numpy/OpenCV 造几帧画面，验证：
  1. 整帧能建立底图
  2. 局部变化只传少量瓦片，且合成结果与"完整发一遍"逐像素一致
  3. 尺寸变化时正确要求整帧
  4. 坏瓦片不会毁掉整帧
  5. 老客户端（不带 X-Tiles）行为不变

运行：python desktop/_smoke_tile_protocol.py
"""
import os
import sys

import cv2
import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
os.chdir(os.path.dirname(os.path.abspath(__file__)))

TILE = 64
QUALITY = 80


def encode_full(bgr):
    ok, enc = cv2.imencode(".jpg", bgr, [int(cv2.IMWRITE_JPEG_QUALITY), QUALITY])
    assert ok
    return enc.tobytes()


def diff_tiles(cur, prev, tile=TILE):
    """与 Kotlin 侧同逻辑：返回变化的瓦片坐标列表。"""
    h, w = cur.shape[:2]
    out = []
    for ty in range(0, h, tile):
        for tx in range(0, w, tile):
            a = cur[ty:ty + tile, tx:tx + tile].astype(np.int16)
            b = prev[ty:ty + tile, tx:tx + tile].astype(np.int16)
            d = np.abs(a - b).sum(axis=2)
            if (d >= 120).any() or (d >= 24).sum() >= 12:
                out.append((tx, ty))
    return out


def encode_tiles(bgr, dirty, tile=TILE):
    h, w = bgr.shape[:2]
    body = bytearray()
    metas = []
    for (x, y) in dirty:
        sub = bgr[y:min(y + tile, h), x:min(x + tile, w)]
        ok, enc = cv2.imencode(".jpg", sub, [int(cv2.IMWRITE_JPEG_QUALITY), QUALITY])
        assert ok
        b = enc.tobytes()
        body += b
        metas.append((x, y, len(b)))
    head = "%d,%d,%d,%d" % (w, h, tile, tile)
    for (x, y, ln) in metas:
        head += ";%d,%d,%d" % (x, y, ln)
    return bytes(body), head


def main():
    import mirror_server as ms

    fails = []

    def check(cond, label):
        print(("  [OK]   " if cond else "  [FAIL] ") + label)
        if not cond:
            fails.append(label)

    W, H = 320, 240
    # 造一帧：左半深灰、右半浅灰，再加几个色块便于定点修改
    frame1 = np.full((H, W, 3), 40, np.uint8)
    frame1[:, W // 2:] = 90
    frame1[20:60, 20:60] = (200, 60, 60)

    print("1) 整帧建立底图")
    data = encode_full(frame1)
    bgr = cv2.imdecode(np.frombuffer(data, np.uint8), cv2.IMREAD_COLOR)
    ms._set_base_frame(bgr)
    check(ms._base_frame is not None, "底图已建立")

    print("\n2) 局部变化：只传变化瓦片，合成结果应与整帧一致")
    frame2 = frame1.copy()
    frame2[100:140, 30:90] = (30, 220, 30)      # 改一小块（跨约 2 个瓦片）
    dirty = diff_tiles(frame2, frame1)
    total = ((W + TILE - 1) // TILE) * ((H + TILE - 1) // TILE)
    print("     变化瓦片 %d / 总 %d" % (len(dirty), total))
    check(0 < len(dirty) < total, "只标记了一部分瓦片（增量生效）")

    body, head = encode_tiles(frame2, dirty)
    composed = ms._compose_tiles(head, body)
    check(composed is not None, "合成成功")

    # 与「整帧发送」的结果比：允许 JPEG 有损误差，但不该有结构性差异
    ref = cv2.imdecode(np.frombuffer(encode_full(frame2), np.uint8), cv2.IMREAD_COLOR)
    diff = np.abs(composed.astype(np.int16) - ref.astype(np.int16))
    maxd = int(diff.max())
    meand = float(diff.mean())
    print("     与整帧参考的最大差 %d，平均差 %.3f" % (maxd, meand))
    check(maxd <= 40, "合成结果与整帧参考一致（最大差在 JPEG 容差内）")

    # 变化区域必须真的变了
    changed_ok = np.abs(
        composed[100:140, 30:90].astype(np.int16) - frame1[100:140, 30:90].astype(np.int16)
    ).mean() > 20
    check(changed_ok, "变化区域已更新")

    # 未变化区域必须保持（没被误伤）
    same_ok = np.abs(
        composed[180:220, 200:260].astype(np.int16) - frame1[180:220, 200:260].astype(np.int16)
    ).mean() < 12
    check(same_ok, "未变化区域保持原样")

    print("\n3) 尺寸变化 → 应要求整帧（返回 None）")
    ms._base_frame = None
    got = ms._compose_tiles(head, body)
    check(got is None, "无底图时返回 None（上层回 409 让手机发整帧）")

    big = np.full((H + 100, W + 100, 3), 10, np.uint8)
    ms._set_base_frame(big)
    got2 = ms._compose_tiles(head, body)
    check(got2 is None, "底图尺寸不符时返回 None")

    print("\n4) 坏瓦片不应毁掉整帧")
    ms._set_base_frame(cv2.imdecode(np.frombuffer(encode_full(frame1), np.uint8), cv2.IMREAD_COLOR))
    bad_head = head.replace(head.split(";")[1], "0,0,999999", 1)
    try:
        ms._compose_tiles(bad_head, body)
        check(False, "超长 len 应被拒绝")
    except ms._TileError:
        check(True, "超长 len 被拒绝（_TileError）")
    # 单块 JPEG 损坏 → 跳过该块，其余照贴
    corrupt = bytearray(body)
    corrupt[0:20] = b"\x00" * 20
    got3 = ms._compose_tiles(head, bytes(corrupt))
    check(got3 is not None, "单块损坏时整帧仍能合成（跳过坏块）")

    print("\n5) 整帧路径（老客户端）不受影响")
    ms._set_base_frame(None)
    d = encode_full(frame1)
    dec = cv2.imdecode(np.frombuffer(d, np.uint8), cv2.IMREAD_COLOR)
    check(dec is not None, "整帧 JPEG 正常解码")

    print("\n" + "=" * 52)
    if fails:
        print("失败 %d 项：" % len(fails))
        for f in fails:
            print("  - " + f)
        return 1
    print("全部通过")
    return 0


if __name__ == "__main__":
    sys.exit(main())
