package com.phonehub

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

/**
 * PhoneHub 手机端 —— 自定义界面背景
 *
 * 支持四种模式：default 跟随默认（深色）/ solid 纯色 / grad 渐变 / image 图片 / blur 图片虚化
 *
 * 【毛玻璃】
 * applyTo() 把整屏背景位图做真实模糊，再按每个卡片在屏幕上的位置裁剪成圆角，
 * 作为该卡片的背景 —— 卡片透出来的确实是背后被模糊的内容。
 *
 * 【一致性】
 * 所有同级卡片走**同一条**处理路径（见 frostCards 不再提前 return），
 * 避免出现「一部分卡片是毛玻璃、一部分还是纯色」的颜色不统一。
 */
object AppBackground {
    private const val PREF = "phonehub_bg"
    private const val PAGE_BG = 0xFF111318.toInt()

    var mode: String = "default"
    var color: Int = 0xFF111318.toInt()
    var gradA: Int = 0xFF1F2A44.toInt()
    var gradB: Int = 0xFF3A1F44.toInt()
    var angle: Int = 45
    var imagePath: String = ""
    var blurRadius: Int = 24
    var dim: Int = 0
    var accent: Int = 0xFFA9C7FF.toInt()

    private var cached: Drawable? = null
    private var cacheKey: String = ""

    private var cachedBackdrop: Bitmap? = null
    private var backdropKey: String = ""

    /** 一次 applyTo 的会话号：避免同一轮里对同一个 View 重复处理 */
    private var session = 0

    // ================================================================
    //  自动反色：按背景亮度决定前景用深色还是浅色
    // ================================================================
    //
    //  需求：「UI 和图标都做上按照背景颜色自动反色」。
    //  用户能任意选背景色（纯色/渐变/图片），固定的白字或黑字在某些背景上会看不清
    //  （比如浅色背景配深灰字、深色背景配纯白字），所以前景色必须跟着背景走。
    //
    //  算法用**感知亮度**（WCAG 定义的相对亮度，不是简单的 (r+g+b)/3）：
    //  绿��在人眼里比蓝色亮得多，简单平均会把黄色算暗、把蓝色算亮，判断就反了。
    //  阈值取 0.5：背景亮 → 用深色前景；背景暗 → 用浅色前景。

    /** 颜色的感知亮度 0~1（WCAG relative luminance）。 */
    fun luminance(c: Int): Double {
        fun ch(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92
            else Math.pow((s + 0.055) / 1.055, 2.4)
        }
        val r = ch(Color.red(c))
        val g = ch(Color.green(c))
        val b = ch(Color.blue(c))
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    /**
     * ARGB → HSV，返回 `[色相0~360, 饱和度0~1, 明度0~1]`。
     *
     * 为什么不直接用现成的：
     * - `android.graphics.Color` **没有** colorToHSV / colorToHSL；
     * - `androidx.core.graphics.ColorUtils` 本项目未引入（编译报 Unresolved reference）。
     * 所以这里按标准算法自己实现一份，取色器与「从当前色初始化滑块」都要用。
     */
    fun rgbToHsv(color: Int): FloatArray {
        val r = Color.red(color) / 255f
        val g = Color.green(color) / 255f
        val b = Color.blue(color) / 255f
        val mx = maxOf(r, g, b)
        val mn = minOf(r, g, b)
        val df = mx - mn

        val h = when {
            df == 0f -> 0f
            mx == r -> 60f * (((g - b) / df) % 6f)
            mx == g -> 60f * (((b - r) / df) + 2f)
            else -> 60f * (((r - g) / df) + 4f)
        }
        // 负值补到 360（% 在这里会保留负号）
        val hue = if (h < 0f) h + 360f else h
        val s = if (mx == 0f) 0f else df / mx
        return floatArrayOf(hue, s, mx)
    }

    /** 前景色不透明度：与背景亮度相乘得到「够暗/够亮但不透」的黑或白。 */
    private const val FG_ALPHA_DARK = 0xF2   // 背景亮 → 前景取近黑
    private const val FG_ALPHA_LIGHT = 0xFF  // 背景暗 → 前景取纯白

    /**
     * 按背景色自动反色，返回可直接用的前景 ARGB。
     * 背景亮 → 近黑；背景暗 → 纯白。
     */
    fun autoFg(bg: Int): Int {
        return if (luminance(bg) > 0.5) {
            Color.argb(FG_ALPHA_DARK, 0, 0, 0)
        } else {
            Color.argb(FG_ALPHA_LIGHT, 0xFF, 0xFF, 0xFF)
        }
    }

    /** 自动反色的「弱化版」（次要文字/图标用，比正文轻一号但仍保持可读）。 */
    fun autoFgMuted(bg: Int): Int {
        return if (luminance(bg) > 0.5) {
            Color.argb(0xB0, 0, 0, 0)
        } else {
            Color.argb(0xB3, 0xFF, 0xFF, 0xFF)
        }
    }

    /**
     * 当前背景的「代表色」——用于决定文字/图标颜色。
     * - solid/default：直接用 color
     * - grad：取两个渐变端点的中间值（再按亮度决定反色方向）
     * - image/blur：图片取缩略后**左上角区域**的平均色 —— 卡片和标题一般在左上，
     *   用整体平均会被大片无关区域带偏。
     */
    fun effectiveBgColor(ctx: Context): Int {
        return when (mode) {
            "solid" -> color
            "grad" -> blend(gradA, gradB, 0.5f)
            "image", "blur" -> {
                // 图片模式用「左上角一小块」的平均色，更贴近标题/图标的实际底色
                val bmp = cachedBackdrop ?: buildBackdrop(ctx)
                if (bmp != null) averageCorner(bmp) else PAGE_BG
            }
            else -> PAGE_BG
        }
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        fun ch(shift: Int): Int {
            val va = (a shr shift) and 0xFF
            val vb = (b shr shift) and 0xFF
            return Math.round(va + (vb - va) * t)
        }
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** 取位图左上角 1/4 区域的平均色。 */
    private fun averageCorner(bmp: Bitmap): Int {
        val w = (bmp.width / 4).coerceAtLeast(1)
        val h = (bmp.height / 4).coerceAtLeast(1)
        var r = 0L
        var g = 0L
        var b = 0L
        var n = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val p = bmp.getPixel(x, y)
                r += Color.red(p); g += Color.green(p); b += Color.blue(p)
                n++
                x += 4
            }
            y += 4
        }
        if (n == 0) return PAGE_BG
        return Color.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
    }

    /**
     * 预热：把当前模式要用的 drawable 与背景位图先构建好并缓存。
     *
     * 需求背景：用户报「启动时图标闪一下之后背景又跳一次」。
     * 原因是图片/虚化模式下，`buildDrawable()` 要解码图片、还要做模糊（几十~几百 ms），
     * 如果这一步发生在首帧之后，画面会先用默认深灰顶一帧、再突然换成图片。
     * 在 `setContentView()` 之前先调一次，首帧就是最终背景。
     */
    fun warmUp(ctx: Context) {
        try {
            buildDrawable(ctx)
            if (mode == "image" || mode == "blur") buildBackdrop(ctx)
        } catch (_: Exception) {
        }
    }

    fun load(ctx: Context) {
        val p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        mode = p.getString("mode", "default") ?: "default"
        color = p.getInt("color", color)
        gradA = p.getInt("gradA", gradA)
        gradB = p.getInt("gradB", gradB)
        angle = p.getInt("angle", angle)
        imagePath = p.getString("image", "") ?: ""
        blurRadius = p.getInt("blur", blurRadius)
        dim = p.getInt("dim", dim)
        accent = p.getInt("accent", accent)
        cached = null
        cachedBackdrop = null
    }

    fun save(ctx: Context) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString("mode", mode)
            .putInt("color", color)
            .putInt("gradA", gradA)
            .putInt("gradB", gradB)
            .putInt("angle", angle)
            .putString("image", imagePath)
            .putInt("blur", blurRadius)
            .putInt("dim", dim)
            .putInt("accent", accent)
            .apply()
        cached = null
        cachedBackdrop = null
    }

    fun importImage(ctx: Context, uri: Uri): String? = try {
        val dir = File(ctx.filesDir, "bg")
        dir.mkdirs()
        val out = File(dir, "custom_bg.jpg")
        ctx.contentResolver.openInputStream(uri)?.use { ins: InputStream ->
            FileOutputStream(out).use { fos -> ins.copyTo(fos) }
        }
        out.absolutePath
    } catch (e: Exception) {
        null
    }

    private fun orientationOf(deg: Int): GradientDrawable.Orientation {
        val d = ((deg % 360) + 360) % 360
        return when {
            d < 23 || d >= 338 -> GradientDrawable.Orientation.LEFT_RIGHT
            d < 68 -> GradientDrawable.Orientation.BL_TR
            d < 113 -> GradientDrawable.Orientation.BOTTOM_TOP
            d < 158 -> GradientDrawable.Orientation.BR_TL
            d < 203 -> GradientDrawable.Orientation.RIGHT_LEFT
            d < 248 -> GradientDrawable.Orientation.TR_BL
            d < 293 -> GradientDrawable.Orientation.TOP_BOTTOM
            else -> GradientDrawable.Orientation.TL_BR
        }
    }

    private fun decodeSampled(f: File, maxW: Int): Bitmap? = try {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, opts)
        var sample = 1
        while (opts.outWidth / sample > maxW * 2) sample *= 2
        val o2 = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeFile(f.absolutePath, o2)
    } catch (e: Exception) {
        null
    }

    /** 单轮降采样近似高斯（成本低） */
    private fun blurOnce(src: Bitmap, radius: Int): Bitmap = try {
        val scale = (1f / (1f + radius / 5f)).coerceAtLeast(0.10f)
        val w = (src.width * scale).toInt().coerceAtLeast(4)
        val h = (src.height * scale).toInt().coerceAtLeast(4)
        val small = Bitmap.createScaledBitmap(src, w, h, true)
        val mid = Bitmap.createScaledBitmap(small, (w * 2).coerceAtLeast(4), (h * 2).coerceAtLeast(4), true)
        Bitmap.createScaledBitmap(mid, src.width, src.height, true)
    } catch (e: Exception) {
        src
    }

    /** 多轮叠加，等效半径显著变大，观感接近毛玻璃 */
    private fun frostBlur(src: Bitmap, radius: Int): Bitmap = try {
        var b = src
        repeat(3) { b = blurOnce(b, radius) }
        b
    } catch (e: Exception) {
        src
    }

    private fun buildDrawable(ctx: Context): Drawable? {
        val key = "$mode|$color|$gradA|$gradB|$angle|$imagePath|$blurRadius|$dim"
        if (cached != null && key == cacheKey) return cached
        val d: Drawable? = when (mode) {
            "solid" -> ColorDrawable(color)
            "grad" -> GradientDrawable(orientationOf(angle), intArrayOf(gradA, gradB))
            "image", "blur" -> {
                val f = File(imagePath)
                val bmp = if (f.exists()) decodeSampled(f, 1440) else null
                if (bmp == null) {
                    ColorDrawable(color)
                } else {
                    val base = if (mode == "blur") blurOnce(bmp, blurRadius) else bmp
                    if (dim > 0) {
                        LayerDrawable(arrayOf(
                            BitmapDrawable(ctx.resources, base),
                            ColorDrawable(Color.argb(dim, 0, 0, 0))
                        ))
                    } else {
                        BitmapDrawable(ctx.resources, base)
                    }
                }
            }
            else -> null
        }
        cached = d
        cacheKey = key
        return d
    }

    /** 整屏背景位图（未模糊），供卡片毛玻璃采样 */
    private fun buildBackdrop(ctx: Context): Bitmap? {
        val key = "$mode|$color|$gradA|$gradB|$angle|$imagePath"
        if (cachedBackdrop != null && key == backdropKey) return cachedBackdrop
        val bmp: Bitmap? = when (mode) {
            "image", "blur" -> {
                val f = File(imagePath)
                if (f.exists()) decodeSampled(f, 1440) else null
            }
            "grad" -> try {
                val w = 480
                val h = 960
                val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val p = Paint().apply {
                    shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), gradA, gradB, Shader.TileMode.CLAMP)
                }
                Canvas(b).drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
                b
            } catch (_: Exception) { null }
            "solid" -> try {
                val b = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
                b.eraseColor(color)
                b
            } catch (_: Exception) { null }
            else -> null
        }
        cachedBackdrop = bmp
        backdropKey = key
        return bmp
    }

    /**
     * 把页面**外层**硬编码的纯色底透明化，让自定义背景透出来。
     *
     * 只在 depth ≤ 1 处理：再往里就是卡片内部的控件了。像剪贴板页的输入框/
     * 内容框是 `setBackgroundColor(colorBackground)`（值恰好等于 PAGE_BG），
     * 无差别递归会把它们也清成透明 —— 表现就是「很多组件都不显示了」。
     */
    private fun softenChildren(v: View, depth: Int) {
        if (depth > 1) return
        if (depth > 0) {
            val bg = v.background
            if (bg is ColorDrawable && bg.color == PAGE_BG) {
                v.background = null
            }
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) softenChildren(v.getChildAt(i), depth + 1)
        }
    }

    /**
     * 把卡片背景换成「背后那层背景的模糊裁剪」——真正的毛玻璃。
     *
     * 修复「颜色不统一」：原实现命中第一个卡片就 return，导致同级的其它卡片
     * 完全没被处理，于是有的卡片是毛玻璃、有的还是纯色，深浅不一。
     * 现在对**所有**符合条件的同级卡片都处理，且继续向下遍历。
     */
    /** 恢复上轮毛玻璃替换前的背景，防止缓存的旧截图背景跨主题残留。 */
    private fun restoreFrostedBackgrounds(v: View) {
        val original = v.getTag(R.id.ph_frost_original_bg) as? Drawable
        if (original != null) {
            v.background = original
            v.setTag(R.id.ph_frost_original_bg, null)
            v.setTag(R.id.ph_frost_tag, null)
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) restoreFrostedBackgrounds(v.getChildAt(i))
        }
    }

    private fun frostCards(bmp: Bitmap, v: View, rootLoc: IntArray, w: Int, h: Int, depth: Int) {
        if (depth > 4) return
        if (v !is ViewGroup) return
        val bg = v.background
        val frostable = bg is ColorDrawable || bg is GradientDrawable || bg is LayerDrawable
        if (depth > 0 && frostable && v.getTag(R.id.ph_frost_tag) != "$session") {
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            val l = loc[0] - rootLoc[0]
            val t = loc[1] - rootLoc[1]
            val vw = v.width
            val vh = v.height
            if (vw > 8 && vh > 8 && l >= 0 && t >= 0 && l + vw <= w && t + vh <= h) {
                try {
                    val crop = Bitmap.createBitmap(bmp, l, t, vw, vh)
                    val radius = if (bg is GradientDrawable) bg.cornerRadius else 0f
                    val d = RoundedBitmapDrawableFactory.create(v.resources, crop)
                    d.cornerRadius = radius
                    // Keep the real card background so a later theme/background switch can restore it
                    // before taking a fresh blur. Without this, RoundedBitmapDrawable is mistaken for
                    // the source surface and the previous theme's pixels stay cached forever.
                    if (v.getTag(R.id.ph_frost_original_bg) == null) {
                        v.setTag(R.id.ph_frost_original_bg, bg)
                    }
                    v.background = d
                    v.setTag(R.id.ph_frost_tag, "$session")
                } catch (_: Exception) {
                }
            }
        }
        for (i in 0 until v.childCount) frostCards(bmp, v.getChildAt(i), rootLoc, w, h, depth + 1)
    }

    private fun applyFrosted(root: View) {
        val src = buildBackdrop(root.context) ?: return
        val w = root.width
        val h = root.height
        if (w <= 0 || h <= 0) return
        val scaled = try {
            Bitmap.createScaledBitmap(src, w, h, true)
        } catch (_: Exception) { return }
        val blurred = frostBlur(scaled, 60)
        val rootLoc = IntArray(2)
        root.getLocationOnScreen(rootLoc)
        try {
            frostCards(blurred, root, rootLoc, w, h, 0)
        } catch (_: Exception) {
        }
    }

    fun applyTo(root: View?) {
        root ?: return
        try {
            // Restore cards before replacing the page backdrop. Otherwise frostCards sees an old
            // RoundedBitmapDrawable, not the original card surface, and cannot rebuild the blur.
            restoreFrostedBackgrounds(root)
            val d = buildDrawable(root.context)
            if (d != null) {
                root.background = d
            } else {
                val out = android.util.TypedValue()
                root.context.theme.resolveAttribute(android.R.attr.colorBackground, out, true)
                root.setBackgroundColor(out.data)
            }
            softenChildren(root, 0)
            // 每次应用开一个新会话，标记可被重新写入
            session++
            root.post { applyFrosted(root) }
        } catch (e: Exception) {
        }
    }
}