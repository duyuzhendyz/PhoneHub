package com.phonehub.core

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **架构守卫**：`com.phonehub.core` 里不许出现任何 Android 依赖。
 *
 * 为什么需要这条测试：
 *   core 层的全部价值就在于「能在纯 JVM 里构造和推理」。本机没有硬件虚拟化
 *   （跑不了模拟器），纯 JVM 单测是唯一能自动验证的手段。一旦有人往 core 里
 *   `import android.content.Context`，编译**照样过**（测试和主代码都链着 android.jar），
 *   但那些类就再也不能在纯 JVM 测试里直接用了 —— 这种退化是静默的，只能靠守卫挡住。
 *
 * 判定方式：去掉注释和字符串字面量后，扫描 `android.` / `androidx.` 引用。
 * 去注释是必须的 —— core 里的文档注释会正常提到 "Android 类型"。
 *
 * ⚠️ 本测试直接读源码文件，Gradle 看不见这个依赖。`app/build.gradle.kts` 的
 *    `tasks.withType<Test> { inputs.files(...) }` 已把 core 目录声明成任务输入
 *    （2026-10-28 加），否则改坏 core 也会报 UP-TO-DATE 而测试根本不跑。
 */
class CorePurityTest {

    private val coreDir = File("src/main/java/com/phonehub/core")

    /** 去注释 + 去字符串字面量，只留“代码骨架”。 */
    private fun stripCommentsAndStrings(src: String): String {
        val out = StringBuilder(src.length)
        var i = 0
        while (i < src.length) {
            val c = src[i]
            val next = if (i + 1 < src.length) src[i + 1] else '\u0000'
            when {
                c == '/' && next == '/' -> {             // 行注释
                    while (i < src.length && src[i] != '\n') i++
                }
                c == '/' && next == '*' -> {             // 块注释（不嵌套，够用）
                    i += 2
                    while (i + 1 < src.length && !(src[i] == '*' && src[i + 1] == '/')) i++
                    i += 2
                }
                c == '"' -> {                            // 普通字符串
                    i++
                    while (i < src.length && src[i] != '"') {
                        if (src[i] == '\\') i++
                        i++
                    }
                    i++
                }
                c == '\'' -> {                           // 字符字面量
                    i++
                    while (i < src.length && src[i] != '\'') {
                        if (src[i] == '\\') i++
                        i++
                    }
                    i++
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun coreFiles(): List<File> =
        coreDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    @Test
    fun `core 目录存在且非空`() {
        assertTrue("找不到 core 源码目录: ${coreDir.absolutePath}", coreDir.isDirectory)
        val files = coreFiles()
        assertTrue("core 下没有任何 .kt 文件", files.isNotEmpty())
    }

    @Test
    fun `core 里没有 android 或 androidx 的 import`() {
        val offenders = mutableListOf<String>()
        for (f in coreFiles()) {
            val code = stripCommentsAndStrings(f.readText())
            for (line in code.lineSequence()) {
                val t = line.trim()
                if (t.startsWith("import android.") || t.startsWith("import androidx.")) {
                    offenders.add("${f.name}: $t")
                }
            }
        }
        assertTrue(
            "core 层禁止依赖 Android（否则纯 JVM 单测就用不了这些类）:\n" +
                offenders.joinToString("\n"),
            offenders.isEmpty()
        )
    }

    @Test
    fun `core 代码里没有内联的 android 全限定名`() {
        val offenders = mutableListOf<String>()
        val re = Regex("""\b(android|androidx)\.[a-z]""")
        for (f in coreFiles()) {
            val code = stripCommentsAndStrings(f.readText())
            code.lineSequence().forEachIndexed { idx, line ->
                if (re.containsMatchIn(line)) {
                    offenders.add("${f.name}:${idx + 1}: ${line.trim().take(80)}")
                }
            }
        }
        assertTrue(
            "core 层出现内联 android 全限定名（同样会绑死平台）:\n" + offenders.joinToString("\n"),
            offenders.isEmpty()
        )
    }

    @Test
    fun `守卫本身可用 —— 去注释后注释里的 android 字样不算违规`() {
        val sample = """
            // 这里提到 android.content.Context 只是注释
            /* 块注释 android.app.Activity 也不算 */
            fun f(): String = "android.os.Build 只是字符串"
        """.trimIndent()
        val code = stripCommentsAndStrings(sample)
        assertTrue(!code.contains("android.content"))
        assertTrue(!code.contains("android.app"))
        assertTrue(!code.contains("android.os"))
    }
}
