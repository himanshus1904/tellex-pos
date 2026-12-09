package com.tellex.pos.sync.server

import android.content.Context
import android.util.Log
import com.tellex.pos.core.Crypto
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.sync.Envelope
import com.tellex.pos.sync.InnerRequest
import com.tellex.pos.sync.InnerResponse
import com.tellex.pos.sync.LanCrypto
import com.tellex.pos.sync.SealedRequest
import dagger.hilt.android.qualifiers.ApplicationContext
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.contentLength
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.utils.io.writeStringUtf8
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.CloseReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import java.net.InetAddress
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds

/**
 * The web server on the main device (port 8686). Serves the browser screens from assets/web, the JSON API,
 * the encrypted waiter API, and live-update WebSockets. Only answers devices on the restaurant's own network.
 */
@Singleton
class LanServer @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val router: ApiRouter,
    private val deviceAuth: DeviceAuth,
    private val hub: LiveHub,
    private val db: AppDatabase,
    private val ai: com.tellex.pos.sync.cloud.AiAssistant,
) {
    companion object {
        const val PORT = 8686
        const val DEVICE_COOKIE = "tlx_dev"
        const val SESSION_COOKIE = "tlx_ses"
        private const val MAX_BODY = 256 * 1024
        private val ASSETS = setOf(
            "index.html", "billing.html", "kitchen.html", "counter.html", "dashboard.html",
            "app.js", "index.js", "billing.js", "kitchen.js", "counter.js", "dashboard.js", "style.css", "logo.png",
            "charts.js", "charts.css", "ai-chat.js", "ai-chat.css",
        )
        private val FONTS = setOf("inter-regular.woff2", "inter-medium.woff2", "inter-semibold.woff2", "inter-bold.woff2", "OFL.txt")

        fun cookie(name: String, value: String, maxAgeSec: Long?): String =
            "$name=$value; Path=/; HttpOnly; SameSite=Strict" + (maxAgeSec?.let { "; Max-Age=$it" } ?: "")

        /** Restaurant network only: loopback, private IPv4 ranges, link-local, IPv6 unique-local. */
        fun isPrivate(ip: String): Boolean = runCatching {
            val clean = ip.removePrefix("/").substringBefore('%')
            if (clean.isEmpty() || !(clean[0].isDigit() || clean.contains(':'))) return false // literal IPs only, never DNS
            val a = InetAddress.getByName(clean)
            val b = a.address
            a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress || (b.size == 16 && (b[0].toInt() and 0xFE) == 0xFC)
        }.getOrDefault(false)

        /** Host header must be an IP address, localhost or a .local name (blocks DNS-rebinding attacks). */
        fun isAllowedHost(host: String?): Boolean {
            if (host.isNullOrBlank()) return false
            if (host.startsWith("[")) return true // IPv6 literal
            val name = host.substringBefore(':')
            return name == "localhost" || name.endsWith(".local") || Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(name)
        }
    }

    private var engine: EmbeddedServer<*, *>? = null
    private val _connections = MutableStateFlow(0)
    /** Open live connections (screens/phones currently online). */
    val connections: StateFlow<Int> = _connections.asStateFlow()
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    @Synchronized
    fun start() {
        if (engine != null) return
        hub.start()
        engine = embeddedServer(CIO, port = PORT, host = "0.0.0.0") {
            install(WebSockets) {
                pingPeriod = 20.seconds
                timeout = 45.seconds
                maxFrameSize = 64 * 1024
            }
            routing {
                get("/") { if (guard(call, false)) asset(call, "index.html") }
                get("/{file}") { if (guard(call, false)) asset(call, call.parameters["file"].orEmpty()) }
                get("/fonts/{file}") { if (guard(call, false)) font(call, call.parameters["file"].orEmpty()) }
                get("/api/{path...}") { if (guard(call, false)) api(call) }
                post("/api/w") { if (guard(call, true)) waiter(call) }
                post("/api/ai/chat") { if (guard(call, true)) aiChat(call) }
                post("/api/ai/feedback") { if (guard(call, true)) aiFeedback(call) }
                post("/api/{path...}") { if (guard(call, true)) api(call) }
                webSocket("/ws") {
                    if (!guard(call, false)) return@webSocket
                    val dev = deviceAuth.browserDevice(call.request.cookies[DEVICE_COOKIE]) ?: return@webSocket close(CloseReason(4401, "pair"))
                    live(this, dev.id)
                }
                webSocket("/ws/w") {
                    if (!guard(call, false)) return@webSocket
                    val id = call.request.queryParameters["d"]?.toLongOrNull() ?: return@webSocket close(CloseReason(4401, "pair"))
                    val (_, key) = deviceAuth.waiterKey(id) ?: return@webSocket close(CloseReason(4401, "pair"))
                    // challenge-response: prove the phone holds the device key
                    val nonce = Crypto.hex(Crypto.randomBytes(16))
                    send(Frame.Text("""{"nonce":"$nonce"}"""))
                    val reply = withTimeoutOrNull(10_000) { (incoming.receive() as? Frame.Text)?.readText() }
                    val expect = LanCrypto.enc(LanCrypto.hmac(key, "ws".toByteArray(), nonce.toByteArray()))
                    if (reply == null || !Crypto.constantTimeEquals(reply.trim().toByteArray(), expect.toByteArray())) return@webSocket close(CloseReason(4401, "auth"))
                    live(this, id)
                }
            }
        }.start(wait = false)
        _running.value = true
        Log.i("Tellex", "LAN server on :$PORT")
    }

    @Synchronized
    fun stop() {
        engine?.stop(500, 2_000)
        engine = null
        hub.stop()
        _running.value = false
        _connections.value = 0
    }

    private suspend fun live(s: io.ktor.server.websocket.DefaultWebSocketServerSession, deviceId: Long) {
        _connections.value++
        try {
            s.send(Frame.Text("""{"t":["hello"]}"""))
            val pump = s.launch {
                hub.events.collect { topics -> s.send(Frame.Text("""{"t":[${topics.joinToString(",") { "\"$it\"" }}]}""")) }
            }
            val watchdog = s.launch { // cut off revoked devices
                while (true) { delay(30_000); if (db.devices().active(deviceId) == null) { s.close(CloseReason(4401, "revoked")); break } }
            }
            for (f in s.incoming) { /* clients only send pings */ }
            pump.cancel(); watchdog.cancel()
        } finally {
            _connections.value = (_connections.value - 1).coerceAtLeast(0)
        }
    }

    private fun ip(call: ApplicationCall) = call.request.local.remoteAddress

    private suspend fun guard(call: ApplicationCall, isPost: Boolean): Boolean {
        val host = call.request.headers[HttpHeaders.Host]
        val fail = when {
            !isPrivate(ip(call)) -> "network"
            !isAllowedHost(host) -> "host"
            isPost && call.request.headers["X-Tellex"] != "1" -> "header"
            call.request.headers[HttpHeaders.Origin]?.let { it != "http://$host" } == true -> "origin"
            (call.request.contentLength() ?: 0) > MAX_BODY -> "size"
            else -> null
        }
        if (fail != null) {
            Log.w("Tellex", "LAN refused ($fail) from ${ip(call)}")
            call.respondText("""{"error":{"en":"Not allowed.","hi":"अनुमति नहीं।"},"code":"REFUSED"}""", ContentType.Application.Json, HttpStatusCode.Forbidden)
            return false
        }
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header("X-Frame-Options", "DENY")
        call.response.header("Referrer-Policy", "no-referrer")
        call.response.header(HttpHeaders.CacheControl, "no-store")
        return true
    }

    private suspend fun asset(call: ApplicationCall, name: String) {
        if (name !in ASSETS) { call.respondText("Not found", status = HttpStatusCode.NotFound); return }
        val bytes = withContext(Dispatchers.IO) { ctx.assets.open("web/$name").use { it.readBytes() } }
        val type = when (name.substringAfterLast('.')) {
            "html" -> ContentType.Text.Html.withParameter("charset", "utf-8")
            "js" -> ContentType.Application.JavaScript.withParameter("charset", "utf-8")
            "css" -> ContentType.Text.CSS.withParameter("charset", "utf-8")
            "png" -> ContentType.Image.PNG
            "wav" -> ContentType.parse("audio/wav")
            else -> ContentType.Application.OctetStream
        }
        if (name.endsWith(".html")) call.response.header("Content-Security-Policy",
            "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'self'; media-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
        call.respondBytes(bytes, type)
    }

    private suspend fun font(call: ApplicationCall, name: String) {
        if (name !in FONTS) { call.respondText("Not found", status = HttpStatusCode.NotFound); return }
        val bytes = withContext(Dispatchers.IO) { ctx.assets.open("web/fonts/$name").use { it.readBytes() } }
        call.respondBytes(bytes, if (name.endsWith(".woff2")) ContentType.parse("font/woff2") else ContentType.Text.Plain.withParameter("charset", "utf-8"))
    }

    private suspend fun api(call: ApplicationCall) {
        val ip = ip(call)
        val dev = deviceAuth.browserDevice(call.request.cookies[DEVICE_COOKIE])?.also { deviceAuth.seen(it, ip) }
        val token = call.request.cookies[SESSION_COOKIE]
        val staff = dev?.let { deviceAuth.staff(token, it) }
        val body = if (call.request.httpMethod.value == "POST") call.receiveText().take(MAX_BODY) else ""
        val res = router.handle(
            ApiRequest(call.request.httpMethod.value, call.request.path(), call.request.queryParameters.entries().associate { it.key to it.value.first() }, body, ip, dev, staff, token)
        )
        res.cookies.forEach { call.response.headers.append(HttpHeaders.SetCookie, it) }
        call.respondText(res.body, ContentType.Application.Json, HttpStatusCode.fromValue(res.status))
    }

    /** The paired browser's logged-in staff member, or a JSON refusal already sent. */
    private suspend fun aiStaff(call: ApplicationCall): com.tellex.pos.data.db.User? {
        val dev = deviceAuth.browserDevice(call.request.cookies[DEVICE_COOKIE])?.also { deviceAuth.seen(it, ip(call)) }
            ?: return null.also { aiRefuse(call, 401, "PAIR", "This device is not connected to the main device yet.", "यह डिवाइस अभी मुख्य डिवाइस से नहीं जुड़ा है।") }
        return deviceAuth.staff(call.request.cookies[SESSION_COOKIE], dev)
            ?: null.also { aiRefuse(call, 401, "LOGIN", "Please log in with your PIN.", "कृपया अपने PIN से लॉग इन करें।") }
    }

    private suspend fun aiRefuse(call: ApplicationCall, status: Int, code: String, en: String, hi: String = en) =
        call.respondText(router.json.encodeToString(ErrorBody(Msg(en, hi), code)), ContentType.Application.Json, HttpStatusCode.fromValue(status))

    /**
     * AI chat for the browser screens (LAN dashboard, Windows app): forwards to Tellex Cloud with this device's
     * token and the staff member's permissions, and pipes the event stream back. If the browser goes away the
     * write fails, this call is cancelled and the cloud connection is closed with it.
     */
    private suspend fun aiChat(call: ApplicationCall) {
        val staff = aiStaff(call) ?: return
        val body = runCatching { router.json.parseToJsonElement(call.receiveText().take(MAX_BODY)) as kotlinx.serialization.json.JsonObject }.getOrNull()
            ?: return aiRefuse(call, 400, "BAD", "Bad request.", "गलत अनुरोध।")
        fun str(o: kotlinx.serialization.json.JsonObject?, k: String) = (o?.get(k) as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
        val message = str(body, "message")?.trim().orEmpty()
        if (message.isEmpty() || message.length > 2_000) return aiRefuse(call, 400, "BAD", "Type a question (up to 2000 characters).", "सवाल लिखें (2000 अक्षर तक)।")
        if (!ai.isAvailable()) return aiRefuse(call, 402, "ADDON_REQUIRED", "AI Assistant is an add-on. Contact your Account Manager to activate it.",
            "AI सहायक एक ऐड-ऑन है। चालू करवाने के लिए अपने अकाउंट मैनेजर से संपर्क करें।")
        val ctxObj = body["context"] as? kotlinx.serialization.json.JsonObject
        val context = ctxObj?.keys?.take(8)?.mapNotNull { k -> str(ctxObj, k)?.let { k to it.take(80) } }?.toMap().orEmpty() + ("surface" to "browser on the restaurant network")
        val req = ai.request(staff, message, str(body, "conversationId"), str(body, "lang").orEmpty(), context)
        call.response.header("X-Accel-Buffering", "no")
        call.respondBytesWriter(ContentType.Text.EventStream, HttpStatusCode.OK) {
            suspend fun send(event: String, data: String) { writeStringUtf8("event: $event\ndata: $data\n\n"); flush() }
            try {
                ai.chat(req) { e, d -> if (e.matches(Regex("^[a-z]{1,12}$"))) send(e, d.replace("\n", " ")) }
            } catch (e: com.tellex.pos.sync.cloud.CloudError) {
                val msg = if (e.network) "Could not reach Tellex Cloud. Check the internet on the main device." else e.message
                send("error", router.json.encodeToString(kotlinx.serialization.json.buildJsonObject { put("code", kotlinx.serialization.json.JsonPrimitive(e.code)); put("message", kotlinx.serialization.json.JsonPrimitive(msg)) }))
            }
        }
    }

    private suspend fun aiFeedback(call: ApplicationCall) {
        aiStaff(call) ?: return
        val req = runCatching { router.json.decodeFromString<com.tellex.pos.cloudproto.AiFeedbackReq>(call.receiveText().take(MAX_BODY)) }.getOrNull()
            ?: return aiRefuse(call, 400, "BAD", "Bad request.", "गलत अनुरोध।")
        try {
            ai.feedback(req.messageId, req.rating)
            call.respondText("""{"ok":true}""", ContentType.Application.Json)
        } catch (e: com.tellex.pos.sync.cloud.CloudError) {
            aiRefuse(call, if (e.status in 400..599) e.status else 502, e.code, e.message)
        }
    }

    /** Encrypted API for waiter phones: decrypt → same router → encrypt. */
    private suspend fun waiter(call: ApplicationCall) {
        val ip = ip(call)
        val refused: suspend (Int, String) -> Unit = { st, code -> call.respondText("""{"code":"$code"}""", ContentType.Application.Json, HttpStatusCode.fromValue(st)) }
        val sealed = runCatching { router.json.decodeFromString<SealedRequest>(call.receiveText().take(MAX_BODY)) }.getOrNull() ?: return refused(400, "BAD")
        val (dev, key) = deviceAuth.waiterKey(sealed.d) ?: return refused(401, "PAIR")
        val plain = runCatching { Envelope.openRequest(key, sealed) }.getOrNull() ?: return refused(400, "BAD")
        if (db.devices().advanceCounter(dev.id, sealed.n) != 1) return refused(409, "REPLAY")
        deviceAuth.seen(dev, ip)
        val inner = runCatching { router.json.decodeFromString<InnerRequest>(plain) }.getOrNull() ?: return refused(400, "BAD")
        val path = inner.p.substringBefore('?')
        if (!path.startsWith("/api/") || path.startsWith("/api/w")) return refused(400, "BAD")
        val query = inner.p.substringAfter('?', "").split('&').filter { '=' in it }.associate {
            java.net.URLDecoder.decode(it.substringBefore('='), "UTF-8") to java.net.URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
        val token = inner.s.ifBlank { null }
        val staff = deviceAuth.staff(token, dev)
        val res = router.handle(ApiRequest(inner.m, path, query, inner.b, ip, dev, staff, token))
        val out = Envelope.sealResponse(key, dev.id, sealed.n, router.json.encodeToString(InnerResponse(res.status, res.body, res.sessionToken)))
        call.respondText(router.json.encodeToString(out), ContentType.Application.Json)
    }
}
