package com.tellex.pos.messaging

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.tellex.pos.R
import com.tellex.pos.data.SecretBox
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.IntegrationConfig
import com.tellex.pos.data.db.IntegrationStatus
import com.tellex.pos.data.db.MsgStatus
import com.tellex.pos.data.db.OutboxMessage
import com.tellex.pos.data.repo.MessagingRepository
import com.tellex.pos.di.AppScope
import com.tellex.pos.integrations.ChannelState
import com.tellex.pos.integrations.Decision
import com.tellex.pos.integrations.HttpEngine
import com.tellex.pos.integrations.MessageText
import com.tellex.pos.integrations.MsgChannel
import com.tellex.pos.integrations.MsgEvent
import com.tellex.pos.integrations.OutboxPolicy
import com.tellex.pos.integrations.SendContext
import com.tellex.pos.integrations.SendOutcome
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import java.time.LocalTime
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sends queued messages. Runs inside the app process: wakes when a message is queued, when the network
 * comes back, and when the next retry is due. Messages survive restarts in the database.
 *
 * Guarantees: a message is never lost while it is still worth sending; it can, rarely, be sent twice
 * (power cut between the provider accepting it and us recording that).
 */
@Singleton
class MessageDispatcher @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val db: AppDatabase,
    private val repo: MessagingRepository,
    @AppScope private val scope: CoroutineScope,
) {
    private val dao get() = db.messaging()
    private val json = Json { ignoreUnknownKeys = true }
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val lock = Mutex()
    private val started = AtomicBoolean(false)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            runCatching { repo.releaseStuckAndPurge(); repo.importLegacySms() }.onFailure { android.util.Log.e(TAG, "messaging start-up", it) }
            launch { dao.nextDueFlow().collect { kick() } }
            registerNetworkCallback()
            while (true) {
                runCatching { drain() }.onFailure { android.util.Log.e(TAG, "drain", it) }
                val next = runCatching { dao.nextDue() }.getOrNull()
                val wait = if (next == null) IDLE_MS else (next - System.currentTimeMillis()).coerceIn(1_000, IDLE_MS)
                withTimeoutOrNull(wait) { wake.receive() }
            }
        }
    }

    fun kick() { wake.trySend(Unit) }

    private fun registerNetworkCallback() {
        runCatching {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = kick()
            })
        }
    }

    private suspend fun drain() = lock.withLock {
        var rounds = 0
        while (rounds++ < 50) {
            val batch = dao.due(System.currentTimeMillis(), 20)
            if (batch.isEmpty()) return@withLock
            batch.forEach { m ->
                runCatching { process(m) }.onFailure { e ->
                    android.util.Log.e(TAG, "message ${m.id}", e)
                    val now = System.currentTimeMillis()
                    val fresh = dao.message(m.id) ?: return@onFailure
                    if (fresh.status == MsgStatus.PENDING || fresh.status == MsgStatus.SENDING) {
                        val attempts = fresh.attempts + 1
                        dao.update(fresh.copy(status = MsgStatus.PENDING, attempts = attempts, nextAttemptAt = now + OutboxPolicy.backoff(attempts),
                            lastError = "Internal error: ${e.javaClass.simpleName}", updatedAt = now))
                    }
                }
            }
        }
    }

    private suspend fun process(m: OutboxMessage) {
        val now = System.currentTimeMillis()
        val event = MsgEvent.of(m.event) ?: return finish(m, MsgStatus.SKIPPED, "Unknown message type", now)
        val cfg = dao.event(m.event)
        if (cfg == null || !cfg.enabled) return finish(m, MsgStatus.SKIPPED, "Message type was switched off", now)
        val order = OutboxPolicy.parseChannels(cfg.channels)
        val integrations = dao.integrations().associateBy { it.channel }
        val templates = dao.templates(m.event).associateBy { it.channel }
        val states = MsgChannel.entries.associateWith { c ->
            val i = integrations[c.name]
            val t = templates[c.name]
            ChannelState(
                channel = c,
                ready = i != null && i.enabled && !(i.secretEnc.isNotEmpty() && SecretBox.open(i.secretEnc).isEmpty()),
                healthy = i != null && (i.status != IntegrationStatus.FAILED || now - i.checkedAt >= OutboxPolicy.PROBE_EVERY_MS),
                hasTemplate = t != null && (t.text.isNotBlank() || t.templateId.isNotBlank()),
                requiresOptIn = i?.requireOptIn == true,
                unchecked = i?.status == IntegrationStatus.NOT_SET,
            )
        }
        val tried = OutboxPolicy.parseChannels(m.channelsTried).toSet()
        when (val d = OutboxPolicy.decide(now, m.expiresAt, m.consent, tried, order, states, LocalTime.now().hour, m.lastError)) {
            is Decision.Expire -> finish(m, MsgStatus.EXPIRED, d.reason, now)
            is Decision.Skip -> finish(m, MsgStatus.SKIPPED, d.reason, now)
            is Decision.Fail -> finish(m, MsgStatus.FAILED, d.reason, now)
            is Decision.Wait -> dao.update(m.copy(nextAttemptAt = d.until, lastError = d.reason, updatedAt = now))
            is Decision.Send -> send(m, d.channel, integrations[d.channel.name]!!, templates[d.channel.name]!!, tried)
        }
    }

    private suspend fun send(m: OutboxMessage, channel: MsgChannel, i: IntegrationConfig, t: com.tellex.pos.data.db.MessageTemplate, tried: Set<MsgChannel>) {
        val start = System.currentTimeMillis()
        if (dao.claim(m.id, channel.name, start) == 0) return
        val vars: Map<String, String> = runCatching { json.decodeFromString<Map<String, String>>(m.varsJson) }.getOrDefault(emptyMap())
        val outcome = HttpEngine.send(
            repo.transport, repo.profileOf(i),
            SendContext(
                apiKey = SecretBox.open(i.secretEnc), userName = i.userName, senderId = i.senderId, entityId = i.entityId,
                templateId = t.templateId, language = t.language, to = m.toPhone,
                message = MessageText.render(t.text, vars, channel), params = MessageText.params(MessageText.parseParams(t.params), vars),
            ),
        )
        val now = System.currentTimeMillis()
        val attempts = m.attempts + 1
        when (outcome) {
            is SendOutcome.Sent -> {
                dao.update(m.copy(status = MsgStatus.SENT, channel = channel.name, attempts = attempts, sentAt = now, providerMsgId = outcome.providerId, lastError = "", updatedAt = now))
                if (i.status != IntegrationStatus.OK || i.failStreak != 0) dao.setHealth(channel.name, IntegrationStatus.OK, "Working", now, 0)
            }
            is SendOutcome.Retry -> dao.update(m.copy(status = MsgStatus.PENDING, channel = channel.name, attempts = attempts,
                nextAttemptAt = minOf(now + OutboxPolicy.backoff(attempts), m.expiresAt), lastError = "${channel.label}: ${outcome.reason}", updatedAt = now))
            is SendOutcome.Rejected -> {
                // try the next channel straight away; the decision step turns "nothing left" into FAILED
                dao.update(m.copy(status = MsgStatus.PENDING, channel = channel.name, attempts = attempts, nextAttemptAt = now,
                    channelsTried = (tried + channel).joinToString(",") { it.name }, lastError = "${channel.label}: ${outcome.reason}", updatedAt = now))
                val streak = i.failStreak + 1
                val failed = streak >= OutboxPolicy.FAILS_BEFORE_UNHEALTHY
                dao.setHealth(channel.name, if (failed) IntegrationStatus.FAILED else i.status, outcome.reason.take(300), now, streak)
                if (failed && i.status != IntegrationStatus.FAILED) notifyFailed(channel, outcome.reason)
            }
        }
    }

    private suspend fun finish(m: OutboxMessage, status: MsgStatus, reason: String, now: Long) =
        dao.update(m.copy(status = status, lastError = reason.take(300), updatedAt = now))

    private fun notifyFailed(channel: MsgChannel, reason: String) = runCatching {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return@runCatching
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return@runCatching
        nm.createNotificationChannel(NotificationChannel(ALERTS, "Alerts", NotificationManager.IMPORTANCE_HIGH))
        val open = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
        val pi = open?.let { android.app.PendingIntent.getActivity(ctx, 0, it, android.app.PendingIntent.FLAG_IMMUTABLE) }
        nm.notify(1000 + channel.ordinal, NotificationCompat.Builder(ctx, ALERTS)
            .setSmallIcon(R.drawable.ic_launcher_mono)
            .setContentTitle("${channel.label} messages are not being sent")
            .setContentText(reason.take(120))
            .setStyle(NotificationCompat.BigTextStyle().bigText("${reason.take(300)}\n\nOpen More → Messages to fix the connection."))
            .setContentIntent(pi).setAutoCancel(true).build())
    }

    companion object {
        private const val TAG = "TellexMsg"
        private const val IDLE_MS = 15 * 60_000L
        const val ALERTS = "alerts"
    }
}
