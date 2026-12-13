@file:UseSerializers(com.tellex.cloud.UuidSerializer::class, com.tellex.cloud.InstantMillisSerializer::class)

package com.tellex.cloud.pos

import com.tellex.pos.cloudproto.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

import com.tellex.cloud.Db
import com.tellex.cloud.Scope
import com.tellex.cloud.StaffCtx
import com.tellex.cloud.Tx
import com.tellex.cloud.millis
import com.tellex.cloud.uuid
import com.tellex.pos.core.Accounts
import com.tellex.pos.core.Money
import com.tellex.pos.core.Perm
import java.util.UUID



class Day(private val db: Db, private val events: PosEvents = PosEvents.None) {

    internal fun Tx.period(where: String, vararg args: Any?): WorkPeriod? =
        one("""SELECT w.id, w.opened_at, w.opening_cash, w.closed_at, w.expected_cash, w.counted_cash, w.note, o.name AS opened_name, c.name AS closed_name
               FROM work_periods w JOIN staff o ON o.id = w.opened_by LEFT JOIN staff c ON c.id = w.closed_by WHERE $where""", *args) {
            WorkPeriod(it.uuid("id")!!, it.millis("opened_at")!!, it.getString("opened_name"), it.getLong("opening_cash"), it.millis("closed_at"),
                it.getString("closed_name"), it.getObject("expected_cash")?.let { _ -> it.getLong("expected_cash") },
                it.getObject("counted_cash")?.let { _ -> it.getLong("counted_cash") }, it.getString("note"))
        }

    suspend fun current(scope: Scope, outlet: UUID): WorkPeriod? = db.tx(scope) { period("w.outlet_id = ? AND w.closed_at IS NULL", outlet) }

    /** The most recently closed day (its Z report), for the website when no day is open. */
    suspend fun lastClosed(scope: Scope, outlet: UUID): WorkPeriod? = db.tx(scope) { period("w.outlet_id = ? AND w.closed_at IS NOT NULL ORDER BY w.closed_at DESC LIMIT 1", outlet) }

    /** Counters of the outlet still holding offline bills, e.g. "C1 Front counter: 3". */
    suspend fun pendingDevices(scope: Scope, outlet: UUID): List<String> = db.tx(scope) {
        query("SELECT label, name, pending_offline FROM devices WHERE outlet_id = ? AND revoked_at IS NULL AND pending_offline > 0 ORDER BY label", outlet) {
            "${it.getString(1)} ${it.getString(2)}: ${it.getInt(3)}"
        }
    }

    suspend fun open(c: StaffCtx, openingCash: Long) {
        c.require(Perm.MANAGE_DAY)
        if (openingCash !in 0..Money.MAX_PAISE) rule("Enter a valid amount.", "सही राशि लिखें।")
        val out = c.dev.outletId
        db.tx(c.scope) {
            requireCanSell(out)
            val id = one("""INSERT INTO work_periods(outlet_id, opened_by, opening_cash) VALUES (?, ?, ?)
                            ON CONFLICT (outlet_id) WHERE closed_at IS NULL DO NOTHING RETURNING id""", out, c.staffId, openingCash) { it.uuid("id")!! }
                ?: rule("Day is already started.", "दिन पहले से शुरू है।")
            posAudit(c, "DAY_OPEN", "work_period", id, "opening=${Money.plain(openingCash)}")
            events.changed(this, out, "day", "floor")
        }
    }

    suspend fun summary(scope: Scope, outlet: UUID, workPeriodId: UUID): DaySummary = db.tx(scope) {
        val wp = period("w.id = ? AND w.outlet_id = ?", workPeriodId, outlet) ?: rule("Day not found.", "दिन नहीं मिला।")
        summaryIn(outlet, wp)
    }

    internal fun Tx.summaryIn(outlet: UUID, wp: WorkPeriod): DaySummary {
        val id = wp.id
        val paid = one("""SELECT count(*), COALESCE(SUM(items_gross + charges), 0), COALESCE(SUM(discount), 0), COALESCE(SUM(cgst + sgst + igst), 0),
                                 COALESCE(SUM(total), 0), COALESCE(SUM(nc_value), 0) FROM bills WHERE work_period_id = ? AND status = 'PAID'""", id) {
            listOf(it.getLong(1), it.getLong(2), it.getLong(3), it.getLong(4), it.getLong(5), it.getLong(6))
        }!!
        val voids = one("SELECT count(*), COALESCE(SUM(total), 0) FROM bills WHERE work_period_id = ? AND status = 'VOID'", id) { it.getLong(1) to it.getLong(2) }!!
        val byMode = query("""SELECT p.mode, SUM(p.amount) FROM payments p JOIN bills b ON b.id = p.bill_id
                              WHERE p.work_period_id = ? AND b.status = 'PAID' GROUP BY p.mode ORDER BY 2 DESC, 1""", id) { it.getString(1) to it.getLong(2) }
        val cancelled = one("""SELECT COALESCE(SUM(i.qty), 0), COALESCE(SUM(i.qty * i.unit_price), 0) FROM order_items i JOIN orders o ON o.id = i.order_id
                               WHERE o.work_period_id = ? AND i.status = 'CANCELLED'""", id) { it.getLong(1) to it.getLong(2) }!!
        val late = one("""SELECT COUNT(*), COALESCE(SUM(b.total), 0) FROM bills b JOIN work_periods w ON w.id = b.work_period_id
                          WHERE b.work_period_id = ? AND b.offline AND b.status <> 'VOID' AND w.closed_at IS NOT NULL AND b.uploaded_at > w.closed_at""", id) {
            it.getLong(1) to it.getLong(2)
        }!!
        val cashMove = long("""SELECT COALESCE(SUM(debit) - SUM(credit), 0) FROM ledger_entries
                               WHERE outlet_id = ? AND account = ? AND at >= to_timestamp(? / 1000.0) AND at <= COALESCE(to_timestamp(? / 1000.0), now())""",
            outlet, Accounts.CASH, wp.openedAt, wp.closedAt)
        return DaySummary(
            wp = wp, billCount = paid[0].toInt(), grossSales = paid[1], discount = paid[2], tax = paid[3], netTotal = paid[4], byMode = byMode,
            voidCount = voids.first.toInt(), voidAmount = voids.second,
            unpaidCount = long("SELECT count(*) FROM bills WHERE work_period_id = ? AND status = 'UNPAID'", id).toInt(),
            cancelledItems = cancelled.first.toInt(), cancelledValue = cancelled.second, ncValue = paid[5],
            cashIn = cashMove, expectedCash = wp.openingCash + cashMove,
            runningOrders = long("SELECT count(*) FROM orders WHERE outlet_id = ? AND status IN ('OPEN', 'BILLED')", outlet).toInt(),
            offlineBills = long("SELECT count(*) FROM bills WHERE work_period_id = ? AND offline AND status <> 'VOID'", id).toInt(),
            lateBills = late.first.toInt(), lateAmount = late.second,
        )
    }

    /**
     * Closes the day with the cash counted in the drawer. Refused while orders are running or unpaid. Waits for any
     * order or bill still being saved, so nothing can land in a day after it closed.
     */
    suspend fun close(c: StaffCtx, countedCash: Long, note: String): DaySummary {
        c.require(Perm.MANAGE_DAY)
        if (countedCash !in 0..Money.MAX_PAISE) rule("Enter the cash counted in the drawer.", "गल्ले में गिना हुआ कैश लिखें।")
        val out = c.dev.outletId
        return db.tx(c.scope) {
            val id = one("SELECT id FROM work_periods WHERE outlet_id = ? AND closed_at IS NULL FOR UPDATE", out) { it.uuid("id")!! }
                ?: rule("No day is open.", "कोई दिन खुला नहीं है।")
            val s = summaryIn(out, period("w.id = ?", id)!!)
            if (s.runningOrders > 0) rule("${s.runningOrders} orders are still running or unpaid. Settle or cancel them first.",
                "${s.runningOrders} ऑर्डर अभी चल रहे हैं या भुगतान बाकी है। पहले उन्हें पूरा या रद्द करें।")
            update("UPDATE work_periods SET closed_at = now(), closed_by = ?, expected_cash = ?, counted_cash = ?, note = ? WHERE id = ?",
                c.staffId, s.expectedCash, countedCash, note.trim().take(200), id)
            posAudit(c, "DAY_CLOSE", "work_period", id,
                "expected=${Money.plain(s.expectedCash)} counted=${Money.plain(countedCash)} diff=${Money.plain(countedCash - s.expectedCash)}")
            events.dayClosed(this, out, id)
            events.changed(this, out, "day", "floor")
            summaryIn(out, period("w.id = ?", id)!!)
        }
    }

    /** Prints the running (X) report without closing the day. */
    suspend fun printX(c: StaffCtx) {
        db.tx(c.scope) {
            val id = openDay(c.dev.outletId)
            events.xReport(this, c.dev.outletId, id)
            posAudit(c, "X_REPORT", "work_period", id)
        }
    }
}
