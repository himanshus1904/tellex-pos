package com.tellex.pos.sync.client

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.tellex.pos.core.L
import com.tellex.pos.sync.Envelope
import com.tellex.pos.sync.InnerRequest
import com.tellex.pos.sync.InnerResponse
import com.tellex.pos.sync.LanCrypto
import com.tellex.pos.sync.LanPrefs
import com.tellex.pos.sync.PosServerService
import com.tellex.pos.sync.SealedResponse
import com.tellex.pos.sync.server.ErrorBody
import com.tellex.pos.sync.server.WaiterPairReq
import com.tellex.pos.sync.server.WaiterPairRes
import dagger.hilt.android.qualifiers.ApplicationContext
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** A failure the waiter should see. [network] = could not reach the main device (safe to retry). */
class LanError(val msg: L, val status: Int = 0, val code: String = "", val network: Boolean = false) : Exception(msg.en)

/**
 * Waiter phone side of the LAN link: encrypted requests to the main device (see LanCrypto/Envelope),
 * live "something changed" pushes, and re-discovery of the main device when its IP address changes.
 */
@Singleton
class WaiterClient @Inject constructor(@ApplicationContext private val ctx: Context, private val prefs: LanPrefs) {
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val http = HttpClient(CIO) {
        install(WebSockets)
        install(HttpTimeout) { requestTimeoutMillis = 12_000; connectTimeoutMillis = 4_000 }
        expectSuccess = false
    }
    private val mutex = Mutex()
    @Volatile var staffToken: String? = null
    private val _online = MutableStateFlow(true)
    val online: StateFlow<Boolean> = _online.asStateFlow()

    private val unreachable = L("Cannot reach the main device. Check that this phone is on the restaurant WiFi.", "मुख्य डिवाइस से संपर्क नहीं। देखें कि फ़ोन रेस्टोरेंट के WiFi पर है।")
    private val unpaired = L("This phone was removed from the main device. Connect it again.", "यह फ़ोन मुख्य डिवाइस से हटा दिया गया। फिर से जोड़ें।")

    fun isPaired() = prefs.waiterLink() != null

    /** One-time pairing using the QR secret (or the 6-digit code typed by hand). Returns the restaurant name. */
    suspend fun pair(host: String, port: Int, secret: String, phoneName: String, boxId: String): String {
        val kp = LanCrypto.newKeyPair()
        val pubA = LanCrypto.publicB64(kp)
        val req = WaiterPairReq(phoneName, pubA, LanCrypto.enc(LanCrypto.clientProof(secret, pubA, phoneName)))
        val resp = try {
            http.post("http://$host:$port/api/w/pair") { header("X-Tellex", "1"); contentType(ContentType.Application.Json); setBody(json.encodeToString(req)) }
        } catch (e: IOException) { throw LanError(unreachable, network = true) } catch (e: Exception) { throw LanError(unreachable, network = true) }
        val text = resp.bodyAsText()
        if (resp.status.value != 200) throw errorOf(resp.status.value, text)
        val res = json.decodeFromString<WaiterPairRes>(text)
        val expect = LanCrypto.serverProof(secret, res.pub, pubA, res.deviceId)
        if (!expect.contentEquals(LanCrypto.dec(res.proof))) throw LanError(L("This is not the right main device.", "यह सही मुख्य डिवाइस नहीं है।"))
        val key = LanCrypto.sessionKey(LanCrypto.ecdh(kp.private, res.pub), secret, res.deviceId)
        prefs.saveWaiterLink(LanPrefs.WaiterLink(host, port, res.deviceId, key, boxId, res.restaurant))
        staffToken = null
        return res.restaurant
    }

    fun unpair() { prefs.clearWaiterLink(); staffToken = null }

    private fun errorOf(status: Int, text: String): LanError {
        val e = runCatching { json.decodeFromString<ErrorBody>(text) }.getOrNull()
        return if (e != null) LanError(L(e.error.en, e.error.hi), status, e.code) else LanError(L("Request failed ($status).", "अनुरोध विफल ($status)।"), status)
    }

    /** Encrypted API call. Throws [LanError]. Requests are sent one at a time so counters stay in order. */
    suspend fun call(method: String, path: String, body: String = ""): String = mutex.withLock { callLocked(method, path, body) }

    private suspend fun callLocked(method: String, path: String, body: String): String {
        var link = prefs.waiterLink() ?: throw LanError(unpaired, 401, "PAIR")
        var attempt = 0
        while (true) {
            attempt++
            val counter = prefs.nextCounter()
            val sealed = Envelope.sealRequest(link.key, link.deviceId, counter, json.encodeToString(InnerRequest(method, path, body, staffToken.orEmpty())))
            val resp = try {
                http.post("http://${link.host}:${link.port}/api/w") { header("X-Tellex", "1"); contentType(ContentType.Application.Json); setBody(json.encodeToString(sealed)) }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                null
            }
            if (resp == null) {
                _online.value = false
                val moved = if (attempt == 1) rediscover(link) else null
                if (moved != null) { link = moved; continue }
                throw LanError(unreachable, network = true)
            }
            _online.value = true
            val text = resp.bodyAsText()
            when (resp.status.value) {
                200 -> {}
                401 -> { throw LanError(unpaired, 401, "PAIR") }
                409 -> if (attempt < 3) continue else throw LanError(L("Please try again.", "दोबारा कोशिश करें।"), 409)
                else -> throw LanError(L("The main device refused the request.", "मुख्य डिवाइस ने अनुरोध नहीं माना।"), resp.status.value)
            }
            val inner = json.decodeFromString<InnerResponse>(Envelope.openResponse(link.key, link.deviceId, counter, json.decodeFromString<SealedResponse>(text)))
            inner.tok?.let { staffToken = it }
            if (inner.st != 200) {
                val err = errorOf(inner.st, inner.b)
                if (err.code == "LOGIN") staffToken = null
                throw err
            }
            return inner.b
        }
    }

    suspend inline fun <reified T> get(path: String): T = json.decodeFromString(call("GET", path))
    suspend inline fun <reified B, reified T> post(path: String, body: B): T = json.decodeFromString(call("POST", path, json.encodeToString(body)))

    /** Finds the main device on the network again (its IP may have changed) by its box id. */
    private suspend fun rediscover(old: LanPrefs.WaiterLink): LanPrefs.WaiterLink? {
        if (old.boxId.isBlank()) return null
        val nsd = ctx.getSystemService(NsdManager::class.java) ?: return null
        val found = CompletableDeferred<String?>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, c: Int) { found.complete(null) }
            override fun onStopDiscoveryFailed(t: String, c: Int) {}
            override fun onServiceLost(i: NsdServiceInfo) {}
            @Suppress("DEPRECATION")
            override fun onServiceFound(i: NsdServiceInfo) {
                runCatching {
                    nsd.resolveService(i, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(s: NsdServiceInfo, c: Int) {}
                        override fun onServiceResolved(s: NsdServiceInfo) {
                            val box = s.attributes["box"]?.let { String(it) }
                            if (box == old.boxId) found.complete(s.host?.hostAddress)
                        }
                    })
                }
            }
        }
        return try {
            nsd.discoverServices(PosServerService.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            val host = withTimeoutOrNull(7_000) { found.await() } ?: return null
            if (host == old.host) return null
            Log.i("Tellex", "Main device moved to $host")
            prefs.updateHost(host)
            prefs.waiterLink()
        } finally { runCatching { nsd.stopServiceDiscovery(listener) } }
    }

    /** Live "something changed" topics from the main device. Reconnects forever while collected. */
    fun topics(): Flow<Set<String>> = channelFlow {
        var backoff = 1_000L
        while (true) {
            val link = prefs.waiterLink() ?: break
            try {
                http.webSocket("ws://${link.host}:${link.port}/ws/w?d=${link.deviceId}") {
                    val hello = (incoming.receive() as? Frame.Text)?.readText().orEmpty()
                    val nonce = Regex("\"nonce\":\"([0-9a-f]+)\"").find(hello)?.groupValues?.get(1) ?: return@webSocket
                    send(Frame.Text(LanCrypto.enc(LanCrypto.hmac(link.key, "ws".toByteArray(), nonce.toByteArray()))))
                    _online.value = true; backoff = 1_000L
                    for (f in incoming) {
                        val txt = (f as? Frame.Text)?.readText() ?: continue
                        val topics = Regex("\"([a-z]+)\"").findAll(txt.substringAfter("[")).map { it.groupValues[1] }.toSet()
                        if (topics.isNotEmpty()) send(topics)
                    }
                }
            } catch (e: Exception) {
                Log.d("Tellex", "live link: ${e.javaClass.simpleName}")
            }
            _online.value = false
            delay(backoff); backoff = (backoff * 2).coerceAtMost(15_000)
            if (backoff >= 8_000) prefs.waiterLink()?.let { rediscover(it) }
        }
    }
}
