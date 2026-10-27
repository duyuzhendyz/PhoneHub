package com.phonehub


import com.phonehub.MainActivity.UrlHistoryItem
import com.phonehub.MainActivity.PageDrag
import com.phonehub.MainActivity.FuncInfo
import com.phonehub.MainActivity.RevealSnapshot
import com.phonehub.MainActivity.SlideSnapshot
import com.phonehub.MainActivity.FileHistoryItem
import com.phonehub.MainActivity.BrushOp
import com.phonehub.MainActivity.ArrowOp
import com.phonehub.MainActivity.RectOp
import com.phonehub.MainActivity.TextOp
import com.phonehub.MainActivity.MosaicOp
import com.phonehub.MainActivity.PcAudioBridge
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.CountDownTimer
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebSettings
import android.webkit.JavascriptInterface
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.util.Log
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.text.Editable
import android.content.res.Configuration
import java.net.HttpURLConnection
import java.net.URL
import android.text.InputType
import android.text.TextWatcher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.drawerlayout.widget.DrawerLayout
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.Manifest
import android.graphics.Typeface
import com.phonehub.livemap.SyncApi
import com.phonehub.livemap.TrackService
import com.phonehub.livemap.TrackViewActivity
import java.util.Calendar

    /** 从 SharedPreferences 加载文件传输历史（兼容早期的三字段格式） */
    internal fun MainActivity.loadFileHistory() {
        fileHistory.clear()
        val prefs = getSharedPreferences("phonehub_prefs", Context.MODE_PRIVATE)
        val raw = prefs.getString("file_transfer_history", "") ?: ""
        if (raw.isEmpty()) return
        for (line in raw.split("\n")) {
            if (line.isBlank()) continue
            val p = line.split("\t")
            val ts = p.getOrNull(0)?.toLongOrNull() ?: continue
            if (p.size >= 7) {
                // 新格式：time, direction, success, text, localPath, pcPath, thumb
                fileHistory.add(FileHistoryItem(
                    time = ts, text = p[3], direction = p[1], success = p[2] == "1",
                    localPath = p[4], pcPath = p[5], thumb = p[6]
                ))
            } else if (p.size >= 3) {
                // 旧格式：time, direction, text（当时没有成功/路径/缩略图，按成功处理）
                fileHistory.add(FileHistoryItem(ts, p[2], p[1]))
            }
        }
    }

    /** 保存文件传输历史到 SharedPreferences（字段里的制表符/换行会破坏格式，先替换掉） */
    internal fun MainActivity.saveFileHistory() {
        fun clean(s: String) = s.replace('\t', ' ').replace('\n', ' ')
        val prefs = getSharedPreferences("phonehub_prefs", Context.MODE_PRIVATE)
        val raw = fileHistory.joinToString("\n") {
            listOf(
                it.time.toString(), clean(it.direction), if (it.success) "1" else "0",
                clean(it.text), clean(it.localPath), clean(it.pcPath), clean(it.thumb)
            ).joinToString("\t")
        }
        prefs.edit().putString("file_transfer_history", raw).apply()
    }

    /**
     * 给图片生成一张小缩略图，存在 cacheDir/file_thumbs 下，返回文件名。
     *
     * 支持两种来源：本地文件路径、以及系统 Download 的 content:// Uri
     * （接收完成的文件会被发布到系统 Download，本地暂存副本已删，所以必须支持 Uri）。
     * 非图片、或生成失败返回空串（列表里就只显示文件名，不留空白图）。
     * 视频/PDF 抽帧成本高、收益低，暂不做。
     */
    internal fun MainActivity.makeHistoryThumb(localPath: String): String {
        if (localPath.isEmpty()) return ""
        return try {
            val isContent = localPath.startsWith("content://")
            val uri = if (isContent) android.net.Uri.parse(localPath) else null
            val src = if (isContent) null else File(localPath)
            if (src != null && !src.exists()) return ""

            val mime = if (isContent) contentResolver.getType(uri!!) ?: "" else ""
            val ext = localPath.substringAfterLast('.', "").lowercase()
            val isImage = if (isContent) mime.startsWith("image/") else
                ext in listOf("jpg", "jpeg", "png", "webp", "gif", "bmp")
            val isVideo = if (isContent) mime.startsWith("video/") else
                ext in listOf("mp4", "mov", "mkv", "webm", "avi", "3gp", "m4v", "ts", "flv")
            if (!isImage && !isVideo) return ""

            fun openStream(): java.io.InputStream? = try {
                if (isContent) contentResolver.openInputStream(uri!!)
                else java.io.FileInputStream(src!!)
            } catch (_: Exception) {
                null
            }

            val dir = File(cacheDir, "file_thumbs").apply { mkdirs() }
            // 用路径 + 修改时间做键：同名不同内容也能区分；命中缓存就不重复解码
            val key = if (isContent) localPath else "${src!!.name}_${src.lastModified()}"
            val dst = File(dir, "${key.hashCode()}.jpg")
            if (dst.exists()) return dst.name

            // 取得一帧位图：图片=解码降采样；视频=MediaMetadataRetriever 抽第一帧
            //（用户实测录屏视频在历史里没缩略图 —— 原先注释"视频抽帧成本高暂不做"，
            //  实际每个视频只抽一次且落盘缓存，成本可接受，2026-10-05 加）
            val bmp: android.graphics.Bitmap = if (isVideo) {
                val r = android.media.MediaMetadataRetriever()
                try {
                    if (isContent) r.setDataSource(this, uri!!)
                    else r.setDataSource(src!!.absolutePath)
                    r.getFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: return ""
                } catch (_: Exception) {
                    return ""
                } finally {
                    try { r.release() } catch (_: Exception) {}
                }
            } else {
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                openStream()?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return ""
                var s = 1
                while (bounds.outWidth / (s * 2) >= 96 && bounds.outHeight / (s * 2) >= 96) s *= 2
                openStream()?.use {
                    android.graphics.BitmapFactory.decodeStream(
                        it, null, android.graphics.BitmapFactory.Options().apply { inSampleSize = s }
                    )
                } ?: return ""
            }

            // 视频抽帧出来是全尺寸，统一降到最长边 256 再落盘（缩略图够用，省空间）
            val finalBmp = run {
                val maxSide = maxOf(bmp.width, bmp.height)
                if (maxSide <= 256) bmp
                else {
                    val scale = 256f / maxSide
                    val small = android.graphics.Bitmap.createScaledBitmap(
                        bmp, (bmp.width * scale).toInt().coerceAtLeast(1),
                        (bmp.height * scale).toInt().coerceAtLeast(1), true)
                    if (small !== bmp) bmp.recycle()
                    small
                }
            }
            java.io.FileOutputStream(dst).use {
                finalBmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it)
            }
            finalBmp.recycle()
            dst.name
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * 缩略图懒加载兜底：优先读缓存文件，没有就现场生成一次（图片才生成）。
     * 修复「缩略图无法正常显示」——历史里 thumb 为空时以前直接留白。
     */
    internal fun MainActivity.loadOrMakeThumb(item: FileHistoryItem): android.graphics.Bitmap? {
        return try {
            val name = makeHistoryThumb(item.localPath)
            if (name.isEmpty()) return null
            val idx = fileHistory.indexOfFirst { it.text == item.text && it.direction == item.direction }
            if (idx >= 0 && fileHistory[idx].thumb.isEmpty()) {
                fileHistory[idx] = fileHistory[idx].copy(thumb = name)
                saveFileHistory()
            }
            loadHistoryThumb(name)
        } catch (_: Exception) {
            null
        }
    }

    /** 读缩略图（列表渲染用；读不到返回 null） */
    internal fun MainActivity.loadHistoryThumb(name: String): android.graphics.Bitmap? {
        if (name.isEmpty()) return null
        return try {
            val f = File(File(cacheDir, "file_thumbs"), name)
            if (f.exists()) android.graphics.BitmapFactory.decodeFile(f.absolutePath) else null
        } catch (_: Exception) {
            null
        }
    }

    /** 缩略图占位底色：生成不出来时也别留一块空白。 */
    internal fun MainActivity.thumbPlaceholder(): android.graphics.drawable.Drawable? = try {
        android.graphics.drawable.ColorDrawable(
            resolveAttrColor(com.google.android.material.R.attr.colorSurfaceVariant)
        )
    } catch (_: Exception) {
        null
    }

    /**
     * 预览加载不出来时的兜底**缩略图图标**（2026-10-20 用户要求）。
     *
     * 以前这一格只是 [thumbPlaceholder] 的一块纯色 —— 用户看到的是"空白格子"，
     * 分不清是图片、视频还是压缩包。现在按扩展名叠一个类型图标上去，
     * 既当"正在生成"的占位，也当"生成失败"的最终样子。
     */
    internal fun MainActivity.thumbFallback(path: String): android.graphics.drawable.Drawable? {
        return try {
            val res = when (path.substringAfterLast('.', "").lowercase()) {
                "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic" -> android.R.drawable.ic_menu_gallery
                "mp4", "mkv", "avi", "mov", "3gp", "webm", "ts" -> android.R.drawable.ic_media_play
                "mp3", "flac", "wav", "aac", "ogg", "m4a", "amr" -> android.R.drawable.ic_media_play
                "apk" -> android.R.drawable.ic_menu_save
                "zip", "rar", "7z", "tar", "gz", "xz" -> android.R.drawable.ic_menu_save
                "txt", "log", "md", "pdf", "doc", "docx", "xls", "xlsx",
                "ppt", "pptx", "csv", "json", "xml" -> android.R.drawable.ic_menu_agenda
                else -> android.R.drawable.ic_menu_info_details
            }
            val bg = thumbPlaceholder()
            val icon = androidx.core.content.ContextCompat.getDrawable(this, res)
            if (icon == null) {
                bg
            } else {
                val layers = android.graphics.drawable.LayerDrawable(arrayOf(bg, icon))
                val inset = (18 * resources.displayMetrics.density).toInt()
                try {
                    layers.setLayerInset(1, inset, inset, inset, inset)
                } catch (_: Exception) {
                }
                layers
            }
        } catch (_: Exception) {
            thumbPlaceholder()
        }
    }

    /**
     * 追加一条文件传输历史并保存。
     *
     * @param success 这次传输是否成功 —— 失败也记一条（用户要求"不管成功与否都显示"，
     *                否则传输失败时历史里什么都没有，反而更难排查）
     * @param localPath 手机本地文件路径（用来做缩略图、单击打开、长按重新上传）
     * @param pcPath 电脑侧路径（只有"手机点名下载"的文件才知道，供长按重新下载）
     */
    internal fun MainActivity.addFileHistory(
        text: String,
        direction: String,
        success: Boolean = true,
        localPath: String = "",
        pcPath: String = ""
    ) {
        if (text.isEmpty()) return
        // 去重：同方向 + 同文件名视为同一条，移到顶部并更新状态/路径
        val existing = fileHistory.indexOfFirst { it.text == text && it.direction == direction }
        if (existing >= 0) {
            val item = fileHistory.removeAt(existing)
            fileHistory.add(0, item.copy(
                time = System.currentTimeMillis(),
                success = success,
                localPath = localPath.ifEmpty { item.localPath },
                pcPath = pcPath.ifEmpty { item.pcPath }
            ))
        } else {
            fileHistory.add(0, FileHistoryItem(
                System.currentTimeMillis(), text, direction, success, localPath, pcPath, ""
            ))
            if (fileHistory.size > 500) fileHistory.subList(500, fileHistory.size).clear()
        }
        saveFileHistory()
        refreshFileHistoryList()

        // 缩略图在后台生成（要解码大图，放主线程会卡），生成完再刷一次列表
        if (localPath.isNotEmpty() && fileHistory.firstOrNull()?.thumb.isNullOrEmpty()) {
            lifecycleScope.launch(Dispatchers.IO) {
                val thumb = makeHistoryThumb(localPath)
                if (thumb.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        val idx = fileHistory.indexOfFirst { it.text == text && it.direction == direction }
                        if (idx >= 0) {
                            fileHistory[idx] = fileHistory[idx].copy(thumb = thumb)
                            saveFileHistory()
                            refreshFileHistoryList()
                        }
                    }
                }
            }
        }
    }

    /** 刷新文件传输历史 ListView（缩略图 + 成功/失败标记 + 单击打开 + 长按重传） */
    internal fun MainActivity.refreshFileHistoryList() {
        val v = pageCache[1] ?: return
        val list = v.findViewById<ListView>(R.id.fileHistoryList) ?: return
        if (fileHistory.isEmpty()) {
            list.adapter = null
            return
        }

        // 缩略图解码结果缓存复用字段级 thumbCache（跨刷新存活），这里不再建局部 Map。

        list.adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = fileHistory.size
            override fun getItem(position: Int): Any = fileHistory[position]
            override fun getItemId(position: Int) = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup?): View {
                val row = convertView
                    ?: layoutInflater.inflate(R.layout.item_file_history, parent, false)
                val item = fileHistory.getOrNull(position) ?: return row
                val time = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(item.time))

                row.findViewById<TextView>(R.id.histTitle)?.text = item.text
                row.findViewById<TextView>(R.id.histSub)?.text =
                    "[${item.direction}] $time" + if (item.success) "" else " · 未完成"
                val status = row.findViewById<TextView>(R.id.histStatus)
                status?.text = if (item.success) "✓" else "✗"
                status?.setTextColor(
                    if (item.success) 0xFF7BD88F.toInt() else 0xFFF2B8B5.toInt()
                )

                val img = row.findViewById<android.widget.ImageView>(R.id.histThumb)
                if (img != null) {
                    // 缓存键：优先用已记录的缩略图名，否则用本地路径（现场生成）
                    val cacheKey = if (item.thumb.isNotEmpty()) item.thumb else "lazy:${item.localPath}"
                    val cached = thumbCache[cacheKey]
                    if (cached != null) {
                        img.setImageBitmap(cached)
                    } else {
                        // ⚠️ 之前这里先 setImageDrawable(null) 再同步解码：
                        // 复用行被清空、解码又还没完成的那一帧就是**空白格** ——
                        // 也就是用户报的「缩略图失常消失，即使文件还在」。
                        // 现在：先放稳定的占位底色，命中缓存直接设图；
                        // 没命中就走后台生成，好了再回主线程刷新这一行。
                        // 先放「类型缩略图」：生成中时它是占位，生成失败就停在它上面
                        // （2026-10-20 用户要求：无法加载预览时显示缩略图，别留空白格）
                        img.setImageBitmap(null)
                        img.setImageDrawable(thumbFallback(item.localPath.ifEmpty { item.thumb }))
                        requestHistoryThumb(item, cacheKey)
                    }
                }
                return row
            }
        }

        // 单击：打开这份文件
        list.onItemClickListener = android.widget.AdapterView.OnItemClickListener { _, _, pos, _ ->
            fileHistory.getOrNull(pos)?.let { openHistoryFile(it) }
        }

        // 长按：重新下载 / 重新上传 / 删除记录
        list.setOnItemLongClickListener { _, _, pos, _ ->
            fileHistory.getOrNull(pos)?.let { showHistoryItemMenu(it) }
            true
        }
    }

    /**
     * 后台生成某条历史的缩略图，生成完回主线程刷新列表。
     *
     * 之前是在 [android.widget.ListView.getView] 里同步解码的 —— 读盘 + 解大图都在主线程，
     * 一次几十到几百毫秒，滑动和刷新时上一帧的图已经被清掉、新图还没设上，
     * 那一格就白着（用户报的「缩略图失常消失」）。这里挪到后台线程，
     * 并用 [thumbPending] 保证同一张图不会重复起线程。
     */
    internal fun MainActivity.requestHistoryThumb(item: FileHistoryItem, cacheKey: String) {
        if (item.localPath.isEmpty()) return
        if (cacheKey in thumbCache) return
        if (!thumbPending.add(cacheKey)) return
        lifecycleScope.launch(Dispatchers.IO) {
            // 已记了名字的先试读缓存（cacheDir 可能被系统回收，读不到再重新生成）
            val bmp = if (item.thumb.isNotEmpty()) {
                loadHistoryThumb(item.thumb) ?: loadOrMakeThumb(item)
            } else {
                loadOrMakeThumb(item)
            }
            val finalKey = if (item.thumb.isNotEmpty()) item.thumb else cacheKey
            withContext(Dispatchers.Main) {
                thumbPending.remove(cacheKey)
                if (bmp != null) {
                    thumbCache[finalKey] = bmp
                    thumbCache[cacheKey] = bmp
                    refreshFileHistoryList()
                } else {
                    // 非图片 / 生成失败：记一个 null，免得每次滚动都重试一遍
                    thumbCache[cacheKey] = null
                }
            }
        }
    }

    internal fun MainActivity.mimeOfName(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
    }

    internal fun MainActivity.openLocalFile(f: File) {
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this, "$packageName.fileprovider", f
            )
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeOfName(f.name))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (e: Exception) {
            Toast.makeText(this, "没有可打开该文件的应用（${e.message}）", Toast.LENGTH_SHORT).show()
        }
    }

    /** 打开一条历史记录对应的文件：本地路径优先，其次系统 Download 里已发布的那份 */
    internal fun MainActivity.openHistoryFile(item: FileHistoryItem) {
        val local = item.localPath.takeIf { it.isNotEmpty() }?.let { File(it) }
        if (local != null && local.exists()) {
            openLocalFile(local)
            return
        }
        val pubUri = ConnectionManager.findPublicDownloadUri(item.text)
        if (pubUri != null) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(pubUri, mimeOfName(item.text))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (e: Exception) {
                Toast.makeText(this, "无法打开文件: ${e.message}", Toast.LENGTH_SHORT).show()
            }
            return
        }
        Toast.makeText(this, "文件不存在（可能已被删除或移动）", Toast.LENGTH_SHORT).show()
    }

    /** 长按历史记录：按方向给出可用的操作 */
    internal fun MainActivity.showHistoryItemMenu(item: FileHistoryItem) {
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        if (item.direction == "接收" && item.pcPath.isNotEmpty()) {
            labels.add("重新下载")
            actions.add {
                ConnectionManager.requestPcFile(item.pcPath, openAfter = false)
                Toast.makeText(this, "正在重新下载 ${item.text}…", Toast.LENGTH_SHORT).show()
            }
        }
        val local = item.localPath.takeIf { it.isNotEmpty() }?.let { File(it) }
        if (local != null && local.exists()) {
            labels.add("重新上传")
            actions.add {
                ConnectionManager.sendFile(local)
                Toast.makeText(this, "正在重新上传 ${item.text}…", Toast.LENGTH_SHORT).show()
            }
            labels.add("打开")
            actions.add { openLocalFile(local) }
        }
        labels.add("删除这条记录")
        actions.add {
            fileHistory.remove(item)
            saveFileHistory()
            refreshFileHistoryList()
        }

        AlertDialog.Builder(this)
            .setTitle(item.text)
            .setItems(labels.toTypedArray()) { _, which -> actions.getOrNull(which)?.invoke() }
            .show()
    }

    /** 重置文件传输界面到初始空闲状态 */
    internal fun MainActivity.resetFileTransferUi(v: View) {
        v.findViewById<TextView>(R.id.fileNameText)?.text = "等待传输..."
        v.findViewById<ProgressBar>(R.id.fileProgress)?.progress = 0
        v.findViewById<TextView>(R.id.fileProgressText)?.text = ""
        v.findViewById<TextView>(R.id.fileSpeedText)?.text = ""
        v.findViewById<Button>(R.id.cancelFileBtn)?.isEnabled = false
        v.findViewById<Button>(R.id.pauseFileBtn)?.isEnabled = false
        v.findViewById<Button>(R.id.pauseFileBtn)?.text = "暂停"
        v.findViewById<Button>(R.id.selectFileBtn)?.isEnabled = true
        v.findViewById<Button>(R.id.doneFileBtn)?.isEnabled = false
        v.findViewById<Button>(R.id.doneFileBtn)?.visibility = View.GONE
        v.findViewById<Button>(R.id.doneFileBtn)?.text = "完成"
        v.findViewById<LinearLayout>(R.id.fileProgressContainer)?.visibility = View.GONE
        v.findViewById<LinearLayout>(R.id.fileTransferBtnContainer)?.visibility = View.GONE
    }

    @Suppress("DEPRECATION")
    internal fun MainActivity.getFilesView(): View {
        val v = LayoutInflater.from(this).inflate(R.layout.page_files, null)
        v.findViewById<Button>(R.id.selectFileBtn)?.applyDarkTheme(primary = true)
        v.findViewById<Button>(R.id.pauseFileBtn)?.applyDarkTheme()
        v.findViewById<Button>(R.id.cancelFileBtn)?.applyDarkTheme()
        v.findViewById<Button>(R.id.doneFileBtn)?.applyDarkTheme()

        // 「自动接收」开关已挪到「设置」页（2026-10-20 用户要求），见 _setupSettingsPage()

        // 首次进入时从 SharedPreferences 加载历史
        if (fileHistory.isEmpty()) loadFileHistory()
        v.post { refreshFileHistoryList() }

        v.findViewById<Button>(R.id.selectFileBtn)?.setOnClickListener {
            val intent = Intent(Intent.ACTION_GET_CONTENT)
            intent.type = "*/*"
            startActivityForResult(Intent.createChooser(intent, "选择文件"), SELECT_FILE_CODE)
        }

        v.findViewById<Button>(R.id.pauseFileBtn)?.setOnClickListener {
            val btn = v.findViewById<Button>(R.id.pauseFileBtn) ?: return@setOnClickListener
            if (btn.text.toString() == "暂停") {
                // 暂停：中断当前传输并通知 PC
                ConnectionManager.pauseTransfer()
                btn.text = "继续"
                v.findViewById<TextView>(R.id.fileSpeedText)?.text = "已暂停"
            } else {
                // 继续：通知 PC resume 并重新发起传输（从头重发）
                ConnectionManager.resumeTransfer()
                btn.text = "暂停"
                v.findViewById<TextView>(R.id.fileSpeedText)?.text = "继续传输..."
            }
        }

        v.findViewById<Button>(R.id.cancelFileBtn)?.setOnClickListener {
            cancelFileTransferFromUi(v)
        }

        v.findViewById<Button>(R.id.doneFileBtn)?.setOnClickListener {
            // "完成" 按钮：将当前传输记录追加到历史并重置界面
            val v2 = pageCache[1] ?: return@setOnClickListener
            val name = v2.findViewById<TextView>(R.id.fileNameText)?.text?.toString() ?: ""
            if (name.isNotEmpty() && name != "等待传输..." && name != "已取消") {
                val direction = if (name.startsWith("发送") || name.startsWith("已发送")) "发送" else "接收"
                val record = name.removePrefix("发送中: ").removePrefix("接收中: ")
                addFileHistory(record, direction)
            }
            resetFileTransferUi(v2)
        }

        // 页面创建时恢复当前传输状态（用户可能在其他页面时传输已开始）
        val currentProgress = ConnectionManager.fileTransferProgress.value
        if (currentProgress != null) {
            v.findViewById<LinearLayout>(R.id.fileProgressContainer)?.visibility = View.VISIBLE
            v.findViewById<LinearLayout>(R.id.fileTransferBtnContainer)?.visibility = View.VISIBLE
            v.findViewById<TextView>(R.id.fileNameText)?.text = currentProgress.fileName
            val pct = if (currentProgress.total > 0) ((currentProgress.sent * 100) / currentProgress.total).toInt() else 0
            v.findViewById<ProgressBar>(R.id.fileProgress)?.progress = pct
            v.findViewById<Button>(R.id.cancelFileBtn)?.isEnabled = true
            v.findViewById<Button>(R.id.pauseFileBtn)?.isEnabled = true
            v.findViewById<Button>(R.id.selectFileBtn)?.isEnabled = false
            v.findViewById<Button>(R.id.doneFileBtn)?.visibility = View.GONE
            v.findViewById<Button>(R.id.doneFileBtn)?.isEnabled = false
            val dirText = if (currentProgress.receiving) "接收中" else "发送中"
            v.findViewById<TextView>(R.id.fileNameText)?.text = "$dirText: ${currentProgress.fileName}"
            fun fmtSize(b: Long): String = when {
                b >= 1024L * 1024 * 1024 -> "%.2f GB".format(b / (1024.0 * 1024 * 1024))
                b >= 1024L * 1024 -> "%.1f MB".format(b / (1024.0 * 1024))
                b >= 1024L -> "%.0f KB".format(b / 1024.0)
                else -> "$b B"
            }
            v.findViewById<TextView>(R.id.fileProgressText)?.text = "${fmtSize(currentProgress.sent)} / ${fmtSize(currentProgress.total)}"
        }

        // 注意：传输完成写历史 + 「下载并打开」的自动打开，都放在 setupFlows() 里全局监听。
        // 以前写在这里（文件传输页创建时才注册）—— 用户没打开过该页时收文件不会进历史，
        // 表现就是"在远程控制里点了截图、传输完成了，但文件传输页的历史里没有"。

        // S4: 监听待用户确认接收的文件，显示"开始下载"按钮
        lifecycleScope.launch {
            ConnectionManager.pendingFileReceive.collect { pending ->
                val v2 = pageCache[1] ?: return@collect
                if (pending == null) {
                    // 待确认状态被清除（已开始下载/已取消/已断开）：恢复默认界面
                    resetFileTransferUi(v2)
                    return@collect
                }
                renderPendingFileReceive(v2, pending)
            }
        }
        // 页面创建时同步恢复：进程被杀后从持久化/内存恢复待确认文件，无需等待 SharedFlow replay
        ConnectionManager.getPendingFileTransfer()?.let { renderPendingFileReceive(v, it) }

        return v
    }

    /**
     * 渲染"待确认接收"界面：显示文件名 + "开始下载"/"取消"按钮
     */
    internal fun MainActivity.renderPendingFileReceive(v2: View, pending: ConnectionManager.PendingFileTransfer) {
        v2.findViewById<TextView>(R.id.fileNameText)?.text = pending.fileName
        v2.findViewById<LinearLayout>(R.id.fileProgressContainer)?.visibility = View.VISIBLE
        v2.findViewById<LinearLayout>(R.id.fileTransferBtnContainer)?.visibility = View.VISIBLE
        v2.findViewById<ProgressBar>(R.id.fileProgress)?.progress = 0
        v2.findViewById<TextView>(R.id.fileProgressText)?.text = "待确认下载"
        v2.findViewById<TextView>(R.id.fileSpeedText)?.text = ""
        v2.findViewById<Button>(R.id.selectFileBtn)?.isEnabled = false
        v2.findViewById<Button>(R.id.pauseFileBtn)?.isEnabled = false
        v2.findViewById<Button>(R.id.cancelFileBtn)?.isEnabled = true
        v2.findViewById<Button>(R.id.cancelFileBtn)?.text = "取消"
        // 将"完成"按钮改为"开始下载"
        v2.findViewById<Button>(R.id.doneFileBtn)?.text = "开始下载"
        v2.findViewById<Button>(R.id.doneFileBtn)?.visibility = View.VISIBLE
        v2.findViewById<Button>(R.id.doneFileBtn)?.isEnabled = true
        // 重新绑定"开始下载"按钮点击事件
        v2.findViewById<Button>(R.id.doneFileBtn)?.setOnClickListener {
            ConnectionManager.startFileDownloadFromNotification(pending.fileId, pending.fileName, pending.fileSize)
            v2.findViewById<Button>(R.id.doneFileBtn)?.visibility = View.GONE
            v2.findViewById<Button>(R.id.doneFileBtn)?.isEnabled = false
            v2.findViewById<TextView>(R.id.fileProgressText)?.text = "下载中..."
        }
        // "取消"按钮点击：取消待接收（与通知里的取消同一套逻辑）
        v2.findViewById<Button>(R.id.cancelFileBtn)?.setOnClickListener {
            cancelFileTransferFromUi(v2, "已取消接收")
        }
    }

    /**
     * 文件传输页「取消」按钮的唯一实现：软件内按钮 与「待确认接收」态都走这里。
     *
     * 之前的坑：renderPendingFileReceive 把取消按钮改绑成"只移除通知"，
     * 而点「开始下载」后这个绑定不会被还原 —— 于是下载中途在软件里点取消什么都没发生
     * （通知里的取消却正常，因为它走 FileTransferReceiver → cancelTransfer）。
     * 两处统一调用本函数即可。
     */
    internal fun MainActivity.cancelFileTransferFromUi(v: View, tip: String = "文件传输已取消") {
        val self: MainActivity = this
        ConnectionManager.cancelTransfer()   // 置位 + 通知 PC + 断连接 + 收尾 + 移除通知
        android.widget.Toast.makeText(self, tip, android.widget.Toast.LENGTH_SHORT).show()
        resetFileTransferUi(v)
        v.findViewById<TextView>(R.id.fileNameText)?.text = "已取消"
    }

    // ============================== 遥控 ==============================

    internal fun MainActivity.showConfirmDialog(title: String, message: String, onConfirm: () -> Unit) {
        // 需求：弹窗必须跟随当前主题。平台 android.app.AlertDialog 走系统对话框主题，
        // 在 M3 下按钮/文字色不跟主题走 —— 统一换成 MaterialAlertDialogBuilder。
        com.google.android.material.dialog.MaterialAlertDialogBuilder(
            this, com.google.android.material.R.style.ThemeOverlay_Material3_MaterialAlertDialog
        )
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("确定") { _, _ -> onConfirm() }
            .setNegativeButton("取消", null)
            .show()
    }

    internal fun MainActivity.showInputDialog(title: String, hint: String, initial: String, onConfirm: (String) -> Unit) {
        val input = EditText(this)
        input.setText(initial)
        input.hint = hint
        input.setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
        input.setHintTextColor(resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
        com.google.android.material.dialog.MaterialAlertDialogBuilder(
            this, com.google.android.material.R.style.ThemeOverlay_Material3_MaterialAlertDialog
        )
            .setTitle(title)
            .setView(input)
            .setPositiveButton("确定") { _, _ -> onConfirm(input.text.toString()) }
            .setNegativeButton("取消", null)
            .show()
    }

    internal fun MainActivity.showInfoDialog(title: String, message: String) {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(
            this, com.google.android.material.R.style.ThemeOverlay_Material3_MaterialAlertDialog
        )
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("确定", null)
            .show()
    }

    internal fun MainActivity.getFileManagerView(): View {
        val self: MainActivity = this
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(resolveAttrColor(android.R.attr.colorBackground))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        // 标题
        val title = TextView(this).apply {
            text = "远程文件管理"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 20f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(title)

        // 汇总当前文件列表供操作菜单使用（磁盘视图时不适用）
        var currentPcFiles = mutableListOf<ConnectionManager.PcFileInfo>()

        // 路径栏：上级 / 刷新 / 排序 / 操作（默认禁用）
        val pathRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            roundedBg(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh))
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val btnUp = Button(this).apply {
            text = "上级"
            applyDarkTheme()
        }
        val btnRefresh = Button(this).apply {
            text = "刷新"
            applyDarkTheme()
        }
        val btnSort = Button(this).apply {
            text = "排序"
            applyDarkTheme()
        }
        val btnOp = Button(this).apply {
            text = "操作"
            applyDarkTheme(primary = true)
            isEnabled = false
        }
        val pathTv = TextView(this).apply {
            id = R.id.fmPath
            text = pcCurPath
            setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            textSize = 12f
            setPadding(dp(8), 0, dp(8), 0)
            gravity = Gravity.CENTER_VERTICAL
        }
        pathRow.addView(btnUp, LinearLayout.LayoutParams(dp(60), dp(40)))
        pathRow.addView(btnRefresh, LinearLayout.LayoutParams(dp(60), dp(40)))
        pathRow.addView(btnSort, LinearLayout.LayoutParams(dp(60), dp(40)))
        pathRow.addView(btnOp, LinearLayout.LayoutParams(dp(60), dp(40)))
        pathRow.addView(pathTv, LinearLayout.LayoutParams(0, dp(40), 1f))
        root.addView(pathRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) })

        // 文件列表（单击目录进入、单击文件弹出操作菜单；已按需求去掉多选框）
        val list = ListView(this)
        val empty = TextView(this).apply {
            id = R.id.fmEmpty
            text = "暂无内容"
            setTextColor(resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            textSize = 13f
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        root.addView(list, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0
        ).apply { weight = 1f })
        root.addView(empty)

        var sortMode = 0 // 0=名称, 1=大小, 2=修改时间

        fun applySort(): List<ConnectionManager.PcFileInfo> {
            val cmp = when (sortMode) {
                1 -> compareBy<ConnectionManager.PcFileInfo> { !it.isDir }.thenByDescending { it.size }
                2 -> compareBy<ConnectionManager.PcFileInfo> { !it.isDir }.thenByDescending { it.modified }
                else -> compareBy<ConnectionManager.PcFileInfo> { !it.isDir }.thenBy { it.name.lowercase() }
            }
            return currentPcFiles.sortedWith(cmp)
        }

        // 多选已移除：批量「操作」按钮不再需要，隐藏（单击文件直接弹单项操作菜单）
        btnOp.visibility = View.GONE

        fun renderPcList(files: List<ConnectionManager.PcFileInfo>) {
            if (files.isEmpty()) {
                empty.visibility = View.VISIBLE
                empty.text = "空目录"
                list.adapter = null
                return
            }
            empty.visibility = View.GONE
            // 自定义行：图标 + 名称 + 大小，文字色跟随主题。
            list.adapter = object : android.widget.BaseAdapter() {
                override fun getCount() = files.size
                override fun getItem(position: Int): Any = files[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup?): View {
                    val f = files[position]
                    val row = android.widget.LinearLayout(self).apply {
                        orientation = android.widget.LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(8), dp(10), dp(8), dp(10))
                    }
                    val iv = android.widget.ImageView(self).apply {
                        setImageResource(fileIconRes(f.name, f.isDir))
                        setColorFilter(resolveAttrColor(android.R.attr.textColorPrimary))
                    }
                    row.addView(iv, android.widget.LinearLayout.LayoutParams(dp(24), dp(24)))
                    val tv = TextView(self).apply {
                        text = if (f.isDir) "${f.name}/" else f.name
                        textSize = 14f
                        setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
                        setPadding(dp(10), 0, 0, 0)
                    }
                    row.addView(tv, android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    val sz = TextView(self).apply {
                        text = if (f.isDir) "目录" else formatSize(f.size)
                        textSize = 12f
                        setTextColor(resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
                    }
                    row.addView(sz)
                    return row
                }
            }
        }

        // 电脑文件浏览逻辑
        fun refreshPcFiles() {
            pcInDrives = false
            pathTv.text = pcCurPath
            empty.visibility = View.VISIBLE
            empty.text = "正在加载..."
            list.adapter = null
            ConnectionManager.fetchPcFiles(pcCurPath) { files, _ ->
                currentPcFiles = files.toMutableList()
                renderPcList(applySort())
            }
        }

        fun refreshPcDrives() {
            pcInDrives = true
            pathTv.text = "我的电脑"
            currentPcFiles = mutableListOf<ConnectionManager.PcFileInfo>()
            empty.visibility = View.VISIBLE
            empty.text = "正在加载磁盘列表..."
            list.adapter = null
            ConnectionManager.fetchPcDrives { drives ->
                currentPcDrives = drives
                if (drives.isEmpty()) {
                    empty.visibility = View.VISIBLE
                    empty.text = "未获取到磁盘信息"
                    list.adapter = null
                } else {
                    empty.visibility = View.GONE
                    val displays = drives.map {
                        // 走 FTP 拿不到容量（total=0）时只显示盘符，别显示"总计 0.0 GB"误导人
                        if (it.total > 0) {
                            val totalGb = it.total / (1024.0 * 1024.0 * 1024.0)
                            val freeGb = it.free / (1024.0 * 1024.0 * 1024.0)
                            "${it.name}  [磁盘]\n总计: %.1f GB  可用: %.1f GB".format(totalGb, freeGb)
                        } else {
                            "${it.name}  [磁盘]"
                        }
                    }
                    list.adapter = ArrayAdapter(this, R.layout.item_simple_list, displays)
                    // 注意：这里**不要**再设 list.onItemClickListener。
                    // 列表的点击统一由下方那个处理器负责（按 pcInDrives 分支 + 越界保护）。
                    // 曾经在此处又设了一个直接用 drives[pos] 的监听器，它会覆盖统一处理器；
                    // 而 refreshPcFiles() 又不会把它清掉 → 在文件列表里点第 N 行时拿 N 去索引
                    // 磁盘数组，直接 IndexOutOfBoundsException 闪退（Index: 5, Size: 5）。
                }
            }
        }

        // 排序菜单
        btnSort.setOnClickListener {
            val sorted = applySort()
            renderPcList(sorted)
            sortMode = (sortMode + 1) % 3
            val label = when (sortMode) { 1 -> "按大小" 2 -> "按修改时间" else -> "按名称" }
            Toast.makeText(this, "排序: $label", Toast.LENGTH_SHORT).show()
        }

        // 单个文件的弹出操作菜单（原批量「操作」菜单改为此处，随点随弹）
        fun showPcFileMenu(file: ConnectionManager.PcFileInfo) {
            val sel = listOf(file)
            val destDir = pcCurPath

            // 锚点挂在列表上：btnOp 已经 setVisibility(GONE)，拿一个隐藏控件当锚点
            // 在部分 ROM 上会让弹窗位置错乱甚至弹不出来
            val popup = android.widget.PopupMenu(this, list)
            popup.menu.add("打开（下载后自动打开）")
            popup.menu.add("下载")
            popup.menu.add("删除")
            popup.menu.add("重命名")
            popup.menu.add("属性")
            popup.menu.add("复制到")
            popup.setOnMenuItemClickListener { item ->
                val label = item.title.toString()
                when (label) {
                    "打开（下载后自动打开）" -> {
                        val f = sel.firstOrNull() ?: return@setOnMenuItemClickListener true
                        val filePath = pcCurPath.trimEnd('\\') + "\\" + f.name
                        pendingPcPaths[f.name] = filePath   // 记下电脑侧路径，供历史「重新下载」
                        // 走文件传输通道：有进度、进传输历史、收完自动用系统默认应用打开
                        ConnectionManager.requestPcFile(filePath, openAfter = true)
                        Toast.makeText(self, "正在从电脑接收 ${f.name}…", Toast.LENGTH_SHORT).show()
                    }
                    "下载" -> {
                        sel.forEach {
                            val p = pcCurPath.trimEnd('\\') + "\\" + it.name
                            pendingPcPaths[it.name] = p
                            ConnectionManager.requestPcFile(p)
                        }
                        Toast.makeText(self, "正在从电脑接收 ${sel.size} 个文件…", Toast.LENGTH_SHORT).show()
                    }
                    "删除" -> {
                        val names = sel.joinToString("、") { it.name }
                        showConfirmDialog("删除", "确定删除选中的 ${sel.size} 项？\n$names") {
                            sel.forEach {
                                ConnectionManager.pcFileDelete(pcCurPath.trimEnd('\\') + "\\" + it.name) { ok, msg ->
                                    runOnUiThread {
                                        if (!ok) Toast.makeText(self, "删除失败: $msg", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                            refreshPcFiles()
                        }
                    }
                    "重命名" -> {
                        val f = sel.firstOrNull() ?: return@setOnMenuItemClickListener true
                        showInputDialog("重命名", "输入新名称", f.name) { newName ->
                            if (newName.isNotBlank() && newName != f.name) {
                                ConnectionManager.pcFileRename(pcCurPath.trimEnd('\\') + "\\" + f.name, newName) { ok, msg ->
                                    runOnUiThread {
                                        Toast.makeText(self, if (ok) "重命名成功" else "重命名失败: $msg", Toast.LENGTH_SHORT).show()
                                        refreshPcFiles()
                                    }
                                }
                            }
                        }
                    }
                    "属性" -> {
                        val f = sel.firstOrNull() ?: return@setOnMenuItemClickListener true
                        ConnectionManager.pcFileInfo(pcCurPath.trimEnd('\\') + "\\" + f.name) { info ->
                            runOnUiThread {
                                if (info == null) {
                                    Toast.makeText(self, "获取属性失败", Toast.LENGTH_SHORT).show()
                                } else {
                                    val type = if (info["is_dir"] == "true") "文件夹" else (if (info["ext"].isNullOrEmpty()) "文件" else info["ext"] + " 文件")
                                    val sizeStr = if (info["is_dir"] == "true") "-" else formatSize(info["size"]?.toLongOrNull() ?: 0L)
                                    val ctime = info["created"]?.toLongOrNull()?.let { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(it * 1000)) } ?: "-"
                                    val mtime = info["modified"]?.toLongOrNull()?.let { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(it * 1000)) } ?: "-"
                                    val content = "名称: ${info["name"]}\n类型: $type\n大小: $sizeStr\n创建时间: $ctime\n修改时间: $mtime"
                                    showInfoDialog("属性", content)
                                }
                            }
                        }
                    }
                    "复制到" -> {
                        // 弹出目录输入（以当前目录为默认目标）
                        showInputDialog("复制到", "输入目标目录", destDir) { input ->
                            val target = input.ifBlank { destDir }
                            sel.forEach {
                                ConnectionManager.pcFileCopy(pcCurPath.trimEnd('\\') + "\\" + it.name, target) { ok, msg ->
                                    runOnUiThread {
                                        if (!ok) Toast.makeText(self, "复制失败: $msg", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        }
                    }
                }
                true
            }
            popup.show()
        }

        // 列表点击：目录进入，文件弹出单项操作菜单（多选模式已移除）
        list.onItemClickListener = android.widget.AdapterView.OnItemClickListener { _, _, pos, _ ->
            if (pcInDrives) {
                if (currentPcDrives.isNotEmpty() && pos < currentPcDrives.size) {
                    pcCurPath = currentPcDrives[pos].name
                    pcInDrives = false
                    refreshPcFiles()
                }
                return@OnItemClickListener
            }
            val sorted = applySort()
            if (pos < sorted.size) {
                val f = sorted[pos]
                if (f.isDir) {
                    pcCurPath = pcCurPath.trimEnd('\\') + "\\" + f.name
                    refreshPcFiles()
                } else {
                    showPcFileMenu(f)
                }
            }
        }

        // 返回上一级：按钮和**系统返回键**共用这一套逻辑。
        // 返回 true 表示已在本页内处理完（系统返回键不该退出页面）。
        fun goUpOneLevel(): Boolean {
            if (pcInDrives) return false      // 已在"我的电脑"，交给默认返回（回首页）
            val trimmed = pcCurPath.trimEnd('\\', '/')
            if (trimmed.length <= 3 && trimmed.isNotEmpty() && trimmed[1] == ':') {
                refreshPcDrives()
                return true
            }
            val lastSlash = trimmed.lastIndexOf('\\')
            val parent = when {
                lastSlash > 2 -> trimmed.substring(0, lastSlash)
                lastSlash == 2 -> trimmed.substring(0, 3)
                else -> null
            }
            if (parent != null) {
                pcCurPath = parent
                refreshPcFiles()
            } else {
                refreshPcDrives()
            }
            return true
        }
        pcNavUpAction = { goUpOneLevel() }

        // 上级
        btnUp.setOnClickListener { goUpOneLevel() }

        // 刷新
        btnRefresh.setOnClickListener {
            if (pcInDrives) refreshPcDrives() else refreshPcFiles()
        }

        // 初始加载
        list.post { refreshPcDrives() }
        return root
    }

    /**
     * 文件类型 -> 简单符号图标资源（与主页图标同一套线性风格）。
     * 原来的 emoji 图标在不同 ROM 上渲染差异极大、还带彩色，和全局风格冲突。
     */
    internal fun MainActivity.fileIconRes(name: String, isDir: Boolean): Int {
        if (isDir) return R.drawable.ic_ph_folder
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "apk" -> R.drawable.ic_ph_apk
            "zip", "rar", "7z" -> R.drawable.ic_ph_zip
            "jpg", "jpeg", "png", "gif", "bmp", "webp" -> R.drawable.ic_ph_image
            "mp4", "avi", "mkv", "mov" -> R.drawable.ic_ph_video
            "mp3", "wav", "flac", "aac", "ogg" -> R.drawable.ic_ph_audio
            "txt", "log", "md", "pdf", "doc", "docx", "xls", "xlsx" -> R.drawable.ic_ph_doc
            else -> R.drawable.ic_ph_file
        }
    }

    internal fun MainActivity.formatSize(bytes: Long): String {
        return when {
            bytes >= 1024 * 1024 * 1024 -> "%.1f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
            bytes >= 1024 -> "%d KB".format(bytes / 1024)
            else -> "$bytes B"
        }
    }

    /**
     * 打开刚接收完的文件（「下载并打开」用）。
     *
     * 关键点：**类型要从文件名后缀推**。以前是 FTP 直连下载、MIME 写死成
     * application/octet-stream，系统因此找不到合适应用，只能弹一堆无关选项。
     */
    internal fun MainActivity.openReceivedFile(uri: android.net.Uri) {
        try {
            val name = uri.lastPathSegment ?: ""
            val ext = name.substringAfterLast('.', "").lowercase()
            val mime = android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(ext) ?: "*/*"
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "没有可打开该文件的应用（${e.message}）", Toast.LENGTH_SHORT).show()
        }
    }

    // ============================== APK 安装 ==============================

    @Suppress("DEPRECATION")
    internal fun MainActivity.getApkInstallView(): View {
        val v = LayoutInflater.from(this).inflate(R.layout.page_apk_install, null)
        v.findViewById<Button>(R.id.btnApkPick)?.applyDarkTheme(primary = true)
        v.findViewById<Button>(R.id.btnApkInstallLast)?.applyDarkTheme()
        val list = v.findViewById<ListView>(R.id.apkList)
        val empty = v.findViewById<TextView>(R.id.apkEmpty)

        v.findViewById<Button>(R.id.btnApkPick)?.setOnClickListener {
            val intent = Intent(Intent.ACTION_GET_CONTENT)
            intent.type = "application/vnd.android.package-archive"
            startActivityForResult(Intent.createChooser(intent, "选择 APK"), SELECT_APK_CODE)
        }
        v.findViewById<Button>(R.id.btnApkInstallLast)?.setOnClickListener {
            val dir = File(getExternalFilesDir(null), "Received")
            val apk = dir.listFiles { f -> f.name.endsWith(".apk") }
                ?.sortedByDescending { it.lastModified() }?.firstOrNull()
            if (apk != null) {
                installApk(apk)
            } else {
                Toast.makeText(this, "暂无接收的 APK", Toast.LENGTH_SHORT).show()
            }
        }
        // 列出已接收的 APK
        val dir = File(getExternalFilesDir(null), "Received")
        val apks = dir.listFiles { f -> f.name.endsWith(".apk") }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
        if (apks.isEmpty()) {
            empty.visibility = View.VISIBLE
            list.adapter = null
        } else {
            empty.visibility = View.GONE
            val names = apks.map { "${it.name}\n${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(it.lastModified()))}" }
            list.adapter = ArrayAdapter(this, R.layout.item_simple_list, names)
            list.onItemClickListener = android.widget.AdapterView.OnItemClickListener { _, _, pos, _ ->
                installApk(apks[pos])
            }
        }
        return v
    }

    internal fun MainActivity.installApk(file: File) {
        try {
            val intent = Intent(Intent.ACTION_VIEW)
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this, "$packageName.fileprovider", file
            )
            intent.setDataAndType(uri, "application/vnd.android.package-archive")
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "无法安装 APK: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    // ============================== 应用管理 ==============================

    internal fun MainActivity.getAppManagerView(): View {
        val v = LayoutInflater.from(this).inflate(R.layout.page_app_manager, null)
        v.findViewById<Button>(R.id.btnAppRefresh)?.applyDarkTheme(primary = true)
        val list = v.findViewById<ListView>(R.id.appList)
        val empty = v.findViewById<TextView>(R.id.appEmpty)
        val filter = v.findViewById<EditText>(R.id.appFilter)

        fun refresh() {
            val pm = packageManager
            val infos = pm.getInstalledApplications(0).sortedBy {
                pm.getApplicationLabel(it).toString().lowercase()
            }
            val q = filter.text?.toString()?.lowercase() ?: ""
            val filtered = infos.filter {
                q.isEmpty() ||
                pm.getApplicationLabel(it).toString().lowercase().contains(q) ||
                it.packageName.lowercase().contains(q)
            }
            if (filtered.isEmpty()) {
                empty.visibility = View.VISIBLE
                list.adapter = null
            } else {
                empty.visibility = View.GONE
                val displays = filtered.map {
                    val label = pm.getApplicationLabel(it).toString()
                    val sys = if ((it.flags and ApplicationInfo.FLAG_SYSTEM) != 0) "[系统]" else ""
                    "$label $sys\n${it.packageName}"
                }
                list.adapter = ArrayAdapter(this, R.layout.item_simple_list, displays)
                list.onItemLongClickListener = android.widget.AdapterView.OnItemLongClickListener { _, _, pos, _ ->
                    val pkg = filtered[pos].packageName
                    val intent = Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg"))
                    startActivity(intent)
                    true
                }
            }
        }
        v.findViewById<Button>(R.id.btnAppRefresh)?.setOnClickListener { refresh() }
        filter.setOnEditorActionListener { _, _, _ -> refresh(); true }
        list.post { refresh() }
        return v
    }

    // ============================== 电源管理 ==============================
