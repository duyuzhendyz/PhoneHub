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