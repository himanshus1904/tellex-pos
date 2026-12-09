package com.tellex.cloud

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll

import com.tellex.cloud.pos.PosEvents
import com.tellex.cloud.pos.Who
import com.tellex.cloud.pos.requireRead
import com.tellex.pos.core.Money
import com.tellex.pos.core.Perm
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.integrations.ChannelState
import com.tellex.pos.integrations.Decision
import com.tellex.pos.integrations.HttpEngine
import com.tellex.pos.integrations.HttpProfile
import com.tellex.pos.integrations.HttpTransport
import com.tellex.pos.integrations.MessageText
import com.tellex.pos.integrations.MsgChannel
import com.tellex.pos.integrations.MsgEvent
import com.tellex.pos.integrations.OutboxPolicy
import com.tellex.pos.integrations.Placeholders
import com.tellex.pos.integrations.SendContext
import com.tellex.pos.integrations.SendOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

// Customer messages (SMS / WhatsApp / RCS) through the restaurant's own provider account. Set up in the website;
// queued INSIDE the business transaction that causes them ([MessageEvents], through [PosEvents]); sent by one server
// at a time ([Messages.start], under a lease) using the shared engine (HttpEngine, OutboxPolicy, MessageText).
//
// Guarantees: a message is queued if and only if its event committed, never twice for one event (dedupe key); it is
// never lost while still worth sending; it can, rarely, be sent twice (a crash between the provider accepting it and
// us recording that). Nothing here can make a bill or a day close fail.

@Serializable class MsgConnectionDto(
    val channel: String, val enabled: Boolean, val profile: HttpProfile, val hasKey: Boolean, val userName: String, val senderId: String,
    val entityId: String, val requireOptIn: Boolean, val status: String, val statusMsg: String, val checkedAt: Long? = null,
    val lastOkAt: Long? = null, val balanceText: String = "",
)
@Serializable class MsgEventDto(
    val event: String, val label: String, val labelHi: String, val vars: List<String>, val toOwner: Boolean, val ttlMinutes: Int, val defaultText: String,
    val enabled: Boolean, val channels: List<String>, val delayMinutes: Int, val toPhone: String,
)
@Serializable class MsgTemplateDto(val event: String, val channel: String, val templateId: String = "", val text: String = "", val params: String = "", val language: String = "en")
@Serializable class MsgCount(val status: String, val n: Int)
@Serializable class MsgSetup(
    val connections: List<MsgConnectionDto>, val events: List<MsgEventDto>, val templates: List<MsgTemplateDto>, val placeholders: List<String>,
    val inboundReady: Boolean, val deliveryUrl: String, val stopUrl: String, val last7Days: List<MsgCount>,
)
@Serializable class MsgConnectionReq(
    val channel: String, val enabled: Boolean, val profile: HttpProfile, val newKey: String? = null, val userName: String = "", val senderId: String = "",
    val entityId: String = "", val requireOptIn: Boolean = false,
)
@Serializable class MsgEventReq(val event: String, val enabled: Boolean, val channels: List<String>, val delayMinutes: Int = 0, val toPhone: String = "")
@Serializable class MsgCheckReq(val channel: String, val testTo: String = "", val event: String = "BILL_PAID")
@Serializable class MsgCheckRes(val ok: Boolean, val message: String)
@Serializable class MsgLogRow(
    val id: Long, val event: String, val to: String, val channel: String, val status: String, val attempts: Int, val lastError: String,
    val createdAt: Long, val sentAt: Long? = null, val delivery: String = "", val deliveredAt: Long? = null, val text: String = "",
)
@Serializable class MsgInboundRes(val deliveryUrl: String, val stopUrl: String, val token: String)

class Messages(private val db: Db, private val cfg: CloudConfig, private val alert: suspend (UUID, String) -> Unit = { _, _ -> }) {
    private val log = LoggerFactory.getLogger("messages")
    internal var transport: HttpTransport = SafeHttpTransport()
    private val box = SecretBoxServer(cfg)
    private val varsSer = MapSerializer(String.serializer(), String.serializer())

    companion object {
        /** A message being sent for this long was cut off (server restart): it goes back to the queue. */
        const val STUCK_MINUTES = 5
        const val KEEP_DAYS = 90
        fun mask(phone: String) = if (phone.length >= 10) phone.take(2) + "••••••" + phone.takeLast(2) else "••••"
        private val STOP_WORDS = setOf("STOP", "STOPALL", "STOP ALL", "UNSUBSCRIBE", "OPTOUT", "OPT OUT", "OPT-OUT", "END", "QUIT", "बंद", "BAND")
        private val START_WORDS = setOf("START", "SUBSCRIBE", "OPTIN", "OPT IN", "UNSTOP", "चालू")
    }

    // ================================================================ set-up (website)

    private fun Who.requireManage() { if (!has(Perm.MANAGE_MESSAGING)) throw denied("Only an owner or manager can change messages.") }

    private fun channelOf(name: String) = MsgChannel.entries.firstOrNull { it.name == name } ?: throw bad("Unknown channel.")
    private fun eventOf(name: String) = MsgEvent.of(name) ?: throw bad("Unknown message type.")
    private fun profileOf(text: String): HttpProfile = runCatching { json.decodeFromString(HttpProfile.serializer(), text) }.getOrDefault(HttpProfile())
    private fun inboundUrl(outlet: UUID, kind: String) = "${cfg.publicUrl}/v1/hooks/msg/$outlet/$kind"

    suspend fun setup(who: Who): MsgSetup = db.tx(who.scope) {
        who.requireRead(Perm.MANAGE_MESSAGING)
        val o = who.outletId
        val conns = query("SELECT * FROM msg_connections WHERE outlet_id = ?", o) { r ->
            MsgConnectionDto(r.getString("channel"), r.getBoolean("enabled"), profileOf(r.getString("profile")), r.getString("secret_enc").isNotEmpty(),
                r.getString("user_name"), r.getString("sender_id"), r.getString("entity_id"), r.getBoolean("require_opt_in"), r.getString("status"),
                r.getString("status_msg"), r.getTimestamp("checked_at")?.time, r.getTimestamp("last_ok_at")?.time, r.getString("balance_text"))
        }.associateBy { it.channel }
        val events = query("SELECT event, enabled, channels, delay_minutes, to_phone FROM msg_events WHERE outlet_id = ?", o) {
            listOf(it.getString(1), it.getBoolean(2), it.getString(3), it.getInt(4), it.getString(5))
        }.associateBy { it[0] as String }
        MsgSetup(
            MsgChannel.entries.map { c -> conns[c.name] ?: MsgConnectionDto(c.name, false, HttpProfile(), false, "", "", "", false, "NOT_SET", "") },
            MsgEvent.entries.map { e ->
                val r = events[e.name]
                MsgEventDto(e.name, e.label.en, e.label.hi, e.vars, e.toOwner, e.ttlMinutes, e.defaultText, r?.get(1) as? Boolean ?: false,
                    OutboxPolicy.parseChannels(r?.get(2) as? String ?: "SMS").map { it.name }, r?.get(3) as? Int ?: 0, r?.get(4) as? String ?: "")
            },
            query("SELECT * FROM msg_templates WHERE outlet_id = ? ORDER BY event, channel", o) {
                MsgTemplateDto(it.getString("event"), it.getString("channel"), it.getString("template_id"), it.getString("text"), it.getString("params"), it.getString("language"))
            },
            Placeholders.ALL.sorted(),
            long("SELECT COUNT(*) FROM msg_inbound WHERE outlet_id = ?", o) > 0, inboundUrl(o, "delivery"), inboundUrl(o, "stop"),
            query("SELECT status, COUNT(*) FROM msg_outbox WHERE outlet_id = ? AND created_at > now() - interval '7 days' GROUP BY status", o) { MsgCount(it.getString(1), it.getInt(2)) },
        )
    }

    suspend fun saveConnection(who: Who.OnWeb, r: MsgConnectionReq) {
        who.requireManage()
        val channel = channelOf(r.channel)
        val p = r.profile.copy(
            url = r.profile.url.trim(), balanceUrl = r.profile.balanceUrl.trim(),
            headers = r.profile.headers.filter { it.name.isNotBlank() }.map { it.copy(name = it.name.trim(), value = it.value.trim()) },
            successContains = r.profile.successContains.trim().take(60), failureContains = r.profile.failureContains.trim().take(60),
            messageIdField = r.profile.messageIdField.trim().take(60), balanceField = r.profile.balanceField.trim().take(60),
        )
        val problems = HttpEngine.validate(p)
        if (problems.isNotEmpty()) throw bad(problems.joinToString("\n"))
        val sender = r.senderId.trim(); val entity = r.entityId.trim(); val user = r.userName.trim()
        if (sender.length > 20 || entity.length > 30 || user.length > 60) throw bad("Sender ID, entity ID or username is too long.")
        if (channel == MsgChannel.SMS && sender.isNotEmpty() && !Regex("^[A-Za-z0-9]{3,11}$").matches(sender))
            throw bad("Sender ID should be letters and numbers, as registered on DLT (usually 6 letters).")
        if (entity.isNotEmpty() && !entity.all { it.isDigit() }) throw bad("The DLT entity ID has only digits.")
        val newKey = r.newKey?.trim().orEmpty()
        if (newKey.length > 500 || newKey.any { it == '\n' || it == '\r' }) throw bad("The API key looks wrong. Paste it again.")
        val pj = json.encodeToString(HttpProfile.serializer(), p)
        db.tx(who.scope) {
            val old = one("SELECT profile, secret_enc, user_name, sender_id, entity_id FROM msg_connections WHERE outlet_id = ? AND channel = ? FOR UPDATE", who.outletId, channel.name) {
                listOf(it.getString(1), it.getString(2), it.getString(3), it.getString(4), it.getString(5))
            }
            val secret = if (newKey.isNotEmpty()) box.seal(newKey, "msg:${who.outletId}:${channel.name}") else old?.get(1).orEmpty()
            val keyUsed = Placeholders.KEY in (Placeholders.find(p.url) + Placeholders.find(p.body) + p.headers.flatMap { Placeholders.find(it.value) })
            if (r.enabled && keyUsed && secret.isEmpty()) throw bad("Enter the API key before switching this on.")
            val changed = old == null || old[0] != pj || newKey.isNotEmpty() || old[2] != user || old[3] != sender || old[4] != entity
            update("""INSERT INTO msg_connections(outlet_id, channel, enabled, profile, secret_enc, user_name, sender_id, entity_id, require_opt_in, status, status_msg, updated_by)
                      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'NOT_SET', 'Saved. Press Check connection.', ?)
                      ON CONFLICT (outlet_id, channel) DO UPDATE SET enabled = EXCLUDED.enabled, profile = EXCLUDED.profile, secret_enc = EXCLUDED.secret_enc,
                        user_name = EXCLUDED.user_name, sender_id = EXCLUDED.sender_id, entity_id = EXCLUDED.entity_id, require_opt_in = EXCLUDED.require_opt_in,
                        status = CASE WHEN ? THEN 'NOT_SET' ELSE msg_connections.status END,
                        status_msg = CASE WHEN ? THEN 'Saved. Press Check connection.' ELSE msg_connections.status_msg END,
                        balance_text = CASE WHEN ? THEN '' ELSE msg_connections.balance_text END,
                        fail_streak = 0, updated_at = now(), updated_by = EXCLUDED.updated_by""",
                who.outletId, channel.name, r.enabled, pj, secret, user, sender, entity, r.requireOptIn, who.accountId, changed, changed, changed)
            audit(who.accountId, who.outletId, "MSG_CONNECTION_SAVE",
                "${channel.name} enabled=${r.enabled} host=${hostOf(p.url)} method=${p.method} key=${if (newKey.isNotEmpty()) "changed" else "kept"} sender=$sender optIn=${r.requireOptIn}", who.actor.ip)
        }
    }

    private fun hostOf(u: String) = runCatching { java.net.URI(u.substringBefore('?').replace(Regex("\\{[^}]*}"), "x")).host }.getOrNull() ?: "?"

    /**
     * "Check connection": the balance address when there is one (costs nothing); otherwise the chosen message type's
     * real template with sample values, to [MsgCheckReq.testTo] (DLT blocks free-text tests).
     */
    suspend fun check(who: Who.OnWeb, r: MsgCheckReq): MsgCheckRes {
        who.requireManage()
        if (!db.allow("msgcheck:${who.outletId}", 10, 60)) throw ApiError(io.ktor.http.HttpStatusCode.TooManyRequests, "TOO_MANY", "Too many checks. Please wait a minute.")
        val channel = channelOf(r.channel)
        val event = eventOf(r.event)
        data class C(val profile: HttpProfile, val key: String, val user: String, val sender: String, val entity: String)
        val (c, t, name) = db.tx(who.scope) {
            val c = one("SELECT * FROM msg_connections WHERE outlet_id = ? AND channel = ?", who.outletId, channel.name) {
                C(profileOf(it.getString("profile")), box.open(it.getString("secret_enc"), "msg:${who.outletId}:${channel.name}"), it.getString("user_name"), it.getString("sender_id"), it.getString("entity_id"))
            } ?: throw bad("Save the connection first.")
            val t = one("SELECT template_id, text, params, language FROM msg_templates WHERE outlet_id = ? AND event = ? AND channel = ?", who.outletId, event.name, channel.name) {
                listOf(it.getString(1), it.getString(2), it.getString(3), it.getString(4))
            }
            Triple(c, t, one("SELECT name FROM outlets WHERE id = ?", who.outletId) { it.getString(1) }.orEmpty())
        }
        val base = SendContext(apiKey = c.key, userName = c.user, senderId = c.sender, entityId = c.entity, to = "", message = "")
        val res = HttpEngine.balance(transport, c.profile, base)?.let { b ->
            when (b) {
                is HttpEngine.BalanceResult.Ok -> MsgCheckRes(true, "Connected. Balance: ${b.text}").also {
                    db.tx(who.scope) { update("UPDATE msg_connections SET balance_text = ? WHERE outlet_id = ? AND channel = ?", b.text.take(60), who.outletId, channel.name) }
                }
                is HttpEngine.BalanceResult.Failed -> MsgCheckRes(false, b.reason)
            }
        } ?: run {
            val to = HttpEngine.normalizeIndianMobile(r.testTo) ?: throw bad("Enter a 10-digit mobile number for the test message.")
            if (t == null || (t[1].isBlank() && t[0].isBlank())) throw bad("Write the ${channel.label} message for \"${event.label.en}\" first; the test sends it.")
            val vars = sampleVars(event, name)
            when (val o = HttpEngine.send(transport, c.profile, base.copy(to = to, templateId = t[0], language = t[3],
                message = MessageText.render(t[1], vars, channel), params = MessageText.params(MessageText.parseParams(t[2]), vars)))) {
                is SendOutcome.Sent -> MsgCheckRes(true, "Test message accepted by the provider${if (o.providerId.isNotEmpty()) " (id ${o.providerId})" else ""}. Check that it arrived on ${mask(to)}.")
                is SendOutcome.Retry -> MsgCheckRes(false, o.reason)
                is SendOutcome.Rejected -> MsgCheckRes(false, o.reason)
            }
        }
        db.tx(who.scope) {
            update("""UPDATE msg_connections SET status = ?, status_msg = ?, checked_at = now(), fail_streak = ?, last_ok_at = CASE WHEN ? THEN now() ELSE last_ok_at END
                      WHERE outlet_id = ? AND channel = ?""",
                if (res.ok) "OK" else "FAILED", res.message.take(300), if (res.ok) 0 else OutboxPolicy.FAILS_BEFORE_UNHEALTHY, res.ok, who.outletId, channel.name)
            audit(who.accountId, who.outletId, "MSG_CONNECTION_CHECK", "${channel.name} ${if (res.ok) "OK" else "FAILED"} ${res.message.take(200)}", who.actor.ip)
        }
        return res
    }

    private fun sampleVars(e: MsgEvent, restaurant: String): Map<String, String> = e.vars.associateWith { v ->
        when (v) {
            "customer" -> "Test"; "restaurant" -> restaurant.ifBlank { "Restaurant" }; "bill", "receipt", "order" -> "T1"
            "amount", "due", "balance", "sales", "cash" -> "1.00"; "amount_inr" -> "₹1.00"; "bills" -> "1"
            "date" -> TimeUtil.date(System.currentTimeMillis()); "time" -> TimeUtil.time(System.currentTimeMillis())
            "link" -> "${cfg.publicUrl}/b/test"; "link_id" -> "test"; "rider" -> "Test"; "rider_phone" -> "9999999999"
            else -> "Test"
        }
    }

    suspend fun saveEvent(who: Who.OnWeb, r: MsgEventReq) {
        who.requireManage()
        val event = eventOf(r.event)
        val channels = r.channels.mapNotNull { n -> MsgChannel.entries.firstOrNull { it.name == n } }.distinct()
        if (r.enabled && channels.isEmpty()) throw bad("Choose at least one channel.")
        if (r.delayMinutes !in 0..1440) throw bad("The delay must be 0 to 1440 minutes.")
        val owner = HttpEngine.normalizeIndianMobile(r.toPhone).orEmpty()
        if (event.toOwner && r.enabled && owner.isEmpty()) throw bad("Enter the owner's 10-digit mobile number.")
        db.tx(who.scope) {
            if (r.enabled) {
                val ts = query("SELECT channel FROM msg_templates WHERE outlet_id = ? AND event = ? AND (text <> '' OR template_id <> '')", who.outletId, event.name) { it.getString(1) }.toSet()
                val missing = channels.filter { it.name !in ts }
                if (missing.isNotEmpty()) throw bad("Write the message for: ${missing.joinToString { it.label }}.")
            }
            update("""INSERT INTO msg_events(outlet_id, event, enabled, channels, delay_minutes, to_phone) VALUES (?, ?, ?, ?, ?, ?)
                      ON CONFLICT (outlet_id, event) DO UPDATE SET enabled = EXCLUDED.enabled, channels = EXCLUDED.channels, delay_minutes = EXCLUDED.delay_minutes,
                        to_phone = EXCLUDED.to_phone, updated_at = now()""",
                who.outletId, event.name, r.enabled, channels.joinToString(",") { it.name }.ifEmpty { "SMS" }, r.delayMinutes, owner)
            audit(who.accountId, who.outletId, "MSG_EVENT_SAVE", "${event.name} enabled=${r.enabled} channels=${channels.joinToString(">")} delay=${r.delayMinutes}", who.actor.ip)
        }
    }

    suspend fun saveTemplate(who: Who.OnWeb, t: MsgTemplateDto) {
        who.requireManage()
        val event = eventOf(t.event)
        val channel = channelOf(t.channel)
        val text = t.text.trim()
        if (text.length > MessageText.MAX_LEN) throw bad("The message is too long (at most ${MessageText.MAX_LEN} characters).")
        val params = MessageText.parseParams(t.params)
        val unknown = MessageText.unknownVars(event, text) + params.filter { it !in event.vars }
        if (unknown.isNotEmpty()) throw bad("Unknown names: ${unknown.joinToString { "{$it}" }}. You can use: ${event.vars.joinToString { "{$it}" }}")
        if (params.size > Placeholders.MAX_PARAMS) throw bad("At most ${Placeholders.MAX_PARAMS} parameters.")
        if (channel == MsgChannel.SMS && text.isBlank() && t.templateId.isNotBlank()) throw bad("For SMS, also enter the exact DLT template text.")
        val tid = t.templateId.trim(); val lang = t.language.trim().ifBlank { "en" }
        if (tid.length > 80 || lang.length > 10 || !Regex("^[A-Za-z_-]{2,10}$").matches(lang)) throw bad("Check the template ID and language code.")
        db.tx(who.scope) {
            // a message type that is on cannot lose its last wording on a channel it uses
            if (text.isBlank() && tid.isBlank()) {
                val on = one("SELECT channels FROM msg_events WHERE outlet_id = ? AND event = ? AND enabled", who.outletId, event.name) { it.getString(1) }
                if (on != null && channel in OutboxPolicy.parseChannels(on)) throw bad("This message is switched on for ${channel.label}. Switch it off first, or keep a message.")
            }
            update("""INSERT INTO msg_templates(outlet_id, event, channel, template_id, text, params, language) VALUES (?, ?, ?, ?, ?, ?, ?)
                      ON CONFLICT (outlet_id, event, channel) DO UPDATE SET template_id = EXCLUDED.template_id, text = EXCLUDED.text, params = EXCLUDED.params,
                        language = EXCLUDED.language, updated_at = now()""",
                who.outletId, event.name, channel.name, tid, text, params.joinToString(","), lang)
            audit(who.accountId, who.outletId, "MSG_TEMPLATE_SAVE", "${event.name}/${channel.name} templateId=$tid len=${text.length}", who.actor.ip)
        }
    }

    suspend fun messageLog(who: Who, status: String?, before: Long?): List<MsgLogRow> = db.tx(who.scope) {
        who.requireRead(Perm.MANAGE_MESSAGING)
        val st = status?.takeIf { it in setOf("PENDING", "SENDING", "SENT", "FAILED", "EXPIRED", "SKIPPED") }
        query("""SELECT m.*, t.text AS ttext FROM msg_outbox m
                 LEFT JOIN msg_templates t ON t.outlet_id = m.outlet_id AND t.event = m.event AND t.channel = m.channel
                 WHERE m.outlet_id = ? AND (?::text IS NULL OR m.status = ?) AND (?::bigint IS NULL OR m.id < ?)
                 ORDER BY m.id DESC LIMIT 200""", who.outletId, st, st, before, before) { r ->
            val vars = runCatching { json.decodeFromString(varsSer, r.getString("vars")) }.getOrDefault(emptyMap())
            val channel = MsgChannel.entries.firstOrNull { it.name == r.getString("channel") }
            MsgLogRow(r.getLong("id"), r.getString("event"), mask(r.getString("to_phone")), r.getString("channel"), r.getString("status"), r.getInt("attempts"),
                r.getString("last_error"), r.getTimestamp("created_at").time, r.getTimestamp("sent_at")?.time, r.getString("delivery"), r.getTimestamp("delivered_at")?.time,
                if (channel != null) MessageText.render(r.getString("ttext").orEmpty(), vars, channel) else "")
        }
    }

    suspend fun resend(who: Who.OnWeb, id: Long) {
        who.requireManage()
        db.tx(who.scope) {
            val (event, to) = one("SELECT event, to_phone, status FROM msg_outbox WHERE id = ? AND outlet_id = ? FOR UPDATE", id, who.outletId) {
                if (it.getString(3) !in setOf("FAILED", "EXPIRED", "SKIPPED")) throw bad("Only failed, expired or skipped messages can be sent again.")
                it.getString(1) to it.getString(2)
            } ?: throw notFound("Message not found.")
            if (blocked(who.outletId, to)) throw bad("This customer said STOP to messages.")
            update("""UPDATE msg_outbox SET status = 'PENDING', channels_tried = '', attempts = 0, next_at = now(), expires_at = now() + interval '1 hour',
                      last_error = '', updated_at = now() WHERE id = ?""", id)
            audit(who.accountId, who.outletId, "MSG_RESEND", "$event to ${mask(to)}", who.actor.ip)
        }
    }

    /** A new secret for the delivery-report and STOP addresses; the old one stops working. Shown once. */
    suspend fun newInboundToken(who: Who.OnWeb): MsgInboundRes {
        who.requireManage()
        val token = Secrets.token(24)
        db.tx(who.scope) {
            update("INSERT INTO msg_inbound(outlet_id, token_hash) VALUES (?, ?) ON CONFLICT (outlet_id) DO UPDATE SET token_hash = EXCLUDED.token_hash, created_at = now()",
                who.outletId, Secrets.sha256("msg:$token"))
            audit(who.accountId, who.outletId, "MSG_INBOUND_TOKEN", "new token", who.actor.ip)
        }
        return MsgInboundRes(inboundUrl(who.outletId, "delivery") + "?t=$token", inboundUrl(who.outletId, "stop") + "?t=$token", token)
    }

    // ================================================================ queue (inside business transactions)

    private fun Tx.blocked(outlet: UUID, phone: String): Boolean =
        long("SELECT COUNT(*) FROM msg_blocked b JOIN outlets o ON o.business_id = b.business_id WHERE o.id = ? AND b.phone = ?", outlet, phone) > 0

    /**
     * Queues [event] for [phone]. Runs inside the caller's transaction, so the message exists if and only if the
     * business change commits; idempotent on [dedupeKey]. Never fails the caller: any problem here is rolled back to a
     * savepoint and logged, because a bill must not fail over a message setting.
     */
    internal fun Tx.queue(outlet: UUID, event: MsgEvent, phone: String, vars: Map<String, String>, dedupeKey: String, refType: String, refId: UUID?) {
        val sp = c.setSavepoint()
        try {
            queueIn(outlet, event, phone, vars, dedupeKey, refType, refId)
            c.releaseSavepoint(sp)
        } catch (e: Exception) {
            runCatching { c.rollback(sp) }
            log.warn("queue ${event.name} for $outlet failed: ${e.javaClass.simpleName} ${e.message?.take(200)}")
        }
    }

    private fun Tx.queueIn(outlet: UUID, event: MsgEvent, phone: String, vars: Map<String, String>, dedupeKey: String, refType: String, refId: UUID?) {
        val (delay, ownerPhone) = one("SELECT delay_minutes, to_phone FROM msg_events WHERE outlet_id = ? AND event = ? AND enabled", outlet, event.name) {
            it.getInt(1) to it.getString(2)
        } ?: return
        val to = HttpEngine.normalizeIndianMobile(if (event.toOwner) ownerPhone else phone) ?: return
        val (customer, consent, optedOut) = if (event.toOwner) Triple(null, true, false) else
            one("""SELECT c.id, c.msg_consent_at IS NOT NULL, c.msg_opt_out FROM customers c JOIN outlets o ON o.business_id = c.business_id
                   WHERE o.id = ? AND c.phone = ?""", outlet, to) { Triple(it.getObject(1) as UUID?, it.getBoolean(2), it.getBoolean(3)) } ?: Triple(null, false, false)
        val stop = optedOut || (!event.toOwner && blocked(outlet, to))
        val zone = one("SELECT timezone FROM outlets WHERE id = ?", outlet) { TimeUtil.zoneOf(it.getString(1)) } ?: ZoneId.of("Asia/Kolkata")
        val now = System.currentTimeMillis()
        val due = if (delay > 0) OutboxPolicy.politeTime(now + delay * 60_000L, zone) else now
        update("""INSERT INTO msg_outbox(outlet_id, dedupe_key, event, to_phone, vars, consent, customer_id, status, last_error, next_at, expires_at, ref_type, ref_id)
                  VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (outlet_id, dedupe_key) DO NOTHING""",
            outlet, dedupeKey.take(120), event.name, to, json.encodeToString(varsSer, vars), consent, customer,
            if (stop) "SKIPPED" else "PENDING", if (stop) "Customer said stop to messages" else "",
            Instant.ofEpochMilli(due), Instant.ofEpochMilli(due + event.ttlMinutes * 60_000L), refType, refId)
    }

    /** A bill was voided: its messages that have not gone yet are dropped (a "thank you, paid" for a cancelled bill is wrong). */
    internal fun Tx.cancelFor(refId: UUID, reason: String) {
        update("UPDATE msg_outbox SET status = 'SKIPPED', last_error = ?, updated_at = now() WHERE ref_id = ? AND status = 'PENDING'", reason.take(300), refId)
    }

    // ================================================================ sender (one server at a time)

    fun start(scope: CoroutineScope) {
        scope.launch {
            var lastPurge = 0L
            while (true) {
                runCatching {
                    if (db.lease("messages", 30)) {
                        drain()
                        if (System.currentTimeMillis() - lastPurge > 6 * 3_600_000L) { purge(); lastPurge = System.currentTimeMillis() }
                    }
                }.onFailure { log.error("messages", it) }
                delay(3_000)
            }
        }
    }

    private class Row(val id: Long, val outlet: UUID, val event: String, val to: String, val vars: String, val consent: Boolean, val tried: String,
                      val attempts: Int, val expiresAt: Long, val lastError: String)
    private class Conn(val channel: MsgChannel, val enabled: Boolean, val profile: HttpProfile, val secretEnc: String, val user: String, val sender: String,
                       val entity: String, val optIn: Boolean, val status: String, val checkedAt: Long, val streak: Int)

    /** Sends what is due. Returns how many messages were looked at. */
    suspend fun drain(): Int {
        db.tx(Scope.SYSTEM) {
            update("UPDATE msg_outbox SET status = 'PENDING', next_at = now(), updated_at = now() WHERE status = 'SENDING' AND updated_at < now() - make_interval(mins => ?)", STUCK_MINUTES)
        }
        var total = 0
        repeat(10) {
            val batch = db.tx(Scope.SYSTEM) {
                query("""UPDATE msg_outbox SET status = 'SENDING', updated_at = now() WHERE id IN (
                             SELECT id FROM msg_outbox WHERE status = 'PENDING' AND next_at <= now() ORDER BY next_at, id LIMIT 25 FOR UPDATE SKIP LOCKED)
                         RETURNING id, outlet_id, event, to_phone, vars, consent, channels_tried, attempts, expires_at, last_error""") {
                    Row(it.getLong(1), it.getObject(2) as UUID, it.getString(3), it.getString(4), it.getString(5), it.getBoolean(6), it.getString(7), it.getInt(8),
                        it.getTimestamp(9).time, it.getString(10))
                }.sortedBy { it.id }
            }
            if (batch.isEmpty()) return total
            total += batch.size
            // restaurants side by side (one slow provider must not hold up the others); in order within each restaurant
            kotlinx.coroutines.coroutineScope { batch.groupBy { it.outlet }.values.map { mine -> async { for (m in mine) {
                runCatching { process(m) }.onFailure { e ->
                    log.error("message ${m.id}", e)
                    val attempts = m.attempts + 1
                    db.tx(Scope.SYSTEM) {
                        update("""UPDATE msg_outbox SET status = 'PENDING', attempts = ?, next_at = now() + make_interval(secs => ?), last_error = ?, updated_at = now()
                                  WHERE id = ? AND status = 'SENDING'""", attempts, (OutboxPolicy.backoff(attempts) / 1000).toInt(), "Internal error: ${e.javaClass.simpleName}", m.id)
                    }
                }
            } } }.awaitAll() }
        }
        return total
    }

    private suspend fun process(m: Row) {
        val now = System.currentTimeMillis()
        val event = MsgEvent.of(m.event) ?: return finish(m.id, "SKIPPED", "Unknown message type")
        data class Cfg(val order: List<MsgChannel>?, val conns: Map<MsgChannel, Conn>, val templates: Map<MsgChannel, List<String>>, val zone: ZoneId)
        val cfg = db.tx(Scope.SYSTEM) {
            Cfg(
                one("SELECT channels FROM msg_events WHERE outlet_id = ? AND event = ? AND enabled", m.outlet, m.event) { OutboxPolicy.parseChannels(it.getString(1)) },
                query("SELECT * FROM msg_connections WHERE outlet_id = ?", m.outlet) { r ->
                    val ch = MsgChannel.valueOf(r.getString("channel"))
                    ch to Conn(ch, r.getBoolean("enabled"), profileOf(r.getString("profile")), r.getString("secret_enc"), r.getString("user_name"), r.getString("sender_id"),
                        r.getString("entity_id"), r.getBoolean("require_opt_in"), r.getString("status"), r.getTimestamp("checked_at")?.time ?: 0L, r.getInt("fail_streak"))
                }.toMap(),
                query("SELECT channel, template_id, text, params, language FROM msg_templates WHERE outlet_id = ? AND event = ?", m.outlet, m.event) {
                    MsgChannel.valueOf(it.getString(1)) to listOf(it.getString(2), it.getString(3), it.getString(4), it.getString(5))
                }.toMap(),
                one("SELECT timezone FROM outlets WHERE id = ?", m.outlet) { TimeUtil.zoneOf(it.getString(1)) } ?: ZoneId.of("Asia/Kolkata"),
            )
        }
        val order = cfg.order ?: return finish(m.id, "SKIPPED", "This message type was switched off")
        val states = MsgChannel.entries.associateWith { c ->
            val i = cfg.conns[c]; val t = cfg.templates[c]
            ChannelState(
                channel = c,
                ready = i != null && i.enabled && (i.secretEnc.isEmpty() || runCatching { box.open(i.secretEnc, "msg:${m.outlet}:${c.name}") }.isSuccess),
                healthy = i != null && (i.status != "FAILED" || now - i.checkedAt >= OutboxPolicy.PROBE_EVERY_MS),
                hasTemplate = t != null && (t[1].isNotBlank() || t[0].isNotBlank()),
                requiresOptIn = i?.optIn == true,
                unchecked = i?.status == "NOT_SET",
            )
        }
        val tried = OutboxPolicy.parseChannels(m.tried).toSet()
        val hour = Instant.ofEpochMilli(now).atZone(cfg.zone).hour
        when (val d = OutboxPolicy.decide(now, m.expiresAt, m.consent, tried, order, states, hour, m.lastError)) {
            is Decision.Expire -> finish(m.id, "EXPIRED", d.reason)
            is Decision.Skip -> finish(m.id, "SKIPPED", d.reason)
            is Decision.Fail -> finish(m.id, "FAILED", d.reason)
            is Decision.Wait -> db.tx(Scope.SYSTEM) {
                update("UPDATE msg_outbox SET status = 'PENDING', next_at = ?, last_error = ?, updated_at = now() WHERE id = ? AND status = 'SENDING'",
                    Instant.ofEpochMilli(d.until), d.reason.take(300), m.id)
            }
            is Decision.Send -> send(m, d.channel, cfg.conns.getValue(d.channel), cfg.templates.getValue(d.channel), tried)
        }
    }

    private suspend fun send(m: Row, channel: MsgChannel, i: Conn, t: List<String>, tried: Set<MsgChannel>) {
        val vars = runCatching { json.decodeFromString(varsSer, m.vars) }.getOrDefault(emptyMap())
        val outcome = HttpEngine.send(transport, i.profile, SendContext(
            apiKey = box.open(i.secretEnc, "msg:${m.outlet}:${channel.name}"), userName = i.user, senderId = i.sender, entityId = i.entity, templateId = t[0], language = t[3], to = m.to,
            message = MessageText.render(t[1], vars, channel), params = MessageText.params(MessageText.parseParams(t[2]), vars),
        ))
        val attempts = m.attempts + 1
        var alertNow = false
        db.tx(Scope.SYSTEM) {
            when (outcome) {
                is SendOutcome.Sent -> {
                    update("""UPDATE msg_outbox SET status = 'SENT', channel = ?, attempts = ?, sent_at = now(), provider_msg_id = ?, last_error = '', updated_at = now()
                              WHERE id = ?""", channel.name, attempts, outcome.providerId.take(80), m.id)
                    if (i.status != "OK" || i.streak != 0)
                        update("UPDATE msg_connections SET status = 'OK', status_msg = 'Working', fail_streak = 0, checked_at = now(), last_ok_at = now() WHERE outlet_id = ? AND channel = ?", m.outlet, channel.name)
                }
                is SendOutcome.Retry -> update("""UPDATE msg_outbox SET status = 'PENDING', channel = ?, attempts = ?, next_at = LEAST(now() + make_interval(secs => ?), expires_at),
                                                    last_error = ?, updated_at = now() WHERE id = ?""",
                    channel.name, attempts, (OutboxPolicy.backoff(attempts) / 1000).toInt(), "${channel.label}: ${outcome.reason}".take(300), m.id)
                is SendOutcome.Rejected -> {
                    // try the next channel at once; the decision step turns "nothing left" into FAILED
                    update("""UPDATE msg_outbox SET status = 'PENDING', channel = ?, attempts = ?, next_at = now(), channels_tried = ?, last_error = ?, updated_at = now() WHERE id = ?""",
                        channel.name, attempts, (tried + channel).joinToString(",") { it.name }, "${channel.label}: ${outcome.reason}".take(300), m.id)
                    val streak = i.streak + 1
                    val failed = streak >= OutboxPolicy.FAILS_BEFORE_UNHEALTHY
                    alertNow = failed && i.status != "FAILED"
                    update("UPDATE msg_connections SET status = ?, status_msg = ?, fail_streak = ?, checked_at = now() WHERE outlet_id = ? AND channel = ?",
                        if (failed) "FAILED" else i.status, outcome.reason.take(300), streak, m.outlet, channel.name)
                }
            }
        }
        if (alertNow) runCatching { alert(m.outlet, "MSG_FAILED") }.onFailure { log.warn("alert failed", it) }
    }

    private suspend fun finish(id: Long, status: String, reason: String) {
        db.tx(Scope.SYSTEM) { update("UPDATE msg_outbox SET status = ?, last_error = ?, updated_at = now() WHERE id = ?", status, reason.take(300), id) }
    }

    suspend fun purge(): Int = db.tx(Scope.SYSTEM) {
        update("DELETE FROM msg_outbox WHERE created_at < now() - make_interval(days => ?) AND status NOT IN ('PENDING', 'SENDING')", KEEP_DAYS)
    }

    // ================================================================ provider → us: delivery reports and STOP replies

    /**
     * [kind] "delivery" or "stop". [fields] are the query and form fields; [body] a JSON body if any. Providers differ, so
     * both are searched: every JSON object (and the flat fields) that has a message id and a status is a delivery
     * report; one that has a sender number and a text is a reply. Returns how many were applied.
     */
    /** The provider webhook's token, checked before its body is read. */
    suspend fun inboundTokenOk(outlet: UUID, token: String): Boolean {
        if (token.length < 20) return false
        val hash = db.tx(Scope.SYSTEM) { one("SELECT token_hash FROM msg_inbound WHERE outlet_id = ?", outlet) { it.getString(1) } } ?: return false
        return Secrets.same(hash, Secrets.sha256("msg:$token"))
    }

    suspend fun inbound(outlet: UUID, kind: String, token: String, fields: Map<String, String>, body: String): Int {
        if (!inboundTokenOk(outlet, token)) throw unauth("Bad token.")
        val objects = ArrayList<Map<String, JsonElement>>()
        if (fields.isNotEmpty()) objects += fields.mapKeys { it.key.lowercase() }.mapValues { JsonPrimitive(it.value) }
        runCatching { json.parseToJsonElement(body) }.getOrNull()?.let { collect(it, objects) }
        return when (kind) {
            "delivery" -> delivery(outlet, objects)
            "stop" -> replies(outlet, objects)
            else -> throw notFound()
        }
    }

    private fun collect(e: JsonElement, out: MutableList<Map<String, JsonElement>>) {
        when (e) {
            is JsonObject -> { out += e.mapKeys { it.key.lowercase() }; e.values.forEach { collect(it, out) } }
            is JsonArray -> e.forEach { collect(it, out) }
            else -> {}
        }
    }

    private fun Map<String, JsonElement>.text(vararg keys: String): String? = keys.firstNotNullOfOrNull { k ->
        when (val v = this[k]) { is JsonPrimitive -> v.content.trim().takeIf { it.isNotEmpty() }; is JsonObject -> (v["body"] as? JsonPrimitive)?.content?.trim(); else -> null }
    }

    private fun deliveryOf(s: String): String? {
        val u = s.uppercase()
        return when {
            "READ" in u -> "READ"
            "DELIVRD" in u || "DELIVERED" in u || u == "SUCCESS" || u == "DELIVERY_SUCCESS" -> "DELIVERED"
            listOf("UNDELIV", "FAIL", "REJECT", "EXPIRED", "ERROR", "DND", "BLOCK", "INVALID").any { it in u } -> "NOT_DELIVERED"
            else -> null   // "sent", "submitted", "queued": not news
        }
    }

    private suspend fun delivery(outlet: UUID, objects: List<Map<String, JsonElement>>): Int {
        val reports = objects.mapNotNull { o ->
            val id = o.text("message_id", "messageid", "msgid", "msg_id", "request_id", "requestid", "sid", "uuid", "id", "reference") ?: return@mapNotNull null
            val st = o.text("status", "dlr_status", "dlrstatus", "delivery_status", "state", "stat", "event")?.let(::deliveryOf) ?: return@mapNotNull null
            id.take(80) to st
        }
        if (reports.isEmpty()) return 0
        return db.tx(Scope.SYSTEM) {
            reports.sumOf { (id, st) ->
                // READ beats DELIVERED beats NOT_DELIVERED: reports can arrive out of order
                update("""UPDATE msg_outbox SET delivery = ?, delivered_at = CASE WHEN ? <> 'NOT_DELIVERED' THEN COALESCE(delivered_at, now()) ELSE delivered_at END, updated_at = now()
                          WHERE outlet_id = ? AND provider_msg_id = ? AND status = 'SENT'
                            AND (CASE delivery WHEN 'READ' THEN 3 WHEN 'DELIVERED' THEN 2 WHEN 'NOT_DELIVERED' THEN 1 ELSE 0 END)
                              < (CASE ? WHEN 'READ' THEN 3 WHEN 'DELIVERED' THEN 2 ELSE 1 END)""", st, st, outlet, id, st)
            }
        }
    }

    private suspend fun replies(outlet: UUID, objects: List<Map<String, JsonElement>>): Int {
        val replies = objects.mapNotNull { o ->
            val from = o.text("from", "mobile", "phone", "sender", "msisdn", "source", "wa_id", "number")?.let(HttpEngine::normalizeIndianMobile) ?: return@mapNotNull null
            val text = o.text("text", "message", "body", "content", "keyword", "msg") ?: return@mapNotNull null
            val word = text.uppercase().replace(Regex("[^\\p{L}\\p{M}\\p{N} -]"), "").replace(Regex("\\s+"), " ").trim()
            when (word) { in STOP_WORDS -> from to true; in START_WORDS -> from to false; else -> null }
        }.distinctBy { it.first }
        if (replies.isEmpty()) return 0
        return db.tx(Scope.SYSTEM) {
            val business = one("SELECT business_id FROM outlets WHERE id = ?", outlet) { it.getObject(1) as UUID? } ?: return@tx 0
            replies.forEach { (phone, stop) ->
                if (stop) {
                    update("INSERT INTO msg_blocked(business_id, phone, source) VALUES (?, ?, 'STOP reply') ON CONFLICT DO NOTHING", business, phone)
                    update("UPDATE customers SET msg_opt_out = true, updated_at = now() WHERE business_id = ? AND phone = ?", business, phone)
                    update("""UPDATE msg_outbox m SET status = 'SKIPPED', last_error = 'Customer said stop to messages', updated_at = now()
                              FROM outlets o WHERE o.id = m.outlet_id AND o.business_id = ? AND m.to_phone = ? AND m.status = 'PENDING'""", business, phone)
                } else {
                    update("DELETE FROM msg_blocked WHERE business_id = ? AND phone = ?", business, phone)
                    update("UPDATE customers SET msg_opt_out = false, msg_consent_at = COALESCE(msg_consent_at, now()), updated_at = now() WHERE business_id = ? AND phone = ?", business, phone)
                }
                audit(null, outlet, if (stop) "MSG_STOP" else "MSG_START", "from ${mask(phone)}", "")
            }
            replies.size
        }
    }
}

/**
 * Which business events send which customer message. Runs inside the event's transaction (see [PosEvents]); writes
 * only queue rows.
 */
class MessageEvents(private val msgs: Messages, private val publicUrl: String, private val day: () -> com.tellex.cloud.pos.Day) : PosEvents {

    private fun Tx.bill(billId: UUID) = one("""SELECT b.outlet_id, b.order_type, b.bill_label, b.total, b.customer_name, b.customer_phone, b.customer_id, b.settled_at, b.created_at, o.name, o.timezone,
                                                      COALESCE((SELECT SUM(p.amount) FROM payments p WHERE p.bill_id = b.id AND p.mode = 'CREDIT'), 0) AS credit
                                               FROM bills b JOIN outlets o ON o.id = b.outlet_id WHERE b.id = ?""", billId) { it.toBillInfo() }

    private class BillInfo(val outlet: UUID, val label: String, val total: Long, val name: String, val phone: String, val customer: UUID?, val at: Long,
                           val restaurant: String, val zone: ZoneId, val credit: Long, val type: String)
    private fun java.sql.ResultSet.toBillInfo() = BillInfo(uuid("outlet_id")!!, getString("bill_label"), getLong("total"), getString("customer_name"), getString("customer_phone"),
        uuid("customer_id"), (getTimestamp("settled_at") ?: getTimestamp("created_at")).time, getString("name"), TimeUtil.zoneOf(getString("timezone")), getLong("credit"), getString("order_type"))

    private fun date(ms: Long, zone: ZoneId) = java.time.format.DateTimeFormatter.ofPattern("dd MMM yyyy").withZone(zone).format(Instant.ofEpochMilli(ms))
    private fun time(ms: Long, zone: ZoneId) = java.time.format.DateTimeFormatter.ofPattern("hh:mm a").withZone(zone).format(Instant.ofEpochMilli(ms))

    override fun billPaid(tx: Tx, outlet: UUID, billId: UUID) = with(tx) {
        val b = bill(billId) ?: return@with
        // Zomato / Swiggy customers belong to the platform: their rules forbid messaging them (and the number is masked)
        if (b.phone.isBlank() || b.type == "SWIGGY" || b.type == "ZOMATO") return@with
        val vars = mapOf("customer" to b.name.ifBlank { "Customer" }, "restaurant" to b.restaurant, "bill" to b.label, "amount" to Money.plain(b.total),
            "amount_inr" to Money.format(b.total), "date" to date(b.at, b.zone), "time" to time(b.at, b.zone), "link" to "$publicUrl/b/${BillLinks.code(billId)}",
            "link_id" to BillLinks.code(billId))
        with(msgs) {
            if (b.credit > 0 && b.customer != null) {
                val due = one("SELECT outstanding FROM customer_accounts WHERE outlet_id = ? AND customer_id = ?", outlet, b.customer) { it.getLong(1) } ?: 0L
                queue(outlet, MsgEvent.CREDIT_BILL, b.phone, mapOf("customer" to vars.getValue("customer"), "restaurant" to b.restaurant, "bill" to b.label,
                    "amount" to Money.plain(b.credit), "due" to Money.plain(due)), "CREDIT_BILL:$billId", "bill", billId)
            }
            queue(outlet, MsgEvent.BILL_PAID, b.phone, vars, "BILL_PAID:$billId", "bill", billId)
            queue(outlet, MsgEvent.FEEDBACK, b.phone, mapOf("customer" to vars.getValue("customer"), "restaurant" to b.restaurant, "bill" to b.label), "FEEDBACK:$billId", "bill", billId)
        }
    }

    override fun billVoided(tx: Tx, outlet: UUID, billId: UUID) = with(tx) { with(msgs) { cancelFor(billId, "Bill was voided") } }

    private fun Tx.order(orderId: UUID) = one("""SELECT o.order_no, o.customer_name, o.customer_phone, t.name AS restaurant, d.name AS rider, d.phone AS rider_phone
                                                 FROM orders o JOIN outlets t ON t.id = o.outlet_id LEFT JOIN delivery_persons d ON d.id = o.delivery_person_id
                                                 WHERE o.id = ?""", orderId) {
        listOf(it.getLong("order_no").toString(), it.getString("customer_name"), it.getString("customer_phone"), it.getString("restaurant"),
            it.getString("rider").orEmpty(), it.getString("rider_phone").orEmpty())
    }

    override fun orderReady(tx: Tx, outlet: UUID, orderId: UUID) = with(tx) {
        val o = order(orderId) ?: return@with
        with(msgs) { queue(outlet, MsgEvent.ORDER_READY, o[2], mapOf("customer" to o[1].ifBlank { "Customer" }, "restaurant" to o[3], "order" to o[0]), "ORDER_READY:$orderId", "order", orderId) }
    }

    override fun riderAssigned(tx: Tx, outlet: UUID, orderId: UUID, riderId: UUID) = with(tx) {
        val o = order(orderId) ?: return@with
        with(msgs) {
            queue(outlet, MsgEvent.OUT_FOR_DELIVERY, o[2], mapOf("customer" to o[1].ifBlank { "Customer" }, "restaurant" to o[3], "order" to o[0], "rider" to o[4], "rider_phone" to o[5]),
                "OUT_FOR_DELIVERY:$orderId:$riderId", "order", orderId)
        }
    }

    override fun receiptCreated(tx: Tx, outlet: UUID, receiptId: UUID) = with(tx) {
        val r = one("""SELECT r.receipt_no, r.amount, r.due_after, c.name, c.phone, o.name AS restaurant FROM customer_receipts r
                       JOIN customers c ON c.id = r.customer_id JOIN outlets o ON o.id = r.outlet_id WHERE r.id = ?""", receiptId) {
            listOf(it.getLong(1).toString(), Money.plain(it.getLong(2)), Money.plain(it.getLong(3)), it.getString(4), it.getString(5), it.getString(6))
        } ?: return@with
        with(msgs) {
            queue(outlet, MsgEvent.DUES_RECEIVED, r[4], mapOf("customer" to r[3], "restaurant" to r[5], "amount" to r[1], "due" to r[2], "receipt" to r[0]),
                "DUES_RECEIVED:$receiptId", "receipt", receiptId)
        }
    }

    override fun walletToppedUp(tx: Tx, outlet: UUID, walletTxnId: UUID) = with(tx) {
        val w = one("""SELECT w.amount, a.wallet_balance, c.name, c.phone, o.name AS restaurant FROM wallet_txns w JOIN customers c ON c.id = w.customer_id
                       JOIN outlets o ON o.id = w.outlet_id JOIN customer_accounts a ON a.outlet_id = w.outlet_id AND a.customer_id = w.customer_id WHERE w.id = ?""", walletTxnId) {
            listOf(Money.plain(it.getLong(1)), Money.plain(it.getLong(2)), it.getString(3), it.getString(4), it.getString(5))
        } ?: return@with
        with(msgs) {
            queue(outlet, MsgEvent.WALLET_TOPUP, w[3], mapOf("customer" to w[2], "restaurant" to w[4], "amount" to w[0], "balance" to w[1]), "WALLET_TOPUP:$walletTxnId", "wallet", walletTxnId)
        }
    }

    override fun dayClosed(tx: Tx, outlet: UUID, workPeriodId: UUID) = with(tx) {
        // the same numbers as the printed Z report
        val d = day()
        val wp = with(d) { period("w.id = ? AND w.outlet_id = ?", workPeriodId, outlet) } ?: return@with
        val s = with(d) { summaryIn(outlet, wp) }
        val (name, zone) = one("SELECT name, timezone FROM outlets WHERE id = ?", outlet) { it.getString(1) to TimeUtil.zoneOf(it.getString(2)) } ?: return@with
        val vars = mapOf("restaurant" to name, "date" to date(wp.closedAt ?: System.currentTimeMillis(), zone), "sales" to Money.plain(s.netTotal),
            "bills" to s.billCount.toString(), "cash" to Money.plain(s.byMode.filter { it.first == "CASH" }.sumOf { it.second }))
        with(msgs) { queue(outlet, MsgEvent.DAY_CLOSED, "", vars, "DAY_CLOSED:$workPeriodId", "day", workPeriodId) }
    }
}

/**
 * The short code in a bill's link: its uuid in base 62 (22 characters), so an SMS can carry it within DLT's 30-character
 * variable limit. As unguessable as the uuid itself.
 */
object BillLinks {
    private const val ABC = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    fun code(id: UUID): String {
        var n = java.math.BigInteger(1, java.nio.ByteBuffer.allocate(16).putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).array())
        val sb = StringBuilder()
        val b = java.math.BigInteger.valueOf(62)
        while (n.signum() > 0) { val (q, r) = n.divideAndRemainder(b); sb.append(ABC[r.toInt()]); n = q }
        return sb.reverse().toString().padStart(22, '0')
    }
    /** A uuid or a 22-character code; null if it is neither. */
    fun parse(s: String): UUID? {
        runCatching { if (s.length == 36) return UUID.fromString(s) }
        if (s.length != 22 || s.any { it !in ABC }) return null
        var n = java.math.BigInteger.ZERO
        s.forEach { n = n.multiply(java.math.BigInteger.valueOf(62)).add(java.math.BigInteger.valueOf(ABC.indexOf(it).toLong())) }
        if (n.bitLength() > 128) return null
        val bytes = n.toByteArray().takeLast(16).toByteArray().let { ByteArray(16 - it.size) + it }
        val bb = java.nio.ByteBuffer.wrap(bytes)
        return UUID(bb.long, bb.long)
    }
}

/** Every follow-up goes to each of [all] in order (print jobs and live pings, then messages). */
class AllEvents(private vararg val all: PosEvents) : PosEvents {
    override fun kotsSent(tx: Tx, outlet: UUID, kotIds: List<UUID>) = all.forEach { it.kotsSent(tx, outlet, kotIds) }
    override fun kotReprint(tx: Tx, outlet: UUID, kotId: UUID) = all.forEach { it.kotReprint(tx, outlet, kotId) }
    override fun itemsCancelled(tx: Tx, outlet: UUID, kotId: UUID, itemIds: List<UUID>, reason: String) = all.forEach { it.itemsCancelled(tx, outlet, kotId, itemIds, reason) }
    override fun billCreated(tx: Tx, outlet: UUID, billId: UUID, print: Boolean) = all.forEach { it.billCreated(tx, outlet, billId, print) }
    override fun billReprint(tx: Tx, outlet: UUID, billId: UUID, duplicate: Boolean) = all.forEach { it.billReprint(tx, outlet, billId, duplicate) }
    override fun billPaid(tx: Tx, outlet: UUID, billId: UUID) = all.forEach { it.billPaid(tx, outlet, billId) }
    override fun billVoided(tx: Tx, outlet: UUID, billId: UUID) = all.forEach { it.billVoided(tx, outlet, billId) }
    override fun orderReady(tx: Tx, outlet: UUID, orderId: UUID) = all.forEach { it.orderReady(tx, outlet, orderId) }
    override fun riderAssigned(tx: Tx, outlet: UUID, orderId: UUID, riderId: UUID) = all.forEach { it.riderAssigned(tx, outlet, orderId, riderId) }
    override fun dayClosed(tx: Tx, outlet: UUID, workPeriodId: UUID) = all.forEach { it.dayClosed(tx, outlet, workPeriodId) }
    override fun xReport(tx: Tx, outlet: UUID, workPeriodId: UUID) = all.forEach { it.xReport(tx, outlet, workPeriodId) }
    override fun receiptCreated(tx: Tx, outlet: UUID, receiptId: UUID) = all.forEach { it.receiptCreated(tx, outlet, receiptId) }
    override fun walletToppedUp(tx: Tx, outlet: UUID, walletTxnId: UUID) = all.forEach { it.walletToppedUp(tx, outlet, walletTxnId) }
    override fun voucherPrint(tx: Tx, outlet: UUID, voucherId: UUID) = all.forEach { it.voucherPrint(tx, outlet, voucherId) }
    override fun changed(tx: Tx, outlet: UUID, vararg topics: String) = all.forEach { it.changed(tx, outlet, *topics) }
}
