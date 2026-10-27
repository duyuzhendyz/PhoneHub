package com.phonehub.livemap

import android.content.Context
import com.phonehub.ConnectionManager
import com.phonehub.getLiveMapBaseUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * 与电脑端的 HTTP 通道（规格六：走 Cloudflare 内网穿透访问电脑端服务）
 * ====================================================================
 * 电脑端地址填完整 URL，例如：
 *   - 局域网直连     http://192.168.3.9:5678
 *   - Cloudflare 隧道 https://xxxx.trycloudflare.com
 * 只用平台 API（HttpURLConnection + org.json），零第三方依赖。
 */
object SyncApi {

    const val PREF = "livemap"
    const val KEY_BASE = "base_url"
    const val KEY_DEV = "device_id"
    const val DEFAULT_BASE = "http://192.168.3.9:5678"
    const val CACHE_TTL_MS = 7 * 24 * 3600_000L      // 规格九：缓存 7 天过期

    /**
     * 把"电脑端地址"规范化成真正可用的 URL。
     *
     * 用户极容易只填 `192.168.3.9:5678`（不带协议）—— 而这种无协议字符串拿去做请求必然失败
     * （`192.168.3.9:5678/api/push` 连 scheme 都没有），表现就是**轨迹点永远上传不上去、
     * 地图上一直没有点**，而且不报明显错误，很难查。所以这里统一兜底补 `http://`。
     */
    fun normalizeBase(raw: String?): String {
        var s = (raw ?: "").trim().trimEnd('/')
        if (s.isEmpty()) return DEFAULT_BASE
        if (!s.contains("://")) s = "http://$s"
        return s
    }

    /**
     * 当前实际要用的电脑端地址（上传/查询/删除全都走这里）。
     *
     * 用户填过自定义地址（非空、且不是内置的局域网默认值）→ 用他的；
     * 否则（从没填过 / 还是默认值）→ **按当前连接通道推导**（隧道 → <隧道根>/5678）。
     *
     * 这一步必须做：只改「移动路线图」输入框的显示是没用的 —— 实际请求都从这里取地址，
     * 若这里仍回落到局域网默认值，就会出现「输入框显示隧道地址、实际却往局域网 IP 上传」。
     */
    fun base(ctx: Context): String {
        val saved = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString(KEY_BASE, "") ?: ""
        if (saved.isNotBlank() && saved != DEFAULT_BASE) return normalizeBase(saved)
        return try {
            normalizeBase(com.phonehub.ConnectionManager.getLiveMapBaseUrl())
        } catch (_: Exception) {
            normalizeBase(saved)
        }
    }

    fun device(ctx: Context): String {
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        var id = sp.getString(KEY_DEV, null)
        if (id.isNullOrBlank()) {
            id = java.util.UUID.randomUUID().toString().substring(0, 8)
            sp.edit().putString(KEY_DEV, id).apply()
        }
        return id
    }

    // ============================ 上传 ============================

    /** 批量补传。返回 (成功写入的 id 列表, 错误信息) */
    fun push(ctx: Context, points: List<TrackPoint>): Pair<List<String>, String?> {
        if (points.isEmpty()) return Pair(emptyList(), null)
        val arr = JSONArray()
        for (p in points) {
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("lat", p.lat)
                put("lng", p.lng)
                put("t", p.ts)
                put("speed", p.speed)
                put("accuracy", p.acc)
                put("net", if (p.net) 1 else 0)
                put("mode", p.mode)
            })
        }
        val body = JSONObject().apply {
            put("device", device(ctx))
            put("points", arr)
        }.toString()
        return try {
            val r = post("${base(ctx)}/api/push", body)
            val ids = ArrayList<String>()
            val got = r.optJSONArray("ids")
            if (got != null) for (i in 0 until got.length()) ids.add(got.getString(i))
            Pair(ids, null)
        } catch (e: Exception) {
            Pair(emptyList(), e.message)
        }
    }

    // ============================ 查询（带缓存） ============================

    /**
     * @param kind  today / yesterday / 7d / custom（只参与缓存 key，不发给服务端）
     * @param force true = 忽略本地缓存直接问电脑（界面上的「刷新」）
     */
    fun query(ctx: Context, kind: String, start: Long, end: Long, force: Boolean = false): String {
        val db = TrackDb(ctx)
        // 「今天/最近7天」的结束时间一直在变，key 只取到天，避免每分钟都失效
        val key = if (kind == "today" || kind == "7d") "$kind|${start / 86400000L}"
        else "$kind|$start|$end"
        if (!force) {
            db.cacheGet(key, CACHE_TTL_MS)?.let { cached ->
                return markSource(cached, true)
            }
        }
        return try {
            val raw = get("${base(ctx)}/api/track?start=$start&end=$end")
            val o = JSONObject(raw)
            if (o.optBoolean("ok", false)) {
                db.cachePut(key, raw)
            }
            markSource(raw, false)
        } catch (e: Exception) {
            // 网络不通时，过期缓存也能救急：尽量返回本地数据并标注来源
            db.cacheGet(key, Long.MAX_VALUE)?.let { return markSource(it, true) }
            JSONObject().apply {
                put("ok", false)
                put("error", e.message ?: "网络异常")
                put("points", JSONArray())
            }.toString()
        }
    }

    private fun markSource(raw: String, cached: Boolean): String = try {
        JSONObject(raw).apply { put("cached", cached) }.toString()
    } catch (_: Exception) {
        raw
    }

    // ============================ 删除 / 清空 ============================

    fun delete(ctx: Context, ids: List<String>): Boolean {
        val arr = JSONArray()
        ids.forEach { arr.put(it) }
        val body = JSONObject().put("ids", arr).toString()
        return try {
            val r = post("${base(ctx)}/api/delete", body)
            TrackDb(ctx).cacheClear()             // 删完作废缓存，下次重新拉（规格十一）
            r.optBoolean("ok", false)
        } catch (_: Exception) {
            false
        }
    }

    fun clearAll(ctx: Context): Boolean {
        return try {
            val r = post("${base(ctx)}/api/clear", "{}")
            val db = TrackDb(ctx)
            db.deleteAll()                        // 双端都清（规格十一）
            db.cacheClear()
            r.optBoolean("ok", false)
        } catch (_: Exception) {
            false
        }
    }

    // ============================ 底层 ============================

    private fun get(url: String, timeoutMs: Int = 8000): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "GET"
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("Accept", "application/json")
            val code = conn.responseCode
            if (code !in 200..299) throw RuntimeException("HTTP $code")
            conn.inputStream.bufferedReader().readText()
        } finally {
            conn.disconnect()
        }
    }

    private fun post(url: String, body: String, timeoutMs: Int = 10000): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "POST"
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setFixedLengthStreamingMode(body.toByteArray(Charsets.UTF_8).size)
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
            val code = conn.responseCode
            if (code !in 200..299) throw RuntimeException("HTTP $code")
            JSONObject(conn.inputStream.bufferedReader().readText())
        } finally {
            conn.disconnect()
        }
    }
}
