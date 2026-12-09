package com.tellex.cloud.ai

import com.tellex.cloud.ApiError
import com.tellex.cloud.Db
import com.tellex.cloud.DeviceCtx
import com.tellex.cloud.Me
import com.tellex.cloud.RateLimiter
import com.tellex.cloud.Scope
import com.tellex.cloud.Tx
import com.tellex.cloud.bad
import com.tellex.cloud.notFound
import com.tellex.cloud.securityHeaders
import com.tellex.pos.cloudproto.AiChatReq
import com.tellex.pos.cloudproto.AiFeedbackReq
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** Server settings for the assistant (environment variables, see cloud/README.md). */
class AiConfig(
    val enabled: Boolean = false,
    val provider: String = "gemini",
    val apiKey: String = "",
    val model: String = "gemini-3.8-flash",
    val fastModel: String = "gemini-3.5-flash-lite",
    val baseUrl: String = "https://generativelanguage.googleapis.com/v1beta",
    val supportWhatsapp: String = "",
    val timeoutMs: Long = 90_000,
) {
    companion object {
        fun fromEnv(e: Map<String, String> = System.getenv(), dev: Boolean = false): AiConfig {
            val provider = e["TELLEX_AI_PROVIDER"]?.trim()?.lowercase().orEmpty().ifEmpty { "gemini" }
            val key = e["TELLEX_AI_API_KEY"].orEmpty().trim()
            val on = e["TELLEX_AI_ENABLED"]?.trim() != "0" && (key.isNotEmpty() || (provider == "fake" && dev))
            return AiConfig(
                enabled = on, provider = provider, apiKey = key,
                model = e["TELLEX_AI_MODEL"]?.trim()?.takeIf { it.isNotEmpty() } ?: "gemini-3.8-flash",
                fastModel = e["TELLEX_AI_MODEL_FAST"]?.trim()?.takeIf { it.isNotEmpty() } ?: "gemini-3.5-flash-lite",
                supportWhatsapp = e["TELLEX_SUPPORT_WHATSAPP"].orEmpty().filter { it.isDigit() }.take(15),
            )
        }
    }
}

/**
 * The AI Assistant add-on: who may use it, its monthly allowance, conversation storage and the streamed answer.
 *
 * It is off unless BOTH the server has a model configured and Tellex has switched the "AI" add-on on for the outlet
 * (Admin → licence). The model only ever sees outlets that have the add-on and that the asker can see.
 */
class Ai(private val db: Db, val cfg: AiConfig, private val provider: LlmProvider?, private val tools: AiTools) {
    companion object {
        const val ADDON = "AI"
        const val PING_MS = 2_000L
        private val IST: ZoneId = ZoneId.of("Asia/Kolkata")
        private const val HISTORY = 12
        private val log = LoggerFactory.getLogger("ai")

        fun build(db: Db, cfg: AiConfig, reports: com.tellex.cloud.Reports): Ai {
            val provider: LlmProvider? = when {
                !cfg.enabled -> null
                cfg.provider == "gemini" -> GeminiProvider(cfg.apiKey, cfg.model, cfg.fastModel, cfg.baseUrl)
                cfg.provider == "fake" -> FakeProvider { v -> FakeMove("This is a demo answer (no AI model is configured). You asked: " + (v.users.lastOrNull() ?: "").take(200)) }
                else -> { log.error("unknown TELLEX_AI_PROVIDER ${cfg.provider}; the assistant is off"); null }
            }
            return Ai(db, cfg, provider, AiTools(db, reports, HelpIndex.load()))
        }
    }

    private val perAsker = RateLimiter(12, 60_000)

    /** Everything checked before the stream opens, so refusals are ordinary JSON errors with a status. */
    class Prepared(val ctx: AiCtx, val outlet: UUID, val owner: String, val conversationId: UUID?, val history: List<ChatMessage>, val message: String, val lang: String)

    // ------------------------------------------------------------------ entry points

    suspend fun preparePortal(me: Me, r: AiChatReq): Prepared {
        val message = checkMessage(r)
        available()
        if (!perAsker.allow("acct:${me.id}")) throw tooMany()
        val (outlets, roles) = db.tx(me.scope) {
            val rows = query("""SELECT o.id, o.name, o.addons, m.role FROM outlet_members m JOIN outlets o ON o.id = m.outlet_id WHERE m.account_id = ? ORDER BY o.name""", me.id) {
                Triple(AiOutlet(it.getObject(1) as UUID, it.getString(2)), hasAddon(it.getString(3)), it.getString(4))
            }
            rows to rows.associate { it.first.id to it.third }
        }
        var allowed = outlets.filter { it.second }.map { it.first }
        val pick = r.outlet.trim()
        if (pick.isNotEmpty() && pick != "all") {
            val id = runCatching { UUID.fromString(pick) }.getOrNull() ?: throw bad("Choose an outlet.")
            val o = outlets.firstOrNull { it.first.id == id } ?: throw notFound("Outlet not found.")
            if (!o.second) throw addonRequired()
            allowed = listOf(o.first)
        }
        if (allowed.isEmpty()) throw addonRequired()
        val outlet = allowed.first().id
        checkAllowance(outlet)
        val owner = "acct:${me.id}"
        val (conv, history) = load(Scope(accountId = me.id), owner, r.conversationId)
        val ctx = AiCtx(Scope(accountId = me.id), allowed, me.name.ifBlank { "Owner" }, roles[outlet]?.lowercase() ?: "owner", helpOnly = false,
            surface = "owner portal (web)", context = clean(r.context))
        return Prepared(ctx, outlet, owner, conv, history, message, lang(r.lang))
    }

    suspend fun prepareDevice(d: DeviceCtx, r: AiChatReq): Prepared {
        val message = checkMessage(r)
        available()
        if (!d.current) throw ApiError(HttpStatusCode.Conflict, "DEVICE_REPLACED", "Another device is now the main device for this outlet.")
        if (!perAsker.allow("dev:${d.deviceId}")) throw tooMany()
        val o = db.tx(d.scope) { one("SELECT name, addons FROM outlets WHERE id = ?", d.outletId) { AiOutlet(d.outletId, it.getString(1)) to hasAddon(it.getString(2)) } } ?: throw notFound()
        if (!o.second) throw addonRequired()
        checkAllowance(d.outletId)
        val owner = "dev:${d.deviceId}"
        val (conv, history) = load(d.scope, owner, r.conversationId)
        val staff = r.staff.filter { it.isLetterOrDigit() || it in " .'-" }.trim().take(40)
        val helpOnly = "VIEW_REPORTS" !in r.perms
        val ctx = AiCtx(d.scope, listOf(o.first), staff.ifBlank { "Staff" }, if (helpOnly) "staff" else "manager", helpOnly,
            surface = r.context["surface"]?.take(30) ?: "restaurant tablet", context = clean(r.context))
        return Prepared(ctx, d.outletId, owner, conv, history, message, lang(r.lang))
    }

    suspend fun feedback(scope: Scope, owner: String, r: AiFeedbackReq) {
        if (r.rating != 1 && r.rating != -1) throw bad("Rating must be 1 or -1.")
        val id = runCatching { UUID.fromString(r.messageId) }.getOrNull() ?: throw notFound()
        val n = db.tx(scope) {
            update("""UPDATE ai_messages SET rating = ? WHERE id = ? AND role = 'assistant'
                      AND conversation_id IN (SELECT id FROM ai_conversations WHERE owner = ?)""", r.rating, id, owner)
        }
        if (n == 0) throw notFound()
    }

    // ------------------------------------------------------------------ streaming

    /**
     * Streams one answer as text/event-stream. The model runs only while the client is connected: a failed write
     * (Stop, tab closed) or a missed heartbeat cancels the agent, which closes the model request.
     */
    suspend fun stream(call: ApplicationCall, p: Prepared) {
        call.securityHeaders()
        call.response.header("X-Accel-Buffering", "no")
        val prov = provider ?: throw off()
        val convId = startConversation(p)
        call.respondBytesWriter(ContentType.Text.EventStream, HttpStatusCode.OK) {
            val lock = Mutex()
            suspend fun send(event: String, data: JsonObject) = lock.withLock { writeStringUtf8("event: $event\ndata: $data\n\n"); flush() }
            var agent: Agent? = null
            var result: AgentResult? = null
            var error: Pair<String, String>? = null
            var gone = false
            try {
                coroutineScope {
                    // frequent heartbeats: a client that left is noticed within seconds, and its model work stopped
                    val ping = launch { while (true) { delay(PING_MS); send("ping", JsonObject(emptyMap())) } }
                    try {
                        send("start", buildJsonObject {
                            put("conversationId", convId.toString())
                            if (cfg.supportWhatsapp.isNotEmpty()) putJsonObject("support") { put("whatsapp", cfg.supportWhatsapp) }
                        })
                        val a = Agent(prov, tools, p.ctx, { e, d -> send(e, d) }, p.lang).also { agent = it }
                        result = withTimeout(cfg.timeoutMs) { a.run(p.history, p.message) }
                    } catch (e: TimeoutCancellationException) {
                        error = "AI_TIMEOUT" to if (p.lang == "hi") "जवाब में बहुत समय लग रहा है। सवाल छोटा करके फिर पूछें।" else "This is taking too long. Please ask a narrower question."
                    } catch (e: LlmException) {
                        error = e.code to (e.message ?: "The assistant is not available right now.")
                    } finally { ping.cancel() }
                }
            } catch (e: CancellationException) {
                gone = true; error = error ?: ("STOPPED" to ""); throw e
            } catch (e: Exception) {
                // the client went away (a write failed) or something unexpected: nothing more can be sent
                if (e !is java.io.IOException && e !is io.ktor.utils.io.ClosedWriteChannelException) log.error("ai stream failed", e)
                gone = true; error = error ?: ("STOPPED" to "")
            } finally {
                withContext(NonCancellable) {
                    val usage = result?.usage ?: agent?.usage ?: Usage()
                    val messageId = runCatching { finish(p, convId, result, error, usage) }.onFailure { log.error("ai save failed", it) }.getOrNull()
                    if (!gone) runCatching {
                        val err = error
                        if (result != null && messageId != null) send("done", buildJsonObject { put("messageId", messageId.toString()) })
                        else if (err != null) send("error", buildJsonObject { put("code", err.first); put("message", err.second) })
                        else send("error", buildJsonObject { put("code", "AI_FAILED"); put("message", "Something went wrong. Please try again.") })
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ storage

    private suspend fun load(scope: Scope, owner: String, id: String?): Pair<UUID?, List<ChatMessage>> {
        val conv = id?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return null to emptyList()
        return db.tx(scope) {
            val ok = one("SELECT 1 FROM ai_conversations WHERE id = ? AND owner = ?", conv, owner) { true } ?: return@tx null to emptyList()
            conv.takeIf { ok } to query("""SELECT role, text FROM (SELECT role, text, created_at FROM ai_messages WHERE conversation_id = ? AND error = '' ORDER BY created_at DESC LIMIT $HISTORY) x
                                           ORDER BY created_at""", conv) {
                ChatMessage(if (it.getString(1) == "user") ChatMessage.Role.USER else ChatMessage.Role.ASSISTANT, it.getString(2).take(4_000))
            }
        }
    }

    private suspend fun startConversation(p: Prepared): UUID = db.tx(p.ctx.scope) {
        val id = p.conversationId ?: one("INSERT INTO ai_conversations(outlet_id, owner, title) VALUES (?, ?, ?) RETURNING id", p.outlet, p.owner, p.message.take(60)) { it.getObject(1) as UUID }!!
        update("UPDATE ai_conversations SET updated_at = now() WHERE id = ?", id)
        update("INSERT INTO ai_messages(conversation_id, outlet_id, role, text) VALUES (?, ?, 'user', ?)", id, p.outlet, p.message)
        id
    }

    private suspend fun finish(p: Prepared, conv: UUID, r: AgentResult?, error: Pair<String, String>?, u: Usage): UUID? {
        val month = LocalDate.now(IST).withDayOfMonth(1)
        db.tx(Scope.SYSTEM) {
            update("""INSERT INTO ai_usage(outlet_id, month, messages, tokens_in, tokens_out) VALUES (?, ?, 1, ?, ?)
                      ON CONFLICT (outlet_id, month) DO UPDATE SET messages = ai_usage.messages + 1, tokens_in = ai_usage.tokens_in + EXCLUDED.tokens_in,
                      tokens_out = ai_usage.tokens_out + EXCLUDED.tokens_out""", p.outlet, month, u.input, u.output)
        }
        return db.tx(p.ctx.scope) {
            if (r == null) {
                // keep the failed question out of the model's history next time
                update("UPDATE ai_messages SET error = ? WHERE id = (SELECT id FROM ai_messages WHERE conversation_id = ? AND role = 'user' ORDER BY created_at DESC LIMIT 1)",
                    error?.first ?: "FAILED", conv)
                null
            } else one("""INSERT INTO ai_messages(conversation_id, outlet_id, role, text, trace, tokens_in, tokens_out) VALUES (?, ?, 'assistant', ?, ?, ?, ?) RETURNING id""",
                conv, p.outlet, r.text.ifBlank { "…" }, Tx.Json(r.trace.toString()), u.input.toInt(), u.output.toInt()) { it.getObject(1) as UUID }
        }
    }

    /** Deletes conversations untouched for 90 days. Runs from the cloud's background loop. */
    suspend fun cleanup(): Int = db.tx(Scope.SYSTEM) { update("DELETE FROM ai_conversations WHERE updated_at < now() - interval '90 days'") }

    fun start(scope: CoroutineScope) = scope.launch {
        while (true) {
            runCatching { cleanup() }.onFailure { log.error("ai cleanup failed", it) }
            delay(6 * 60 * 60_000L)
        }
    }

    // ------------------------------------------------------------------ checks

    private fun hasAddon(addons: String?) = ADDON in addons.orEmpty().split(',').map { it.trim() }

    private fun checkMessage(r: AiChatReq): String {
        val m = r.message.trim()
        if (m.isEmpty()) throw bad("Type a question.")
        if (m.length > 2_000) throw bad("Please keep the question under 2,000 characters.")
        return m
    }

    private fun available() { if (!cfg.enabled || provider == null) throw off() }

    private suspend fun checkAllowance(outlet: UUID) {
        val month = LocalDate.now(IST).withDayOfMonth(1)
        val (used, cap) = db.tx(Scope.SYSTEM) {
            (one("SELECT messages FROM ai_usage WHERE outlet_id = ? AND month = ?", outlet, month) { it.getInt(1) } ?: 0) to
                (one("SELECT ai_monthly_cap FROM outlets WHERE id = ?", outlet) { it.getInt(1) } ?: 0)
        }
        if (used >= cap) throw ApiError(HttpStatusCode.TooManyRequests, "AI_LIMIT",
            "This month's AI Assistant allowance is used up. It renews on 1 ${month.plusMonths(1).month.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH)}. Contact your Account Manager for more.")
    }

    private fun clean(c: Map<String, String>): Map<String, String> =
        c.entries.filter { it.key.matches(Regex("^[a-zA-Z_]{1,20}$")) }.take(8).associate { it.key to it.value.replace(Regex("[\\r\\n]+"), " ").take(80) }

    private fun lang(l: String) = if (l == "hi") "hi" else "en"
    private fun off() = ApiError(HttpStatusCode.ServiceUnavailable, "AI_OFF", "The AI Assistant is not available right now.")
    private fun tooMany() = ApiError(HttpStatusCode.TooManyRequests, "TOO_MANY", "Too many questions in a minute. Please wait a moment.")
    private fun addonRequired() = ApiError(HttpStatusCode.PaymentRequired, "ADDON_REQUIRED", "AI Assistant is an add-on. Contact your Account Manager to activate it.")
}
