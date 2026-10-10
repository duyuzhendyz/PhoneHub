package com.phonehub.toolbox

/**
 * 应用间通信的进程内消息总线（news.md §9.2）。
 *
 * 同一时刻只有一个应用在运行（[ToolboxRunner] 一次只跑一个），所以：
 *  - 目标应用正在运行 → 直接投递；
 *  - 目标应用没在运行 → **排队**，等它下次被打开时立刻补投。
 *    （这实现了「目标应用不必打开」的语义；真正的常驻后台接收需要给每个应用各起一个
 *     常驻 WebView，成本和内存都不划算，先按排队补投做。）
 */
object ToolboxMessageBus {

    /** 正在运行的应用：appId -> 投递回调。 */
    private val handlers = HashMap<String, (fromAppId: String, action: String, data: Any?) -> Unit>()

    /** 还没送达的消息：appId -> 队列。 */
    private val pending = HashMap<String, MutableList<PendingMessage>>()

    private data class PendingMessage(val fromAppId: String, val action: String, val data: Any?)

    @Synchronized
    fun register(appId: String, handler: (fromAppId: String, action: String, data: Any?) -> Unit) {
        handlers[appId] = handler
        // 补投排队中的消息
        pending.remove(appId)?.forEach { m -> handler(m.fromAppId, m.action, m.data) }
    }

    @Synchronized
    fun unregister(appId: String) {
        handlers.remove(appId)
    }

    /** @return true = 已直接送达；false = 目标没在运行，已排队。 */
    @Synchronized
    fun send(fromAppId: String, toAppId: String, action: String, data: Any?): Boolean {
        val h = handlers[toAppId]
        if (h != null) {
            h(fromAppId, action, data)
            return true
        }
        val q = pending.getOrPut(toAppId) { ArrayList() }
        if (q.size >= MAX_PENDING) q.removeAt(0)
        q.add(PendingMessage(fromAppId, action, data))
        return false
    }

    private const val MAX_PENDING = 50
}
