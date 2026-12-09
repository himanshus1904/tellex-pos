package com.tellex.pos.integrations

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI
import java.net.URLEncoder

/*
 * Restaurant-configured HTTP integrations ("bring your own provider").
 *
 * The restaurant's admin describes their provider's API once as a [HttpProfile]: URL, method, headers and
 * body with {placeholders}. One engine sends every provider's messages; no provider-specific code.
 *
 * Pure Kotlin (no Android imports) so it is unit-tested on the JVM and can move to the cloud server unchanged.
 */

enum class HttpMethod { GET, POST }
enum class BodyType { NONE, FORM, JSON, TEXT }

/** How the customer's mobile number is written into the request. */
enum class PhoneFormat { TEN_DIGIT, WITH_91, PLUS_91 }

@Serializable
data class HeaderKV(val name: String, val value: String)

@Serializable
data class HttpProfile(
    val method: HttpMethod = HttpMethod.GET,
    val url: String = "",
    val headers: List<HeaderKV> = emptyList(),
    val bodyType: BodyType = BodyType.NONE,
    val body: String = "",
    val phoneFormat: PhoneFormat = PhoneFormat.TEN_DIGIT,
    /** Reply must contain this text to count as sent (blank = any 2xx reply counts). */
    val successContains: String = "",
    /** Reply containing this text counts as failed even with a 2xx status (e.g. "error"). */
    val failureContains: String = "",
    /** Dotted JSON path of the provider's message id in the reply, e.g. "data.id" (optional). */
    val messageIdField: String = "",
    /** Optional GET URL that returns the balance; used for the health check without spending a message. */
    val balanceUrl: String = "",
    /** Dotted JSON path of the balance in that reply (blank = show the reply text). */
    val balanceField: String = "",
)

/** Everything a request may need. Secrets are only here in memory; never stored in plain text. */
data class SendContext(
    val apiKey: String,
    val userName: String = "",
    val senderId: String = "",
    val entityId: String = "",
    val templateId: String = "",
    val language: String = "en",
    val to: String,
    val message: String,
    /** Ordered template parameters for {var1}..{var10} (WhatsApp / RCS template APIs). */
    val params: List<String> = emptyList(),
)

data class HttpRequest(val method: HttpMethod, val url: String, val headers: List<HeaderKV>, val body: ByteArray?, val contentType: String?)

data class HttpResponse(val code: Int, val body: String)

/** Abstracts the network so the engine can be tested with a fake. */
fun interface HttpTransport {
    /** Must throw [java.io.IOException] for network failures (no connection, DNS, timeout). */
    suspend fun execute(req: HttpRequest): HttpResponse
}

sealed interface SendOutcome {
    data class Sent(val providerId: String) : SendOutcome
    /** Worth trying again later with the same channel (network down, provider busy). */
    data class Retry(val reason: String) : SendOutcome
    /** This channel will not deliver this message (rejected, bad key, bad number). */
    data class Rejected(val reason: String) : SendOutcome
}

class ProfileError(message: String) : IllegalArgumentException(message)

object Placeholders {
    const val KEY = "key"; const val USER = "user"; const val TO = "to"; const val MSG = "msg"
    const val SENDER = "sender"; const val ENTITY = "entity"; const val TEMPLATE = "template"; const val LANG = "lang"
    const val MAX_PARAMS = 10
    val ALL: Set<String> = setOf(KEY, USER, TO, MSG, SENDER, ENTITY, TEMPLATE, LANG) + (1..MAX_PARAMS).map { "var$it" }
    private val TOKEN = Regex("\\{([a-zA-Z0-9_]+)}")

    fun find(text: String): Set<String> = TOKEN.findAll(text).map { it.groupValues[1] }.toSet()

    /** Replaces known {tokens}; each value is passed through [encode]. Unknown tokens are left as they are. */
    fun render(text: String, values: Map<String, String>, encode: (String) -> String): String =
        TOKEN.replace(text) { m -> values[m.groupValues[1]]?.let(encode) ?: m.value }
}

object HttpEngine {
    private const val MAX_URL = 2000
    private const val MAX_BODY = 8000
    private const val MAX_HEADERS = 12
    private val HEADER_NAME = Regex("^[A-Za-z0-9!#$%&'*+.^_`|~-]{1,64}$")
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** Checks a profile before it is saved. Returns the problems found (empty = valid). */
    fun validate(p: HttpProfile): List<String> {
        val errors = ArrayList<String>()
        fun checkUrl(label: String, u: String) {
            if (u.length > MAX_URL) { errors += "$label is too long"; return }
            val probe = Placeholders.render(u, Placeholders.ALL.associateWith { "x" }) { it }
            val uri = runCatching { URI(probe) }.getOrNull()
            if (uri == null || uri.scheme?.lowercase() != "https" || uri.host.isNullOrBlank()) errors += "$label must be a full https:// address"
            // the server name itself must be fixed text, so a message can never be sent to a host chosen by data
            if (u.substringAfter("://", "").substringBefore('/').substringBefore('?').contains('{')) errors += "$label: the server name cannot contain a placeholder"
        }
        checkUrl("Send URL", p.url.trim())
        if (p.balanceUrl.isNotBlank()) checkUrl("Balance URL", p.balanceUrl.trim())
        if (p.headers.size > MAX_HEADERS) errors += "Too many headers (max $MAX_HEADERS)"
        p.headers.forEach { h ->
            if (!HEADER_NAME.matches(h.name.trim())) errors += "Header name \"${h.name.take(30)}\" is not valid"
            if (h.value.any { it == '\r' || it == '\n' }) errors += "Header ${h.name.take(30)} must be on one line"
            if (h.name.trim().equals("Content-Length", true) || h.name.trim().equals("Host", true)) errors += "Header ${h.name} is set automatically"
        }
        if (p.method == HttpMethod.GET && p.bodyType != BodyType.NONE) errors += "A GET request cannot have a body"
        if (p.method == HttpMethod.POST && p.bodyType == BodyType.NONE && p.body.isNotBlank()) errors += "Choose the body type (Form, JSON or Text)"
        if (p.body.length > MAX_BODY) errors += "Body is too long"
        if (p.bodyType == BodyType.JSON && p.body.isNotBlank()) {
            // must be valid JSON once placeholders are filled (placeholders sit inside quotes)
            val filled = Placeholders.render(p.body, Placeholders.ALL.associateWith { "1" }) { it }
            if (runCatching { json.parseToJsonElement(filled) }.isFailure) errors += "Body is not valid JSON (put each {placeholder} inside quotes)"
        }
        val used = Placeholders.find(p.url) + Placeholders.find(p.body) + p.headers.flatMap { Placeholders.find(it.value) }
        val unknown = used - Placeholders.ALL
        if (unknown.isNotEmpty()) errors += "Unknown placeholder: " + unknown.sorted().joinToString { "{$it}" }
        val balUnknown = Placeholders.find(p.balanceUrl) - setOf(Placeholders.KEY, Placeholders.USER, Placeholders.SENDER)
        if (balUnknown.isNotEmpty()) errors += "Balance URL can only use {key}, {user}, {sender}"
        if (Placeholders.TO !in used) errors += "The request must include {to} (the customer's number)"
        if (Placeholders.MSG !in used && "var1" !in used && Placeholders.TEMPLATE !in used) errors += "The request must include {msg}, or {template} with {var1}…"
        return errors.distinct()
    }

    fun formatPhone(tenDigit: String, f: PhoneFormat): String = when (f) {
        PhoneFormat.TEN_DIGIT -> tenDigit
        PhoneFormat.WITH_91 -> "91$tenDigit"
        PhoneFormat.PLUS_91 -> "+91$tenDigit"
    }

    /** Normalises what staff typed (+91 98…, 091…, spaces) to 10 digits; null if it is not an Indian mobile. */
    fun normalizeIndianMobile(raw: String): String? {
        var d = raw.filter { it.isDigit() }
        if (d.length == 12 && d.startsWith("91")) d = d.drop(2)
        if (d.length == 11 && d.startsWith("0")) d = d.drop(1)
        return d.takeIf { Regex("^[6-9][0-9]{9}$").matches(it) }
    }

    private fun values(p: HttpProfile, c: SendContext): Map<String, String> {
        val m = HashMap<String, String>()
        m[Placeholders.KEY] = c.apiKey; m[Placeholders.USER] = c.userName; m[Placeholders.SENDER] = c.senderId
        m[Placeholders.ENTITY] = c.entityId; m[Placeholders.TEMPLATE] = c.templateId; m[Placeholders.LANG] = c.language
        m[Placeholders.TO] = formatPhone(c.to, p.phoneFormat); m[Placeholders.MSG] = c.message
        for (i in 1..Placeholders.MAX_PARAMS) m["var$i"] = c.params.getOrElse(i - 1) { "" }
        return m
    }

    private fun urlEnc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    private fun formEnc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun jsonEnc(s: String): String = JsonPrimitive(s).toString().let { it.substring(1, it.length - 1) }
    private fun headerEnc(s: String): String = s.filter { it != '\r' && it != '\n' }

    fun buildSend(p: HttpProfile, c: SendContext): HttpRequest {
        val v = values(p, c)
        val url = Placeholders.render(p.url.trim(), v, ::urlEnc)
        val headers = p.headers.map { HeaderKV(it.name.trim(), Placeholders.render(it.value, v, ::headerEnc)) }
        val (body, type) = when (p.bodyType) {
            BodyType.NONE -> null to null
            BodyType.FORM -> Placeholders.render(p.body, v, ::formEnc) to "application/x-www-form-urlencoded; charset=utf-8"
            BodyType.JSON -> Placeholders.render(p.body, v, ::jsonEnc) to "application/json; charset=utf-8"
            BodyType.TEXT -> Placeholders.render(p.body, v) { it } to "text/plain; charset=utf-8"
        }
        return HttpRequest(p.method, url, headers, body?.toByteArray(Charsets.UTF_8), type)
    }

    fun buildBalance(p: HttpProfile, c: SendContext): HttpRequest? {
        if (p.balanceUrl.isBlank()) return null
        val v = values(p, c)
        val headers = p.headers.map { HeaderKV(it.name.trim(), Placeholders.render(it.value, v, ::headerEnc)) }
        return HttpRequest(HttpMethod.GET, Placeholders.render(p.balanceUrl.trim(), v, ::urlEnc), headers, null, null)
    }

    /** Hides every secret value before text is shown or stored. */
    fun redact(text: String, secrets: List<String>): String =
        secrets.filter { it.length >= 4 }.fold(text) { acc, s -> acc.replace(s, "•••") }.let { r ->
            r.replace(Regex("[\\r\\n\\t]+"), " ").trim().take(300)
        }

    fun classify(p: HttpProfile, r: HttpResponse, secrets: List<String>): SendOutcome {
        val body = r.body
        val excerpt = { redact(body, secrets).take(160) }
        return when {
            r.code in 200..299 -> when {
                p.failureContains.isNotBlank() && body.contains(p.failureContains, ignoreCase = true) -> SendOutcome.Rejected("Provider replied: ${excerpt()}")
                p.successContains.isNotBlank() && !body.contains(p.successContains, ignoreCase = true) -> SendOutcome.Rejected("Reply did not contain \"${p.successContains}\": ${excerpt()}")
                else -> SendOutcome.Sent(jsonField(body, p.messageIdField)?.take(80) ?: "")
            }
            r.code == 408 || r.code == 425 || r.code == 429 || r.code in 500..599 -> SendOutcome.Retry("Provider busy (HTTP ${r.code})")
            r.code == 401 || r.code == 403 -> SendOutcome.Rejected("API key or account not accepted (HTTP ${r.code}): ${excerpt()}")
            else -> SendOutcome.Rejected("HTTP ${r.code}: ${excerpt()}")
        }
    }

    /** Reads a dotted path ("data.0.id") from a JSON reply; null when absent or not JSON. */
    fun jsonField(body: String, path: String): String? {
        if (path.isBlank()) return null
        var e: JsonElement = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return null
        for (part in path.trim().split('.')) {
            e = when (e) {
                is JsonObject -> e[part] ?: return null
                is JsonArray -> part.toIntOrNull()?.let { e.getOrNull(it) } ?: return null
                else -> return null
            }
        }
        return when (e) {
            is JsonNull -> null
            is JsonPrimitive -> e.content
            else -> e.toString()
        }
    }

    suspend fun send(t: HttpTransport, p: HttpProfile, c: SendContext): SendOutcome {
        val secrets = listOf(c.apiKey)
        val req = runCatching { buildSend(p, c) }.getOrElse { return SendOutcome.Rejected("Setup error: ${it.message}") }
        return try {
            classify(p, t.execute(req), secrets)
        } catch (e: java.io.IOException) {
            SendOutcome.Retry("Network: ${redact(e.javaClass.simpleName + " " + (e.message ?: ""), secrets).take(120)}")
        }
    }

    sealed interface BalanceResult {
        data class Ok(val text: String) : BalanceResult
        data class Failed(val reason: String, val retryable: Boolean) : BalanceResult
    }

    suspend fun balance(t: HttpTransport, p: HttpProfile, c: SendContext): BalanceResult? {
        val req = buildBalance(p, c) ?: return null
        val secrets = listOf(c.apiKey)
        return try {
            val r = t.execute(req)
            when (val o = classify(p.copy(successContains = "", messageIdField = ""), r, secrets)) {
                is SendOutcome.Sent -> BalanceResult.Ok((jsonField(r.body, p.balanceField) ?: redact(r.body, secrets)).take(60))
                is SendOutcome.Retry -> BalanceResult.Failed(o.reason, true)
                is SendOutcome.Rejected -> BalanceResult.Failed(o.reason, false)
            }
        } catch (e: java.io.IOException) {
            BalanceResult.Failed("Network: ${redact(e.message ?: e.javaClass.simpleName, secrets).take(120)}", true)
        }
    }
}

/** Default transport using the JDK. No redirects (they could leak the key to another host), HTTPS only, capped reply size. */
class JdkHttpTransport(
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 15_000,
    private val maxReply: Int = 64 * 1024,
) : HttpTransport {
    override suspend fun execute(req: HttpRequest): HttpResponse = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val url = java.net.URL(req.url)
        if (url.protocol.lowercase() != "https") throw ProfileError("Only https:// addresses are allowed")
        val c = url.openConnection() as java.net.HttpURLConnection
        try {
            c.instanceFollowRedirects = false
            c.connectTimeout = connectTimeoutMs; c.readTimeout = readTimeoutMs
            c.requestMethod = req.method.name
            c.setRequestProperty("User-Agent", "TellexPOS")
            c.setRequestProperty("Accept", "application/json, text/plain, */*")
            req.headers.forEach { c.setRequestProperty(it.name, it.value) }
            if (req.body != null) {
                c.doOutput = true
                req.contentType?.let { ct -> if (req.headers.none { it.name.equals("Content-Type", true) }) c.setRequestProperty("Content-Type", ct) }
                c.setFixedLengthStreamingMode(req.body.size)
                c.outputStream.use { it.write(req.body) }
            }
            val code = c.responseCode
            val stream = if (code >= 400) c.errorStream else c.inputStream
            val text = stream?.use { s ->
                val buf = java.io.ByteArrayOutputStream(); val chunk = ByteArray(4096)
                while (buf.size() < maxReply) { val n = s.read(chunk); if (n < 0) break; buf.write(chunk, 0, minOf(n, maxReply - buf.size())) }
                buf.toString("UTF-8")
            }.orEmpty()
            HttpResponse(code, text)
        } finally { c.disconnect() }
    }
}
