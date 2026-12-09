package com.tellex.pos.data.repo

import androidx.room.withTransaction
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.PosError
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.WorkPeriod
import com.tellex.pos.domain.Accounts
import com.tellex.pos.domain.AuditLogger
import com.tellex.pos.core.Perm
import com.tellex.pos.print.DocBuilder
import com.tellex.pos.print.PrintManager
import com.tellex.pos.print.ReceiptDoc
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

data class DaySummary(
    val wp: WorkPeriod,
    val billCount: Int,
    val grossSales: Long,
    val discount: Long,
    val tax: Long,
    val netTotal: Long,
    val byMode: List<Pair<String, Long>>,
    val voidCount: Int,
    val voidAmount: Long,
    val unpaidCount: Int,
    val cancelledItems: Int,
    val cancelledValue: Long,
    val ncValue: Long,
    val cashIn: Long,
    val expectedCash: Long,
    val runningOrders: Int,
)

@Singleton
class DayRepository @Inject constructor(
    private val db: AppDatabase,
    private val auth: AuthRepository,
    private val audit: AuditLogger,
    private val printer: PrintManager,
    private val license: com.tellex.pos.domain.LicenseGuard,
    private val messaging: MessagingRepository,
) {
    val current: Flow<WorkPeriod?> = db.workPeriods().currentFlow()
    val recent = db.workPeriods().recent()

    suspend fun openDay(openingCash: Long) {
        val (actor, _) = auth.authorize(Perm.MANAGE_DAY, null)
        license.requireCanStartDay()
        if (openingCash < 0 || openingCash > Money.MAX_PAISE) throw PosError(L("Enter a valid amount.", "सही राशि लिखें।"))
        db.withTransaction {
            if (db.workPeriods().current() != null) throw PosError(L("Day is already started.", "दिन पहले से शुरू है।"))
            val id = db.workPeriods().insert(WorkPeriod(openedAt = System.currentTimeMillis(), openedBy = actor.id, openingCash = openingCash))
            audit.log(actor, "DAY_OPEN", "work_period", id, "opening=${Money.plain(openingCash)}")
        }
    }

    private fun q(sql: String, vararg args: Any): Long = db.query(sql, args).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L }

    suspend fun summary(wp: WorkPeriod): DaySummary = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { summaryNow(wp) }

    /** Runs on the calling thread. Inside a transaction, call this (never switch dispatchers there). */
    private fun summaryNow(wp: WorkPeriod): DaySummary {
        val id = wp.id
        val to = wp.closedAt ?: System.currentTimeMillis()
        val byMode = ArrayList<Pair<String, Long>>()
        db.query("SELECT mode, SUM(amount) FROM payments p JOIN bills b ON b.id = p.billId WHERE p.workPeriodId = ? AND b.status = 'PAID' GROUP BY mode ORDER BY 2 DESC", arrayOf<Any>(id)).use { c ->
            while (c.moveToNext()) byMode += c.getString(0) to c.getLong(1)
        }
        val cashMove = q("SELECT COALESCE(SUM(debit) - SUM(credit), 0) FROM ledger_entries WHERE account = ? AND date BETWEEN ? AND ?", Accounts.CASH, wp.openedAt, to)
        return DaySummary(
            wp = wp,
            billCount = q("SELECT COUNT(*) FROM bills WHERE workPeriodId = ? AND status = 'PAID'", id).toInt(),
            grossSales = q("SELECT SUM(itemsGross + charges) FROM bills WHERE workPeriodId = ? AND status = 'PAID'", id),
            discount = q("SELECT SUM(discount) FROM bills WHERE workPeriodId = ? AND status = 'PAID'", id),
            tax = q("SELECT SUM(cgst + sgst + igst) FROM bills WHERE workPeriodId = ? AND status = 'PAID'", id),
            netTotal = q("SELECT SUM(total) FROM bills WHERE workPeriodId = ? AND status = 'PAID'", id),
            byMode = byMode,
            voidCount = q("SELECT COUNT(*) FROM bills WHERE workPeriodId = ? AND status = 'VOID'", id).toInt(),
            voidAmount = q("SELECT SUM(total) FROM bills WHERE workPeriodId = ? AND status = 'VOID'", id),
            unpaidCount = q("SELECT COUNT(*) FROM bills WHERE workPeriodId = ? AND status = 'UNPAID'", id).toInt(),
            cancelledItems = q("SELECT COALESCE(SUM(i.qty),0) FROM order_items i JOIN orders o ON o.id = i.orderId WHERE o.workPeriodId = ? AND i.status = 'CANCELLED'", id).toInt(),
            cancelledValue = q("SELECT SUM(i.qty * i.unitPrice) FROM order_items i JOIN orders o ON o.id = i.orderId WHERE o.workPeriodId = ? AND i.status = 'CANCELLED'", id),
            ncValue = q("SELECT SUM(ncValue) FROM bills WHERE workPeriodId = ? AND status = 'PAID'", id),
            cashIn = cashMove,
            expectedCash = wp.openingCash + cashMove,
            runningOrders = q("SELECT COUNT(*) FROM orders WHERE status IN ('OPEN','BILLED')").toInt(),
        )
    }

    suspend fun closeDay(countedCash: Long, note: String): DaySummary {
        val (actor, _) = auth.authorize(Perm.MANAGE_DAY, null)
        if (countedCash < 0) throw PosError(L("Enter the cash counted in the drawer.", "गल्ले में गिना हुआ कैश लिखें।"))
        val result = db.withTransaction {
            val wp = db.workPeriods().current() ?: throw PosError(L("No day is open.", "कोई दिन खुला नहीं है।"))
            val s = summaryNow(wp)
            if (s.runningOrders > 0) throw PosError(L("${s.runningOrders} orders are still running or unpaid. Settle or cancel them first.", "${s.runningOrders} ऑर्डर अभी चल रहे हैं या भुगतान बाकी है। पहले उन्हें पूरा या रद्द करें।"))
            val closed = wp.copy(closedAt = System.currentTimeMillis(), closedBy = actor.id, expectedCash = s.expectedCash, countedCash = countedCash, note = note.take(200))
            db.workPeriods().update(closed)
            audit.log(actor, "DAY_CLOSE", "work_period", wp.id, "expected=${Money.plain(s.expectedCash)} counted=${Money.plain(countedCash)} diff=${Money.plain(countedCash - s.expectedCash)}")
            messaging.enqueue(
                com.tellex.pos.integrations.MsgEvent.DAY_CLOSED, "",
                mapOf("restaurant" to messaging.restaurantName(), "date" to com.tellex.pos.core.TimeUtil.date(wp.openedAt), "sales" to Money.plain(s.netTotal),
                    "bills" to s.billCount.toString(), "cash" to Money.plain(countedCash)),
                "DAY_CLOSED:${wp.id}:${wp.openedAt}", "DAY", wp.id,
            )
            s.copy(wp = closed)
        }
        printer.enqueueDoc("Day End Report", zReport(result))
        return result
    }

    /** Prints the running (X) report for a day without closing it. */
    suspend fun printX(wp: WorkPeriod) { printer.enqueueDoc("X Report", zReport(summary(wp))) }

    suspend fun zReport(s: DaySummary): ReceiptDoc {
        val p = db.settings().profile()
        val d = DocBuilder()
        d.center(p?.name ?: "Tellex POS", 1, true)
        d.center("DAY END REPORT (Z)", 1, true)
        d.hr()
        d.lr("Opened", TimeUtil.dateTime(s.wp.openedAt))
        s.wp.closedAt?.let { d.lr("Closed", TimeUtil.dateTime(it)) }
        d.hr()
        d.lr("Bills", "${s.billCount}")
        d.lr("Gross Sales", Money.plain(s.grossSales))
        d.lr("Discount", "-" + Money.plain(s.discount))
        d.lr("Tax", Money.plain(s.tax))
        d.lr("NET TOTAL", Money.plain(s.netTotal), 1, true)
        d.hr()
        d.text("Payment modes", 0, true)
        s.byMode.forEach { (m, a) -> d.lr(m, Money.plain(a)) }
        d.hr()
        d.lr("Cancelled bills", "${s.voidCount} / ${Money.plain(s.voidAmount)}")
        d.lr("Cancelled items", "${s.cancelledItems} / ${Money.plain(s.cancelledValue)}")
        d.lr("Free (NC) items value", Money.plain(s.ncValue))
        d.hr()
        d.lr("Opening Cash", Money.plain(s.wp.openingCash))
        d.lr("Cash movement", Money.plain(s.cashIn))
        d.lr("Expected Cash", Money.plain(s.expectedCash), 0, true)
        s.wp.countedCash?.let {
            d.lr("Counted Cash", Money.plain(it), 0, true)
            d.lr("Difference", Money.plain(it - s.expectedCash), 0, true)
        }
        d.feed()
        d.center("Printed ${TimeUtil.dateTime(System.currentTimeMillis())}")
        return d.build()
    }
}
