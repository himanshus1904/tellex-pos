package com.tellex.pos.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

enum class IntegrationStatus { NOT_SET, OK, FAILED }
enum class MsgStatus { PENDING, SENDING, SENT, FAILED, EXPIRED, SKIPPED }

/**
 * One messaging connection (SMS, WhatsApp or RCS) set up by the restaurant's admin.
 * [secretEnc] is sealed with this device's Android Keystore; after a restore on another device it cannot be
 * opened and the screen asks for the key again.
 */
@Entity(tableName = "integrations")
data class IntegrationConfig(
    @PrimaryKey val channel: String,
    val enabled: Boolean = false,
    val profileJson: String = "{}",
    val secretEnc: String = "",
    val userName: String = "",
    val senderId: String = "",
    val entityId: String = "",
    val requireOptIn: Boolean = false,
    val status: IntegrationStatus = IntegrationStatus.NOT_SET,
    val statusMsg: String = "",
    val checkedAt: Long = 0,
    val lastOkAt: Long = 0,
    val balanceText: String = "",
    val failStreak: Int = 0,
    val updatedAt: Long = 0,
    val updatedBy: Long? = null,
)

/** Per message type: on/off and which channels to try, in order (e.g. "WHATSAPP,SMS"). */
@Entity(tableName = "message_events")
data class MessageEventConfig(
    @PrimaryKey val event: String,
    val enabled: Boolean = false,
    val channels: String = "SMS",
    val delayMinutes: Int = 0,
    /** Owner messages only: the number to send to. */
    val toPhone: String = "",
    val updatedAt: Long = 0,
)

/** The wording (and provider template id) of one message type on one channel. */
@Entity(tableName = "message_templates", primaryKeys = ["event", "channel"])
data class MessageTemplate(
    val event: String,
    val channel: String,
    val templateId: String = "",
    val text: String = "",
    /** Comma-separated variable names sent as {var1}, {var2}… (WhatsApp / RCS template APIs). */
    val params: String = "",
    val language: String = "en",
    val updatedAt: Long = 0,
)

/**
 * The send queue and message log. A row is written in the same transaction as the business event, so a paid
 * bill always gets exactly one queued message no matter which device (tablet, PC, waiter phone) paid it.
 * Device-only: a restored backup must never re-send old messages.
 */
@Entity(
    tableName = "message_outbox",
    indices = [Index(value = ["dedupeKey"], unique = true), Index(value = ["status", "nextAttemptAt"]), Index("createdAt")],
)
data class OutboxMessage(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** e.g. "BILL_PAID:<bill uuid>" — the same event can never queue twice. */
    val dedupeKey: String,
    val event: String,
    val toPhone: String,
    val varsJson: String,
    val consent: Boolean = false,
    val channel: String = "",
    val channelsTried: String = "",
    val status: MsgStatus = MsgStatus.PENDING,
    val attempts: Int = 0,
    val nextAttemptAt: Long,
    val expiresAt: Long,
    val providerMsgId: String = "",
    val lastError: String = "",
    val refType: String = "",
    val refId: Long = 0,
    val createdAt: Long,
    val updatedAt: Long,
    val sentAt: Long? = null,
)

data class OutboxCount(val status: MsgStatus, val n: Int)

@Dao
interface MessagingDao {
    @Query("SELECT * FROM integrations") fun integrationsFlow(): Flow<List<IntegrationConfig>>
    @Query("SELECT * FROM integrations") suspend fun integrations(): List<IntegrationConfig>
    @Query("SELECT * FROM integrations WHERE channel = :channel") suspend fun integration(channel: String): IntegrationConfig?
    @Upsert suspend fun upsertIntegration(c: IntegrationConfig)
    @Query("UPDATE integrations SET status = :status, statusMsg = :msg, checkedAt = :at, failStreak = :streak, lastOkAt = CASE WHEN :status = 'OK' THEN :at ELSE lastOkAt END WHERE channel = :channel")
    suspend fun setHealth(channel: String, status: IntegrationStatus, msg: String, at: Long, streak: Int)
    @Query("UPDATE integrations SET balanceText = :text WHERE channel = :channel") suspend fun setBalance(channel: String, text: String)

    @Query("SELECT * FROM message_events") fun eventsFlow(): Flow<List<MessageEventConfig>>
    @Query("SELECT * FROM message_events") suspend fun events(): List<MessageEventConfig>
    @Query("SELECT * FROM message_events WHERE event = :event") suspend fun event(event: String): MessageEventConfig?
    @Upsert suspend fun upsertEvent(e: MessageEventConfig)

    @Query("SELECT * FROM message_templates") fun templatesFlow(): Flow<List<MessageTemplate>>
    @Query("SELECT * FROM message_templates WHERE event = :event") suspend fun templates(event: String): List<MessageTemplate>
    @Query("SELECT * FROM message_templates WHERE event = :event AND channel = :channel") suspend fun template(event: String, channel: String): MessageTemplate?
    @Upsert suspend fun upsertTemplate(t: MessageTemplate)

    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun enqueue(m: OutboxMessage): Long
    @Update suspend fun update(m: OutboxMessage)
    @Query("SELECT * FROM message_outbox WHERE id = :id") suspend fun message(id: Long): OutboxMessage?
    @Query("SELECT * FROM message_outbox WHERE status = 'PENDING' AND nextAttemptAt <= :now ORDER BY nextAttemptAt, id LIMIT :limit")
    suspend fun due(now: Long, limit: Int): List<OutboxMessage>
    @Query("SELECT MIN(nextAttemptAt) FROM message_outbox WHERE status = 'PENDING'") fun nextDueFlow(): Flow<Long?>
    @Query("SELECT MIN(nextAttemptAt) FROM message_outbox WHERE status = 'PENDING'") suspend fun nextDue(): Long?
    /** Claims a message for sending; returns 0 if someone else already took it. */
    @Query("UPDATE message_outbox SET status = 'SENDING', channel = :channel, updatedAt = :now WHERE id = :id AND status = 'PENDING'")
    suspend fun claim(id: Long, channel: String, now: Long): Int
    /** After a crash or power cut mid-send: put the message back (it may be sent twice, never lost). */
    @Query("UPDATE message_outbox SET status = 'PENDING', nextAttemptAt = :now, updatedAt = :now WHERE status = 'SENDING'")
    suspend fun releaseStuck(now: Long): Int
    @Query("SELECT * FROM message_outbox WHERE (:status IS NULL OR status = :status) ORDER BY createdAt DESC, id DESC LIMIT 300")
    fun logFlow(status: MsgStatus?): Flow<List<OutboxMessage>>
    @Query("SELECT status, COUNT(*) AS n FROM message_outbox WHERE createdAt >= :since GROUP BY status") fun countsFlow(since: Long): Flow<List<OutboxCount>>
    @Query("DELETE FROM message_outbox WHERE createdAt < :before AND status != 'PENDING' AND status != 'SENDING'") suspend fun purge(before: Long): Int
    /** A bill was cancelled: drop its messages that have not gone out yet. */
    @Query("UPDATE message_outbox SET status = 'SKIPPED', lastError = :reason, updatedAt = :now WHERE refType = :refType AND refId = :refId AND status = 'PENDING'")
    suspend fun cancelPending(refType: String, refId: Long, reason: String, now: Long): Int
}
