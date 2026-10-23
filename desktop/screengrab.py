# -*- coding: utf-8 -*-
"""抓屏小工具：去掉 mss 在 Windows 上硬编码的 CAPTUREBLT 标志。

问题（用户实测现象：**电脑投屏给手机时，电脑屏幕上的鼠标一直在闪**）
=========================================================================
mss 的 Windows 后端执行 BitBlt 时固定传 `SRCCOPY | CAPTUREBLT`：

    gdi.BitBlt(memdc, 0, 0, w, h, srcdc, left, top, SRCCOPY | CAPTUREBLT)

CAPTUREBLT 的用途是让"分层窗口（layered window）/光标"也被合成进来，
但 Windows 的实现方式是：**每次带这个标志抓屏前先隐藏鼠标光标，抓完再显示回来**
（微软 Raymond Chen《The Case of the Disappearing Cursor》原文：
"the composition engine has to hide the cursor, do the CAPTUREBLT, and then re-show
the cursor"）。于是连续抓屏时，光标每秒被"藏掉-显回"几十次 —— 就是肉眼看到的闪烁。
FFmpeg 的 gdigrab 也为此专门加了 `use_captureblt` 选项（默认 1，设 0 就为修光标闪烁）。

代价
=========================================================================
去掉 CAPTUREBLT 后 BitBlt 不再强制合成"分层窗口"。实测本项目画面
（普通应用窗口 + 桌面）下两者像素**完全一致**；本项目也不需要把自家的透明浮层
抓进流里，所以这个代价是零。（若以后真需要抓分层窗口再说。）

用法
=========================================================================
    import screengrab
    screengrab.patch_mss_no_captureblt()   # 只要在创建 mss 实例之前调一次
    sct = mss.mss()
"""
import logging

logger = logging.getLogger("phonehub")

# 自检用：最近一次抓屏时 mss 原本要传的 rop / 实际传给 gdi32 的 rop
_last_rop_raw = -1
_last_rop_used = -1


def patch_mss_no_captureblt():
    """把 mss Windows 后端 BitBlt 里的 CAPTUREBLT 位去掉。

    必须在 **创建 mss 实例之前** 调用（它包装的是 MSS.__init__）。
    重复调用无害；不是在 Windows 上用 mss 时返回 False，不影响其它功能。
    """
    global _last_rop_raw, _last_rop_used
    try:
        import mss.windows as mw
    except Exception:
        # 非 Windows 或没装 mss：不需要处理
        return False

    if getattr(mw.MSS, "_phonehub_no_captureblt", False):
        return True

    try:
        cap_flag = mw.CAPTUREBLT
        orig_init = mw.MSS.__init__

        def _init(self, *args, **kwargs):
            orig_init(self, *args, **kwargs)
            try:
                real_bitblt = self.gdi32.BitBlt
                if getattr(real_bitblt, "_phonehub_wrapped", False):
                    return

                def _bitblt_no_capture(hdc_dst, xd, yd, w, h, hdc_src, xs, ys, rop,
                                       _real=real_bitblt, _cap=cap_flag):
                    global _last_rop_raw, _last_rop_used
                    _last_rop_raw = rop
                    _last_rop_used = rop & ~_cap
                    return _real(hdc_dst, xd, yd, w, h, hdc_src, xs, ys, _last_rop_used)

                _bitblt_no_capture._phonehub_wrapped = True
                self.gdi32.BitBlt = _bitblt_no_capture
            except Exception as e:
                logger.warning("去掉 CAPTUREBLT 失败（抓屏仍可用，但光标可能闪）: %s", e)

        mw.MSS.__init__ = _init
        mw.MSS._phonehub_no_captureblt = True
        logger.info("抓屏已去掉 CAPTUREBLT（消除鼠标光标闪烁）")
        return True
    except Exception as e:
        logger.warning("安装 CAPTUREBLT 补丁失败: %s", e)
        return False
