package com.phonehub.core

import com.phonehub.core.clipboard.ClipboardSearch
import com.phonehub.core.model.ClipboardItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 剪贴板检索的回归测试。
 *
 * 语义：**大小写不敏感的子串匹配**，空查询返回全部，保持原有顺序。
 * 抽到 core 之前这两个函数直接读 StateFlow，单测里造不出干净输入。
 */
class ClipboardSearchTest {

    private fun item(content: String, favorite: Boolean = false, ts: Long = 0L) =
        ClipboardItem(content = content, source = "phone", timestamp = ts, favorite = favorite)

    private val items = listOf(
        item("Hello World"),
        item("hello kotlin"),
        item("剪贴板中文内容"),
        item("ANOTHER hello"),
        item("no match here")
    )

    @Test
    fun `空查询返回全部`() {
        assertEquals(items, ClipboardSearch.filter(items, ""))
    }

    @Test
    fun `大小写不敏感匹配`() {
        assertEquals(3, ClipboardSearch.filter(items, "HELLO").size)
        assertEquals(3, ClipboardSearch.filter(items, "hello").size)
    }

    @Test
    fun `子串匹配不是整词匹配`() {
        assertEquals(1, ClipboardSearch.filter(items, "World").size)
        assertEquals(1, ClipboardSearch.filter(items, "rld").size)
    }

    @Test
    fun `中文内容可检索`() {
        val r = ClipboardSearch.filter(items, "中文")
        assertEquals(1, r.size)
        assertEquals("剪贴板中文内容", r.first().content)
    }

    @Test
    fun `保持原有顺序`() {
        val r = ClipboardSearch.filter(items, "hello")
        assertEquals(listOf("Hello World", "hello kotlin", "ANOTHER hello"), r.map { it.content })
    }

    @Test
    fun `无命中返回空列表而不是 null`() {
        assertTrue(ClipboardSearch.filter(items, "zzz").isEmpty())
    }

    @Test
    fun `空输入列表安全`() {
        assertTrue(ClipboardSearch.filter(emptyList(), "x").isEmpty())
    }

    @Test
    fun `收藏过滤只留 favorite 项`() {
        val mixed = listOf(item("a", favorite = true), item("b"), item("c", favorite = true))
        assertEquals(listOf("a", "c"), ClipboardSearch.favorites(mixed).map { it.content })
    }
}
