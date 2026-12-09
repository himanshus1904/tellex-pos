package com.tellex.cloud.pos

import com.tellex.pos.cloudproto.*
import com.tellex.cloud.Db
import com.tellex.cloud.Dev
import com.tellex.cloud.Tx
import com.tellex.cloud.denied
import com.tellex.cloud.json
import com.tellex.cloud.uuid
import com.tellex.pos.core.Block
import com.tellex.pos.core.Perm
import com.tellex.pos.core.ReceiptDoc
import com.tellex.cloud.pos.Docs.bill
import com.tellex.cloud.pos.Docs.dayReport
import com.tellex.cloud.pos.Docs.kot
import com.tellex.cloud.pos.Docs.receipt
import com.tellex.cloud.pos.Docs.voucher
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.util.Base64
import java.util.UUID

/** Where a job goes: the printer and the device that prints for it. */
internal data class PrintTarget(val printerId: UUID, val name: String, val stationId: UUID?)



/**
 * Print jobs: written inside business transactions ([enqueue]), claimed by print stations with a lease, reported
 * printed or failed. A job left unclaimed for [LATE_SECONDS] shows as "printer offline" to whoever sent it.
 */
class PrintJobs(private val db: Db) {
    companion object {
        const val LEASE_SECONDS = 45
        const val LATE_SECONDS = 20
        val STATION_KINDS = setOf("COUNTER", "MAIN", "PRINTER")
    }

    internal fun Tx.billPrinter(outlet: UUID): PrintTarget? =
        one("SELECT id, name, station_device_id FROM printers WHERE outlet_id = ? AND active AND is_bill_printer", outlet) {
            PrintTarget(it.uuid("id")!!, it.getString("name"), it.uuid("station_device_id"))
        }

    /** The kitchen's printer at this outlet; no section or no printer set falls back to the bill printer. Null = not printed (screen only). */
    internal fun Tx.kitchenPrinter(outlet: UUID, kitchenId: UUID?): Pair<PrintTarget?, Boolean> {
        if (kitchenId == null) return billPrinter(outlet) to true
        val row = one("""SELECT ok.print_kot, p.id, p.name, p.station_device_id FROM outlet_kitchens ok
                         LEFT JOIN printers p ON p.id = ok.printer_id AND p.active WHERE ok.outlet_id = ? AND ok.kitchen_id = ?""", outlet, kitchenId) {
            Triple(it.getBoolean("print_kot"), it.uuid("id"), it.getString("name")) to it.uuid("station_device_id")
        }
        if (row != null && !row.first.first) return null to false
        val p = row?.first?.second?.let { PrintTarget(it, row.first.third, row.second) }
        return (p ?: billPrinter(outlet)) to true
    }

    /** Saves a job in the caller's transaction. Without a printer or a print station it is kept as NO_PRINTER. */
    internal fun Tx.enqueue(outlet: UUID, kind: String, refId: UUID?, title: String, doc: ReceiptDoc, target: PrintTarget?,
                            copies: Int = 1, openDrawer: Boolean = false, by: UUID? = null): UUID {
        val (status, error) = when {
            target == null -> "NO_PRINTER" to "No printer is set up for this. Set it up in the website: Printers."
            target.stationId == null -> "NO_PRINTER" to "No device prints for ${target.name}. Choose its print station in the website: Printers."
            else -> "WAITING" to ""
        }
        val id = one("""INSERT INTO print_jobs(outlet_id, kind, ref_id, title, printer_id, station_device_id, copies, open_drawer, doc, status, error, created_by)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
            outlet, kind, refId, title.take(80), target?.printerId, target?.stationId, copies.coerceIn(1, 5), openDrawer,
            Tx.Json(json.encodeToString(ReceiptDoc.serializer(), doc)), status, error.take(200), by) { it.uuid("id")!! }!!
        notify(outlet, "print")
        return id
    }

    // ---------------------------------------------------------------- print station

    /** Jobs for printers this device prints for: new ones, and ones whose lease ran out (marked [StationJob.again]). */
    suspend fun claim(dev: Dev, max: Int = 10): List<StationJob> {
        if (dev.kind !in STATION_KINDS) throw denied("This device does not print.")
        return db.tx(dev.scope) {
            update("UPDATE devices SET station_seen_at = now() WHERE id = ?", dev.id)
            val rows = query("""UPDATE print_jobs j SET status = 'PRINTING', attempts = attempts + 1, lease_until = now() + make_interval(secs => ?)
                                WHERE j.id IN (SELECT id FROM print_jobs WHERE outlet_id = ? AND station_device_id = ?
                                               AND (status = 'WAITING' OR (status = 'PRINTING' AND lease_until < now()))
                                               ORDER BY created_at LIMIT ? FOR UPDATE SKIP LOCKED)
                                RETURNING j.id, j.kind, j.title, j.printer_id, j.copies, j.open_drawer, j.attempts, j.doc::text AS doc""",
                LEASE_SECONDS, dev.outletId, dev.id, max.coerceIn(1, 20)) {
                listOf(it.uuid("id")!!, it.getString("kind"), it.getString("title"), it.uuid("printer_id"), it.getInt("copies"), it.getBoolean("open_drawer"),
                    it.getInt("attempts"), it.getString("doc"))
            }
            if (rows.isNotEmpty()) notify(dev.outletId, "print")
            rows.mapNotNull { r ->
                val printerId = r[3] as UUID? ?: return@mapNotNull null
                val p = one("SELECT name, connection, address, port, paper_mm FROM printers WHERE id = ?", printerId) {
                    listOf(it.getString(1), it.getString(2), it.getString(3), it.getInt(4), it.getInt(5))
                } ?: return@mapNotNull null
                var doc = json.decodeFromString(ReceiptDoc.serializer(), r[7] as String)
                val again = (r[6] as Int) > 1
                if (again) doc = ReceiptDoc(listOf(Block.Text("REPRINT - check if already printed", 0, true, 1, inverted = true)) + doc.blocks)
                StationJob(r[0].toString(), r[1] as String, r[2] as String, printerId.toString(), p[0] as String, p[1] as String, p[2] as String, p[3] as Int,
                    p[4] as Int, r[4] as Int, r[5] as Boolean, again, Base64.getEncoder().encodeToString(Render.escPos(doc, p[4] as Int)), doc)
            }
        }
    }

    /** The station's report. Repeated or late reports (after the job was re-claimed) are ignored. */
    suspend fun done(dev: Dev, jobId: UUID, ok: Boolean, error: String) = db.tx(dev.scope) {
        val n = update("""UPDATE print_jobs SET status = ?, error = ?, printed_at = CASE WHEN ? THEN now() END, lease_until = NULL
                          WHERE id = ? AND outlet_id = ? AND station_device_id = ? AND status = 'PRINTING'""",
            if (ok) "PRINTED" else "FAILED", if (ok) "" else error.trim().take(200).ifEmpty { "Printer did not respond." }, ok, jobId, dev.outletId, dev.id)
        if (n > 0) notify(dev.outletId, "print")
        Unit
    }

    /**
     * The print helper's list of printers installed on its computer, shown in the website when a Windows printer is set
     * up. Names are kept as Windows gives them (they are only ever passed back to Windows, never shown unescaped).
     */
    suspend fun reportPrinters(dev: Dev, names: List<String>) {
        if (dev.kind != "PRINTER") throw denied("Only the print helper reports its printers.")
        val clean = names.asSequence().map { it.trim() }.filter { it.isNotEmpty() && it.length <= 120 && it.none(Char::isISOControl) }.distinct().take(50).toList()
        db.tx(dev.scope) {
            update("UPDATE devices SET local_printers = ?, station_seen_at = now() WHERE id = ?",
                Tx.Json(json.encodeToString<List<String>>(clean)), dev.id)
        }
    }

    // ---------------------------------------------------------------- the people who sent it

    /**
     * Send a failed / not-printed job again (after fixing paper, power or the printer setting). The printer is looked
     * up again, so a printer or print station set up since then is used.
     */
    suspend fun retry(who: Who, jobId: UUID) = db.tx(who.scope) {
        val (kind, ref, status) = one("SELECT kind, ref_id, status FROM print_jobs WHERE id = ? AND outlet_id = ? FOR UPDATE", jobId, who.outletId) {
            Triple(it.getString(1), it.getObject(2) as UUID?, it.getString(3))
        } ?: rule("Print job not found.", "प्रिंट जॉब नहीं मिला।")
        if (status !in setOf("FAILED", "NO_PRINTER", "WAITING")) rule("This job is already printing or printed.", "यह जॉब छप रहा है या छप चुका है।")
        val kitchenJob = kind == "KOT" || kind == "CANCEL"
        if (!kitchenJob && !who.has(Perm.BILL_AND_PAY) && !who.has(Perm.MANAGE_MASTERS)) throw denied("Your role cannot print this.")
        val target = when {
            kitchenJob && ref != null -> kitchenPrinter(who.outletId, one("SELECT kitchen_id FROM kots WHERE id = ?", ref) { it.uuid("kitchen_id") }).first
            kind == "TEST" -> one("""SELECT p.id, p.name, p.station_device_id FROM print_jobs j JOIN printers p ON p.id = j.printer_id AND p.active WHERE j.id = ?""", jobId) {
                PrintTarget(it.uuid("id")!!, it.getString("name"), it.uuid("station_device_id"))
            }
            else -> billPrinter(who.outletId)
        }
        if (target?.stationId == null) rule("Set up the printer and its print station first (website: Printers).", "पहले प्रिंटर और उसका प्रिंट डिवाइस सेट करें (वेबसाइट: प्रिंटर)।")
        update("UPDATE print_jobs SET status = 'WAITING', printer_id = ?, station_device_id = ?, error = '', lease_until = NULL, created_at = now() WHERE id = ?",
            target.printerId, target.stationId, jobId)
        notify(who.outletId, "print")
        Unit
    }

    /** Jobs of these documents (KOTs, bills ...), newest first. */
    suspend fun status(who: Who, refIds: List<UUID>): List<JobStatus> = db.tx(who.scope) { statusIn(who.outletId, refIds) }

    internal fun Tx.statusIn(outlet: UUID, refIds: List<UUID>?, limit: Int = 100): List<JobStatus> =
        query("""SELECT j.id, j.kind, j.title, j.ref_id, COALESCE(p.name, '') AS printer, j.status, j.error, j.created_at,
                        (j.status = 'WAITING' AND j.created_at < now() - make_interval(secs => ?)) AS late
                 FROM print_jobs j LEFT JOIN printers p ON p.id = j.printer_id
                 WHERE j.outlet_id = ? AND (?::uuid[] IS NULL OR j.ref_id = ANY(?::uuid[])) ORDER BY j.created_at DESC LIMIT ?""",
            LATE_SECONDS, outlet, refIds?.let { uuids(it) }, refIds?.let { uuids(it) }, limit) {
            JobStatus(it.uuid("id")!!.toString(), it.getString("kind"), it.getString("title"), it.uuid("ref_id")?.toString(), it.getString("printer"),
                it.getString("status"), it.getString("error"), it.getBoolean("late"), it.getTimestamp("created_at").time)
        }

    /** Recent jobs that need attention (failed, no printer, or waiting too long), for the counter's banner. */
    suspend fun problems(who: Who): List<JobStatus> = db.tx(who.scope) {
        statusIn(who.outletId, null, 200).filter { it.status == "FAILED" || it.status == "NO_PRINTER" || it.late }
            .filter { System.currentTimeMillis() - it.createdAt < 6 * 3_600_000L }
    }

    suspend fun testPrint(who: Who, printerId: UUID): UUID = db.tx(who.scope) {
        if (!who.has(Perm.MANAGE_MASTERS)) throw denied("${Perm.MANAGE_MASTERS.label.en}: your role cannot do this.")
        val t = one("SELECT id, name, station_device_id, paper_mm FROM printers WHERE id = ? AND outlet_id = ? AND active", printerId, who.outletId) {
            PrintTarget(it.uuid("id")!!, it.getString("name"), it.uuid("station_device_id")) to it.getInt("paper_mm")
        } ?: rule("Printer not found.", "प्रिंटर नहीं मिला।")
        enqueue(who.outletId, "TEST", null, "Test - ${t.first.name}", Docs.testPage(t.first.name, t.second), t.first, by = who.staffId)
    }

    /** Stops a waiting job (e.g. a KOT for a printer that is broken today; the kitchen screen still shows it). */
    suspend fun cancel(who: Who, jobId: UUID) = db.tx(who.scope) {
        if (update("UPDATE print_jobs SET status = 'CANCELLED', lease_until = NULL WHERE id = ? AND outlet_id = ? AND status IN ('WAITING', 'FAILED', 'NO_PRINTER')", jobId, who.outletId) == 0)
            rule("This job is already printing or printed.", "यह जॉब छप रहा है या छप चुका है।")
        notify(who.outletId, "print")
        Unit
    }
}

/** Tell every server's live connections that [topics] changed at [outlet]. Delivered only if the transaction commits. */
internal fun Tx.notify(outlet: UUID, vararg topics: String) {
    one("SELECT pg_notify('tellex_live', ?)", "$outlet|${topics.joinToString(",")}") { }
}

/**
 * What the POS services' follow-ups do in the cloud: print jobs for the outlet's printers, and live pings to every
 * screen of the outlet. Everything is written inside the business transaction.
 */
class CloudEvents(private val jobs: PrintJobs, private val day: () -> Day) : PosEvents {

    private data class PrintCfg(val autoKot: Boolean, val autoBill: Boolean, val kotCopies: Int, val billCopies: Int)

    private fun Tx.cfg(outlet: UUID) = one("SELECT auto_print_kot, auto_print_bill, kot_copies, bill_copies FROM outlet_settings WHERE outlet_id = ?", outlet) {
        PrintCfg(it.getBoolean(1), it.getBoolean(2), it.getInt(3), it.getInt(4))
    } ?: PrintCfg(true, true, 1, 1)

    private fun Tx.kotJob(outlet: UUID, kotId: UUID, banner: String?, only: Collection<UUID>? = null, cancel: Boolean = false, copies: Int = 1) {
        val (kitchen, no) = one("SELECT kitchen_id, kot_no FROM kots WHERE id = ?", kotId) { it.uuid("kitchen_id") to it.getLong("kot_no") } ?: return
        val doc = with(Docs) { kot(outlet, kotId, banner, only, cancel) } ?: return
        val (target, print) = with(jobs) { kitchenPrinter(outlet, kitchen) }
        if (!print) return
        with(jobs) { enqueue(outlet, if (cancel) "CANCEL" else "KOT", kotId, if (cancel) "Cancel KOT #$no" else "KOT #$no", doc, target, copies) }
    }

    override fun kotsSent(tx: Tx, outlet: UUID, kotIds: List<UUID>) = with(tx) {
        val c = cfg(outlet)
        if (c.autoKot) kotIds.forEach { kotJob(outlet, it, null, copies = c.kotCopies) }
        notify(outlet, "floor", "kitchen")
    }

    override fun kotReprint(tx: Tx, outlet: UUID, kotId: UUID) = with(tx) { kotJob(outlet, kotId, "REPRINT") }

    override fun itemsCancelled(tx: Tx, outlet: UUID, kotId: UUID, itemIds: List<UUID>, reason: String) = with(tx) {
        kotJob(outlet, kotId, "CANCELLED: ${reason.take(60)}", itemIds, cancel = true)
        notify(outlet, "floor", "kitchen")
    }

    private fun Tx.billJob(outlet: UUID, billId: UUID, duplicate: Boolean, copies: Int) {
        val label = one("SELECT bill_label FROM bills WHERE id = ?", billId) { it.getString(1) } ?: return
        val doc = with(Docs) { bill(outlet, billId, duplicate) } ?: return
        with(jobs) { enqueue(outlet, "BILL", billId, (if (duplicate) "Duplicate bill " else "Bill ") + label, doc, billPrinter(outlet), copies) }
    }

    override fun billCreated(tx: Tx, outlet: UUID, billId: UUID, print: Boolean) = with(tx) {
        val c = cfg(outlet)
        if (print && c.autoBill) billJob(outlet, billId, false, c.billCopies)
        notify(outlet, "floor", "bills")
    }

    override fun billReprint(tx: Tx, outlet: UUID, billId: UUID, duplicate: Boolean) = with(tx) { billJob(outlet, billId, duplicate, 1) }
    override fun billPaid(tx: Tx, outlet: UUID, billId: UUID) = tx.notify(outlet, "floor", "bills", "day")
    override fun billVoided(tx: Tx, outlet: UUID, billId: UUID) = tx.notify(outlet, "floor", "bills", "day")
    override fun orderReady(tx: Tx, outlet: UUID, orderId: UUID) = tx.notify(outlet, "floor", "kitchen")
    override fun riderAssigned(tx: Tx, outlet: UUID, orderId: UUID, riderId: UUID) = tx.notify(outlet, "floor")

    private fun Tx.reportJob(outlet: UUID, workPeriodId: UUID) {
        val d = day()
        val wp = with(d) { period("w.id = ? AND w.outlet_id = ?", workPeriodId, outlet) } ?: return
        val doc = with(Docs) { dayReport(outlet, with(d) { summaryIn(outlet, wp) }) }
        with(jobs) { enqueue(outlet, "REPORT", workPeriodId, if (wp.closedAt != null) "Day end report (Z)" else "Running report (X)", doc, billPrinter(outlet)) }
    }

    override fun dayClosed(tx: Tx, outlet: UUID, workPeriodId: UUID) = with(tx) { reportJob(outlet, workPeriodId); notify(outlet, "day", "floor") }
    override fun xReport(tx: Tx, outlet: UUID, workPeriodId: UUID) = with(tx) { reportJob(outlet, workPeriodId) }

    override fun receiptCreated(tx: Tx, outlet: UUID, receiptId: UUID) = with(tx) {
        val no = one("SELECT receipt_no FROM customer_receipts WHERE id = ?", receiptId) { it.getLong(1) } ?: return@with
        val doc = with(Docs) { receipt(outlet, receiptId) } ?: return@with
        with(jobs) { enqueue(outlet, "RECEIPT", receiptId, "Receipt #$no", doc, billPrinter(outlet)) }
        Unit
    }

    override fun voucherPrint(tx: Tx, outlet: UUID, voucherId: UUID) = with(tx) {
        val no = one("SELECT voucher_no FROM expense_vouchers WHERE id = ?", voucherId) { it.getLong(1) } ?: return@with
        val doc = with(Docs) { voucher(outlet, voucherId) } ?: return@with
        with(jobs) { enqueue(outlet, "VOUCHER", voucherId, "Voucher #$no", doc, billPrinter(outlet)) }
        Unit
    }

    override fun changed(tx: Tx, outlet: UUID, vararg topics: String) = tx.notify(outlet, *topics)
}
