package com.tellex.pos.data.repo

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.tellex.pos.core.L
import com.tellex.pos.core.PosError
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.SecretBox
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.DbKeyStore
import net.zetetic.database.sqlcipher.SQLiteDatabase
import com.tellex.pos.domain.AuditLogger
import com.tellex.pos.core.Perm
import com.tellex.pos.domain.Session
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Backups are full SQLCipher databases encrypted with an owner-chosen password (sqlcipher_export).
 * They can be restored on any device that knows the password. Restore replaces all tables inside
 * a single transaction after verifying the schema matches, so a bad file can never half-restore.
 */
@Singleton
class BackupRepository @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val db: AppDatabase,
    private val auth: AuthRepository,
    private val audit: AuditLogger,
    private val session: Session,
) {
    private val autoDir get() = File(ctx.filesDir, "auto_backups").apply { mkdirs() }
    private val prefs get() = ctx.getSharedPreferences("backup_meta", Context.MODE_PRIVATE)

    companion object { const val MIN_PASSWORD = 6 }

    fun suggestedName() = "Tellex_${TimeUtil.fileStamp()}.tlxbak"
    fun hasAutoPassword() = prefs.getString("pw", "").orEmpty().isNotEmpty()
    fun lastBackupAt() = prefs.getLong("last", 0L)
    fun autoBackups(): List<File> = autoDir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()

    suspend fun setAutoPassword(pw: String) {
        auth.authorize(Perm.COMPANY_SETTINGS, null)
        if (pw.length < MIN_PASSWORD) throw PosError(L("Password must be at least $MIN_PASSWORD characters.", "पासवर्ड कम से कम $MIN_PASSWORD अक्षर का हो।"))
        prefs.edit().putString("pw", SecretBox.seal(pw)).apply()
    }

    private fun sql() = db.openHelper.writableDatabase
    private val livePath get() = ctx.getDatabasePath(AppDatabase.NAME).absolutePath
    private fun devicePass() = DbKeyStore(ctx).getOrCreatePassphrase()

    /**
     * Opens a SEPARATE SQLCipher handle on the backup file and attaches the live DB to it.
     * ATTACH is never run on Room's own connection (that would disable WAL for the app and can
     * deadlock it). The live DB stays in WAL mode and Room keeps working during the backup.
     */
    private fun <T> withBackupFile(file: File, password: String, block: (SQLiteDatabase) -> T): T {
        val h = SQLiteDatabase.openOrCreateDatabase(file, password, null, null as net.zetetic.database.DatabaseErrorHandler?)
        try {
            h.execSQL("ATTACH DATABASE ? AS live KEY ?", arrayOf<Any>(livePath, devicePass()))
            try { return block(h) } finally { runCatching { h.execSQL("DETACH DATABASE live") } }
        } finally { h.close() }
    }

    private fun exportTo(file: File, password: String) {
        if (file.exists()) file.delete()
        withBackupFile(file, password) { h -> h.rawQuery("SELECT sqlcipher_export('main', 'live')", null).use { it.moveToFirst() } }
    }

    /** Manual backup to a user-chosen location (Drive, pen drive, Downloads). Owner only: the file contains everything. */
    suspend fun backupTo(uri: Uri, password: String) = withContext(Dispatchers.IO) {
        val (actor, _) = auth.authorize(Perm.COMPANY_SETTINGS, null)
        if (password.length < MIN_PASSWORD) throw PosError(L("Password must be at least $MIN_PASSWORD characters.", "पासवर्ड कम से कम $MIN_PASSWORD अक्षर का हो।"))
        val tmp = File(ctx.cacheDir, "export.tmp")
        try {
            exportTo(tmp, password)
            ctx.contentResolver.openOutputStream(uri, "w")?.use { out -> tmp.inputStream().use { it.copyTo(out) } } ?: throw PosError(L("Could not write the backup file.", "बैकअप फ़ाइल नहीं लिख पाए।"))
            prefs.edit().putLong("last", System.currentTimeMillis()).apply()
            db.withTransaction { audit.log(actor, "BACKUP_EXPORT", "backup", "manual", "${tmp.length()} bytes") }
        } finally { tmp.delete() }
    }

    /** Silent daily backup into app-private storage (keeps last 7). Called at day end. */
    suspend fun autoBackup(): Boolean = withContext(Dispatchers.IO) {
        val pw = SecretBox.open(prefs.getString("pw", "").orEmpty())
        if (pw.isEmpty()) return@withContext false
        runCatching {
            exportTo(File(autoDir, suggestedName()), pw)
            autoBackups().filter { it.name.startsWith("Tellex_") }.drop(7).forEach { it.delete() }
            prefs.edit().putLong("last", System.currentTimeMillis()).apply()
        }.onFailure { android.util.Log.e("Tellex", "auto backup failed", it) }.isSuccess
    }

    data class BackupInfo(val restaurant: String, val bills: Long, val lastBill: Long)

    private fun identity(h: SQLiteDatabase, schema: String): String? = runCatching {
        h.rawQuery("SELECT identity_hash FROM $schema.room_master_table LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    /**
     * Restore from a file. Owner only. A safety copy of current data is saved first, every table is
     * replaced in ONE transaction (all-or-nothing), then the app restarts with the restored data.
     */
    suspend fun restoreFrom(uri: Uri, password: String): BackupInfo = withContext(Dispatchers.IO) {
        val (actor, _) = auth.authorize(Perm.COMPANY_SETTINGS, null)
        val tmp = File(ctx.cacheDir, "restore.tmp")
        ctx.contentResolver.openInputStream(uri)?.use { input -> tmp.outputStream().use { input.copyTo(it) } } ?: throw PosError(L("Could not open the file.", "फ़ाइल नहीं खुली।"))
        val badFile = PosError(L("Wrong password or not a Tellex backup file.", "गलत पासवर्ड या यह Tellex बैकअप फ़ाइल नहीं है।"))
        try {
            // 1. verify the file + password before touching anything
            val probe = try { SQLiteDatabase.openDatabase(tmp.absolutePath, password, null, SQLiteDatabase.OPEN_READONLY, null as net.zetetic.database.DatabaseErrorHandler?, null as net.zetetic.database.sqlcipher.SQLiteDatabaseHook?) } catch (e: Exception) { throw badFile }
            val info = try {
                probe.rawQuery("SELECT (SELECT name FROM restaurant_profile LIMIT 1), (SELECT COUNT(*) FROM bills), (SELECT MAX(createdAt) FROM bills)", null).use { c ->
                    c.moveToFirst(); BackupInfo(c.getString(0) ?: "", c.getLong(1), if (c.isNull(2)) 0 else c.getLong(2))
                }
            } catch (e: Exception) { throw badFile } finally { probe.close() }
            db.withTransaction { audit.log(actor, "BACKUP_RESTORE_START", "backup", "file", "${info.restaurant} bills=${info.bills}") }

            // 2. safety copy of current data (stays on this device)
            val safety = SecretBox.open(prefs.getString("pw", "").orEmpty()).ifEmpty { "tellex-safety-" + ctx.packageName }
            exportTo(File(autoDir, "before_restore_${TimeUtil.fileStamp()}.tlxbak"), safety)

            // 3. replace all tables atomically
            withBackupFile(tmp, password) { h ->
                // Same schema, or an older one (columns added later keep their defaults). Never a newer one.
                val backupHash = identity(h, "main")
                val backupVersion = if (backupHash != null && backupHash == identity(h, "live")) AppDatabase.VERSION else AppDatabase.OLDER_SCHEMAS[backupHash]
                if (backupVersion == null)
                    throw PosError(L("This backup is from a newer app version. Update the app and try again.", "यह बैकअप नए ऐप वर्शन का है। ऐप अपडेट करके दोबारा कोशिश करें।"))
                fun tables(schema: String) = h.rawQuery("SELECT name FROM $schema.sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name NOT IN ('android_metadata','room_master_table')", null).use { c ->
                    val l = ArrayList<String>(); while (c.moveToNext()) l += c.getString(0); l
                }
                fun columns(schema: String, t: String) = h.rawQuery("PRAGMA $schema.table_info(`$t`)", null).use { c ->
                    val l = ArrayList<String>(); val i = c.getColumnIndexOrThrow("name"); while (c.moveToNext()) l += c.getString(i); l
                }
                val names = tables("live").filter { it !in AppDatabase.DEVICE_ONLY_TABLES }
                val inBackup = tables("main").toSet()
                h.beginTransaction()
                try {
                    names.forEach { t -> h.execSQL("DELETE FROM live.`$t`") }
                    names.filter { it in inBackup }.forEach { t ->
                        val backupCols = columns("main", t).toSet()
                        val cols = columns("live", t).filter { it in backupCols }.joinToString(",") { "`$it`" }
                        h.execSQL("INSERT INTO live.`$t` ($cols) SELECT $cols FROM main.`$t`")
                    }
                    // the cloud copy must be compared again from scratch after a restore
                    h.execSQL("DELETE FROM live.sync_log")
                    h.execSQL("UPDATE live.sync_state SET backfillDone = 0, confirmedSeq = 0")
                    h.setTransactionSuccessful()
                } finally { h.endTransaction() }
            }
            info
        } finally { tmp.delete() }
    }

    /** Restart the app process so every screen and cache reloads from the restored database. */
    fun restartApp() {
        session.logout()
        runCatching { db.close() }
        val i = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)?.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
        if (i != null) ctx.startActivity(i)
        Runtime.getRuntime().exit(0)
    }

    /** Purge: deletes closed orders/bills/KOTs older than [before]. Owner only, after a forced backup. */
    suspend fun purgeBefore(before: Long, backupUri: Uri, password: String): Int = withContext(Dispatchers.IO) {
        val (actor, _) = auth.authorize(Perm.COMPANY_SETTINGS, null)
        if (before > System.currentTimeMillis() - 90L * 86_400_000) throw PosError(L("You can only purge data older than 90 days.", "सिर्फ़ 90 दिन से पुराना डेटा हटा सकते हैं।"))
        db.sync().state()?.takeIf { it.enabled }?.let { s ->
            if (!s.backfillDone || db.sync().pending(s.confirmedSeq) > 0)
                throw PosError(L("The cloud has not received all data yet. Connect to the internet, wait for the upload to finish, then purge.", "क्लाउड को अभी पूरा डेटा नहीं मिला। इंटरनेट जोड़ें, अपलोड पूरा होने दें, फिर डेटा हटाएँ।"))
        }
        backupTo(backupUri, password)
        db.withTransaction {
            val s = sql()
            val n = s.query("SELECT COUNT(*) FROM bills WHERE createdAt < ? AND status != 'UNPAID'", arrayOf<Any>(before)).use { it.moveToFirst(); it.getInt(0) }
            s.execSQL("DELETE FROM payments WHERE billId IN (SELECT id FROM bills WHERE createdAt < ? AND status != 'UNPAID')", arrayOf<Any>(before))
            s.execSQL("DELETE FROM order_items WHERE orderId IN (SELECT id FROM orders WHERE createdAt < ? AND status IN ('SETTLED','CANCELLED','MERGED'))", arrayOf<Any>(before))
            s.execSQL("DELETE FROM kots WHERE orderId IN (SELECT id FROM orders WHERE createdAt < ? AND status IN ('SETTLED','CANCELLED','MERGED'))", arrayOf<Any>(before))
            s.execSQL("DELETE FROM bill_orders WHERE billId IN (SELECT id FROM bills WHERE createdAt < ? AND status != 'UNPAID')", arrayOf<Any>(before))
            s.execSQL("DELETE FROM orders WHERE createdAt < ? AND status IN ('SETTLED','CANCELLED','MERGED')", arrayOf<Any>(before))
            s.execSQL("DELETE FROM bills WHERE createdAt < ? AND status != 'UNPAID'", arrayOf<Any>(before))
            s.execSQL("DELETE FROM print_jobs WHERE createdAt < ?", arrayOf<Any>(before))
            audit.log(actor, "PURGE", "bills", "before=${TimeUtil.date(before)}", "$n bills removed (ledger kept)")
            n
        }
    }
}
