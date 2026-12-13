package com.tellex.cloud

import com.tellex.pos.core.Money
import com.tellex.pos.integrations.HttpEngine
import com.tellex.pos.integrations.HttpProfile
import com.tellex.pos.integrations.SendContext
import com.tellex.pos.integrations.SendOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.tellex.pos.core.BillLine
import com.tellex.pos.core.ChargeLine
import com.tellex.pos.core.PrintDocs
import com.tellex.pos.core.TaxRowDto
import kotlinx.serialization.builtins.ListSerializer
import org.slf4j.LoggerFactory
import java.time.format.DateTimeFormatter

/**
 * Public bill page: /b/<code>, the link in the customer's bill message. The code is the bill's random uuid (or its
 * 22-character short form, see [BillLinks]), so it cannot be guessed; the customer's phone is never shown.
 */
class BillPage(private val db: Db) {
    private val fmt = DateTimeFormatter.ofPattern("dd MMM yyyy, hh:mm a")

    private fun esc(s: String) = buildString { s.forEach { c -> when (c) { '<' -> append("&lt;"); '>' -> append("&gt;"); '&' -> append("&amp;"); '"' -> append("&quot;"); '\'' -> append("&#39;"); else -> append(c) } } }

    suspend fun html(code: String): String? {
        val id = BillLinks.parse(code) ?: return null
        return db.tx(Scope.SYSTEM) {
            val outlet = one("SELECT outlet_id FROM bills WHERE id = ?", id) { it.uuid("outlet_id") } ?: return@tx null
            val p = with(com.tellex.cloud.pos.Docs) { profile(outlet) }
            val pays = query("SELECT mode, SUM(amount) FROM payments WHERE bill_id = ? GROUP BY mode ORDER BY mode", id) { it.getString(1) to it.getLong(2) }
            one("SELECT * FROM bills WHERE id = ?", id) { b -> page(id, p, b, pays) }
        }
    }

    /**
     * The restaurant's colour for the bill page, as a stylesheet (the page's CSP allows only styles from its own address, so
     * the colour cannot be written into the page). Any code, known or not, gets a stylesheet, so this cannot be used to
     * find out whether a bill exists.
     */
    suspend fun themeCss(code: String): String {
        val id = BillLinks.parse(code)
        val stored = id?.let { db.tx(Scope.SYSTEM) { one("SELECT b.theme_primary FROM bills x JOIN outlets o ON o.id = x.outlet_id JOIN businesses b ON b.id = o.business_id WHERE x.id = ?", id) { r -> r.getString(1) } } }
        return Theme.css(Theme.tokensFor(stored) ?: Theme.default.tokens)
    }

    private fun page(billId: java.util.UUID, p: com.tellex.cloud.pos.Docs.Profile, b: java.sql.ResultSet, pays: List<Pair<String, Long>>): String {
        val items = json.decodeFromString(ListSerializer(BillLine.serializer()), b.getString("items"))
        val charges = json.decodeFromString(ListSerializer(ChargeLine.serializer()), b.getString("charge_lines"))
        val taxes = json.decodeFromString(ListSerializer(TaxRowDto.serializer()), b.getString("tax_rows"))
        val status = b.getString("status")
        val total = b.getLong("total")
        val label = b.getString("bill_label")
        val sb = StringBuilder()
        sb.append("<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><meta name=\"robots\" content=\"noindex\">")
        sb.append("<title>Bill ${esc(label)}</title><link rel=\"stylesheet\" href=\"/bill.css\"><link rel=\"stylesheet\" href=\"/b/$billId/theme.css\"></head><body><main>")
        sb.append("<h1>${esc(p.name)}</h1>")
        if (p.address.isNotBlank()) sb.append("<p class=\"m\">${esc(p.address)}</p>")
        if (p.phone.isNotBlank()) sb.append("<p class=\"m\">Phone ${esc(p.phone)}</p>")
        if (p.gstin.isNotBlank()) sb.append("<p class=\"m\">GSTIN ${esc(p.gstin)}</p>")
        if (p.fssai.isNotBlank()) sb.append("<p class=\"m\">FSSAI Lic. No. ${esc(p.fssai)}</p>")
        when (status) {
            "VOID" -> sb.append("<p class=\"void\">This bill was cancelled.</p>")
            "PAID" -> sb.append("<p class=\"paid\">Paid</p>")
            else -> sb.append("<p class=\"unpaid\">Not paid yet</p>")
        }
        val at = (b.getTimestamp("settled_at") ?: b.getTimestamp("created_at")).toInstant().atZone(p.zone)
        sb.append("<p><b>Bill ${esc(label)}</b> · ${esc(fmt.format(at))}</p>")
        val gstin = b.getString("customer_gstin")
        if (gstin.isNotBlank()) sb.append("<p class=\"m\">Billed to ${esc(b.getString("customer_name"))} · GSTIN ${esc(gstin)}</p>")
        sb.append("<table><tr><th>Item</th><th class=\"n\">Qty</th><th class=\"n\">Rate</th><th class=\"n\">Amount</th></tr>")
        items.forEach { i ->
            sb.append("<tr><td>${esc(i.name)}${if (i.isNc) " (NC)" else ""}${if (i.detail.isNotBlank()) "<br><small>${esc(i.detail)}</small>" else ""}</td>")
            sb.append("<td class=\"n\">${i.qty}</td><td class=\"n\">${Money.plain(i.rate)}</td><td class=\"n\">${Money.plain(i.amount)}</td></tr>")
        }
        sb.append("</table><table class=\"t\">")
        fun row(name: String, v: Long, strong: Boolean = false) = sb.append("<tr${if (strong) " class=\"s\"" else ""}><td>${esc(name)}</td><td class=\"n\">${Money.format(v)}</td></tr>")
        row("Items", b.getLong("items_gross"))
        if (b.getLong("discount") > 0) row(b.getString("discount_label").ifBlank { "Discount" }, -b.getLong("discount"))
        charges.forEach { row(it.label, it.amount) }
        taxes.forEach { t ->
            val half = t.taxBps / 2
            if (t.cgst > 0) row("CGST ${half / 100.0}%", t.cgst)
            if (t.sgst > 0) row("SGST ${half / 100.0}%", t.sgst)
            if (t.igst > 0) row("IGST ${t.taxBps / 100.0}%", t.igst)
        }
        if (b.getLong("round_off") != 0L) row("Round off", b.getLong("round_off"))
        row("Total", total, true)
        sb.append("</table>")
        if (status == "PAID" && pays.isNotEmpty())
            sb.append("<p class=\"m\">Paid by ${esc(pays.joinToString(", ") { (m, a) -> "${PrintDocs.modeLabel(m)} ${Money.format(a)}" })}</p>")
        // an unpaid bill can be paid by UPI from the phone (the restaurant confirms it at the counter)
        if (status == "UNPAID" && p.upiId.isNotBlank() && total > 0) {
            val uri = PrintDocs.upiUri(p.upiId, p.upiName.ifBlank { p.name }, total, label)
            sb.append("<p class=\"c\"><a class=\"pay\" href=\"${esc(uri)}\">Pay ${Money.format(total)} by UPI</a></p>")
            sb.append("<p class=\"m c\">After paying, show the payment to the cashier.</p>")
        }
        if (p.footer.isNotBlank()) sb.append("<p class=\"m c\">${esc(p.footer)}</p>")
        sb.append("<p class=\"m c small\">This is a copy of your bill.</p>")
        sb.append("<p class=\"m c small\">${esc(com.tellex.pos.core.Brand.poweredBy())}</p></main></body></html>")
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
    private val transport = SafeHttpTransport()

    /**
     * Owner alert by SMS for [kind] (ORDER_WAITING, CHANNEL_FAILED), using the DLT template in TELLEX_ALERT_<KIND>_TEXT
     * (with {outlet}) and TELLEX_ALERT_<KIND>_TEMPLATE_ID. Without them the alert is only logged and audited.
     */
    suspend fun alert(outlet: java.util.UUID, kind: String) {
        val text = System.getenv("TELLEX_ALERT_${kind}_TEXT").orEmpty().takeIf { "{outlet}" in it }
        val tid = System.getenv("TELLEX_ALERT_${kind}_TEMPLATE_ID").orEmpty()
        val owners = db.tx(Scope.SYSTEM) {
            query("""SELECT a.phone, o.name FROM outlets o JOIN business_members m ON m.business_id = o.business_id AND m.role = 'OWNER'
                     JOIN accounts a ON a.id = m.account_id WHERE o.id = ?""", outlet) { it.getString(1) to it.getString(2) }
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

    /** Hourly, on one server at a time: silent-outlet alerts and clearing old sign-in rows. */
    fun start(scope: CoroutineScope) = scope.launch {
        while (true) {
            if (runCatching { db.lease("hourly-jobs", 50 * 60) }.getOrDefault(false)) {
                runCatching { silentOutlets() }.onFailure { log.error("silent-outlet check failed", it) }
                runCatching { cleanUp() }.onFailure { log.error("clean-up failed", it) }
            }
            delay(60 * 60_000L)
        }
    }

    /** Sign-in codes, sessions, approvals and device codes long past use. Audit rows and business data are kept. */
    suspend fun cleanUp() = db.tx(Scope.SYSTEM) {
        update("DELETE FROM otp_requests WHERE created_at < now() - interval '30 days'")
        update("DELETE FROM sessions WHERE expires_at < now() - interval '30 days'")
        update("DELETE FROM staff_sessions WHERE (revoked OR last_active < now() - interval '2 days') AND last_active < now() - interval '30 days'")
        update("DELETE FROM approvals WHERE expires_at < now() - interval '30 days'")
        update("DELETE FROM device_codes WHERE expires_at < now() - interval '30 days'")
        update("DELETE FROM live_tickets WHERE expires_at < now()")
    }

    /**
     * An outlet that has been billing (in the last 14 days) but whose counters have not been online for 24 hours: the
     * owner is told once a day (counters cannot bill online and offline bills are not reaching the cloud).
     */
    suspend fun silentOutlets() {
        val due = db.tx(Scope.SYSTEM) {
            query("""SELECT o.id, o.name, a.phone FROM outlets o
                     JOIN business_members m ON m.business_id = o.business_id AND m.role = 'OWNER' JOIN accounts a ON a.id = m.account_id
                     WHERE o.status IN ('TRIAL', 'ACTIVE')
                       AND EXISTS (SELECT 1 FROM bills b WHERE b.outlet_id = o.id AND b.created_at > now() - interval '14 days')
                       AND EXISTS (SELECT 1 FROM devices d WHERE d.outlet_id = o.id AND d.kind IN ('COUNTER', 'POS_WEB') AND d.revoked_at IS NULL)
                       AND NOT EXISTS (SELECT 1 FROM devices d WHERE d.outlet_id = o.id AND d.kind IN ('COUNTER', 'POS_WEB') AND d.revoked_at IS NULL
                                         AND d.last_seen > now() - interval '24 hours')
                       AND NOT EXISTS (SELECT 1 FROM alerts_sent s WHERE s.outlet_id = o.id AND s.kind = 'SILENT' AND s.sent_at > now() - interval '24 hours')""") {
                Triple(it.uuid("id")!!, it.getString("name"), it.getString("phone"))
            }
        }
        for ((id, name, phone) in due) {
            val p = profile; val text = alertText
            if (p == null || text == null) { log.warn("outlet $id: no counter online for 24h (no alert template configured)"); }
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
