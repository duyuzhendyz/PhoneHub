package com.phonehub

import android.util.Log
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 极简 FTP 客户端（只覆盖本项目用到的动作），**手写、零第三方依赖**。
 *
 * 为什么不引 commons-net：本项目打包走 `--offline`，而 commons-net 不在 Gradle 缓存里，
 * 加依赖拉不下来。FTP 协议本身不复杂，手写反而更可控。
 *
 * 服务端是 PC 上常驻的 `F:\python_code\super_island\file_share\ftp_server.pyw`（pyftpdlib）：
 *  · 虚拟根 "/" 列出本机所有磁盘（C: / D: / F: …），"/C:" 形式进入各盘真实目录；
 *  · 支持 MLSD（type/size/modify 全给，比 LIST 好解析）、RETR、STOR、DELE、RNFR/RNTO、MLST。
 *
 * 几个刻意为之的点：
 *  · **忽略 PASV 回告的地址，统一用控制连接的 host 回连** —— 服务端配了 masquerade_address，
 *    多网卡/NAT 下容易给错地址，直接用已知可达的 host 最稳。
 *  · 每次操作新建一条连接（LAN 上握手极快），不做连接池，逻辑简单、也不会卡住长连接。
 */
class FtpClient(
    private val host: String,
    private val port: Int = 5430,
    private val user: String = "duyuzhen",
    private val pass: String = "1q2w3e4r5t6y7u8i9o0p",
    private val timeoutMs: Int = 8000
) : Closeable {

    /** 一条目录项（来自 MLSD 的 facts） */
    data class Entry(
        val name: String,
        val isDir: Boolean,
        val size: Long,
        val modified: Long      // 毫秒时间戳，0 = 未知
    )

    private var ctrl: Socket? = null
    private var reader: BufferedReader? = null
    private var writer: BufferedWriter? = null
    private var dataSock: Socket? = null

    // ==================== 连接 / 登录 ====================

    fun connect() {
        val s = Socket()
        s.connect(InetSocketAddress(host, port), timeoutMs)
        s.soTimeout = timeoutMs
        ctrl = s
        reader = s.getInputStream().bufferedReader(Charsets.UTF_8)
        writer = s.getOutputStream().bufferedWriter(Charsets.UTF_8)

        expect(220)
        send("USER $user"); expect(331, 230)
        send("PASS $pass"); expect(230)
        send("TYPE I"); expect(200)                 // 二进制模式：下载/上传原始字节
        try { send("OPTS UTF8 ON"); readReply() } catch (_: Exception) {}   // 中文名；服务端本来也是 UTF-8
    }

    override fun close() {
        try { closeData() } catch (_: Exception) {}
        try { send("QUIT") } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try { writer?.close() } catch (_: Exception) {}
        try { ctrl?.close() } catch (_: Exception) {}
        ctrl = null; reader = null; writer = null
    }

    fun closeQuietly() {
        try { close() } catch (_: Exception) {}
    }

    // ==================== 目录 ====================

    /** 列目录。ftpPath 形如 "/" 或 "/C:/Windows"（空串等同 "/"）。 */
    fun list(ftpPath: String): List<Entry> {
        val p = ftpPath.ifBlank { "/" }
        if (p != "/") {
            send("CWD $p"); expect(250)
        }
        val d = openData()
        send("MLSD")
        expect(125, 150)
        val out = ArrayList<Entry>()
        try {
            d.getInputStream().bufferedReader(Charsets.UTF_8).use { r ->
                while (true) {
                    val line = r.readLine() ?: break
                    parseMlsd(line)?.let { out.add(it) }
                }
            }
        } finally {
            closeData()
        }
        expect(226, 250)
        return out
    }

    /** 单个路径的属性（MLST）。不存在返回 null。 */
    fun stat(ftpPath: String): Entry? {
        send("MLST $ftpPath")
        val (code, text) = readReply()
        if (code != 250) return null
        // MLST 应答：首行 250-...、中间一行 facts 空格 path、末行 250 End
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.startsWith("250")) continue
            parseMlsd(trimmed)?.let { e ->
                // MLST 回告里的"名字"其实是完整路径（/F:/x/y.txt），界面要的是文件名
                val base = e.name.trimEnd('/', '\\')
                    .substringAfterLast('/')
                    .substringAfterLast('\\')
                return e.copy(name = base.ifBlank { e.name })
            }
        }
        return null
    }

    // ==================== 传输 ====================

    /** 下载：把服务器上的文件写进 out，返回字节数。 */
    fun retrieve(ftpPath: String, out: OutputStream): Long {
        val d = openData()
        send("RETR $ftpPath")
        expect(125, 150)
        var total = 0L
        try {
            d.getInputStream().use { ins ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    total += n
                }
            }
        } finally {
            closeData()
        }
        out.flush()
        expect(226, 250)
        return total
    }

    /** 上传：把 ins 的内容写到服务器上的 ftpPath。 */
    fun store(ftpPath: String, ins: InputStream): Long {
        val d = openData()
        send("STOR $ftpPath")
        expect(125, 150)
        var total = 0L
        try {
            d.getOutputStream().use { os ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    os.write(buf, 0, n)
                    total += n
                }
                os.flush()
            }
        } finally {
            closeData()
        }
        expect(226, 250)
        return total
    }

    // ==================== 增删改 ====================

    fun delete(ftpPath: String) {
        send("DELE $ftpPath"); expect(250)
    }

    fun rename(fromPath: String, toPath: String) {
        send("RNFR $fromPath"); expect(350)
        send("RNTO $toPath"); expect(250)
    }

    fun mkdir(ftpPath: String) {
        send("MKD $ftpPath"); expect(257)
    }

    fun rmdir(ftpPath: String) {
        send("RMD $ftpPath"); expect(250)
    }

    /** 目录是否存在（CWD 成功即存在） */
    fun existsDir(ftpPath: String): Boolean {
        return try {
            send("CWD $ftpPath")
            val (code, _) = readReply()
            code == 250
        } catch (_: Exception) {
            false
        }
    }

    // ==================== 协议底层 ====================

    private fun send(line: String) {
        val w = writer ?: throw IllegalStateException("FTP 未连接")
        w.write(line)
        w.write("\r\n")
        w.flush()
    }

    /** 读一条应答（自动处理多行：'220-' 开头一直读到 '220 '） */
    private fun readReply(): Pair<Int, String> {
        val r = reader ?: throw IllegalStateException("FTP 未连接")
        val first = r.readLine() ?: throw java.io.IOException("FTP 连接已关闭")
        val code = first.take(3).toIntOrNull() ?: -1
        val sb = StringBuilder(first)
        if (first.length > 3 && first[3] == '-') {
            while (true) {
                val l = r.readLine() ?: break
                sb.append('\n').append(l)
                if (l.length > 3 && l.startsWith(code.toString()) && l[3] == ' ') break
            }
        }
        return Pair(code, sb.toString())
    }

    private fun expect(vararg codes: Int): String {
        val (code, text) = readReply()
        if (!codes.contains(code)) {
            Log.w("PHFtp", "FTP 应答异常: $code ${text.lineSequence().first()}")
            throw java.io.IOException("FTP ${code}: ${text.lineSequence().first()}")
        }
        return text
    }

    /** 进被动模式并连上数据端口（忽略回告地址，用控制连接的 host） */
    private fun openData(): Socket {
        val text = run { send("PASV"); expect(227) }
        val m = Regex("\\((\\d+),(\\d+),(\\d+),(\\d+),(\\d+),(\\d+)\\)").find(text)
            ?: throw java.io.IOException("无法解析 PASV 应答: $text")
        val dp = m.groupValues[5].toInt() * 256 + m.groupValues[6].toInt()
        val d = Socket()
        d.connect(InetSocketAddress(host, dp), timeoutMs)
        d.soTimeout = 20000
        dataSock = d
        return d
    }

    private fun closeData() {
        val d = dataSock ?: return
        dataSock = null
        try { d.close() } catch (_: Exception) {}
    }

    private fun parseMlsd(line: String): Entry? {
        val sp = line.indexOf(' ')
        if (sp <= 0) return null
        val facts = line.substring(0, sp)
        val name = line.substring(sp + 1).trim()
        if (name.isEmpty() || name == "." || name == "..") return null
        var isDir = false
        var size = 0L
        var modified = 0L
        for (f in facts.split(';')) {
            val eq = f.indexOf('=')
            if (eq <= 0) continue
            when (f.substring(0, eq)) {
                "type" -> {
                    val v = f.substring(eq + 1)
                    isDir = v.startsWith("dir") || v == "cdir" || v == "pdir"
                }
                "size" -> size = f.substring(eq + 1).toLongOrNull() ?: 0L
                "modify" -> modified = parseUtc("yyyyMMddHHmmss", f.substring(eq + 1))
            }
        }
        return Entry(name, isDir, size, modified)
    }

    private fun parseUtc(pattern: String, v: String): Long {
        return try {
            SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")   // MLSD 的 modify 是 UTC
            }.parse(v)?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
    }
}
