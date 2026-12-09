package com.tellex.cloud

import com.tellex.pos.integrations.HttpRequest
import com.tellex.pos.integrations.HttpResponse
import com.tellex.pos.integrations.HttpTransport
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A network problem with a short reason that is safe to show (no internal detail). */
class OutboundError(reason: String) : IOException(reason)

/**
 * Every call this server makes to an address someone typed in (SMS / WhatsApp providers, the Zomato / Swiggy
 * integrator) and to Tellex's own SMS provider goes through here:
 * - its own small pool of threads, so a slow provider can never hold the threads that serve the database;
 * - one deadline for the whole call (connect, send and the whole reply), enforced by closing the connection;
 * - public internet addresses only: loopback, private, link-local, carrier-grade NAT, multicast, unique-local IPv6 and
 *   the IPv4 forms hidden in IPv6 are refused. The JDK caches the name lookup, so the connection goes to the address
 *   that was checked;
 * - https only, no redirects (they could carry the key to another host), a capped reply.
 */
class SafeHttpTransport(
    private val totalMs: Long = 20_000,
    private val connectMs: Int = 8_000,
    private val maxReply: Int = 64 * 1024,
    private val allowPrivate: Boolean = System.getenv("TELLEX_OUTBOUND_ALLOW_PRIVATE") == "1",
) : HttpTransport {

    override suspend fun execute(req: HttpRequest): HttpResponse {
        val url = runCatching { URI(req.url).toURL() }.getOrNull() ?: throw OutboundError("Not a valid address")
        if (url.protocol.lowercase() != "https") throw OutboundError("Only https:// addresses are allowed")
        val host = url.host.orEmpty().removePrefix("[").removeSuffix("]")
        if (host.isEmpty()) throw OutboundError("Not a valid address")
        val result = withTimeoutOrNull(totalMs) {
            val addresses = withContext(dispatcher) {
                try { InetAddress.getAllByName(host).toList() } catch (_: UnknownHostException) { throw OutboundError("Server name not found") }
            }
            if (!allowPrivate && addresses.any { !isPublic(it) }) throw OutboundError("This address is not on the public internet")
            suspendCancellableCoroutine { cont ->
                val c = url.openConnection() as HttpURLConnection
                cont.invokeOnCancellation { runCatching { c.disconnect() } }
                pool.execute {
                    if (!cont.isActive) return@execute
                    try { cont.resume(exchange(c, req)) } catch (e: Throwable) { cont.resumeWithException(e) } finally { c.disconnect() }
                }
            }
        }
        return result ?: throw OutboundError("No answer within ${totalMs / 1000} seconds")
    }

    private fun exchange(c: HttpURLConnection, req: HttpRequest): HttpResponse = try {
        c.instanceFollowRedirects = false
        c.connectTimeout = connectMs; c.readTimeout = totalMs.toInt()
        c.requestMethod = req.method.name
        c.setRequestProperty("User-Agent", "TellexPOS")
        c.setRequestProperty("Accept", "application/json, text/plain, */*")
        req.headers.forEach { c.setRequestProperty(it.name, it.value) }
        if (req.body != null) {
            c.doOutput = true
            req.contentType?.let { ct -> if (req.headers.none { it.name.equals("Content-Type", true) }) c.setRequestProperty("Content-Type", ct) }
            c.setFixedLengthStreamingMode(req.body!!.size)
            c.outputStream.use { it.write(req.body) }
        }
        val code = c.responseCode
        val text = (if (code >= 400) c.errorStream else c.inputStream)?.use { s ->
            val buf = java.io.ByteArrayOutputStream(); val chunk = ByteArray(4096)
            while (buf.size() < maxReply) { val n = s.read(chunk); if (n < 0) break; buf.write(chunk, 0, minOf(n, maxReply - buf.size())) }
            buf.toString(Charsets.UTF_8)
        }.orEmpty()
        HttpResponse(code, text)
    } catch (e: OutboundError) { throw e } catch (e: IOException) { throw OutboundError(reason(e)) }

    companion object {
        private val n = AtomicInteger()
        /** Shared by every caller: at most this many outside calls at once, whatever the database is doing. */
        private val pool = Executors.newFixedThreadPool(32, ThreadFactory { r -> Thread(r, "outbound-${n.incrementAndGet()}").apply { isDaemon = true } })
        private val dispatcher = pool.asCoroutineDispatcher()

        internal fun reason(e: IOException): String = when (e) {
            is java.net.SocketTimeoutException -> "Timed out"
            is java.net.ConnectException, is java.net.NoRouteToHostException -> "Could not connect"
            is javax.net.ssl.SSLException -> "Secure connection (TLS) failed"
            is UnknownHostException -> "Server name not found"
            else -> "Network error"
        }

        /** True only for an ordinary public internet address. */
        fun isPublic(a: InetAddress): Boolean {
            if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isMulticastAddress) return false
            val b = a.address.map { it.toInt() and 0xff }
            if (a is Inet4Address) return isPublicV4(b)
            if (a is Inet6Address) {
                if ((b[0] and 0xfe) == 0xfc) return false                                 // fc00::/7 unique local
                if (b[0] == 0xfe && (b[1] and 0xc0) == 0xc0) return false                // fec0::/10 old site-local
                if (b.subList(0, 10).all { it == 0 } && (b[10] == 0xff && b[11] == 0xff || b[10] == 0 && b[11] == 0))
                    return isPublicV4(b.subList(12, 16))                                  // ::ffff:a.b.c.d and ::a.b.c.d
                if (b[0] == 0x00 && b[1] == 0x64 && b[2] == 0xff && b[3] == 0x9b) return isPublicV4(b.subList(12, 16))   // 64:ff9b::/96
                if (b[0] == 0x20 && b[1] == 0x02) return isPublicV4(b.subList(2, 6))     // 2002::/16 (6to4)
                if (b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x0d && b[3] == 0xb8) return false   // documentation
                return true
            }
            return false
        }

        private fun isPublicV4(b: List<Int>): Boolean = when {
            b[0] == 0 || b[0] == 10 || b[0] == 127 || b[0] >= 224 -> false             // this network, private, loopback, multicast, reserved
            b[0] == 100 && b[1] in 64..127 -> false                                     // carrier-grade NAT
            b[0] == 169 && b[1] == 254 -> false                                         // link-local (cloud metadata)
            b[0] == 172 && b[1] in 16..31 -> false
            b[0] == 192 && b[1] == 168 -> false
            b[0] == 192 && b[1] == 0 && (b[2] == 0 || b[2] == 2) -> false              // protocol assignments, documentation
            b[0] == 198 && (b[1] == 18 || b[1] == 19) -> false                          // benchmarking
            b[0] == 198 && b[1] == 51 && b[2] == 100 -> false
            b[0] == 203 && b[1] == 0 && b[2] == 113 -> false
            else -> true
        }
    }
}
