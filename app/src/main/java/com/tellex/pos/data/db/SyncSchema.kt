package com.tellex.pos.data.db

import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Database-level change capture for cloud sync.
 *
 * Every synced table gets AFTER INSERT/UPDATE/DELETE triggers that append to sync_log, but only while
 * sync_state.enabled = 1, so restaurants that never switch the cloud on pay nothing. Triggers live in the
 * database, so no repository can forget to record a change, and hard deletes are captured too.
 *
 * Runs on every open: creates missing triggers (new tables in later versions are picked up automatically)
 * and gives rows from older versions or older backups their stable uuid.
 */
object SyncSchema {
    /** Never uploaded: device-only state, print queue, and connections holding device-sealed secrets. */
    val NOT_SYNCED = AppDatabase.DEVICE_ONLY_TABLES + setOf("sync_log", "sync_state", "print_jobs", "integrations")
    private val INTERNAL = setOf("android_metadata", "room_master_table", "sqlite_sequence")
    private const val NOW_MS = "CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)"

    val callback = object : RoomDatabase.Callback() {
        override fun onOpen(db: SupportSQLiteDatabase) = install(db)
    }

    fun tables(db: SupportSQLiteDatabase): List<String> =
        db.query("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'").use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }.filter { it !in INTERNAL }

    private class Col(val name: String, val pk: Int)

    private fun columns(db: SupportSQLiteDatabase, t: String): List<Col> = db.query("PRAGMA table_info(`$t`)").use { c ->
        val n = c.getColumnIndexOrThrow("name"); val pk = c.getColumnIndexOrThrow("pk")
        buildList { while (c.moveToNext()) add(Col(c.getString(n), c.getInt(pk))) }
    }

    fun install(db: SupportSQLiteDatabase) {
        val all = tables(db)
        if ("sync_log" !in all || "sync_state" !in all) return
        for (t in all) {
            val cols = columns(db, t)
            // stable ids are kept by the repositories on update (a self-correcting trigger would recurse when
            // recursive_triggers is on); here we only fill ids missing from older versions or older backups
            db.execSQL("DROP TRIGGER IF EXISTS `keep_uuid_$t`")
            if (cols.any { it.name == "uuid" }) db.execSQL("UPDATE `$t` SET uuid = lower(hex(randomblob(16))) WHERE uuid = '' OR uuid IS NULL")
            if (t in NOT_SYNCED) continue
            val keys = cols.filter { it.pk > 0 }.sortedBy { it.pk }.map { it.name }.ifEmpty { return@ifEmpty listOf("rowid") }
            fun key(row: String) = keys.joinToString(" || ':' || ") { "$row.`$it`" }
            for ((op, row, code) in listOf(Triple("INSERT", "NEW", "I"), Triple("UPDATE", "NEW", "U"), Triple("DELETE", "OLD", "D"))) {
                db.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS `sync_${t}_${code}` AFTER $op ON `$t` " +
                        "WHEN (SELECT enabled FROM sync_state WHERE id = 1) = 1 " +
                        "BEGIN INSERT INTO sync_log(tbl, rowKey, op, at) VALUES ('$t', ${key(row)}, '$code', $NOW_MS); END"
                )
            }
        }
    }
}
