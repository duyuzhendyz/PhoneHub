package com.phonehub

import android.net.Uri
import java.io.File
import kotlinx.coroutines.CompletableDeferred

/**
 * 文件传输的**非纯**内部状态（放在 com.phonehub 而非 core）。
 *
 * 为什么不在 core：它们持有 android.net.Uri / java.io.File / CompletableDeferred，
 * 属于「平台相关的传输状态」而不是纯数据模型。core 的规则是**零 Android 依赖**。
 * 从 connectionmanager.kt 的嵌套类型搬出（2026-10-28 core 分层），字段一字未改。
 */

// 待发送文件信息：发送 send_file_head 后等待 PC 的 file_accept 才开始上传
internal data class PendingSendInfo(
    val fileId: String,
    val fileName: String,
    val fileSize: Long,
    val file: File? = null,
    val uri: Uri? = null,
    val resolvedName: String = "",
    val deferred: CompletableDeferred<Boolean>
)
// 暂停后保留的恢复信息（继续时断点续传）
internal data class ResumeInfo(
    val fileId: String,
    val fileName: String,
    val fileSize: Long,
    val file: File? = null,
    val uri: Uri? = null,
    @Volatile var resumeOffset: Long = 0
)
