package com.tellex.cloud

import kotlinx.coroutines.sync.withPermit

import com.tellex.cloud.pos.Settlements
import com.tellex.cloud.pos.Who
import com.tellex.cloud.pos.posAudit
import com.tellex.cloud.pos.requireRead
import com.tellex.pos.core.Money
import com.tellex.pos.core.Perm
import com.tellex.pos.core.TimeUtil
import kotlinx.serialization.Serializable
import java.time.Duration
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
 * for disputes, read, matched with the outlet's bills and checked against its own rate cards (Payouts → Rate cards).
 * Re-running keeps what people already did with an issue (raised, resolved, notes).
 */
class Recon(private val db: Db, private val settlements: Settlements) {
    companion object {
        const val ADDON = "RECON"
        const val MAX_BYTES = 20L * 1024 * 1024
        val PLATFORMS = setOf("ZOMATO", "SWIGGY")
        val STATUSES = setOf("OPEN", "RAISED", "RESOLVED")
    }

    /** The add-on must be on (Tellex support may always look); [change] = the caller may record payouts. */
    private fun Tx.access(who: Who.OnWeb, change: Boolean) {
        val addons = one("SELECT addons FROM outlets WHERE id = ?", who.outletId) { it.getString(1) }.orEmpty()
        if (who.role != Roles.SUPPORT && ADDON !in addons.split(',').map { it.trim() })
            throw ApiError(io.ktor.http.HttpStatusCode.PaymentRequired, "ADDON_REQUIRED", "Payout check is an add-on. Contact your Account Manager to switch it on.")
        if (change) { if (!who.has(Perm.RECORD_PAYOUT)) throw denied("Your role (${who.role}) cannot do this.") }
        else who.requireRead(Perm.RECORD_PAYOUT)
    }

    private fun cleanName(n: String) = n.substringAfterLast('/').substringAfterLast('\\').filter { it.isLetterOrDigit() || it in " ._-()" }.trim().take(120).ifBlank { "payout file" }

    /** Reading a big workbook takes memory: at most two at a time on this server, off the request threads. */
    private val reading = kotlinx.coroutines.sync.Semaphore(2)
    private suspend fun read(bytes: ByteArray) = reading.withPermit {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { PayoutParser.parse(Sheets.read(bytes)) }
    }

    suspend fun upload(who: Who.OnWeb, platformIn: String, name: String, bytes: ByteArray): PayoutFileDto {
        val platform = platformIn.trim().uppercase()
        val outlet = who.outletId
        if (platform !in PLATFORMS) throw bad("Choose Zomato or Swiggy.")
        if (bytes.isEmpty()) throw bad("The file is empty.")
        if (bytes.size > MAX_BYTES) throw bad("The file is larger than 20 MB. Upload one payout period at a time.")
        db.tx(who.scope) { access(who, change = true) }             // refuse before the (slow) read
        val parsed = read(bytes)          // a file we cannot read is refused with the reason, nothing is saved
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return db.tx(who.scope) {
            access(who, change = true)
            val id = one("""INSERT INTO payout_files(outlet_id, platform, file_name, sha256, content, uploaded_by) VALUES (?, ?, ?, ?, ?, ?)
                            ON CONFLICT (outlet_id, sha256) DO NOTHING RETURNING id""", outlet, platform, cleanName(name), sha, bytes, who.accountId) { it.getLong(1) }
            if (id == null) {
                val old = one("SELECT id FROM payout_files WHERE outlet_id = ? AND sha256 = ?", outlet, sha) { it.getLong(1) }!!
                return@tx file(outlet, old)!!.let { PayoutFileDto(it.id, it.platform, it.fileName, it.uploadedAt, it.from, it.to, it.lineCount, it.summary, duplicate = true) }
            }
            process(outlet, id, platform, parsed)
            posAudit(who, "PAYOUT_FILE_UPLOAD", "payout_file", id, "$platform ${cleanName(name)} lines=${parsed.lines.size}")
            file(outlet, id)!!
        }
    }

    suspend fun rerun(who: Who.OnWeb, fileId: Long): PayoutFileDto {
        val outlet = who.outletId
        val (platform, bytes) = db.tx(who.scope) {
            access(who, change = true)
            one("SELECT platform, content FROM payout_files WHERE id = ? AND outlet_id = ?", fileId, outlet) { it.getString(1) to it.getBytes(2) } ?: throw notFound("File not found.")
        }
        val parsed = read(bytes)
        return db.tx(who.scope) {
            access(who, change = true)
            process(outlet, fileId, platform, parsed)
            posAudit(who, "PAYOUT_FILE_RERUN", "payout_file", fileId)
            file(outlet, fileId) ?: throw notFound("File not found.")
        }
    }

    /** Matches and checks [parsed], replacing the file's lines and issues. One file is processed at a time (row lock). */
    private fun Tx.process(outlet: UUID, fileId: Long, platform: String, parsed: ParsedPayout) {
        one("SELECT id FROM payout_files WHERE id = ? AND outlet_id = ? FOR UPDATE", fileId, outlet) { it.getLong(1) } ?: throw notFound("File not found.")
        val zone = one("SELECT timezone FROM outlets WHERE id = ?", outlet) { TimeUtil.zoneOf(it.getString(1)) } ?: ZoneId.of("Asia/Kolkata")
        val from = parsed.from; val to = parsed.to
        val (fromAt, toAt) = if (from != null && to != null)
            from.minusDays(3).atStartOfDay(zone).toInstant() to to.plusDays(4).atStartOfDay(zone).toInstant()
        else Instant.now().minus(Duration.ofDays(120)) to Instant.now().plus(Duration.ofDays(1))
        val bills = query("""SELECT id, bill_label, created_at, status, platform_ref, items_gross, discount, charges, cgst + sgst + igst AS tax, total FROM bills
                             WHERE outlet_id = ? AND order_type = ? AND platform_ref NOT LIKE 'TEST-%' AND created_at >= ? AND created_at < ? LIMIT 100000""", outlet, platform, fromAt, toAt) { r ->
            PosBill(r.getString("id"), r.getString("bill_label"), r.getTimestamp("created_at").toInstant().atZone(zone).toLocalDate(), r.getString("status"),
                r.getString("platform_ref"), r.getLong("items_gross"), r.getLong("discount"), r.getLong("charges"), r.getLong("tax"), r.getLong("total"))
        }
        val cards = with(settlements) { cards(outlet, platform) }.map { c ->
            RateRow(LocalDate.parse(c.effectiveFrom), settlements.rates(c), c.tolerancePerOrder, c.tolerancePerPayout)
        }
        val receipts = query("SELECT window_start, window_end, received, utr FROM payout_receipts WHERE outlet_id = ? AND platform = ? AND NOT voided", outlet, platform) { r ->
            Receipt(r.getDate(1).toLocalDate(), r.getDate(2).toLocalDate(), r.getLong(3), r.getString(4))
        }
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

    suspend fun files(who: Who.OnWeb): List<PayoutFileDto> = db.tx(who.scope) {
        access(who, change = false)
        val outlet = who.outletId
        query("SELECT id FROM payout_files WHERE outlet_id = ? ORDER BY COALESCE(period_to, uploaded_at::date) DESC, id DESC LIMIT 200", outlet) { it.getLong(1) }
            .mapNotNull { file(outlet, it) }
    }

    suspend fun detail(who: Who.OnWeb, fileId: Long): PayoutFileDetail = db.tx(who.scope) {
        access(who, change = false)
        val f = file(who.outletId, fileId) ?: throw notFound("File not found.")
        PayoutFileDetail(f, issues(fileId))
    }

    private fun Tx.issues(fileId: Long) =
        query("""SELECT id, category, order_ref, bill_label, expected, actual, details, status, note, updated_at FROM recon_issues WHERE file_id = ?
                 ORDER BY CASE status WHEN 'OPEN' THEN 0 WHEN 'RAISED' THEN 1 ELSE 2 END, category, order_ref LIMIT 20000""", fileId) { r ->
            ReconIssueDto(r.getLong(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5), r.getLong(6), r.getString(7), r.getString(8), r.getString(9), r.getTimestamp(10).time)
        }

    suspend fun updateIssue(who: Who.OnWeb, issueId: Long, req: IssueUpdateReq) {
        val status = req.status.trim().uppercase()
        if (status !in STATUSES) throw bad("Unknown status.")
        db.tx(who.scope) {
            access(who, change = true)
            if (update("UPDATE recon_issues SET status = ?, note = ?, updated_at = now() WHERE id = ? AND outlet_id = ?", status, req.note.trim().take(500), issueId, who.outletId) == 0) throw notFound("Issue not found.")
            posAudit(who, "RECON_ISSUE", "recon_issue", issueId, "status=$status")
        }
    }

    suspend fun delete(who: Who.OnWeb, fileId: Long) = db.tx(who.scope) {
        access(who, change = true)
        if (who.role != "OWNER") throw denied("Only the owner can delete a payout file.")
        if (update("DELETE FROM payout_files WHERE id = ? AND outlet_id = ?", fileId, who.outletId) == 0) throw notFound("File not found.")
        posAudit(who, "PAYOUT_FILE_DELETE", "payout_file", fileId)
    }

    /** Summary and every issue as CSV for the platform's support team or the accountant. */
    suspend fun export(who: Who.OnWeb, fileId: Long): Raw = db.tx(who.scope) {
        access(who, change = false)
        val f = file(who.outletId, fileId) ?: throw notFound("File not found.")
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
            row("Received (recorded in Payouts)", s.received?.let { Money.plain(it) } ?: "not recorded"); row("Difference", s.difference?.let { Money.plain(it) } ?: "")
        }
        row()
        row("Issue", "Order ID", "Bill", "Expected", "Actual", "Difference", "Details", "Status", "Note")
        for (i in issues(fileId)) row(i.category.lowercase().replace('_', ' '), i.orderRef, i.billLabel, Money.plain(i.expected), Money.plain(i.actual),
            Money.plain(i.actual - i.expected), i.details, i.status.lowercase(), i.note)
        Raw(sb.toString(), io.ktor.http.ContentType.Text.CSV.withParameter("charset", "utf-8"),
            "reconciliation-${f.platform.lowercase()}-${f.from ?: f.id}.csv")
    }
}

/** Text cell for CSV opened in Excel: quoted, and never read as a formula. */
fun csvCell(v: Any?): String {
    if (v == null) return ""
    if (v is Number) return v.toString()
    var s = v.toString().replace("\r", " ").replace("\n", " ")
    if (s.isNotEmpty() && s[0] in "=+-@\t" && s.toBigDecimalOrNull() == null) s = "'$s"
    return if (s.any { it == ',' || it == '"' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
}
