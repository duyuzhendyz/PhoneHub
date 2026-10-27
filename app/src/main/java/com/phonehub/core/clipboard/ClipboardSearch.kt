package com.phonehub.core.clipboard

import com.phonehub.core.model.ClipboardItem

/**
 * 剪贴板历史/收藏的检索（纯函数）。
 *
 * 从 `cm_clipboard.kt` 的 `searchClipboardHistory` / `searchClipboardFavorites`
 * 抽出来（2026-10-28 core 分层）。原来这两个函数直接读 `MutableStateFlow` 的
 * `.value`，把「检索」和「读状态」焊在一起，单测里造不出干净的输入。
 *
 * 语义保持完全一致：**大小写不敏感的子串匹配**，空查询返回全部。
 */
object ClipboardSearch {

    /** 按内容做大小写不敏感的子串过滤，保持原有顺序。 */
    fun filter(items: List<ClipboardItem>, query: String): List<ClipboardItem> {
        val q = query.lowercase()
        return items.filter { it.content.lowercase().contains(q) }
    }

    /** 只看收藏项（`favorite == true`）。 */
    fun favorites(items: List<ClipboardItem>): List<ClipboardItem> = items.filter { it.favorite }
}
