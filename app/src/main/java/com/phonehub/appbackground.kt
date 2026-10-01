package com.phonehub

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

/**
 * PhoneHub 手机端 —— 自定义界面背景
 *
 * 支持四种模式：
 *   default 跟随默认（深色）
 *   solid   纯色
 *   grad    渐变色（两色 + 角度）
 *   image   图片
 *   blur    图片并虚化
 *
 * 配置存 SharedPreferences("phonehub_bg")；[applyTo] 会递归把页面里硬编码的
 * 纯色底（#1E1E1E）透明化，让自定义背景透出来，其余纯色卡片加一点透明度保留层次。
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
    var dim: Int = 0            // 0..255，图片上叠暗色，越大越暗
    var accent: Int = 0xFFA9C7FF.toInt()   // 主题色（点击/选中反馈颜色）

    private var cached: Drawable? = null
    private var cacheKey: String = ""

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
    }

    /** 把相册选中的图片复制进私有目录，返回新路径（失败返回 null） */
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

    /** 简易近似高斯：大幅降采样再放大回去（速度快、效果够用） */
    private fun blur(src: Bitmap, radius: Int): Bitmap = try {
        val scale = (1f / (1f + radius / 5f)).coerceAtLeast(0.10f)
        val w = (src.width * scale).toInt().coerceAtLeast(4)
        val h = (src.height * scale).toInt().coerceAtLeast(4)
        val small = Bitmap.createScaledBitmap(src, w, h, true)
        val mid = Bitmap.createScaledBitmap(small, (w * 2).coerceAtLeast(4), (h * 2).coerceAtLeast(4), true)
        Bitmap.createScaledBitmap(mid, src.width, src.height, true)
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
                    val base = if (mode == "blur") blur(bmp, blurRadius) else bmp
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

    /** 递归把页面硬编码的纯色底透明化/半透明化，让自定义背景透出来 */
    private fun softenChildren(v: View, isRoot: Boolean) {
        if (!isRoot) {
            val bg = v.background
            if (bg is ColorDrawable) {
                val c = bg.color
                if (c == PAGE_BG) {
                    v.background = null
                } else if ((c ushr 24) and 0xFF == 0xFF) {
                    // 不透明卡片：压到约 70% 不透明度，保留分层感又能看到背景
                    v.background = ColorDrawable((c and 0x00FFFFFF) or (0xB3 shl 24))
                }
            } else if (bg is GradientDrawable) {
                // 圆角卡片（@drawable/bg_card、bg_input 以及 Kotlin 里 roundedBg 生成的）：
                // 保留圆角，只降低不透明度，让自定义背景能透出来，与纯色卡片观感一致。
                try { bg.mutate().alpha = 0xB3 } catch (_: Exception) {}
            }
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) softenChildren(v.getChildAt(i), false)
        }
    }

    /** 把背景应用到某个根视图（幂等，可反复调用） */
    fun applyTo(root: View?) {
        root ?: return
        try {
            val d = buildDrawable(root.context)
            if (d != null) {
                root.background = d
            } else {
                // default 模式：恢复主题底色
                val out = android.util.TypedValue()
                root.context.theme.resolveAttribute(android.R.attr.colorBackground, out, true)
                root.setBackgroundColor(out.data)
            }
            softenChildren(root, true)
        } catch (e: Exception) {
        }
    }
}