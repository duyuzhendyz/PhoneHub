package com.ph.mirror

import android.content.Context
import android.os.Build
import android.os.Environment
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 投屏测试 App 的**完整落盘日志**。
 *
 * 设计目标（2026-10-21 用户要求「超级详细完整的日志保存机制，方便查阅」）：
 *  · `Log.i/w/e` 之外**每一行都同时写文件**，不依赖 logcat（手机上没法看 logcat）；
 *  · 位置对用户友好：`/sdcard/Android/data/com.ph.mirror/files/logs/mirror_YYYYMMDD.log`
 *    （这个目录任何文件管理器都能进，`adb pull` 也直接能拉）；
 *  · 一键导出到 `/sdcard/Download/PhoneHubMirror/`，手机上的文件管理器/微信都能发出来；
 *  · 自动轮转：单文件超过 [MAX_FILE_BYTES] 就改名 `.1`，只保留 [KEEP_DAYS] 天；
 *  · 捕获未处理异常（崩溃也留证据）；
 *  · 记录设备/版本等环境信息，方便对照。
 *
 * ⚠️ 本类必须在 `Application` 或 Service `onCreate` 阶段 [init]，否则早期日志会丢。
 */
object MirrorLog {

    private const val TAG = "MirrorLog"

    /** 单文件上限 20MB，超过就轮转（投屏详细日志很吃空间）。 */
    private const val MAX_FILE_BYTES = 20L * 1024 * 1024

    /** 日志保留天数。 */
    private const val KEEP_DAYS = 7

    /** 目录名：外部私有目录下的子目录，免存储权限。 */
    private const val DIR_NAME = "logs"

    private val fileFmt = SimpleDateFormat("yyyyMMdd", Locale.US)
    private val lineFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile
    private var logDir: File? = null

    @Volatile
    private var ready = false

    private val lock = Any()

    // ---------------------------------------------------------------- 初始化

    /** 初始化日志系统（幂等）。 */
    @Synchronized
    fun init(context: Context) {
        if (ready) return
        val app = context.applicationContext

        val dir = try {
            // 外部私有目录：免权限、文件管理器可见、adb pull 方便
            File(app.getExternalFilesDir(null) ?: app.filesDir, DIR_NAME)
        } catch (t: Throwable) {
            File(app.filesDir, DIR_NAME)
        }
        if (!dir.exists()) {
            try {
                dir.mkdirs()
            } catch (_: Throwable) {
            }
        }
        logDir = dir
        ready = true

        installCrashHandler()

        // 环境信息：出问题第一眼看这个
        i(TAG, "========== 投屏测试 App 启动 ==========")
        i(TAG, "时间      : ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
        i(TAG, "App       : ${app.packageName} v${appVersion(app)}")
        i(TAG, "设备      : ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        i(TAG, "Android   : ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        i(TAG, "ABI       : ${Build.SUPPORTED_ABIS.joinToString(",")}")
        i(TAG, "日志目录  : ${dir.absolutePath}")
        i(TAG, "=====================================")

        pruneOld()
    }

    private fun appVersion(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"
    } catch (_: Throwable) {
        "?"
    }

    // ---------------------------------------------------------------- 写日志

    fun i(tag: String, msg: String) = write("I", tag, msg, null)
    fun w(tag: String, msg: String) = write("W", tag, msg, null)
    fun d(tag: String, msg: String) = write("D", tag, msg, null)
    fun e(tag: String, msg: String, tr: Throwable? = null) = write("E", tag, msg, tr)

    private fun write(level: String, tag: String, msg: String, tr: Throwable?) {
        // 1) 照常进 logcat（连着 adb 时方便）
        try {
            when (level) {
                "E" -> if (tr != null) Log.e(tag, msg, tr) else Log.e(tag, msg)
                "W" -> Log.w(tag, msg)
                "D" -> Log.d(tag, msg)
                else -> Log.i(tag, msg)
            }
        } catch (_: Throwable) {
        }

        // 2) 落盘
        val dir = logDir ?: return          // 没 init 就只走 logcat
        val now = Date()
        val sb = StringBuilder(160)
        sb.append(lineFmt.format(now))
            .append(' ').append(level)
            .append('/').append(tag)
            .append(" [").append(Thread.currentThread().name).append("] ")
            .append(msg)
        if (tr != null) {
            sb.append('\n').append(Log.getStackTraceString(tr))
        }
        sb.append('\n')

        val line = sb.toString()
        synchronized(lock) {
            try {
                val f = currentFile(dir, now)
                // 超限轮转
                if (f.exists() && f.length() > MAX_FILE_BYTES) {
                    val rolled = File(dir, f.name + ".1")
                    try {
                        if (rolled.exists()) rolled.delete()
                        f.renameTo(rolled)
                    } catch (_: Throwable) {
                    }
                }
                FileWriter(f, true).use { it.write(line) }
            } catch (_: Throwable) {
                // 写盘失败绝不能让投屏挂掉
            }
        }
    }

    private fun currentFile(dir: File, now: Date): File =
        File(dir, "mirror_${fileFmt.format(now)}.log")

    // ---------------------------------------------------------------- 清理

    private fun pruneOld() {
        val dir = logDir ?: return
        val cutoff = System.currentTimeMillis() - KEEP_DAYS * 24L * 3600_000L
        try {
            dir.listFiles()?.forEach { f ->
                try {
                    if (f.isFile && f.lastModified() < cutoff) {
                        f.delete()
                        Log.i(TAG, "清理过期日志: ${f.name}")
                    }
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------- 崩溃捕获

    private fun installCrashHandler() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                e(TAG, "!!! 未捕获异常，线程=${thread.name} 进程即将退出 !!!", throwable)
            } catch (_: Throwable) {
            }
            prev?.uncaughtException(thread, throwable)
        }
    }

    // ---------------------------------------------------------------- 对外查询

    /** 日志目录（可能为 null，未 init）。 */
    fun dir(): File? = logDir

    /** 当前日志文件（可能为 null）。 */
    fun currentFile(): File? {
        val d = logDir ?: return null
        return currentFile(d, Date())
    }

    /** 读取最后 [maxLines] 行（给 App 内展示用）。 */
    fun tail(maxLines: Int = 300): String {
        val f = currentFile() ?: return "(日志尚未初始化)"
        if (!f.exists()) return "(今天还没有日志)"
        return try {
            val all = f.readLines()
            val from = (all.size - maxLines).coerceAtLeast(0)
            all.subList(from, all.size).joinToString("\n")
        } catch (t: Throwable) {
            "(读取日志失败: $t)"
        }
    }

    /**
     * 把日志导出到 **`/sdcard/Download/PhoneHubMirror/`**，返回导出的文件路径列表。
     *
     * 为什么要导出：App 私有目录虽然文件管理器能进，但**微信/QQ 选文件时看不到**；
     * 拷到公共 Download 目录后才能直接发给别人或从手机上导出。
     */
    fun exportToPublic(): List<String> {
        val d = logDir ?: return emptyList()
        val out = ArrayList<String>()
        val target = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "PhoneHubMirror"
        )
        try {
            target.mkdirs()
        } catch (_: Throwable) {
        }
        try {
            d.listFiles()?.sortedBy { it.name }?.forEach { f ->
                try {
                    if (!f.isFile) return@forEach
                    // 只导最近 3 个文件，避免一次拷太多
                    if (out.size >= 3) return@forEach
                    val dst = File(target, f.name)
                    f.copyTo(dst, overwrite = true)
                    out.add(dst.absolutePath)
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
        if (out.isNotEmpty()) i(TAG, "日志已导出: ${out.joinToString(", ")}")
        return out
    }
}
