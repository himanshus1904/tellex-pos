package com.tellex.pos.data.repo

import com.tellex.pos.cloudproto.DashCancel
import com.tellex.pos.cloudproto.DashItem
import com.tellex.pos.cloudproto.DashMath
import com.tellex.pos.cloudproto.DashPeriod
import com.tellex.pos.cloudproto.DashboardV2
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.WorkPeriod
import com.tellex.pos.domain.model.TaxRowDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sales dashboard for one work period (a business day), used by the tablet app and the LAN/PC dashboard.
 * Read-only. Totals come from [DayRepository.summary] so the dashboard always agrees with the X/Z report.
 */
@Singleton
class DashboardRepository @Inject constructor(
    private val db: AppDatabase,
    private val day: DayRepository,
) {
    /** Replaceable in tests. */
    internal var clock: () -> Long = System::currentTimeMillis

    private val json = Json { ignoreUnknownKeys = true }
    private val zone: ZoneId get() = ZoneId.systemDefault()

    private fun long(sql: String, vararg a: Any): Long = db.query(sql, a).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L }
    private fun str(sql: String, vararg a: Any): String = db.query(sql, a).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else "" }

    /** Work periods to choose from, newest first (at most 30). */
    suspend fun periods(): List<DashPeriod> = withContext(Dispatchers.IO) { db.workPeriods().recent().first().take(30).map { period(it) } }

    private fun period(wp: WorkPeriod): DashPeriod {
        val d = Instant.ofEpochMilli(wp.openedAt).atZone(zone).toLocalDate()
        val today = TimeUtil.today()
        val label = when {
            wp.closedAt == null -> "Today (open)"
            d == today -> "Today"
            d == today.minusDays(1) -> "Yesterday"
            else -> "${d.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)}, ${d.dayOfMonth} ${d.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)}"
        }
        return DashPeriod("wp:${wp.id}", label, wp.openedAt, wp.closedAt)
    }

    /**
     * Dashboard for [periodId] ("wp:<id>"), or the open day, or (no day open) the latest closed day.
     * Unknown or malformed ids fall back to the default rather than failing.
     */
    suspend fun build(periodId: String? = null): DashboardV2 = withContext(Dispatchers.IO) {
        val now = clock()
        val recent = db.workPeriods().recent().first()
        val chosen = periodId?.removePrefix("wp:")?.toLongOrNull()?.let { id -> db.workPeriods().get(id) }
        val wp = chosen ?: db.workPeriods().current() ?: recent.firstOrNull()
        val outlet = str("SELECT name FROM restaurant_profile LIMIT 1")
        val periods = recent.take(30).map { period(it) }
        val settings = db.settings().pos()
        if (wp == null) {
            return@withContext DashboardV2(outlet = outlet, updatedAt = now, periods = periods, avgTarget = settings?.avgBillTarget ?: 0, discountCapBps = settings?.discountCapBps ?: 500)
        }
        val id = wp.id
        val s = day.summary(wp)
        val to = wp.closedAt ?: now

        // payments by mode (amount, bills)
        val modes = LinkedHashMap<String, Pair<Long, Long>>()
        db.query("SELECT p.mode, SUM(p.amount), COUNT(DISTINCT p.billId) FROM payments p JOIN bills b ON b.id = p.billId WHERE p.workPeriodId = ? AND b.status = 'PAID' GROUP BY p.mode", arrayOf<Any>(id)).use { c ->
            while (c.moveToNext()) modes[c.getString(0)] = c.getLong(1) to c.getLong(2)
        }
        val cashSales = modes["CASH"]?.first ?: 0L
        val cashOut = long("SELECT SUM(amount) FROM expense_vouchers WHERE workPeriodId = ? AND mode = 'CASH' AND deleted = 0", id)

        // channels
        val types = LinkedHashMap<String, Pair<Long, Long>>()
        db.query("SELECT orderType, SUM(total), COUNT(*) FROM bills WHERE workPeriodId = ? AND status = 'PAID' GROUP BY orderType", arrayOf<Any>(id)).use { c ->
            while (c.moveToNext()) types[c.getString(0)] = c.getLong(1) to c.getLong(2)
        }

        // hours (local time of the bill)
        val hours = HashMap<Int, Pair<Long, Long>>()
        db.query("SELECT CAST(strftime('%H', createdAt/1000, 'unixepoch', 'localtime') AS INTEGER), SUM(total), COUNT(*) FROM bills WHERE workPeriodId = ? AND status = 'PAID' GROUP BY 1", arrayOf<Any>(id)).use { c ->
            while (c.moveToNext()) hours[c.getInt(0)] = c.getLong(1) to c.getLong(2)
        }

        // top items by quantity (value before discount & tax, NC excluded from value)
        val top = ArrayList<DashItem>()
        db.query(
            """SELECT i.name, SUM(i.qty), SUM(CASE WHEN i.isNc = 0 THEN i.qty * i.unitPrice ELSE 0 END) FROM order_items i
               JOIN bill_orders bo ON bo.orderId = i.orderId JOIN bills b ON b.id = bo.billId
               WHERE b.workPeriodId = ? AND b.status = 'PAID' AND i.status = 'ACTIVE' GROUP BY i.menuItemId, i.name ORDER BY 2 DESC, 3 DESC LIMIT 10""", arrayOf<Any>(id),
        ).use { c -> while (c.moveToNext()) top += DashItem(c.getString(0) ?: "", c.getLong(1), c.getLong(2)) }

        // cancelled items, newest first
        val cancels = ArrayList<DashCancel>()
        db.query(
            """SELECT COALESCE(i.cancelledAt, i.createdAt), i.name, i.qty, i.qty * i.unitPrice, i.cancelReason,
                      COALESCE((SELECT name FROM users WHERE id = i.cancelledBy), ''), COALESCE((SELECT name FROM dining_tables WHERE id = o.tableId), o.type)
               FROM order_items i JOIN orders o ON o.id = i.orderId WHERE o.workPeriodId = ? AND i.status = 'CANCELLED' ORDER BY 1 DESC LIMIT 50""", arrayOf<Any>(id),
        ).use { c -> while (c.moveToNext()) cancels += DashCancel(c.getLong(0), c.getString(1) ?: "", c.getLong(2), c.getLong(3), c.getString(4) ?: "", c.getString(5) ?: "", tableLabel(c.getString(6) ?: "")) }

        // GST slabs actually charged
        val rates = HashSet<Int>()
        db.query("SELECT taxRowsJson FROM bills WHERE workPeriodId = ? AND status = 'PAID'", arrayOf<Any>(id)).use { c ->
            while (c.moveToNext()) runCatching { json.decodeFromString<List<TaxRowDto>>(c.getString(0) ?: "[]") }.getOrNull()
                ?.forEach { if (it.taxBps > 0 && (it.cgst + it.sgst + it.igst) > 0) rates += it.taxBps }
        }

        // live floor (only meaningful for the open day)
        val open = wp.closedAt == null
        val running = if (open) db.orders().runningTotals().first() else emptyList()
        val tables = db.masters().tablesNow().filter { it.active }
        val busyTables = if (open) long("SELECT COUNT(DISTINCT tableId) FROM orders WHERE status IN ('OPEN','BILLED') AND tableId IS NOT NULL").toInt() else 0

        val voidValue = s.voidAmount
        val cmp = compare(wp, recent, now)
        DashboardV2(
            outlet = outlet,
            periodId = "wp:$id",
            periodLabel = period(wp).label,
            from = wp.openedAt,
            to = to,
            updatedAt = now,
            dayOpen = open,
            openedAt = wp.openedAt,
            openedBy = str("SELECT name FROM users WHERE id = ?", wp.openedBy),
            net = s.netTotal,
            gross = s.grossSales,
            bills = s.billCount.toLong(),
            compareNet = cmp?.first,
            compareLabel = cmp?.second ?: "",
            avg = DashMath.avg(s.netTotal, s.billCount.toLong()),
            avgTarget = settings?.avgBillTarget ?: 0,
            runningOrders = running.size,
            runningValue = running.sumOf { it.amount },
            tablesBusy = busyTables,
            tablesTotal = tables.size,
            discount = s.discount,
            discountPctBps = DashMath.pctBps(s.discount, s.grossSales),
            discountCapBps = settings?.discountCapBps ?: 500,
            cancelledItems = s.cancelledItems.toLong(),
            cancelledValue = s.cancelledValue,
            voids = s.voidCount.toLong(),
            voidValue = voidValue,
            tax = s.tax,
            netAfterTax = s.netTotal - s.tax,
            gstSlabLabel = DashMath.slabLabel(rates),
            byMode = DashMath.modes(modes),
            cashKnown = true,
            openingCash = wp.openingCash,
            cashSales = cashSales,
            cashOut = cashOut,
            otherCash = s.expectedCash - wp.openingCash - cashSales + cashOut,
            expectedCash = s.expectedCash,
            hourly = DashMath.hours(hours),
            topItems = top,
            cancelLog = cancels,
            channelMix = DashMath.channels(types),
            periods = periods,
        )
    }

    private fun tableLabel(raw: String) = if (raw.isNotEmpty() && raw.all { it.isUpperCase() || it == '_' }) DashMath.typeLabel(raw) else raw

    /**
     * Net sales of the same weekday one week earlier (else the previous day), counted up to the same time into the day
     * while [wp] is still open, so a half-finished day is never compared with a whole one.
     */
    private fun compare(wp: WorkPeriod, recent: List<WorkPeriod>, now: Long): Pair<Long, String>? {
        val date = Instant.ofEpochMilli(wp.openedAt).atZone(zone).toLocalDate()
        val older = recent.filter { it.openedAt < wp.openedAt }
        fun dateOf(w: WorkPeriod) = Instant.ofEpochMilli(w.openedAt).atZone(zone).toLocalDate()
        val (base, label) = older.firstOrNull { dateOf(it) == date.minusDays(7) }?.let { it to "vs last ${date.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)}" }
            ?: older.firstOrNull()?.let { it to "vs previous day" }
            ?: return null
        val open = wp.closedAt == null
        val until = if (open) base.openedAt + (now - wp.openedAt) else Long.MAX_VALUE
        val net = long("SELECT SUM(total) FROM bills WHERE workPeriodId = ? AND status = 'PAID' AND createdAt <= ?", base.id, until)
        return net to (if (open) "$label, same time" else label)
    }
}
