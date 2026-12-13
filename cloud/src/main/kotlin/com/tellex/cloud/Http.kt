package com.tellex.cloud

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

/** A refusal with a message safe to show to the user. */
/** [perm] names the permission when [code] is APPROVAL_NEEDED, so the device can ask a manager for exactly that. */
class ApiError(val status: HttpStatusCode, val code: String, message: String, val perm: String? = null) : Exception(message)

fun bad(msg: String, code: String = "BAD_REQUEST") = ApiError(HttpStatusCode.BadRequest, code, msg)
fun denied(msg: String = "Not allowed.") = ApiError(HttpStatusCode.Forbidden, "FORBIDDEN", msg)
fun unauth(msg: String = "Please sign in again.") = ApiError(HttpStatusCode.Unauthorized, "UNAUTHORIZED", msg)
fun notFound(msg: String = "Not found.") = ApiError(HttpStatusCode.NotFound, "NOT_FOUND", msg)

/** [hi] is the Hindi text of [error] when the rule has one (counter screens show the chosen language). */
@Serializable class ErrorBody(val error: String, val code: String, val hi: String? = null, val perm: String? = null)

private fun sqlState(e: Throwable): String? {
    var c: Throwable? = e
    while (c != null) { if (c is java.sql.SQLException && c.sqlState != null) return c.sqlState; c = c.cause }
    return null
}

private val log = LoggerFactory.getLogger("api")

/** Uniform handler: JSON out, errors mapped, unexpected errors logged without request bodies. */
suspend fun ApplicationCall.handle(block: suspend () -> Any) {
    securityHeaders()
    try {
        when (val r = block()) {
            is String -> respondText(r, ContentType.Application.Json)
            is Streamed -> Unit
            is RawBytes -> {
                response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"" + r.fileName.filter { c -> c.isLetterOrDigit() || c in "._-" } + "\"")
                respondBytes(r.bytes, r.type)
            }
            is Raw -> {
                r.fileName?.let { response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"" + it.filter { c -> c.isLetterOrDigit() || c in "._-" } + "\"") }
                respondText(r.text, r.type)
            }
            else -> respondText("{\"ok\":true}", ContentType.Application.Json)
        }
    } catch (e: ApiError) {
        respondText(json.encodeToString(ErrorBody.serializer(), ErrorBody(e.message ?: "", e.code, perm = e.perm)), ContentType.Application.Json, e.status)
    } catch (e: com.tellex.pos.core.PosError) {
        // a POS rule (day not started, bill already paid, …), in English and Hindi
        respondText(json.encodeToString(ErrorBody.serializer(), ErrorBody(e.msg.en, "RULE", e.msg.hi)), ContentType.Application.Json, HttpStatusCode.Conflict)
    } catch (e: kotlinx.serialization.SerializationException) {
        respondText(json.encodeToString(ErrorBody.serializer(), ErrorBody("The request was not understood.", "BAD_JSON")), ContentType.Application.Json, HttpStatusCode.BadRequest)
    } catch (e: Exception) {
        // two devices changed the same thing at the same moment: the database kept one, the other is told to refresh
        if (sqlState(e) in setOf("23505", "40001", "40P01")) {
            log.warn("conflict ${sqlState(e)}: ${request.local.method.value} ${request.local.uri.substringBefore('?')}")
            respondText(json.encodeToString(ErrorBody.serializer(), ErrorBody("Someone else just changed this. Refresh and try again.", "CONFLICT", "किसी और ने अभी इसे बदला है। रीफ़्रेश करके फिर से करें।")), ContentType.Application.Json, HttpStatusCode.Conflict)
            return
        }
        log.error("request failed: ${request.local.method.value} ${request.local.uri.substringBefore('?')}", e)
        respondText(json.encodeToString(ErrorBody.serializer(), ErrorBody("Something went wrong. Please try again.", "SERVER")), ContentType.Application.Json, HttpStatusCode.InternalServerError)
    }
}

/** [cache] replaces the default no-store for the few public files that may be cached (the bill page's stylesheets). */
fun ApplicationCall.securityHeaders(cache: String = "no-store") {
    response.header("X-Content-Type-Options", "nosniff")
    response.header("Referrer-Policy", "no-referrer")
    response.header("X-Frame-Options", "DENY")
    response.header("Cache-Control", cache)
    response.header("Strict-Transport-Security", "max-age=31536000")
}

/** The block already answered (e.g. a text/event-stream); nothing more to send. */
object Streamed

/** A non-JSON answer (e.g. a CSV download). */
class Raw(val text: String, val type: ContentType, val fileName: String? = null)
/** A file download (an Excel report). */
class RawBytes(val bytes: ByteArray, val type: ContentType, val fileName: String)

/** Reads the body with a hard size limit (also for chunked bodies without Content-Length). */
suspend fun ApplicationCall.bodyBytes(limit: Long = 256 * 1024): ByteArray {
    request.header(HttpHeaders.ContentLength)?.toLongOrNull()?.let { if (it > limit) throw ApiError(HttpStatusCode.PayloadTooLarge, "TOO_LARGE", "The request is too large.") }
    val bytes = receiveChannel().readRemaining(limit + 1).readByteArray()
    if (bytes.size > limit) throw ApiError(HttpStatusCode.PayloadTooLarge, "TOO_LARGE", "The request is too large.")
    return bytes
}

suspend fun ApplicationCall.body(limit: Long = 256 * 1024): String = bodyBytes(limit).decodeToString()

suspend inline fun <reified T> ApplicationCall.receiveJson(limit: Long = 256 * 1024): T = json.decodeFromString(body(limit))

inline fun <reified T> T.toJson(): String = json.encodeToString(kotlinx.serialization.serializer<T>(), this)

/** How many proxies of ours stand in front of the API (DINEX_PROXY_HOPS, default 1: Caddy). */
private val proxyHops = Env.get("DINEX_PROXY_HOPS")?.toIntOrNull()?.coerceIn(1, 5) ?: 1

/**
 * Client address. Behind a proxy set DINEX_TRUST_PROXY=1. The address is read from the right of X-Forwarded-For
 * (each proxy appends the address it saw), skipping our own [proxyHops] - 1 inner proxies: entries further left were
 * written by the client and can be anything.
 */
fun ApplicationCall.ip(trustProxy: Boolean): String {
    if (!trustProxy) return request.local.remoteAddress
    val hops = request.headers.getAll("X-Forwarded-For").orEmpty().flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }
    return hops.getOrNull(hops.size - proxyHops)?.take(64) ?: request.local.remoteAddress
}

/**
 * Who a request is counted against: the credential it carries (device token, account token or session cookie), hashed so
 * no token sits in memory as a key; without one, the client address. Counting by credential matters in India: phones on
 * mobile data share public addresses through the carrier, and a food court shares one Wi-Fi address, so a per-address
 * limit would throttle unrelated restaurants. [ip] still gets its own, much higher, ceiling against floods.
 */
fun ApplicationCall.limitKey(trustProxy: Boolean): String {
    val cred = request.header(HttpHeaders.Authorization)?.trim()?.takeIf { it.isNotEmpty() }
        ?: request.cookieOr(Auth.COOKIE, Auth.LEGACY_COOKIE) ?: request.cookieOr(Devices.DEVICE_COOKIE, Devices.LEGACY_DEVICE_COOKIE)
    if (cred.isNullOrEmpty()) return "ip:" + ip(trustProxy)
    val d = java.security.MessageDigest.getInstance("SHA-256").digest(cred.toByteArray())
    return "c:" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(d.copyOf(18))
}

/** Sliding-window limiter in memory (per server). OTP limits are also enforced in the database. Idle keys are swept. */
class RateLimiter(private val max: Int, private val windowMs: Long) {
    private val hits = ConcurrentHashMap<String, ArrayDeque<Long>>()
    private val calls = java.util.concurrent.atomic.AtomicLong()
    fun allow(key: String, now: Long = System.currentTimeMillis()): Boolean {
        if (calls.incrementAndGet() % SWEEP_EVERY == 0L || hits.size > MAX_KEYS) sweep(now)
        val q = hits.computeIfAbsent(key) { ArrayDeque() }
        synchronized(q) {
            while (q.isNotEmpty() && q.first() <= now - windowMs) q.removeFirst()
            if (q.size >= max) return false
            q.addLast(now); return true
        }
    }
    /** Forgets keys with no hit inside the window (a sweep racing a hit can forget that one hit: lenient, never stricter). */
    internal fun sweep(now: Long = System.currentTimeMillis()) {
        hits.entries.removeIf { (_, q) -> synchronized(q) { q.isEmpty() || q.last() <= now - windowMs } }
    }
    internal fun size() = hits.size
    private companion object { const val SWEEP_EVERY = 5_000L; const val MAX_KEYS = 200_000 }
}

object Phone {
    /** Indian mobile as 10 digits, or null. */
    fun normalize(raw: String): String? {
        var d = raw.filter { it.isDigit() }
        if (d.length == 12 && d.startsWith("91")) d = d.drop(2)
        if (d.length == 11 && d.startsWith("0")) d = d.drop(1)
        return d.takeIf { Regex("^[6-9][0-9]{9}$").matches(it) }
    }
    fun mask(p: String) = if (p.length >= 10) p.take(2) + "••••••" + p.takeLast(2) else "••••"
}
