package com.phonehub.toolbox

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * `.ptim` 的校验与解压（news.md §4、§10、§13）。
 *
 * 流程严格按 news.md §4：
 *  1. 用户选 `.ptim`；
 *  2. **先只解压 `manifest.json`** 做校验（这一步不落盘）；
 *  3. 校验失败 → 抛 [InstallError]，`message` 直接拿去弹窗；
 *  4. 通过 → [extract] 解压全部，回调进度；
 *  5. 调用方把返回的 [ToolboxApp] 写库、刷新界面。
 *
 * 安全（news.md §4「安全要求」）：防 `../../` 路径穿越、限制单文件与总大小防 Zip Bomb。
 * 用 JDK 自带的 [ZipInputStream]（成熟解压库），不引第三方依赖。
 */
object ToolboxInstaller {

    /** 单文件上限（解压后）。 */
    private const val MAX_FILE_BYTES = 64L * 1024 * 1024
    /** 全包解压后总大小上限。 */
    private const val MAX_TOTAL_BYTES = 256L * 1024 * 1024
    /** 包内条目数上限。 */
    private const val MAX_ENTRIES = 3000
    /** manifest.json 本身的上限，防止塞一个超大 JSON。 */
    private const val MAX_MANIFEST_BYTES = 1L * 1024 * 1024

    private const val MANIFEST = "manifest.json"

    /** 校验失败 / 解压失败。`message` 是给用户看的具体问题（不用错误码）。 */
    class InstallError(message: String) : Exception(message)

    /** 校验结果：解析好的 manifest + 包内条目数（解压时用来算进度）。 */
    data class Validation(val manifest: ToolboxManifest, val entryCount: Int)

    // ==================================================================
    // 第一步：只读 manifest.json 做校验
    // ==================================================================

    fun readAndValidate(ctx: Context, uri: Uri): Validation {
        var manifestText: String? = null
        val names = LinkedHashSet<String>()
        var count = 0
        var declaredTotal = 0L

        openZip(ctx, uri).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (++count > MAX_ENTRIES) {
                    throw InstallError("包内文件数超过上限（$MAX_ENTRIES）")
                }
                val name = safeEntryName(entry.name)
                if (name == null) {
                    throw InstallError("包内存在非法路径：${entry.name}")
                }
                if (!name.endsWith("/")) {
                    names.add(name)
                    if (entry.size > MAX_FILE_BYTES) {
                        throw InstallError("单个文件超过上限（64MB）：$name")
                    }
                    if (entry.size > 0) {
                        declaredTotal += entry.size
                        if (declaredTotal > MAX_TOTAL_BYTES) {
                            throw InstallError("解压后总大小超过上限（256MB）")
                        }
                    }
                }
                if (name == MANIFEST) {
                    manifestText = zip.readLimited(MAX_MANIFEST_BYTES)
                }
                zip.closeEntry()
            }
        }

        val text = manifestText ?: throw InstallError("包内缺少 manifest.json")
        val manifest = ToolboxManifest.parse(text, names)

        // 不允许版本降级（news.md §10）
        val existing = ToolboxDb(ctx).getApp(manifest.id)
        if (existing != null &&
            ToolboxManifest.compareVersion(manifest.version, existing.version) < 0
        ) {
            throw InstallError(
                "不允许降级安装：已装版本 ${existing.version}，包内是 ${manifest.version}"
            )
        }

        return Validation(manifest, count)
    }

    // ==================================================================
    // 第二步：解压全部
    // ==================================================================

    /**
     * 解压到 `Android/data/<包名>/files/apps/<id>/`。
     *
     * ⚠️ 覆盖更新时会把**安装目录整个重建**，但**数据目录**（[toolboxAppDataDir]）和
     * **WebView 目录**（localStorage 在里面）不动 —— 这就是「保留用户数据」。
     *
     * @param onProgress (已处理条目数, 总条目数)，用来驱动进度条。
     */
    fun extract(
        ctx: Context,
        uri: Uri,
        validation: Validation,
        onProgress: (done: Int, total: Int) -> Unit
    ): ToolboxApp {
        val manifest = validation.manifest
        val total = validation.entryCount.coerceAtLeast(1)
        val dir = toolboxAppDir(ctx, manifest.id)

        if (dir.exists() && !dir.deleteRecursively()) {
            throw InstallError("无法清理旧的安装目录：${dir.absolutePath}")
        }
        if (!dir.mkdirs() && !dir.isDirectory) {
            throw InstallError("无法创建安装目录（存储空间不足？）：${dir.absolutePath}")
        }

        var written = 0L
        var done = 0
        try {
            openZip(ctx, uri).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    done++
                    val name = safeEntryName(entry.name)
                        ?: throw InstallError("包内存在非法路径：${entry.name}")
                    val out = File(dir, name)

                    if (name.endsWith("/")) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        out.outputStream().use { os ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = zip.read(buf)
                                if (n <= 0) break
                                written += n
                                if (written > MAX_TOTAL_BYTES) {
                                    throw InstallError("解压后总大小超过上限（256MB）")
                                }
                                os.write(buf, 0, n)
                            }
                        }
                    }
                    zip.closeEntry()
                    onProgress(done, total)
                }
            }
        } catch (e: InstallError) {
            dir.deleteRecursively()
            throw e
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw InstallError("解压失败：${e.message ?: "未知错误"}")
        }

        // 图标缺省（news.md §3「图标缺省」）：manifest 没写或文件不存在 → 留空，UI 用占位图
        val iconPath = manifest.icon
            .takeIf { it.isNotBlank() }
            ?.let { File(dir, it) }
            ?.takeIf { it.isFile }
            ?.absolutePath
            .orEmpty()

        val existing = ToolboxDb(ctx).getApp(manifest.id)
        val now = System.currentTimeMillis()
        return ToolboxApp(
            id = manifest.id,
            name = manifest.name,
            version = manifest.version,
            author = manifest.author,
            description = manifest.description,
            iconPath = iconPath,
            entry = manifest.entry,
            settings = manifest.settings,
            installPath = dir.absolutePath,
            // 覆盖更新时保留原始安装时间和启用状态
            installedAt = existing?.installedAt ?: now,
            lastUsedAt = existing?.lastUsedAt ?: 0L,
            enabled = existing?.enabled ?: true,
            manifestJson = manifest.rawJson,
            capabilities = manifest.capabilities
        )
    }

    // ==================================================================
    // 卸载
    // ==================================================================

    /** 删除应用文件 + 该应用数据 + WebView 目录 + 数据库记录（news.md §10）。 */
    fun uninstall(ctx: Context, appId: String) {
        runCatching { toolboxAppDir(ctx, appId).deleteRecursively() }
        runCatching { toolboxAppDataDir(ctx, appId).deleteRecursively() }
        runCatching { toolboxAppWebViewDir(ctx, appId).deleteRecursively() }
        runCatching { ToolboxDb(ctx).deleteApp(appId) }
    }

    // ==================================================================
    // 工具
    // ==================================================================

    private fun openZip(ctx: Context, uri: Uri): ZipInputStream {
        val raw: InputStream = try {
            ctx.contentResolver.openInputStream(uri)
        } catch (e: Exception) {
            null
        } ?: throw InstallError("无法读取所选文件")
        return ZipInputStream(raw.buffered())
    }

    /**
     * 归一化 zip 条目名并做路径穿越防护。
     * 返回 null 表示这是非法路径（含 `..`、绝对路径、空名）。
     */
    private fun safeEntryName(rawName: String): String? {
        var n = rawName.replace('\\', '/')
        while (n.startsWith("./")) n = n.substring(2)
        if (n.isEmpty()) return null
        if (n.startsWith("/")) return null
        if (n.split('/').any { it == ".." }) return null
        // Windows 盘符式（C:/…）也拦掉
        if (n.length >= 2 && n[1] == ':') return null
        return n
    }

    /** 只读到 [limit] 字节，超了直接报错（防超大 manifest）。 */
    private fun ZipInputStream.readLimited(limit: Long): String {
        val buf = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val n = read(chunk)
            if (n <= 0) break
            total += n
            if (total > limit) throw InstallError("manifest.json 过大")
            buf.write(chunk, 0, n)
        }
        return buf.toString("UTF-8")
    }
}
