package com.tellex.cloud

import com.tellex.pos.core.Money
import com.tellex.pos.recon.Base
import com.tellex.pos.recon.Rates
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

@Serializable class PayoutFileDto(val id: Long, val platform: String, val fileName: String, val uploadedAt: Long, val from: String?, val to: String?,
                                  val lineCount: Int, val summary: ReconSummary? = null, val duplicate: Boolean = false)
@Serializable class ReconIssueDto(val id: Long, val category: String, val orderRef: String, val billLabel: String, val expected: Long, val actual: Long,
                                  val details: String, val status: String, val note: String, val updatedAt: Long)
@Serializable class PayoutFileDetail(val file: PayoutFileDto, val issues: List<ReconIssueDto>)
@Serializable class IssueUpdateReq(val status: String, val note: String = "")

/**
 * Payout reconciliation (paid add-on "RECON"). The restaurant uploads the platform's payout file; it is kept unchanged
 * for disputes, read, matched with the bills its device uploaded and checked against its own rate card. Re-running
 * keeps what people already did with an issue (raised, resolved, notes).
 */
class Recon(private val db: Db, private val outlets: Outlets) {
    companion object {
        const val ADDON = "RECON"
        const val MAX_BYTES = 20L * 1024 * 1024
        val PLATFORMS = setOf("ZOMATO", "SWIGGY")
        val STATUSES = setOf("OPEN", "RAISED", "RESOLVED")
        private val IST: ZoneId = ZoneId.of("Asia/Kolkata")
    }

    /** Role in the outlet, after checking the add-on is active. Admins can always look (support). */
    private fun Tx.access(me: Me, outlet: UUID): String {
        val role = with(outlets) { role(me, outlet) }
        val addons = one("SELECT addons FROM outlets WHERE id = ?", outlet) { it.getString(1) }.orEmpty()
        if (!me.admin && ADDON !in addons.split(',').map { it.trim() })
            throw ApiError(io.ktor.http.HttpStatusCode.PaymentRequired, "ADDON_REQUIRED", "Payout reconciliation is an add-on. Contact your Account Manager to activate it.")
        return role
    }

    private fun cleanName(n: String) = n.substringAfterLast('/').substringAfterLast('\\').filter { it.isLetterOrDigit() || it in " ._-()" }.trim().take(120).ifBlank { "payout file" }

    suspend fun upload(me: Me, outlet: UUID, platformIn: String, name: String, bytes: ByteArray, ip: String): PayoutFileDto {
        val platform = platformIn.trim().uppercase()
        if (platform !in PLATFORMS) throw bad("Choose Zomato or Swiggy.")
        if (bytes.size > MAX_BYTES) throw bad("The file is larger than 20 MB. Upload one payout period at a time.")
        db.tx(me.scope) { access(me, outlet) }                      // refuse before the (slow) read
        val parsed = PayoutParser.parse(Sheets.read(bytes))          // a file we cannot read is refused with the reason, nothing is saved
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return db.tx(me.scope) {
            access(me, outlet)
            val id = one("""INSERT INTO payout_files(outlet_id, platform, file_name, sha256, content, uploaded_by) VALUES (?, ?, ?, ?, ?, ?)
                            ON CONFLICT (outlet_id, sha256) DO NOTHING RETURNING id""", outlet, platform, cleanName(name), sha, bytes, me.id) { it.getLong(1) }
            if (id == null) {
                val old = one("SELECT id FROM payout_files WHERE outlet_id = ? AND sha256 = ?", outlet, sha) { it.getLong(1) }!!
                return@tx file(outlet, old)!!.let { PayoutFileDto(it.id, it.platform, it.fileName, it.uploadedAt, it.from, it.to, it.lineCount, it.summary, duplicate = true) }
            }
            process(outlet, id, platform, parsed)
            audit(me.id, outlet, "PAYOUT_FILE_UPLOAD", "$platform ${cleanName(name)} lines=${parsed.lines.size}", ip)
            file(outlet, id)!!
        }
    }

    suspend fun rerun(me: Me, outlet: UUID, fileId: Long, ip: String): PayoutFileDto {
        val (platform, bytes) = db.tx(me.scope) {
            access(me, outlet)
            one("SELECT platform, content FROM payout_files WHERE id = ? AND outlet_id = ?", fileId, outlet) { it.getString(1) to it.getBytes(2) } ?: throw notFound("File not found.")
        }
        val parsed = PayoutParser.parse(Sheets.read(bytes))
        return db.tx(me.scope) {
            access(me, outlet)
            process(outlet, fileId, platform, parsed)
            audit(me.id, outlet, "PAYOUT_FILE_RERUN", "file=$fileId", ip)
            file(outlet, fileId) ?: throw notFound("File not found.")
        }
    }

    /** Matches and checks [parsed], replacing the file's lines and issues. One file is processed at a time (row lock). */
    private fun Tx.process(outlet: UUID, fileId: Long, platform: String, parsed: ParsedPayout) {
        one("SELECT id FROM payout_files WHERE id = ? AND outlet_id = ? FOR UPDATE", fileId, outlet) { it.getLong(1) } ?: throw notFound("File not found.")
        val from = parsed.from; val to = parsed.to
        val (fromMs, toMs) = if (from != null && to != null)
            from.minusDays(3).atStartOfDay(IST).toInstant().toEpochMilli() to to.plusDays(4).atStartOfDay(IST).toInstant().toEpochMilli()
        else System.currentTimeMillis() - 120L * 86_400_000 to System.currentTimeMillis() + 86_400_000
        val bills = query("""SELECT row_key, data FROM sync_rows WHERE outlet_id = ? AND tbl = 'bills' AND NOT deleted AND data->>'orderType' = ?
                             AND (data->>'createdAt')::bigint BETWEEN ? AND ? LIMIT 100000""", outlet, platform, fromMs, toMs) { r ->
            val d = obj(r.getString(2))
            PosBill(r.getString(1), d.str("billLabel"), Instant.ofEpochMilli(d.long("createdAt")).atZone(IST).toLocalDate(), d.str("status"), d.str("platformRef"),
                d.long("itemsGross"), d.long("discount"), d.long("charges"), d.long("cgst") + d.long("sgst") + d.long("igst"), d.long("total"))
        }
        val cards = query("SELECT data FROM sync_rows WHERE outlet_id = ? AND tbl = 'rate_cards' AND NOT deleted AND data->>'platform' = ?", outlet, platform) { r ->
            val d = obj(r.getString(1))
            RateRow(LocalDate.ofEpochDay(d.long("effectiveFrom")), Rates(
                commissionBps = d.long("commissionBps").toInt(), base = if (d.str("commissionBase") == "GROSS_WITH_TAX") Base.GROSS_WITH_TAX else Base.AFTER_DISCOUNT_BEFORE_TAX,
                commissionOnPackaging = d.bool("commissionOnPackaging", true), paymentFeeBps = d.long("paymentFeeBps").toInt(), fixedFeePerOrder = d.long("fixedFeePerOrder"),
                gstOnFeesBps = d.long("gstOnFeesBps", 1800).toInt(), tdsBps = d.long("tdsBps", 10).toInt(), tcsBps = d.long("tcsBps").toInt(),
                platformPaysGst = d.bool("platformPaysGst", true)), d.long("tolerancePerOrder", 100), d.long("tolerancePerPayout", 1000))
        }
        val receipts = query("SELECT data FROM sync_rows WHERE outlet_id = ? AND tbl = 'payout_receipts' AND NOT deleted AND data->>'platform' = ?", outlet, platform) { r ->
            val d = obj(r.getString(1))
            if (d.bool("voided", false)) null else Receipt(LocalDate.ofEpochDay(d.long("windowStart")), LocalDate.ofEpochDay(d.long("windowEnd")), d.long("received"), d.str("utr"))
        }.filterNotNull()
        val result = Match.run(platform, parsed, bills, cards, receipts)

        update("DELETE FROM payout_lines WHERE file_id = ?", fileId)
        parsed.lines.chunked(1000).forEach { chunk ->
            batch("""INSERT INTO payout_lines(file_id, outlet_id, order_ref, order_date, status, order_total, item_total, restaurant_disc, packaging, commission, payment_fee,
                     gst_on_fees, tds, tcs, gst_by_platform, other, net_payout, utr, raw) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                chunk.map { l -> arrayOf<Any?>(fileId, outlet, l.ref, l.date, l.status, l.orderTotal, l.itemTotal, l.restaurantDisc, l.packaging, l.commission, l.paymentFee,
                    l.gstOnFees, l.tds, l.tcs, l.gstByPlatform, l.other, l.net, l.utr, Tx.Json(json.encodeToString(kotlinx.serialization.serializer<Map<String, String>>(), l.raw))) })
        }
        // keep what people already did with an issue that is still there
        val kept = query("SELECT category, order_ref, bill_label, status, note FROM recon_issues WHERE file_id = ? AND (status <> 'OPEN' OR note <> '')", fileId) {
            listOf(it.getString(1), it.getString(2), it.getString(3)).joinToString("|") to (it.getString(4) to it.getString(5))
        }.toMap()
        update("DELETE FROM recon_issues WHERE file_id = ?", fileId)
        result.issues.chunked(1000).forEach { chunk ->
            batch("INSERT INTO recon_issues(file_id, outlet_id, category, order_ref, bill_label, expected, actual, details, status, note) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                chunk.map { i ->
                    val k = kept[listOf(i.category, i.orderRef.take(80), i.billLabel.take(40)).joinToString("|")]
                    arrayOf<Any?>(fileId, outlet, i.category, i.orderRef.take(80), i.billLabel.take(40), i.expected, i.actual, i.details.take(500), k?.first ?: "OPEN", k?.second ?: "")
                })
        }
        update("UPDATE payout_files SET period_from = ?, period_to = ?, line_count = ?, summary = ? WHERE id = ?",
            from, to, parsed.lines.size, Tx.Json(json.encodeToString(ReconSummary.serializer(), result.summary)), fileId)
    }

    private fun Tx.file(outlet: UUID, id: Long): PayoutFileDto? =
        one("SELECT id, platform, file_name, uploaded_at, period_from, period_to, line_count, summary FROM payout_files WHERE id = ? AND outlet_id = ?", id, outlet) { r ->
            PayoutFileDto(r.getLong(1), r.getString(2), r.getString(3), r.getTimestamp(4).time, r.getDate(5)?.toString(), r.getDate(6)?.toString(), r.getInt(7),
                runCatching { json.decodeFromString(ReconSummary.serializer(), r.getString(8)) }.getOrNull())
        }

    suspend fun files(me: Me, outlet: UUID): List<PayoutFileDto> = db.tx(me.scope) {
        access(me, outlet)
        query("SELECT id FROM payout_files WHERE outlet_id = ? ORDER BY COALESCE(period_to, uploaded_at::date) DESC, id DESC LIMIT 200", outlet) { it.getLong(1) }
            .mapNotNull { file(outlet, it) }
    }

    suspend fun detail(me: Me, outlet: UUID, fileId: Long): PayoutFileDetail = db.tx(me.scope) {
        access(me, outlet)
        val f = file(outlet, fileId) ?: throw notFound("File not found.")
        PayoutFileDetail(f, issues(fileId))
    }

    private fun Tx.issues(fileId: Long) =
        query("""SELECT id, category, order_ref, bill_label, expected, actual, details, status, note, updated_at FROM recon_issues WHERE file_id = ?
                 ORDER BY CASE status WHEN 'OPEN' THEN 0 WHEN 'RAISED' THEN 1 ELSE 2 END, category, order_ref LIMIT 20000""", fileId) { r ->
            ReconIssueDto(r.getLong(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5), r.getLong(6), r.getString(7), r.getString(8), r.getString(9), r.getTimestamp(10).time)
        }

    suspend fun updateIssue(me: Me, outlet: UUID, issueId: Long, req: IssueUpdateReq, ip: String) {
        val status = req.status.trim().uppercase()
        if (status !in STATUSES) throw bad("Unknown status.")
        db.tx(me.scope) {
            access(me, outlet)
            if (update("UPDATE recon_issues SET status = ?, note = ?, updated_at = now() WHERE id = ? AND outlet_id = ?", status, req.note.trim().take(500), issueId, outlet) == 0) throw notFound("Issue not found.")
            audit(me.id, outlet, "RECON_ISSUE", "issue=$issueId status=$status", ip)
        }
    }

    suspend fun delete(me: Me, outlet: UUID, fileId: Long, ip: String) = db.tx(me.scope) {
        if (access(me, outlet) != "OWNER") throw denied("Only the owner can delete a payout file.")
        if (update("DELETE FROM payout_files WHERE id = ? AND outlet_id = ?", fileId, outlet) == 0) throw notFound("File not found.")
        audit(me.id, outlet, "PAYOUT_FILE_DELETE", "file=$fileId", ip)
    }

    /** Summary and every issue as CSV for the platform's support team or the accountant. */
    suspend fun export(me: Me, outlet: UUID, fileId: Long): Raw = db.tx(me.scope) {
        access(me, outlet)
        val f = file(outlet, fileId) ?: throw notFound("File not found.")
        val s = f.summary
        val sb = StringBuilder()
        fun row(vararg cells: Any?) { sb.append(cells.joinToString(",") { csvCell(it) }).append("\r\n") }
        row("Payout reconciliation", f.platform, f.fileName)
        row("Period", f.from ?: "", f.to ?: "")
        if (s != null) {
            row("Orders in file", s.lines); row("Delivered", s.delivered); row("Cancelled", s.cancelled); row("Matched with bills", s.matched)
            row("Order value", Money.plain(s.orderTotal)); row("Commission", Money.plain(s.commission)); row("Payment fee", Money.plain(s.paymentFee))
            row("GST on fees", Money.plain(s.gstOnFees)); row("TDS", Money.plain(s.tds)); row("TCS", Money.plain(s.tcs)); row("GST paid by platform", Money.plain(s.gstByPlatform))
            row("Other deductions", Money.plain(s.other)); row("Net payout in file", Money.plain(s.net))
            row("Received (recorded on POS)", s.received?.let { Money.plain(it) } ?: "not recorded"); row("Difference", s.difference?.let { Money.plain(it) } ?: "")
        }
        row()
        row("Issue", "Order ID", "Bill", "Expected", "Actual", "Difference", "Details", "Status", "Note")
        for (i in issues(fileId)) row(i.category.lowercase().replace('_', ' '), i.orderRef, i.billLabel, Money.plain(i.expected), Money.plain(i.actual),
            Money.plain(i.actual - i.expected), i.details, i.status.lowercase(), i.note)
        Raw(sb.toString(), io.ktor.http.ContentType.Text.CSV.withParameter("charset", "utf-8"),
            "reconciliation-${f.platform.lowercase()}-${f.from ?: f.id}.csv")
    }

    // ---- small JSON helpers for uploaded rows (SQLite booleans arrive as 0 / 1)
    private fun obj(s: String) = json.parseToJsonElement(s) as JsonObject
    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.content.orEmpty()
    private fun JsonObject.long(k: String, def: Long = 0) = (this[k] as? JsonPrimitive)?.let { it.longOrNull ?: it.content.toDoubleOrNull()?.toLong() } ?: def
    private fun JsonObject.bool(k: String, def: Boolean) = (this[k] as? JsonPrimitive)?.let { p -> p.booleanOrNull ?: p.longOrNull?.let { it != 0L } } ?: def
}

/** Text cell for CSV opened in Excel: quoted, and never read as a formula. */
fun csvCell(v: Any?): String {
    if (v == null) return ""
    if (v is Number) return v.toString()
    var s = v.toString().replace("\r", " ").replace("\n", " ")
    if (s.isNotEmpty() && s[0] in "=+-@\t" && s.toBigDecimalOrNull() == null) s = "'$s"
    return if (s.any { it == ',' || it == '"' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
}
