package com.tellex.cloud.ai

import com.tellex.cloud.ApiError
import com.tellex.cloud.Db
import com.tellex.cloud.Me
import com.tellex.cloud.PosServices
import com.tellex.cloud.Roles
import com.tellex.cloud.Tenancy
import com.tellex.cloud.pos.Who
import com.tellex.pos.core.Perm
import com.tellex.pos.core.TimeUtil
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
        fun fromEnv(raw: Map<String, String> = System.getenv(), dev: Boolean = false): AiConfig {
            val e = com.tellex.cloud.Env.normalize(raw)
            val provider = e["DINEX_AI_PROVIDER"]?.trim()?.lowercase().orEmpty().ifEmpty { "gemini" }
            val key = e["DINEX_AI_API_KEY"].orEmpty().trim()
            val on = e["DINEX_AI_ENABLED"]?.trim() != "0" && (key.isNotEmpty() || (provider == "fake" && dev))
            return AiConfig(
                enabled = on, provider = provider, apiKey = key,
                model = e["DINEX_AI_MODEL"]?.trim()?.takeIf { it.isNotEmpty() } ?: "gemini-3.8-flash",
                fastModel = e["DINEX_AI_MODEL_FAST"]?.trim()?.takeIf { it.isNotEmpty() } ?: "gemini-3.5-flash-lite",
                supportWhatsapp = e["DINEX_SUPPORT_WHATSAPP"].orEmpty().filter { it.isDigit() }.take(15),
                // https only: the key travels with every request
                baseUrl = e["DINEX_AI_BASE_URL"]?.trim()?.trimEnd('/')?.takeIf { it.startsWith("https://") } ?: "https://generativelanguage.googleapis.com/v1beta",
                timeoutMs = (e["DINEX_AI_TIMEOUT_SECONDS"]?.trim()?.toLongOrNull() ?: 90L).coerceIn(15L, 300L) * 1000,
            )
        }
    }
}

/**
 * The AI Assistant add-on: who may use it, its monthly allowance, conversation storage and the streamed answer.
 *
 * It is off unless BOTH the server has a model configured and DineX has switched the "AI" add-on on for the outlet.
 * Who is asking always comes from the server's own session (a website account, or a staff member signed in on a
 * registered device), never from the request. The model only ever sees outlets that have the add-on and that the
 * asker can see.
 */
class Ai(private val db: Db, val cfg: AiConfig, private val provider: LlmProvider?, private val tools: AiTools, private val tenancy: Tenancy) {
    companion object {
        const val ADDON = "AI"
        const val PING_MS = 2_000L
        /** Questions per person per minute (shared by every server). */
        const val PER_MINUTE = 12
        private const val HISTORY = 12
        private val log = LoggerFactory.getLogger("ai")

        fun build(db: Db, cfg: AiConfig, pos: PosServices, tenancy: Tenancy): Ai {
            val provider: LlmProvider? = when {
                !cfg.enabled -> null
                cfg.provider == "gemini" -> GeminiProvider(cfg.apiKey, cfg.model, cfg.fastModel, cfg.baseUrl)
                cfg.provider == "fake" -> FakeProvider { v -> FakeMove("This is a demo answer (no AI model is configured). You asked: " + (v.users.lastOrNull() ?: "").take(200)) }
                else -> { log.error("unknown DINEX_AI_PROVIDER ${cfg.provider}; the assistant is off"); null }
            }
            return Ai(db, cfg, provider, AiTools(db, pos, HelpIndex.load()), tenancy)
        }
    }

    /** Everything checked before the stream opens, so refusals are ordinary JSON errors with a status. */
    class Prepared(val ctx: AiCtx, val outlet: UUID, val owner: String, val conversationId: UUID?, val history: List<ChatMessage>, val message: String, val lang: String)

    private class Row(val o: AiOutlet, val ai: Boolean)

    // ------------------------------------------------------------------ entry points

    /**
     * The website. [r].outlet picks the outlets to read ("all" or one id); [r].focus is the outlet chosen at the top
     * of the website, whose monthly allowance the question uses (if it has none left, or no add-on, another of the
     * read outlets that has some is used).
     */
    suspend fun prepareWeb(me: Me, business: UUID, r: AiChatReq): Prepared {
        val message = checkMessage(r)
        available()
        val (role, rows) = db.tx(me.webScope) {
            val (role, ids) = with(tenancy) { visibleOutlets(me, business) }
            role to outletRows(ids)
        }
        if (role == Roles.SUPPORT) throw ApiError(HttpStatusCode.Forbidden, "READ_ONLY", "Support access is read-only; the assistant uses the restaurant's allowance.")
        val pick = r.outlet.trim()
        val read = if (pick.isEmpty() || pick == "all") rows.filter { it.ai } else {
            val id = runCatching { UUID.fromString(pick) }.getOrNull() ?: throw bad("Choose an outlet.")
            val o = rows.firstOrNull { it.o.id == id } ?: throw notFound("Outlet not found.")
            if (!o.ai) throw addonRequired()
            listOf(o)
        }
        if (read.isEmpty()) throw addonRequired()
        if (!db.allow("ai:acct:${me.id}", PER_MINUTE, 60)) throw tooMany()
        val focus = runCatching { UUID.fromString(r.focus.trim()) }.getOrNull()
        val charge = chargeOutlet(read.map { it.o }, focus)
        val owner = "acct:${me.id}"
        val (conv, history) = load(me.webScope, owner, r.conversationId)
        val helpOnly = !Who.webHas(role, Perm.VIEW_REPORTS)
        val ctx = AiCtx(me.webScope, business, read.map { it.o }, me.name.ifBlank { "Owner" }, role.lowercase(), helpOnly,
            surface = "website", context = clean(r.context))
        reserve(charge)
        return Prepared(ctx, charge, owner, conv, history, message, lang(r.lang))
    }

    /** An app (counter or waiter): the staff member signed in on this registered device, for this device's outlet. */
    suspend fun prepareStaff(who: Who.OnDevice, r: AiChatReq): Prepared {
        val message = checkMessage(r)
        available()
        val row = db.tx(who.scope) { outletRows(listOf(who.outletId)) }.firstOrNull() ?: throw notFound()
        if (!row.ai) throw addonRequired()
        if (!db.allow("ai:staff:${who.staffId}", PER_MINUTE, 60)) throw tooMany()
        val owner = "staff:${who.staffId}"
        val (conv, history) = load(who.scope, owner, r.conversationId)
        val helpOnly = !who.has(Perm.VIEW_REPORTS)
        val ctx = AiCtx(who.scope, who.businessId, listOf(row.o), who.name.ifBlank { "Staff" }, who.c.role.name.lowercase(), helpOnly,
            surface = r.context["surface"]?.take(30) ?: "DineX app", context = clean(r.context))
        reserve(who.outletId)
        return Prepared(ctx, who.outletId, owner, conv, history, message, lang(r.lang))
    }

    /** A thumbs up or down on an answer, with an optional comment. Only the conversation's owner can rate it. */
    suspend fun feedback(scope: Scope, owner: String, r: AiFeedbackReq) {
        if (r.rating != 1 && r.rating != -1) throw bad("Rating must be 1 or -1.")
        val id = runCatching { UUID.fromString(r.messageId) }.getOrNull() ?: throw notFound()
        val comment = r.comment.replace(Regex("[\\u0000-\\u001f]+"), " ").trim().take(500)
        val n = db.tx(scope) {
            update("""UPDATE ai_messages SET rating = ?, feedback = ? WHERE id = ? AND role = 'assistant'
                      AND conversation_id IN (SELECT id FROM ai_conversations WHERE owner = ?)""", r.rating, comment, id, owner)
        }
        if (n == 0) throw notFound()
    }

    private fun Tx.outletRows(ids: List<UUID>): List<Row> = if (ids.isEmpty()) emptyList() else
        query("SELECT id, name, timezone, addons FROM outlets WHERE id = ANY(?::uuid[]) ORDER BY created_at", AiTools.arr(ids)) {
            val addons = it.getString("addons").orEmpty().split(',').map(String::trim).filter(String::isNotEmpty).toSet()
            Row(AiOutlet(it.getObject("id") as UUID, it.getString("name"), TimeUtil.zoneOf(it.getString("timezone")), addons), ADDON in addons)
        }

    /** The outlet whose allowance a website question uses: the focus outlet if it can, else the one with most left. */
    private suspend fun chargeOutlet(read: List<AiOutlet>, focus: UUID?): UUID {
        val left = db.tx(Scope.SYSTEM) {
            query("""SELECT o.id, o.ai_monthly_cap - COALESCE(u.messages, 0) FROM outlets o
                     LEFT JOIN ai_usage u ON u.outlet_id = o.id AND u.month = ? WHERE o.id = ANY(?::uuid[])""", month(read.first().zone), AiTools.arr(read.map { it.id })) {
                (it.getObject(1) as UUID) to it.getInt(2)
            }.toMap()
        }
        if (focus != null && (left[focus] ?: 0) > 0) return focus
        val best = read.maxByOrNull { left[it.id] ?: 0 } ?: throw addonRequired()
        if ((left[best.id] ?: 0) <= 0) throw limitReached(read.first().zone)
        return best.id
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
        val month = month(p.ctx.zone)
        db.tx(Scope.SYSTEM) {
            // the message itself was counted by [reserve]; add what it cost
            update("""INSERT INTO ai_usage(outlet_id, month, messages, tokens_in, tokens_out) VALUES (?, ?, 0, ?, ?)
                      ON CONFLICT (outlet_id, month) DO UPDATE SET tokens_in = ai_usage.tokens_in + EXCLUDED.tokens_in,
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

    /** Deletes conversations untouched for 90 days and old rate-limit windows. Runs from the cloud's background loop. */
    suspend fun cleanup(): Int = db.tx(Scope.SYSTEM) {
        update("DELETE FROM rate_hits WHERE window_start < now() - interval '1 day'")
        update("DELETE FROM ai_conversations WHERE updated_at < now() - interval '90 days'")
    }

    /** One server at a time (a lease), every 6 hours. */
    fun start(scope: CoroutineScope) = scope.launch {
        while (true) {
            runCatching { if (db.lease("ai-cleanup", 600)) cleanup() }.onFailure { log.error("ai cleanup failed", it) }
            delay(6 * 60 * 60_000L)
        }
    }

    // ------------------------------------------------------------------ checks

    private fun checkMessage(r: AiChatReq): String {
        val m = r.message.trim()
        if (m.isEmpty()) throw bad("Type a question.")
        if (m.length > 2_000) throw bad("Please keep the question under 2,000 characters.")
        return m
    }

    private fun available() { if (!cfg.enabled || provider == null) throw off() }

    /** Takes one message of this month's allowance before answering, in one statement: questions sent together cannot overshoot it. */
    private suspend fun reserve(outlet: UUID) {
        val (zone, ok) = db.tx(Scope.SYSTEM) {
            val (zone, cap) = one("SELECT timezone, ai_monthly_cap FROM outlets WHERE id = ?", outlet) { TimeUtil.zoneOf(it.getString(1)) to it.getInt(2) } ?: throw notFound()
            zone to (cap > 0 && one("""INSERT INTO ai_usage(outlet_id, month, messages, tokens_in, tokens_out) VALUES (?, ?, 1, 0, 0)
                                       ON CONFLICT (outlet_id, month) DO UPDATE SET messages = ai_usage.messages + 1 WHERE ai_usage.messages < ?
                                       RETURNING messages""", outlet, month(zone), cap) { true } == true)
        }
        if (!ok) throw limitReached(zone)
    }

    /** The first day of this month where the outlet is: allowances renew on the 1st, local time. */
    private fun month(zone: ZoneId): LocalDate = LocalDate.now(zone).withDayOfMonth(1)

    private fun limitReached(zone: ZoneId) = ApiError(HttpStatusCode.TooManyRequests, "AI_LIMIT",
        "This month's AI Assistant allowance is used up. It renews on 1 ${month(zone).plusMonths(1).month.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH)}. Contact your Account Manager for more.")

    private fun clean(c: Map<String, String>): Map<String, String> =
        c.entries.filter { it.key.matches(Regex("^[a-zA-Z_]{1,20}$")) }.take(8).associate { it.key to it.value.replace(Regex("[\\r\\n]+"), " ").take(80) }

    private fun lang(l: String) = if (l == "hi") "hi" else "en"
    private fun off() = ApiError(HttpStatusCode.ServiceUnavailable, "AI_OFF", "The AI Assistant is not switched on for this server yet. Please tell your DineX account manager.")
    private fun tooMany() = ApiError(HttpStatusCode.TooManyRequests, "TOO_MANY", "Too many questions in a minute. Please wait a moment.")
    private fun addonRequired() = ApiError(HttpStatusCode.PaymentRequired, "ADDON_REQUIRED", "AI Assistant is an add-on. Contact your Account Manager to activate it.")
}
