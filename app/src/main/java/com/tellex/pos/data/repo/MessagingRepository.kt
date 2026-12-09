package com.tellex.pos.data.repo

import androidx.room.withTransaction
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.PosError
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.core.Validators
import com.tellex.pos.data.SecretBox
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.Bill
import com.tellex.pos.data.db.IntegrationConfig
import com.tellex.pos.data.db.IntegrationStatus
import com.tellex.pos.data.db.MessageEventConfig
import com.tellex.pos.data.db.MessageTemplate
import com.tellex.pos.data.db.MsgStatus
import com.tellex.pos.data.db.OutboxMessage
import com.tellex.pos.domain.AuditLogger
import com.tellex.pos.core.Perm
import com.tellex.pos.integrations.HttpEngine
import com.tellex.pos.integrations.HttpProfile
import com.tellex.pos.integrations.HttpTransport
import com.tellex.pos.integrations.JdkHttpTransport
import com.tellex.pos.integrations.MessageText
import com.tellex.pos.integrations.MsgChannel
import com.tellex.pos.integrations.MsgEvent
import com.tellex.pos.integrations.OutboxPolicy
import com.tellex.pos.integrations.SendContext
import com.tellex.pos.integrations.SendOutcome
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Messaging set-up (connections, message types, templates) and the queue that business events write to.
 * Sending happens in [com.tellex.pos.messaging.MessageDispatcher].
 */
@Singleton
class MessagingRepository @Inject constructor(
    private val db: AppDatabase,
    private val auth: AuthRepository,
    private val audit: AuditLogger,
) {
    private val dao get() = db.messaging()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    internal var transport: HttpTransport = JdkHttpTransport()

    val integrations: Flow<List<IntegrationConfig>> = db.messaging().integrationsFlow()
    val events: Flow<List<MessageEventConfig>> = db.messaging().eventsFlow()
    val templates: Flow<List<MessageTemplate>> = db.messaging().templatesFlow()
    fun log(status: MsgStatus?) = dao.logFlow(status)
    fun counts(since: Long) = dao.countsFlow(since)

    fun profileOf(c: IntegrationConfig?): HttpProfile =
        c?.let { runCatching { json.decodeFromString<HttpProfile>(it.profileJson) }.getOrNull() } ?: HttpProfile()

    /** True when a key was saved but this device cannot open it (restored from another device's backup). */
    fun keyLost(c: IntegrationConfig): Boolean = c.secretEnc.isNotEmpty() && SecretBox.open(c.secretEnc).isEmpty()

    // ---------------- Set-up (admin) ----------------

    data class ConnectionInput(
        val channel: MsgChannel, val enabled: Boolean, val profile: HttpProfile, val newKey: String?,
        val userName: String, val senderId: String, val entityId: String, val requireOptIn: Boolean,
    )

    suspend fun saveConnection(i: ConnectionInput) {
        val (actor, _) = auth.authorize(Perm.MANAGE_MESSAGING, null)
        val p = i.profile.copy(
            url = i.profile.url.trim(), balanceUrl = i.profile.balanceUrl.trim(),
            headers = i.profile.headers.filter { it.name.isNotBlank() }.map { it.copy(name = it.name.trim(), value = it.value.trim()) },
            successContains = i.profile.successContains.trim().take(60), failureContains = i.profile.failureContains.trim().take(60),
            messageIdField = i.profile.messageIdField.trim().take(60), balanceField = i.profile.balanceField.trim().take(60),
        )
        val problems = HttpEngine.validate(p)
        if (problems.isNotEmpty()) throw PosError(L(problems.joinToString("\n"), problems.joinToString("\n")))
        val sender = i.senderId.trim().take(20); val entity = i.entityId.trim().take(30); val user = i.userName.trim().take(60)
        if (i.channel == MsgChannel.SMS && sender.isNotEmpty() && !Regex("^[A-Za-z0-9]{3,11}$").matches(sender))
            throw PosError(L("Sender ID should be letters/numbers, as registered on DLT (usually 6 letters).", "सेंडर ID DLT पर रजिस्टर्ड अक्षर/अंक हों (अक्सर 6 अक्षर)।"))
        if (entity.isNotEmpty() && !entity.all { it.isDigit() }) throw PosError(L("DLT Entity ID has only digits.", "DLT एंटिटी ID में सिर्फ़ अंक होते हैं।"))
        val newKey = i.newKey?.trim().orEmpty()
        if (newKey.length > 500 || newKey.any { it == '\n' || it == '\r' }) throw PosError(L("The API key looks wrong. Paste it again.", "API key सही नहीं लगती। दोबारा पेस्ट करें।"))
        db.withTransaction {
            val old = dao.integration(i.channel.name)
            val secret = if (newKey.isNotEmpty()) SecretBox.seal(newKey) else old?.secretEnc.orEmpty()
            val keyUsed = "key" in (com.tellex.pos.integrations.Placeholders.find(p.url) + com.tellex.pos.integrations.Placeholders.find(p.body) + p.headers.flatMap { com.tellex.pos.integrations.Placeholders.find(it.value) })
            if (i.enabled && keyUsed && SecretBox.open(secret).isEmpty())
                throw PosError(L("Enter the API key before switching this on.", "चालू करने से पहले API key डालें।"))
            val pj = json.encodeToString(p)
            val connectionChanged = old == null || old.profileJson != pj || old.secretEnc != secret || old.userName != user || old.senderId != sender || old.entityId != entity
            val now = System.currentTimeMillis()
            dao.upsertIntegration(
                IntegrationConfig(
                    channel = i.channel.name, enabled = i.enabled, profileJson = pj, secretEnc = secret, userName = user,
                    senderId = sender, entityId = entity, requireOptIn = i.requireOptIn,
                    status = if (connectionChanged) IntegrationStatus.NOT_SET else old!!.status,
                    statusMsg = if (connectionChanged) "Saved. Run Check connection." else old!!.statusMsg,
                    checkedAt = if (connectionChanged) 0 else old!!.checkedAt, lastOkAt = old?.lastOkAt ?: 0,
                    balanceText = if (connectionChanged) "" else old!!.balanceText, failStreak = 0,
                    updatedAt = now, updatedBy = actor.id,
                )
            )
            audit.log(actor, "INTEGRATION_SAVE", "integration", i.channel.name,
                "enabled=${i.enabled} url=${hostOf(p.url)} method=${p.method} key=${if (newKey.isNotEmpty()) "changed" else "kept"} sender=$sender optIn=${i.requireOptIn}")
        }
    }

    private fun hostOf(u: String) = runCatching { java.net.URI(u.substringBefore('?').replace(Regex("\\{[^}]*}"), "x")).host }.getOrNull() ?: "?"

    data class CheckResult(val ok: Boolean, val text: String)

    /**
     * Health check. Uses the balance URL when there is one (costs nothing); otherwise sends the chosen
     * message type's real template, with sample values, to [testTo] (a free-text test would be blocked by DLT).
     */
    suspend fun checkConnection(channel: MsgChannel, testTo: String, testEvent: MsgEvent): CheckResult {
        val (actor, _) = auth.authorize(Perm.MANAGE_MESSAGING, null)
        val c = dao.integration(channel.name) ?: throw PosError(L("Save the connection first.", "पहले कनेक्शन सेव करें।"))
        val key = SecretBox.open(c.secretEnc)
        if (c.secretEnc.isNotEmpty() && key.isEmpty()) throw PosError(L("The saved API key can't be read on this device. Enter it again.", "सेव की हुई API key इस डिवाइस पर नहीं खुलती। दोबारा डालें।"))
        val p = profileOf(c)
        val base = SendContext(apiKey = key, userName = c.userName, senderId = c.senderId, entityId = c.entityId, to = "", message = "")
        val now = System.currentTimeMillis()
        val result: CheckResult = HttpEngine.balance(transport, p, base)?.let { b ->
            when (b) {
                is HttpEngine.BalanceResult.Ok -> { dao.setBalance(channel.name, b.text); CheckResult(true, "Connected. Balance: ${b.text}") }
                is HttpEngine.BalanceResult.Failed -> CheckResult(false, b.reason)
            }
        } ?: run {
            val to = HttpEngine.normalizeIndianMobile(testTo) ?: throw PosError(L("Enter a 10-digit mobile number for the test message.", "टेस्ट मैसेज के लिए 10 अंकों का मोबाइल नंबर लिखें।"))
            val t = dao.template(testEvent.name, channel.name)
            if (t == null || (t.text.isBlank() && t.templateId.isBlank()))
                throw PosError(L("Set the ${channel.label} message for \"${testEvent.label.en}\" first; the test uses it.", "पहले \"${testEvent.label.hi}\" का ${channel.label} मैसेज सेट करें; टेस्ट उसी से होगा।"))
            val vars = sampleVars(testEvent)
            when (val o = HttpEngine.send(transport, p, base.copy(to = to, templateId = t.templateId, language = t.language,
                message = MessageText.render(t.text, vars, channel), params = MessageText.params(MessageText.parseParams(t.params), vars)))) {
                is SendOutcome.Sent -> CheckResult(true, "Test message accepted by the provider${if (o.providerId.isNotEmpty()) " (id ${o.providerId})" else ""}. Check that it arrived on $to.")
                is SendOutcome.Retry -> CheckResult(false, o.reason)
                is SendOutcome.Rejected -> CheckResult(false, o.reason)
            }
        }
        db.withTransaction {
            dao.setHealth(channel.name, if (result.ok) IntegrationStatus.OK else IntegrationStatus.FAILED, result.text.take(300), now, if (result.ok) 0 else OutboxPolicy.FAILS_BEFORE_UNHEALTHY)
            audit.log(actor, "INTEGRATION_CHECK", "integration", channel.name, (if (result.ok) "OK " else "FAILED ") + result.text.take(200))
        }
        return result
    }

    private suspend fun sampleVars(e: MsgEvent): Map<String, String> {
        val name = db.settings().profile()?.name.orEmpty().ifBlank { "Restaurant" }
        return e.vars.associateWith { v ->
            when (v) {
                "customer" -> "Test"; "restaurant" -> name; "bill", "receipt" -> "T1"; "order" -> "T1"
                "amount", "due", "balance", "sales", "cash" -> "1.00"; "amount_inr" -> "₹1.00"; "bills" -> "1"
                "date" -> TimeUtil.date(System.currentTimeMillis()); "time" -> TimeUtil.time(System.currentTimeMillis())
                "link" -> "https://example.in/b/test"
                "rider" -> "Test"; "rider_phone" -> "9999999999"
                else -> "Test"
            }
        }
    }

    suspend fun saveEvent(cfg: MessageEventConfig) {
        val (actor, _) = auth.authorize(Perm.MANAGE_MESSAGING, null)
        val event = MsgEvent.of(cfg.event) ?: throw PosError(L("Unknown message type.", "अज्ञात मैसेज प्रकार।"))
        val channels = OutboxPolicy.parseChannels(cfg.channels)
        if (cfg.enabled && channels.isEmpty()) throw PosError(L("Choose at least one channel.", "कम से कम एक चैनल चुनें।"))
        if (cfg.delayMinutes !in 0..1440) throw PosError(L("Delay must be 0–1440 minutes.", "देरी 0–1440 मिनट हो।"))
        val owner = cfg.toPhone.trim()
        if (event.toOwner && cfg.enabled && HttpEngine.normalizeIndianMobile(owner) == null) throw PosError(L("Enter the owner's 10-digit mobile number.", "मालिक का 10 अंकों का मोबाइल नंबर लिखें।"))
        db.withTransaction {
            if (cfg.enabled) {
                val ts = dao.templates(event.name).associateBy { it.channel }
                val missing = channels.filter { ts[it.name].let { t -> t == null || (t.text.isBlank() && t.templateId.isBlank()) } }
                if (missing.isNotEmpty()) throw PosError(L("Write the message for: ${missing.joinToString { it.label }}.", "इनके लिए मैसेज लिखें: ${missing.joinToString { it.label }}।"))
            }
            dao.upsertEvent(cfg.copy(channels = channels.joinToString(",") { it.name }, toPhone = HttpEngine.normalizeIndianMobile(owner).orEmpty(), updatedAt = System.currentTimeMillis()))
            audit.log(actor, "MSG_EVENT_SAVE", "message_event", event.name, "enabled=${cfg.enabled} channels=${channels.joinToString(">")} delay=${cfg.delayMinutes}")
        }
    }

    suspend fun saveTemplate(t: MessageTemplate) {
        val (actor, _) = auth.authorize(Perm.MANAGE_MESSAGING, null)
        val event = MsgEvent.of(t.event) ?: throw PosError(L("Unknown message type.", "अज्ञात मैसेज प्रकार।"))
        val channel = MsgChannel.entries.firstOrNull { it.name == t.channel } ?: throw PosError(L("Unknown channel.", "अज्ञात चैनल।"))
        val text = t.text.trim()
        if (text.length > MessageText.MAX_LEN) throw PosError(L("Message is too long.", "मैसेज बहुत लंबा है।"))
        val unknown = MessageText.unknownVars(event, text) + MessageText.parseParams(t.params).filter { it !in event.vars }
        if (unknown.isNotEmpty()) throw PosError(L("Unknown names: ${unknown.joinToString { "{$it}" }}. You can use: ${event.vars.joinToString { "{$it}" }}",
            "अज्ञात नाम: ${unknown.joinToString { "{$it}" }}। आप ये इस्तेमाल कर सकते हैं: ${event.vars.joinToString { "{$it}" }}"))
        if (MessageText.parseParams(t.params).size > com.tellex.pos.integrations.Placeholders.MAX_PARAMS) throw PosError(L("At most 10 parameters.", "अधिकतम 10 पैरामीटर।"))
        if (channel == MsgChannel.SMS && text.isBlank() && t.templateId.isNotBlank()) throw PosError(L("For SMS, also enter the exact DLT template text.", "SMS के लिए DLT टेम्पलेट का पूरा टेक्स्ट भी लिखें।"))
        db.withTransaction {
            dao.upsertTemplate(t.copy(text = text, templateId = t.templateId.trim().take(80), params = MessageText.parseParams(t.params).joinToString(","), language = t.language.trim().ifBlank { "en" }.take(10), updatedAt = System.currentTimeMillis()))
            audit.log(actor, "MSG_TEMPLATE_SAVE", "message_template", "${event.name}/${channel.name}", "templateId=${t.templateId.trim()} len=${text.length}")
        }
    }

    suspend fun resend(id: Long) {
        val (actor, _) = auth.authorize(Perm.MANAGE_MESSAGING, null)
        db.withTransaction {
            val m = dao.message(id) ?: throw PosError(L("Message not found.", "मैसेज नहीं मिला।"))
            if (m.status !in setOf(MsgStatus.FAILED, MsgStatus.EXPIRED, MsgStatus.SKIPPED)) throw PosError(L("Only failed or expired messages can be sent again.", "सिर्फ़ फ़ेल या समय-सीमा पार मैसेज दोबारा भेज सकते हैं।"))
            val now = System.currentTimeMillis()
            dao.update(m.copy(status = MsgStatus.PENDING, channelsTried = "", attempts = 0, nextAttemptAt = now, expiresAt = now + 60 * 60_000L, lastError = "", updatedAt = now))
            audit.log(actor, "MSG_RESEND", "message", id, "${m.event} to ${mask(m.toPhone)}")
        }
    }

    // ---------------- Queue (called inside business transactions) ----------------

    /**
     * Queues a message for [event]. Call inside the same transaction as the business change so the message
     * exists if and only if the change does. Never throws for messaging reasons: a bill must not fail because
     * of an SMS setting. Idempotent on [dedupeKey].
     */
    suspend fun enqueue(event: MsgEvent, phone: String, vars: Map<String, String>, dedupeKey: String, refType: String, refId: Long) {
        runCatching {
            val cfg = dao.event(event.name) ?: return
            if (!cfg.enabled) return
            val to = HttpEngine.normalizeIndianMobile(if (event.toOwner) cfg.toPhone else phone) ?: return
            val customer = if (event.toOwner) null else db.customers().byPhone(to)
            val now = System.currentTimeMillis()
            val due = if (cfg.delayMinutes > 0) OutboxPolicy.politeTime(now + cfg.delayMinutes * 60_000L, ZoneId.systemDefault()) else now
            val optedOut = customer?.msgOptOut == true
            dao.enqueue(
                OutboxMessage(
                    dedupeKey = dedupeKey.take(120), event = event.name, toPhone = to, varsJson = json.encodeToString(vars),
                    consent = event.toOwner || customer?.msgConsentAt != null,
                    status = if (optedOut) MsgStatus.SKIPPED else MsgStatus.PENDING, lastError = if (optedOut) "Customer opted out" else "",
                    nextAttemptAt = due, expiresAt = due + event.ttlMinutes * 60_000L, refType = refType, refId = refId, createdAt = now, updatedAt = now,
                )
            )
        }.onFailure { android.util.Log.e("Tellex", "enqueue ${event.name} failed", it) }
    }

    suspend fun billVars(b: Bill): Map<String, String> {
        val p = db.settings().profile()
        return mapOf(
            "customer" to b.customerName.ifBlank { "Customer" }, "restaurant" to p?.name.orEmpty(), "bill" to b.billLabel,
            "amount" to Money.plain(b.total), "amount_inr" to Money.format(b.total),
            "date" to TimeUtil.date(b.settledAt ?: b.createdAt), "time" to TimeUtil.time(b.settledAt ?: b.createdAt),
            // page of this bill on Tellex Cloud (only when the cloud is on); the bill's random id makes the link unguessable
            "link" to (db.sync().state()?.takeIf { it.enabled && it.cloudUrl.isNotBlank() }?.let { "${it.cloudUrl}/b/${b.uuid}" } ?: ""),
        )
    }

    suspend fun restaurantName(): String = db.settings().profile()?.name.orEmpty()

    // ---------------- Start-up housekeeping ----------------

    /**
     * One-time move of the v1.0–v1.2 single SMS setting into the new SMS connection, keeping the exact same
     * message text so an already-registered DLT template keeps matching.
     */
    suspend fun importLegacySms() {
        db.withTransaction {
            if (dao.integration(MsgChannel.SMS.name) != null) return@withTransaction
            val pos = db.settings().pos() ?: return@withTransaction
            if (pos.smsApiUrl.isBlank()) return@withTransaction
            val now = System.currentTimeMillis()
            val profile = HttpProfile(url = pos.smsApiUrl.trim())
            // a bill SMS that was already working keeps working after the upgrade; otherwise it waits for a check
            dao.upsertIntegration(
                IntegrationConfig(
                    channel = MsgChannel.SMS.name, enabled = true, profileJson = json.encodeToString(profile), secretEnc = pos.smsApiKeyEnc,
                    senderId = pos.smsSenderId, requireOptIn = false,
                    status = if (pos.smsOnBill) IntegrationStatus.OK else IntegrationStatus.NOT_SET,
                    statusMsg = "Moved from earlier SMS settings.", updatedAt = now,
                )
            )
            dao.upsertTemplate(MessageTemplate(MsgEvent.BILL_PAID.name, MsgChannel.SMS.name, templateId = pos.smsDltTemplateId,
                text = "Thank you for visiting {restaurant}. Bill {bill}: {amount_inr}.", updatedAt = now))
            dao.upsertEvent(MessageEventConfig(MsgEvent.BILL_PAID.name, enabled = pos.smsOnBill, channels = MsgChannel.SMS.name, updatedAt = now))
            audit.log(null, "INTEGRATION_IMPORT", "integration", "SMS", "moved earlier SMS settings; bill SMS=${pos.smsOnBill}")
        }
    }

    suspend fun releaseStuckAndPurge() {
        val now = System.currentTimeMillis()
        dao.releaseStuck(now)
        dao.purge(now - 90L * 86_400_000)
    }

    companion object {
        fun mask(phone: String) = if (phone.length >= 10) phone.take(2) + "••••••" + phone.takeLast(2) else "••••"
        fun validMobile(s: String) = Validators.isValidIndianMobile(s)
    }
}
