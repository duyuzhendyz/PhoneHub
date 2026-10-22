package com.ph.mirror

import java.net.HttpURLConnection

/**
 * 5423 的鉴权凭据。
 *
 * ⚠️ 为什么需要它（2026-10-21 用户报「连不上电脑」，实测 `/status` 返回 401）：
 *    PC 端 `desktop/mirror_server.py` 已经**强制 Bearer 鉴权**（`_AUTH_EXEMPT_PATHS` 为空），
 *    而这个测试 App 原来**一个 token 都没带** —— 于是：
 *      · `probeServer()` 请求 `/status` 拿到 **401**，而它只认 200 → 直接判定「连不上」；
 *      · 就算连上了，`/upload`、`/audio`、`/stop` 也全会被 401 拒掉。
 *
 * 令牌必须和 `desktop/settings.json` 里的 `secret_token` 一致
 * （默认值来自 `connection_manager.DEFAULT_SECRET_TOKEN`）。
 * 换过令牌的话，改这里的 [TOKEN] 即可（或后续做成界面上可填）。
 */
object MirrorAuth {

    /** 与 PC 端 settings.json 的 secret_token 保持一致。 */
    const val TOKEN: String = "541881452418845"

    /**
     * 给请求补上 `Authorization: Bearer <token>`。
     * 所有发往 5423 的请求都必须先调一次，否则一律 401。
     */
    fun apply(conn: HttpURLConnection) {
        try {
            conn.setRequestProperty("Authorization", "Bearer $TOKEN")
        } catch (t: Throwable) {
            MirrorLog.e("MirrorAuth", "设置 Authorization 头失败", t)
        }
    }
}
