package com.phonehub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `public.xml` 锁表自检 —— 把以前每次都要手动跑的"五项"固化成自动测试。
 *
 * ## 为什么要锁
 * `app/src/main/res/values/public.xml` 是一张**锁死的资源 ID 表**（744 个 id，
 * id 段从 `0x7f080000` 起连续）。任何新 id（布局里的 `@+id/xxx`、`values/ids.xml` 的 item）
 * 不在这里登记，AAPT 就会自行分配、把它后面所有已锁定 id **顶偏一位**，
 * 运行时 `findViewById(R.id.某个老控件)` 拿不到视图 → onCreate 直接崩：
 *
 *     java.lang.NullPointerException: findViewById(...) must not be null
 *
 * 报错行指向一个跟新代码毫无关系的老控件，**极具误导性**。
 *
 * ## 新增 id 的正确流程（务必照做）
 * 1. 先看 id 段**真实末尾**（`grep 'type="id"' public.xml | tail -8`）；
 * 2. 新 id **接在末尾 + 续编号**；
 * 3. 名字必须真的排在最后一个已有 id 之后；
 * 4. 字母序与编号顺序要**同时递增**；
 * 5. 改完跑本测试。
 *
 * ⚠️ **id 段不保证「z 前缀都在末尾」** —— 实测末尾是 `zVSplash*`，
 * 而 `zTone*` 插在 `zSetupTabs` 与 `zVSplashIcon` 之间。
 * 「z 前缀天然排最后」这个想当然的认知会让编号顶乱、甚至造成 id 值重复
 * （2026-10-04 实测踩中）。所以**只能接末尾，别凭直觉猜**。
 *
 * ⚠️ 改了 public.xml 必须 `gradle clean assembleDebug`：
 * 增量编译会缓存 R 类 → 运行时 `NoSuchFieldError`。clean 全量约 30 分钟，别随便触发。
 */
class PublicXmlTest {

    private val publicXml: File =
        File("src/main/res/values/public.xml")

    /** 解析出所有 `<public type="id" name="xxx" id="0x7f08yyyy" />` */
    private data class IdEntry(val name: String, val value: Int)

    private fun parseIds(): List<IdEntry> {
        assertTrue(
            "找不到 ${publicXml.path}（测试要从 app/ 模块目录下跑）",
            publicXml.exists()
        )
        val text = publicXml.readText(Charsets.UTF_8)
        val re = Regex("""<public\s+type="id"\s+name="([^"]+)"\s+id="0x([0-9a-fA-F]+)""")
        return re.findAll(text).map {
            IdEntry(it.groupValues[1], it.groupValues[2].toLong(16).toInt())
        }.toList()
    }

    @Test
    fun `id 段非空`() {
        val ids = parseIds()
        assertTrue("public.xml 里一个 id 都没有，文件是不是被清空了？", ids.size > 100)
    }

    /** 第 1 项：id 段编号必须连续，不能有空洞 */
    @Test
    fun `id 段编号连续无空洞`() {
        val ids = parseIds()
        val sorted = ids.sortedBy { it.value }
        val gaps = mutableListOf<String>()
        for (i in 1 until sorted.size) {
            val expect = sorted[i - 1].value + 1
            if (sorted[i].value != expect) {
                gaps += "  ${sorted[i - 1].name}(0x%08x) -> ${sorted[i].name}(0x%08x)，期望 0x%08x"
                    .format(sorted[i - 1].value, sorted[i].value, expect)
            }
        }
        assertTrue(
            "id 段编号有空洞（新增 id 必须在末尾续编号，不能乱插）：\n" + gaps.joinToString("\n"),
            gaps.isEmpty()
        )
    }

    /** 第 2 项：全表 id 值唯一 —— 重复会导致 findViewById 拿到错的那个控件 */
    @Test
    fun `id 值全表唯一`() {
        val ids = parseIds()
        val dup = ids.groupBy { it.value }.filter { it.value.size > 1 }
        assertTrue(
            "有 id 值重复了（不同名字共用同一个 id，运行时必然拿错视图）：\n" +
                dup.entries.joinToString("\n") { (v, list) ->
                    "  0x%08x <- %s".format(v, list.map { it.name }.joinToString(", "))
                },
            dup.isEmpty()
        )
    }

    /** 第 3 项：id 名字全表唯一 */
    @Test
    fun `id 名字全表唯一`() {
        val ids = parseIds()
        val dup = ids.groupBy { it.name }.filter { it.value.size > 1 }
        assertTrue(
            "有 id 重名：\n" + dup.keys.joinToString("\n") { "  $it" },
            dup.isEmpty()
        )
    }

    /** 第 4 项：id 段按 ASCII 字母序排列（别凭直觉，'e' < 'u' 这种最易错） */
    @Test
    fun `id 段按 ASCII 字母序排列`() {
        val ids = parseIds()
        val names = ids.map { it.name }
        val sorted = names.sorted()
        if (names != sorted) {
            // 找第一处乱序，给出可定位的提示
            val idx = names.indices.first { names[it] != sorted[it] }
            val ctx = names.subList(
                maxOf(0, idx - 2),
                minOf(names.size, idx + 3)
            )
            assertTrue(
                "id 段不是 ASCII 字母序（第 $idx 个 ${names[idx]} 应为 ${sorted[idx]}）。" +
                    "注意 ASCII 比的是码点：'e'(101) < 'u'(117)，" +
                    "所以 zToneHexText 排在 zToneHue 之前。附近片段：$ctx",
                names == sorted
            )
        }
    }

    /**
     * 第 5 项：字母序与编号顺序要**同时递增**。
     *
     * 光满足「字母序」不够 —— 可能出现名字递增而编号乱排
     * （比如新 id 名字 `zTone*` 但编号插到了中间），那同样是错的。
     */
    @Test
    fun `字母序与编号顺序同时递增`() {
        val ids = parseIds()
        val byName = ids.sortedBy { it.name }
        // 按字母序排完后，编号必须同样递增
        val descents = byName.zipWithNext()
            .filter { (prev, next) -> next.value < prev.value }
            .map { (prev, next) ->
                "  ${prev.name}(0x%08x) 的编号大于后面的 ${next.name}(0x%08x)"
                    .format(prev.value, next.value)
            }
        assertTrue(
            "名字按字母序排，但编号不是递增的：\n" + descents.joinToString("\n"),
            descents.isEmpty()
        )
    }

    /**
     * 交叉校验：id 段在文件里必须**连续出现**（不能被 style/xml 等其它 type 打断）。
     *
     * 这是「只能在末尾追加」这条规则的物理保证 —— 一旦有人在中间插入别的 type，
     * 后续新增 id 就会脱离 id 段，编号规则就很难再维持了。
     */
    @Test
    fun `id 段在文件中是连续的`() {
        val lines = publicXml.readLines(Charsets.UTF_8)
        val idLines = lines.withIndex().filter { it.value.contains("""type="id""" ) }
        assertTrue("没找到 id 行", idLines.isNotEmpty())

        val first = idLines.first().index
        val last = idLines.last().index
        // 段内不能有非 id 类型的 public 声明
        val inside = lines.subList(first, last + 1)
        val intruders = inside.withIndex()
            .filter { it.value.contains("<public") && !it.value.contains("""type="id""" ) }
            .map { "  第 ${first + it.index} 行：${it.value.trim()}" }
        assertTrue(
            "id 段中间混进了其它 type 的 public 声明，会破坏 id 段的可维护性：\n" +
                intruders.joinToString("\n"),
            intruders.isEmpty()
        )
    }

    /** 把 id 段末尾打印出来，方便人工确认"下一个新 id 该接哪" */
    @Test
    fun `打印id段末尾供人工确认`() {
        val ids = parseIds()
        println("id 总数: ${ids.size}")
        println("--- 末尾 8 个（下一个新 id 接在最后一行之后）---")
        ids.takeLast(8).forEach { println("  %-24s 0x%08x".format(it.name, it.value)) }
        val last = ids.maxByOrNull { it.value }!!
        println("--- 下一个可用编号: 0x%08x ---".format(last.value + 1))
        assertEquals("id 段应当非空", true, ids.isNotEmpty())
    }
}
