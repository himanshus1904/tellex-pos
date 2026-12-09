package com.tellex.pos.net

import android.os.Build
import com.tellex.pos.BuildConfig
import com.tellex.pos.cloudproto.DeviceRegisterReq
import com.tellex.pos.cloudproto.DeviceRegisterRes
import com.tellex.pos.core.L
import com.tellex.pos.core.PosError
import com.tellex.pos.device.DeviceStore
import com.tellex.pos.device.RegisterCode
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import javax.inject.Inject
import javax.inject.Singleton

/** The same JSON settings as the cloud (unknown fields ignored, so a newer cloud never breaks an older app). */
val wireJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

/** A refusal from the cloud, with its message in English and Hindi. [perm] names the permission a manager can approve. */
class ApiException(val status: Int, val code: String, msg: L, val perm: String? = null) : PosError(msg)

/** The cloud could not be reached (no internet, server down, timeout). Safe to try again; counters bill offline. */
class NetworkException(cause: Throwable? = null) : PosError(
    L("No internet. Check the connection and try again.", "इंटरनेट नहीं है। कनेक्शन देखकर फिर से कोशिश करें।"),
) { init { cause?.let { initCause(it) } } }

@Serializable private class ErrorBody(val error: String = "", val code: String = "", val hi: String? = null, val perm: String? = null)

/** Who is signed in on this device, for the X-Staff-Session header. Set by the staff session. */
fun interface StaffToken { fun token(): String? }

/**
 * Every call this app makes to Tellex. Adds the device token (and the signed-in staff member's session), turns the
 * cloud's errors into [ApiException]s and lost connections into [NetworkException]s, and keeps [online] up to date.
 */
@Singleton
class Cloud @Inject constructor(private val device: DeviceStore) {
    private val http = HttpClient(CIO) {
        install(WebSockets)
        install(HttpTimeout) { connectTimeoutMillis = 8_000; requestTimeoutMillis = 25_000; socketTimeoutMillis = 25_000 }
        expectSuccess = false
    }
    val client: HttpClient get() = http

    @Volatile var staffToken: StaffToken = StaffToken { null }

    /** Called when the cloud says the signed-in staff session ended (idle, PIN changed, signed in elsewhere). */
    @Volatile var onStaffSignedOut: (L) -> Unit = {}

    private val _online = MutableStateFlow(true)
    /** False after a call failed to reach the cloud; true again after the next one gets through. */
    val online: StateFlow<Boolean> = _online.asStateFlow()
    fun markOnline(v: Boolean) { _online.value = v }

    /** The last time any call reached the cloud (epoch ms), and the cloud's clock minus ours at that moment. */
    @Volatile var lastContact: Long = 0L; private set
    @Volatile var clockSkew: Long = 0L

    val appVersion: String = BuildConfig.VERSION_NAME

    suspend fun register(c: RegisterCode, name: String): DeviceRegisterRes {
        val body = wireJson.encodeToString(DeviceRegisterReq.serializer(), DeviceRegisterReq(c.code, name.trim().take(40), "android ${Build.VERSION.RELEASE} ${Build.MODEL}".take(40), appVersion))
        val text = send(c.server, HttpMethod.Post, "/v1/devices/register", body, auth = false)
        return wireJson.decodeFromString(DeviceRegisterRes.serializer(), text).also { device.save(c.server, it) }
    }

    suspend fun <T> get(path: String, out: DeserializationStrategy<T>): T = wireJson.decodeFromString(out, call(HttpMethod.Get, path, null))

    suspend fun <B, T> post(path: String, body: B, inS: SerializationStrategy<B>, out: DeserializationStrategy<T>): T =
        wireJson.decodeFromString(out, call(HttpMethod.Post, path, wireJson.encodeToString(inS, body)))

    /** POST whose answer carries nothing the app needs ({"ok":true}). */
    suspend fun <B> post(path: String, body: B, inS: SerializationStrategy<B>) { call(HttpMethod.Post, path, wireJson.encodeToString(inS, body)) }

    suspend inline fun <reified T> get(path: String): T = get(path, serializer<T>())
    suspend inline fun <reified B, reified T> post(path: String, body: B): T = post(path, body, serializer<B>(), serializer<T>())
    suspend inline fun <reified B> postOk(path: String, body: B) = post(path, body, serializer<B>())
    suspend fun postEmpty(path: String) { call(HttpMethod.Post, path, "{}") }

    /** The raw answer text (for the few calls that answer something other than one JSON type). */
    suspend fun call(method: HttpMethod, path: String, body: String?): String {
        val reg = device.current ?: throw ApiException(401, "DEVICE_REVOKED", L("This device is not registered.", "यह डिवाइस रजिस्टर नहीं है।"))
        return send(reg.server, method, path, body, auth = true)
    }

    private suspend fun send(server: String, method: HttpMethod, path: String, body: String?, auth: Boolean): String {
        val resp = try {
            http.request(server + path) {
                this.method = method
                header("X-Tellex-App", appVersion)
                if (auth) {
                    device.current?.let { header("Authorization", "Device ${it.token}") }
                    staffToken.token()?.let { header("X-Staff-Session", it) }
                }
                if (body != null) { contentType(ContentType.Application.Json); setBody(body) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _online.value = false
            throw NetworkException(e)
        }
        val text = try { resp.bodyAsText() } catch (e: CancellationException) { throw e } catch (e: Exception) { _online.value = false; throw NetworkException(e) }
        val status = resp.status.value
        // a proxy or captive portal answering instead of Tellex (hotel / mall Wi-Fi login pages) is "no internet" too
        val looksLikeOurs = resp.headers["Content-Type"]?.startsWith("application/json") == true
        if (status in 500..599 && !looksLikeOurs || (status in 200..299 && !looksLikeOurs && text.isNotEmpty())) {
            _online.value = false
            throw NetworkException()
        }
        _online.value = true
        lastContact = System.currentTimeMillis()
        resp.headers["Date"]?.let { d -> runCatching { java.time.ZonedDateTime.parse(d, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull() }
            ?.let { clockSkew = it - lastContact }
        if (status in 200..299) return text
        fail(status, text)
    }

    /** Turns the cloud's error answer into an [ApiException] (and acts on a removed device or an ended staff session). */
    private fun fail(status: Int, text: String): Nothing {
        val e = runCatching { wireJson.decodeFromString(ErrorBody.serializer(), text) }.getOrNull() ?: ErrorBody("Something went wrong. Please try again.", "SERVER")
        val msg = L(e.error.ifBlank { "Something went wrong. Please try again." }, e.hi ?: e.error.ifBlank { "कुछ गड़बड़ हुई। कृपया दोबारा कोशिश करें।" })
        when (e.code) {
            "DEVICE_REVOKED" -> device.clear()
            "STAFF_LOGIN" -> onStaffSignedOut(msg)
        }
        throw ApiException(status, e.code, msg, e.perm)
    }

    /**
     * POSTs [body] and reads a text/event-stream answer line by line, calling [onEvent] for each event (pings skipped).
     * Answers can take a while (the server sends a ping every 2 s), so this call has its own longer timeouts.
     * Cancelling the coroutine closes the connection, which stops the work on the server.
     */
    suspend fun stream(path: String, body: String, onEvent: suspend (String, kotlinx.serialization.json.JsonObject) -> Unit) {
        val reg = device.current ?: throw ApiException(401, "DEVICE_REVOKED", L("This device is not registered.", "यह डिवाइस रजिस्टर नहीं है।"))
        try {
            http.preparePost(reg.server + path) {
                header("X-Tellex-App", appVersion)
                header("Authorization", "Device ${reg.token}")
                staffToken.token()?.let { header("X-Staff-Session", it) }
                header("Accept", "text/event-stream")
                contentType(ContentType.Application.Json); setBody(body)
                timeout { requestTimeoutMillis = 330_000; socketTimeoutMillis = 30_000 }
            }.execute { resp ->
                _online.value = true; lastContact = System.currentTimeMillis()
                if (resp.status.value !in 200..299) fail(resp.status.value, resp.bodyAsText())
                val ch = resp.bodyAsChannel()
                var event = "message"; val data = StringBuilder()
                while (true) {
                    val line = ch.readUTF8Line() ?: break
                    when {
                        line.isEmpty() -> {
                            if (event != "ping" && data.isNotEmpty())
                                runCatching { wireJson.parseToJsonElement(data.toString()) as kotlinx.serialization.json.JsonObject }.getOrNull()?.let { onEvent(event, it) }
                            event = "message"; data.clear()
                        }
                        line.startsWith("event:") -> event = line.removePrefix("event:").trim()
                        line.startsWith("data:") -> data.append(line.removePrefix("data:").trim())
                    }
                }
            }
        } catch (e: CancellationException) { throw e
        } catch (e: ApiException) { throw e
        } catch (e: PosError) { throw e
        } catch (e: Exception) { _online.value = false; throw NetworkException(e) }
    }
}
