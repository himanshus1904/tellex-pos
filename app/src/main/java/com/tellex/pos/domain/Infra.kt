package com.tellex.pos.domain

import android.os.Build
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.AuditLog
import com.tellex.pos.data.db.NumberSequence
import com.tellex.pos.data.db.User
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AuditLogger @Inject constructor(private val db: AppDatabase) {
    private val device = "${Build.MANUFACTURER} ${Build.MODEL}".take(40)

    /** Call inside the same transaction as the change it records. */
    suspend fun log(actor: User?, action: String, entity: String, entityId: Any, details: String = "", approver: User? = null) {
        db.audit().insert(
            AuditLog(
                at = System.currentTimeMillis(), userId = actor?.id, userName = actor?.name ?: "system",
                approverId = approver?.id, approverName = approver?.name ?: "",
                action = action, entity = entity, entityId = entityId.toString(), details = details.take(2000),
                device = kotlinx.coroutines.currentCoroutineContext()[ActorElement]?.device?.let { "$it (via LAN)" }?.take(60) ?: device,
            )
        )
    }
}

@Singleton
class Sequences @Inject constructor(private val db: AppDatabase) {
    /** Must be called inside a transaction. Returns the next number and advances the counter. */
    suspend fun next(name: String, startAt: Long = 1): Long {
        val dao = db.sequences()
        val cur = dao.get(name)?.next ?: startAt
        dao.upsert(NumberSequence(name, cur + 1))
        return cur
    }

    suspend fun peek(name: String, startAt: Long = 1): Long = db.sequences().get(name)?.next ?: startAt
}
