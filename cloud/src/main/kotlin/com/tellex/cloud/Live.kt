package com.tellex.cloud

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.postgresql.PGConnection
import org.slf4j.LoggerFactory
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Live screen updates. Business transactions call pg_notify('tellex_live', "<outlet>|topic,topic"); every server
 * listens on its own connection and pings the screens of that outlet connected to it. Screens then re-read what
 * they show. Pings carry no data, so a missed ping costs only freshness (screens also refresh on reconnect).
 */
class LiveHub {
    companion object {
        const val PER_DEVICE = 3
        const val PER_ACCOUNT = 30
        /** Inside a transaction: close this device's / account's live sockets on every server once it commits. */
        fun Tx.cutOffDevice(device: UUID) = one("SELECT pg_notify('tellex_live', ?)", "revoke|$device") { true }
        fun Tx.cutOffAccount(account: UUID) = one("SELECT pg_notify('tellex_live', ?)", "account|$account") { true }
    }

    /** One connected screen. [deviceId] is set for registered devices, so revoking the device closes it at once. */
    class Session(val outletId: UUID, val deviceId: UUID?, val accountId: UUID?) {
        val since = System.nanoTime()
        val out = Channel<String>(capacity = 64)
        @Volatile var closed = false
        fun send(msg: String) { if (!closed) out.trySend(msg) }
        fun close() { closed = true; out.close() }
    }

    private val byOutlet = ConcurrentHashMap<UUID, MutableSet<Session>>()

    /**
     * Adds a socket. A device keeps at most [PER_DEVICE] and a signed-in person [PER_ACCOUNT] on this server: the oldest
     * go first, so a phone that reconnects after a network drop (its old socket not yet noticed dead) is never refused.
     */
    fun add(s: Session) {
        val set = byOutlet.computeIfAbsent(s.outletId) { ConcurrentHashMap.newKeySet() }
        set.add(s)
        fun trim(mine: List<Session>, max: Int) { if (mine.size > max) mine.sortedBy { it.since }.take(mine.size - max).forEach { remove(it) } }
        s.deviceId?.let { d -> trim(byOutlet.values.flatMap { v -> v.filter { it.deviceId == d } }, PER_DEVICE) }
        s.accountId?.let { a -> trim(byOutlet.values.flatMap { v -> v.filter { it.accountId == a } }, PER_ACCOUNT) }
    }
    fun remove(s: Session) { byOutlet[s.outletId]?.remove(s); s.close() }

    fun publish(outlet: UUID, topics: List<String>) {
        val msg = """{"t":"changed","topics":[${topics.filter { it.matches(Regex("[a-z]{1,20}")) }.joinToString(",") { "\"$it\"" }}],"at":${System.currentTimeMillis()}}"""
        byOutlet[outlet]?.forEach { it.send(msg) }
    }

    fun closeDevice(deviceId: UUID) { byOutlet.values.forEach { set -> set.filter { it.deviceId == deviceId }.forEach { remove(it) } } }
    fun closeAccount(accountId: UUID) { byOutlet.values.forEach { set -> set.filter { it.accountId == accountId }.forEach { remove(it) } } }

    fun connected(outlet: UUID): Int = byOutlet[outlet]?.size ?: 0

    /**
     * Parses a notification payload: "<outlet uuid>|topic,topic" pings screens; "revoke|<device uuid>" and
     * "account|<account uuid>" close those sockets (on every server: a device removed on one server is cut off on all).
     */
    fun onNotify(payload: String) {
        when (payload.substringBefore('|')) {
            "revoke" -> { runCatching { UUID.fromString(payload.substringAfter('|')) }.getOrNull()?.let { closeDevice(it) }; return }
            "account" -> { runCatching { UUID.fromString(payload.substringAfter('|')) }.getOrNull()?.let { closeAccount(it) }; return }
        }
        val outlet = runCatching { UUID.fromString(payload.substringBefore('|')) }.getOrNull() ?: return
        publish(outlet, payload.substringAfter('|', "").split(',').filter { it.isNotBlank() })
    }

    /** Keeps a LISTEN connection open (reconnecting with back-off) and feeds notifications into the hub. */
    fun listen(scope: CoroutineScope, cfg: CloudConfig) = scope.launch(Dispatchers.IO) {
        val log = LoggerFactory.getLogger("live")
        var backoff = 1_000L
        while (isActive) {
            try {
                DriverManager.getConnection(cfg.dbUrl, cfg.dbUser, cfg.dbPassword).use { c ->
                    c.createStatement().use { it.execute("LISTEN tellex_live") }
                    val pg = c.unwrap(PGConnection::class.java)
                    backoff = 1_000L
                    log.info("live: listening")
                    while (isActive) {
                        pg.getNotifications(10_000)?.forEach { onNotify(it.parameter) }
                        // a cheap round trip so a dead connection is noticed
                        c.createStatement().use { it.execute("SELECT 1") }
                    }
                }
            } catch (e: Exception) {
                if (!isActive) break
                log.warn("live: connection lost (${e.javaClass.simpleName}); retrying in ${backoff / 1000}s")
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(30_000L)
            }
        }
    }
}
