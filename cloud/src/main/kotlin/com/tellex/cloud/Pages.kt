package com.tellex.cloud

import com.tellex.pos.core.Money
import com.tellex.pos.integrations.HttpEngine
import com.tellex.pos.integrations.HttpProfile
import com.tellex.pos.integrations.JdkHttpTransport
import com.tellex.pos.integrations.SendContext
import com.tellex.pos.integrations.SendOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Public bill page: /b/<bill uuid>. The uuid is random (unguessable); the customer's phone is never shown. */
class BillPage(private val db: Db) {
    private val fmt = DateTimeFormatter.ofPattern("dd MMM yyyy, hh:mm a").withZone(ZoneId.of("Asia/Kolkata"))

    private fun esc(s: String) = buildString { s.forEach { c -> when (c) { '<' -> append("&lt;"); '>' -> append("&gt;"); '&' -> append("&amp;"); '"' -> append("&quot;"); '\'' -> append("&#39;"); else -> append(c) } } }
    private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.content.orEmpty()
    private fun JsonObject.l(k: String) = s(k).toLongOrNull() ?: 0L

    suspend fun html(uuid: String): String? {
        if (!Regex("^[0-9a-fA-F-]{32,36}$").matches(uuid)) return null
        val (bill, profile) = db.tx(Scope.SYSTEM) {
            val b = one("SELECT outlet_id, data FROM sync_rows WHERE tbl = 'bills' AND NOT deleted AND data->>'uuid' = ? LIMIT 1", uuid) { it.uuid("outlet_id")!! to it.getString("data") } ?: return@tx null to null
            b.second to one("SELECT data FROM sync_rows WHERE outlet_id = ? AND tbl = 'restaurant_profile' AND NOT deleted LIMIT 1", b.first) { it.getString(1) }
        }
        val b = bill?.let { json.parseToJsonElement(it).jsonObject } ?: return null
        val p = profile?.let { json.parseToJsonElement(it).jsonObject }
        fun arr(k: String) = runCatching { json.parseToJsonElement(b.s(k)) as JsonArray }.getOrDefault(JsonArray(emptyList()))
        val sb = StringBuilder()
        sb.append("<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><meta name=\"robots\" content=\"noindex\">")
        sb.append("<title>Bill ${esc(b.s("billLabel"))}</title><link rel=\"stylesheet\" href=\"/bill.css\"></head><body><main>")
        sb.append("<h1>${esc(p?.s("name").orEmpty())}</h1>")
        p?.s("address")?.takeIf { it.isNotBlank() }?.let { sb.append("<p class=\"m\">${esc(it)}</p>") }
        p?.s("gstin")?.takeIf { it.isNotBlank() }?.let { sb.append("<p class=\"m\">GSTIN ${esc(it)}</p>") }
        p?.s("fssai")?.takeIf { it.isNotBlank() }?.let { sb.append("<p class=\"m\">FSSAI ${esc(it)}</p>") }
        val status = b.s("status")
        if (status == "VOID") sb.append("<p class=\"void\">This bill was cancelled.</p>")
        sb.append("<p><b>Bill ${esc(b.s("billLabel"))}</b> · ${esc(fmt.format(Instant.ofEpochMilli(b.l("createdAt"))))}</p><table>")
        sb.append("<tr><th>Item</th><th class=\"n\">Qty</th><th class=\"n\">Rate</th><th class=\"n\">Amount</th></tr>")
        arr("itemsJson").forEach { e ->
            val i = e.jsonObject
            sb.append("<tr><td>${esc(i.s("name"))}${if (i.s("isNc") == "true") " (NC)" else ""}${i.s("detail").takeIf { it.isNotBlank() }?.let { "<br><small>${esc(it)}</small>" } ?: ""}</td>")
            sb.append("<td class=\"n\">${esc(i.s("qty"))}</td><td class=\"n\">${Money.plain(i.l("rate"))}</td><td class=\"n\">${Money.plain(i.l("amount"))}</td></tr>")
        }
        sb.append("</table><table class=\"t\">")
        fun row(label: String, v: Long, strong: Boolean = false) = sb.append("<tr${if (strong) " class=\"s\"" else ""}><td>${esc(label)}</td><td class=\"n\">${Money.format(v)}</td></tr>")
        row("Items", b.l("itemsGross"))
        if (b.l("discount") > 0) row("Discount", -b.l("discount"))
        arr("chargesJson").forEach { c -> row(c.jsonObject.s("label"), c.jsonObject.l("amount")) }
        arr("taxRowsJson").forEach { t ->
            val r = t.jsonObject; val rate = r.l("taxBps") / 2
            if (r.l("cgst") > 0) row("CGST ${rate / 100.0}%", r.l("cgst"))
            if (r.l("sgst") > 0) row("SGST ${rate / 100.0}%", r.l("sgst"))
            if (r.l("igst") > 0) row("IGST ${r.l("taxBps") / 100.0}%", r.l("igst"))
        }
        if (b.l("roundOff") != 0L) row("Round off", b.l("roundOff"))
        row("Total", b.l("total"), true)
        sb.append("</table>")
        p?.s("billFooter")?.takeIf { it.isNotBlank() }?.let { sb.append("<p class=\"m c\">${esc(it)}</p>") }
        sb.append("<p class=\"m c small\">Bill copy from Tellex POS</p></main></body></html>")
        return sb.toString()
    }
}

/**
 * Background jobs. Hourly: tell owners when an outlet has not uploaded for 24 hours (once a day per outlet), using
 * the configured SMS template TELLEX_ALERT_TEXT with {outlet}. Without a template the job only logs.
 */
class Jobs(private val db: Db, private val cfg: CloudConfig) {
    private val log = LoggerFactory.getLogger("jobs")
    private val alertText = System.getenv("TELLEX_ALERT_TEXT").orEmpty().takeIf { "{outlet}" in it }
    private val alertTemplate = System.getenv("TELLEX_ALERT_TEMPLATE_ID").orEmpty()
    private val profile: HttpProfile? = cfg.otpProfileJson.takeIf { it.isNotBlank() }?.let { json.decodeFromString(HttpProfile.serializer(), it) }
    private val transport = JdkHttpTransport()

    /**
     * Owner alert by SMS for [kind] (ORDER_WAITING, CHANNEL_FAILED), using the DLT template in TELLEX_ALERT_<KIND>_TEXT
     * (with {outlet}) and TELLEX_ALERT_<KIND>_TEMPLATE_ID. Without them the alert is only logged and audited.
     */
    suspend fun alert(outlet: java.util.UUID, kind: String) {
        val text = System.getenv("TELLEX_ALERT_${kind}_TEXT").orEmpty().takeIf { "{outlet}" in it }
        val tid = System.getenv("TELLEX_ALERT_${kind}_TEMPLATE_ID").orEmpty()
        val owners = db.tx(Scope.SYSTEM) {
            query("SELECT a.phone, o.name FROM outlet_members m JOIN accounts a ON a.id = m.account_id JOIN outlets o ON o.id = m.outlet_id WHERE m.outlet_id = ? AND m.role = 'OWNER'", outlet) { it.getString(1) to it.getString(2) }
        }
        val p = profile
        for ((phone, name) in owners) {
            if (p == null || text == null) { log.warn("alert $kind for outlet $outlet (no template configured)"); continue }
            val o = HttpEngine.send(transport, p, SendContext(apiKey = cfg.otpKey, senderId = cfg.otpSender, entityId = cfg.otpEntity, templateId = tid,
                to = phone, message = text.replace("{outlet}", name.take(30)), params = listOf(name.take(30))))
            if (o !is SendOutcome.Sent) log.warn("alert $kind not sent: $o")
        }
        db.tx(Scope.SYSTEM) { audit(null, outlet, "ALERT_$kind", "${owners.size} owner(s)", "") }
    }

    fun start(scope: CoroutineScope) = scope.launch {
        while (true) {
            runCatching { silentOutlets() }.onFailure { log.error("silent-outlet check failed", it) }
            delay(60 * 60_000L)
        }
    }

    suspend fun silentOutlets() {
        val due = db.tx(Scope.SYSTEM) {
            query("""SELECT o.id, o.name, a.phone FROM outlets o
                     JOIN sync_cursors c ON c.device_id = o.main_device
                     JOIN outlet_members m ON m.outlet_id = o.id AND m.role = 'OWNER' JOIN accounts a ON a.id = m.account_id
                     WHERE c.last_push_at < now() - interval '24 hours'
                       AND NOT EXISTS (SELECT 1 FROM alerts_sent s WHERE s.outlet_id = o.id AND s.kind = 'SILENT' AND s.sent_at > now() - interval '24 hours')""") {
                Triple(it.uuid("id")!!, it.getString("name"), it.getString("phone"))
            }
        }
        for ((id, name, phone) in due) {
            val p = profile; val text = alertText
            if (p == null || text == null) { log.warn("outlet $id silent for 24h (no alert template configured)"); }
            else {
                val o = HttpEngine.send(transport, p, SendContext(apiKey = cfg.otpKey, senderId = cfg.otpSender, entityId = cfg.otpEntity, templateId = alertTemplate,
                    to = phone, message = text.replace("{outlet}", name.take(30)), params = listOf(name.take(30))))
                if (o !is SendOutcome.Sent) { log.warn("silent alert for $id not sent: $o"); continue }
            }
            db.tx(Scope.SYSTEM) {
                update("INSERT INTO alerts_sent(outlet_id, kind) VALUES (?, 'SILENT') ON CONFLICT (outlet_id, kind) DO UPDATE SET sent_at = now()", id)
                audit(null, id, "ALERT_SILENT", Phone.mask(phone), "")
            }
        }
    }
}
