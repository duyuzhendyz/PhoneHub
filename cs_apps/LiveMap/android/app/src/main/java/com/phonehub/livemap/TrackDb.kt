package com.phonehub.livemap

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * 手机端本地库（规格五/九/十二）
 * ==============================
 *  - `track`：采样到的轨迹点。`uploaded=0` 表示还没传给电脑；补传成功后**整条删掉**
 *    （规格五：补传成功后清本地已传的点）。有网时它基本是空的，只在断网期间堆积。
 *  - `cache`：查询结果缓存（规格九），key 为「时间段」，7 天过期后重新向电脑拉。
 */
data class TrackPoint(
    val id: String,
    val ts: Long,                 // 采样时间戳（毫秒，手机时钟）
    val lat: Double,
    val lng: Double,
    val speed: Double,            // 计算速度 m/s
    val acc: Double,              // GPS 精度半径（米）
    val net: Boolean,             // 采样时是否有网
    val mode: String              // "move" | "still"
)

class TrackDb(ctx: Context) : SQLiteOpenHelper(ctx, "livemap_track.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS track (
                id TEXT PRIMARY KEY,
                ts INTEGER NOT NULL,
                lat REAL NOT NULL,
                lng REAL NOT NULL,
                speed REAL NOT NULL DEFAULT 0,
                acc REAL NOT NULL DEFAULT 0,
                net INTEGER NOT NULL DEFAULT 0,
                mode TEXT NOT NULL DEFAULT 'move',
                uploaded INTEGER NOT NULL DEFAULT 0)"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS ix_track_ts ON track(ts)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS cache (
                k TEXT PRIMARY KEY,
                json TEXT NOT NULL,
                ts INTEGER NOT NULL)"""
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldV: Int, newV: Int) {
        // 第一版，暂无迁移
    }

    // ============================ 轨迹点 ============================

    fun insert(p: TrackPoint) {
        val v = ContentValues().apply {
            put("id", p.id)
            put("ts", p.ts)
            put("lat", p.lat)
            put("lng", p.lng)
            put("speed", p.speed)
            put("acc", p.acc)
            put("net", if (p.net) 1 else 0)
            put("mode", p.mode)
            put("uploaded", 0)
        }
        writableDatabase.insertWithOnConflict("track", null, v, SQLiteDatabase.CONFLICT_IGNORE)
    }

    /** 待补传的点，按时间戳升序（规格五：补传顺序按时间戳升序，保证轨迹连续） */
    fun pending(limit: Int = 500): List<TrackPoint> {
        val out = ArrayList<TrackPoint>()
        readableDatabase.query("track", null, null, null, null, null, "ts ASC", limit.toString())
            .use { c ->
                while (c.moveToNext()) out.add(read(c))
            }
        return out
    }

    private fun read(c: android.database.Cursor) = TrackPoint(
        id = c.getString(c.getColumnIndexOrThrow("id")),
        ts = c.getLong(c.getColumnIndexOrThrow("ts")),
        lat = c.getDouble(c.getColumnIndexOrThrow("lat")),
        lng = c.getDouble(c.getColumnIndexOrThrow("lng")),
        speed = c.getDouble(c.getColumnIndexOrThrow("speed")),
        acc = c.getDouble(c.getColumnIndexOrThrow("acc")),
        net = c.getInt(c.getColumnIndexOrThrow("net")) == 1,
        mode = c.getString(c.getColumnIndexOrThrow("mode"))
    )

    fun deleteIds(ids: Collection<String>): Int {
        if (ids.isEmpty()) return 0
        val db = writableDatabase
        var n = 0
        db.beginTransaction()
        try {
            for (id in ids) n += db.delete("track", "id=?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return n
    }

    fun deleteAll() {
        writableDatabase.delete("track", null, null)
    }

    fun count(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM track", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    /** 本地存了多少天前的点就清掉（电脑端只留 7 天，本地也没必要留） */
    fun cleanupOlderThan(cutMs: Long): Int {
        val db = writableDatabase
        db.beginTransaction()
        return try {
            val n = db.delete("track", "ts<?", arrayOf(cutMs.toString()))
            db.setTransactionSuccessful()
            n
        } finally {
            db.endTransaction()
        }
    }

    /** 本地尚未补传的点里最早的时间戳（给界面显示"最早待传"用） */
    fun oldestTs(): Long {
        readableDatabase.rawQuery("SELECT MIN(ts) FROM track", null).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }

    // ============================ 查询缓存 ============================

    fun cacheGet(key: String, ttlMs: Long): String? {
        readableDatabase.query("cache", arrayOf("json", "ts"), "k=?", arrayOf(key), null, null, null)
            .use { c ->
                if (c.moveToFirst()) {
                    val ts = c.getLong(1)
                    if (System.currentTimeMillis() - ts <= ttlMs) return c.getString(0)
                }
            }
        return null
    }

    fun cachePut(key: String, json: String) {
        val v = ContentValues().apply {
            put("k", key)
            put("json", json)
            put("ts", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("cache", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** 数据变动（上传/删除/清空）后作废缓存，保证下次看到的是最新结果 */
    fun cacheClear() {
        writableDatabase.delete("cache", null, null)
    }
}
