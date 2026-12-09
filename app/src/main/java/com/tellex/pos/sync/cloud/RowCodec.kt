package com.tellex.pos.sync.cloud

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.SyncSchema
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Generic table rows <-> JSON for cloud upload and restore. Works for every synced table, including ones added
 * by later versions, without per-table code. Secrets never leave the device.
 */
class RowCodec(private val db: SupportSQLiteDatabase) {
    companion object {
        /** PINs, the recovery code and device-sealed secrets stay on the device. */
        fun private(col: String) = col in setOf("pinHash", "pinSalt", "recoveryHash", "recoverySalt") || col.endsWith("Enc")
    }

    class Column(val name: String, val pk: Int, val notNull: Boolean, val hasDefault: Boolean, val type: String)

    private val cols = HashMap<String, List<Column>>()

    fun columns(t: String): List<Column> = cols.getOrPut(t) {
        db.query("PRAGMA table_info(`$t`)").use { c ->
            buildList { while (c.moveToNext()) add(Column(c.getString(c.getColumnIndexOrThrow("name")), c.getInt(c.getColumnIndexOrThrow("pk")),
                c.getInt(c.getColumnIndexOrThrow("notnull")) == 1, !c.isNull(c.getColumnIndexOrThrow("dflt_value")), c.getString(c.getColumnIndexOrThrow("type")).uppercase())) }
        }
    }

    fun keyColumns(t: String): List<String> = columns(t).filter { it.pk > 0 }.sortedBy { it.pk }.map { it.name }.ifEmpty { listOf("rowid") }

    fun syncedTables(): List<String> = SyncSchema.tables(db).filter { it !in SyncSchema.NOT_SYNCED }

    private fun obj(c: Cursor): JsonObject {
        val m = LinkedHashMap<String, JsonElement>()
        for (i in 0 until c.columnCount) {
            val n = c.getColumnName(i)
            if (private(n)) continue
            m[n] = when (c.getType(i)) {
                Cursor.FIELD_TYPE_NULL -> JsonNull
                Cursor.FIELD_TYPE_INTEGER -> JsonPrimitive(c.getLong(i))
                Cursor.FIELD_TYPE_FLOAT -> JsonPrimitive(c.getDouble(i))
                Cursor.FIELD_TYPE_STRING -> JsonPrimitive(c.getString(i))
                else -> continue
            }
        }
        return JsonObject(m)
    }

    private fun keyOf(c: Cursor, keys: List<String>) = keys.joinToString(":") { c.getString(c.getColumnIndexOrThrow(it)) }

    /** The current row for [key] ("12" or "3:7"), or null if it no longer exists. */
    fun read(t: String, key: String): JsonObject? {
        val keys = keyColumns(t)
        val parts = if (keys.size == 1) listOf(key) else key.split(':', limit = keys.size)
        if (parts.size != keys.size) return null
        return db.query("SELECT * FROM `$t` WHERE " + keys.joinToString(" AND ") { "`$it` = ?" }, parts.toTypedArray()).use { c -> if (c.moveToFirst()) obj(c) else null }
    }

    /** One page of a table, for the first full upload. */
    fun page(t: String, offset: Int, limit: Int): List<Pair<String, JsonObject>> {
        val keys = keyColumns(t)
        val sel = if (keys == listOf("rowid")) "rowid, *" else "*"
        return db.query("SELECT $sel FROM `$t` ORDER BY rowid LIMIT $limit OFFSET $offset").use { c ->
            buildList { while (c.moveToNext()) add(keyOf(c, keys) to obj(c)) }
        }
    }

    /**
     * Restore: inserts a row from the cloud. Columns this version does not have are ignored; NOT NULL columns
     * missing from the cloud copy (e.g. PINs, which are never uploaded) get an empty value.
     */
    fun insert(t: String, data: JsonObject) {
        val local = columns(t)
        val names = ArrayList<String>(); val values = ArrayList<Any?>()
        for (col in local) {
            val v = data[col.name]
            val value: Any? = when {
                v == null || v is JsonNull -> if (col.notNull && !col.hasDefault && col.pk == 0) (if (col.type.contains("INT") || col.type.contains("REAL")) 0 else "") else null
                v is JsonPrimitive && v.isString -> v.content
                v is JsonPrimitive -> v.longOrNull ?: v.doubleOrNull ?: v.booleanOrNull?.let { if (it) 1L else 0L } ?: v.content
                else -> v.toString()
            }
            if (value == null && (v == null || col.hasDefault)) continue
            names += col.name; values += value
        }
        if (names.isEmpty()) return
        db.execSQL("INSERT OR REPLACE INTO `$t` (" + names.joinToString(",") { "`$it`" } + ") VALUES (" + names.joinToString(",") { "?" } + ")", values.toTypedArray())
    }

    fun clearForRestore() {
        val all = SyncSchema.tables(db).filter { it !in AppDatabase.DEVICE_ONLY_TABLES && it != "print_jobs" && it != "integrations" }
        all.forEach { db.execSQL("DELETE FROM `$it`") }
    }
}
