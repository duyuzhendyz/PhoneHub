package com.phonehub.toolbox

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray

/**
 * 工具箱本地数据库（news.md §14）。
 *
 * 用原生 [SQLiteOpenHelper]，不引 Room —— 免得往 `build.gradle.kts` 加 ksp/room 依赖。
 * 两张表：`apps`（应用表）、`app_comm_grants`（应用通信授权表）。
 */
class ToolboxDb(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    companion object {
        private const val DB_NAME = "toolbox.db"
        private const val DB_VERSION = 1

        private const val T_APPS = "apps"
        private const val T_GRANTS = "app_comm_grants"
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $T_APPS (
                id           TEXT PRIMARY KEY,
                name         TEXT NOT NULL,
                version      TEXT NOT NULL,
                author       TEXT,
                description  TEXT,
                iconPath     TEXT,
                entry        TEXT,
                settings     TEXT,
                installPath  TEXT NOT NULL,
                installedAt  INTEGER NOT NULL,
                lastUsedAt   INTEGER NOT NULL,
                enabled      INTEGER NOT NULL DEFAULT 1,
                manifestJson TEXT,
                capabilities TEXT
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE $T_GRANTS (
                fromAppId TEXT NOT NULL,
                toAppId   TEXT NOT NULL,
                grantedAt INTEGER NOT NULL,
                PRIMARY KEY (fromAppId, toAppId)
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 起步，暂无迁移；将来加字段时在这里按 oldVersion 分支 ALTER TABLE。
    }

    // ================== 应用表 ==================

    /** 全部应用（含被禁用的）。排序交给调用方。 */
    fun listApps(): List<ToolboxApp> {
        val out = ArrayList<ToolboxApp>()
        readableDatabase.query(T_APPS, null, null, null, null, null, null)?.use { c ->
            while (c.moveToNext()) out.add(c.toApp())
        }
        return out
    }

    fun getApp(id: String): ToolboxApp? {
        readableDatabase.query(T_APPS, null, "id=?", arrayOf(id), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.toApp()
        }
        return null
    }

    /** 安装 / 覆盖更新（同 id 覆盖）。 */
    fun upsert(app: ToolboxApp) {
        writableDatabase.insertWithOnConflict(
            T_APPS, null, app.toValues(), SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    fun setEnabled(id: String, enabled: Boolean) {
        writableDatabase.update(
            T_APPS, ContentValues().apply { put("enabled", if (enabled) 1 else 0) },
            "id=?", arrayOf(id)
        )
    }

    /** 记一次「最近使用」（打开应用时调用，用于排序）。 */
    fun touchLastUsed(id: String, at: Long = System.currentTimeMillis()) {
        writableDatabase.update(
            T_APPS, ContentValues().apply { put("lastUsedAt", at) }, "id=?", arrayOf(id)
        )
    }

    fun deleteApp(id: String) {
        writableDatabase.delete(T_APPS, "id=?", arrayOf(id))
        // 顺带清掉跟它相关的通信授权，避免残留
        writableDatabase.delete(T_GRANTS, "fromAppId=? OR toAppId=?", arrayOf(id, id))
    }

    // ================== 应用通信授权表 ==================

    /** 首次授权后永久有效（news.md §9.2）。 */
    fun grantComm(fromAppId: String, toAppId: String) {
        writableDatabase.insertWithOnConflict(
            T_GRANTS, null,
            ContentValues().apply {
                put("fromAppId", fromAppId)
                put("toAppId", toAppId)
                put("grantedAt", System.currentTimeMillis())
            },
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    fun isCommGranted(fromAppId: String, toAppId: String): Boolean {
        readableDatabase.query(
            T_GRANTS, arrayOf("fromAppId"), "fromAppId=? AND toAppId=?",
            arrayOf(fromAppId, toAppId), null, null, null
        )?.use { c -> return c.moveToFirst() }
        return false
    }

    // ================== Cursor 映射 ==================

    private fun Cursor.toApp(): ToolboxApp = ToolboxApp(
        id = str("id"),
        name = str("name"),
        version = str("version"),
        author = str("author"),
        description = str("description"),
        iconPath = str("iconPath"),
        entry = str("entry"),
        settings = str("settings"),
        installPath = str("installPath"),
        installedAt = long("installedAt"),
        lastUsedAt = long("lastUsedAt"),
        enabled = long("enabled") != 0L,
        manifestJson = str("manifestJson"),
        capabilities = str("capabilities").let { raw ->
            if (raw.isBlank()) emptyList() else runCatching {
                val arr = JSONArray(raw)
                (0 until arr.length()).map { arr.optString(it, "") }.filter { it.isNotBlank() }
            }.getOrDefault(emptyList())
        }
    )

    private fun Cursor.str(col: String): String =
        getColumnIndex(col).let { if (it < 0) "" else getString(it).orEmpty() }

    private fun Cursor.long(col: String): Long =
        getColumnIndex(col).let { if (it < 0) 0L else getLong(it) }

    private fun ToolboxApp.toValues(): ContentValues = ContentValues().apply {
        put("id", id)
        put("name", name)
        put("version", version)
        put("author", author)
        put("description", description)
        put("iconPath", iconPath)
        put("entry", entry)
        put("settings", settings)
        put("installPath", installPath)
        put("installedAt", installedAt)
        put("lastUsedAt", lastUsedAt)
        put("enabled", if (enabled) 1 else 0)
        put("manifestJson", manifestJson)
        put("capabilities", JSONArray(capabilities).toString())
    }
}
