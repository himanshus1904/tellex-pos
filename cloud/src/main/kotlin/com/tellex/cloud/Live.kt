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
    /** One connected screen. [deviceId] is set for registered devices, so revoking the device closes it at once. */
    class Session(val outletId: UUID, val deviceId: UUID?, val accountId: UUID?) {
        val out = Channel<String>(capacity = 64)
        @Volatile var closed = false
        fun send(msg: String) { if (!closed) out.trySend(msg) }
        fun close() { closed = true; out.close() }
    }

    private val byOutlet = ConcurrentHashMap<UUID, MutableSet<Session>>()

    fun add(s: Session) { byOutlet.computeIfAbsent(s.outletId) { ConcurrentHashMap.newKeySet() }.add(s) }
    fun remove(s: Session) { byOutlet[s.outletId]?.remove(s); s.close() }

    fun publish(outlet: UUID, topics: List<String>) {
        val msg = """{"t":"changed","topics":[${topics.filter { it.matches(Regex("[a-z]{1,20}")) }.joinToString(",") { "\"$it\"" }}],"at":${System.currentTimeMillis()}}"""
        byOutlet[outlet]?.forEach { it.send(msg) }
    }

    fun closeDevice(deviceId: UUID) { byOutlet.values.forEach { set -> set.filter { it.deviceId == deviceId }.forEach { remove(it) } } }

    fun connected(outlet: UUID): Int = byOutlet[outlet]?.size ?: 0

    /** Parses a notification payload "<outlet uuid>|topic,topic". */
    fun onNotify(payload: String) {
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
