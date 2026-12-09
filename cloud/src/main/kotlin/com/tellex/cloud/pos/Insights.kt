package com.tellex.cloud.pos

import com.tellex.cloud.Db
import com.tellex.cloud.Scope
import com.tellex.cloud.Tx
import com.tellex.cloud.uuid
import com.tellex.pos.cloudproto.DashCancel
import com.tellex.pos.cloudproto.DashItem
import com.tellex.pos.cloudproto.DashMath
import com.tellex.pos.cloudproto.DashPeriod
import com.tellex.pos.cloudproto.DashboardV2
import com.tellex.pos.cloudproto.WorkPeriod
import java.time.Instant
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale
import java.util.UUID

/**
 * The one sales dashboard, read by the website, the counter and the AI assistant.
 *
 * Two views over the same queries:
 *  - a **day** (work period) of one outlet: its headline totals come from [Day.summaryIn], so they always equal the
 *    X / Z report to the paisa;
 *  - a **date range** over one or more outlets (the owner's view), bills counted by the time they were made.
 */
class Dashboards(private val db: Db, private val day: Day) {

    /** Which bills a view covers: `b` is the bills alias. */
    internal class Span(val bills: String, val args: List<Any?>, val outlets: List<UUID>, val from: Instant, val to: Instant, val period: WorkPeriod? = null)

    internal fun Tx.daySpan(outlet: UUID, wp: WorkPeriod, now: Long): Span =
        Span("b.work_period_id = ?", listOf(wp.id), listOf(outlet), Instant.ofEpochMilli(wp.openedAt), Instant.ofEpochMilli(wp.closedAt ?: now), wp)

    internal fun Tx.rangeSpan(outlets: List<UUID>, from: Instant, to: Instant): Span =
        Span("b.outlet_id = ANY(?) AND b.created_at >= ? AND b.created_at <= ?", listOf(uuids(outlets), from, to), outlets, from, to)

    /** The work period [id] of [outlet]; else the open day; else the latest closed one; null for a brand-new outlet. */
    internal fun Tx.pickPeriod(outlet: UUID, id: UUID?): WorkPeriod? = with(day) {
        id?.let { period("w.id = ? AND w.outlet_id = ?", it, outlet) }
            ?: period("w.outlet_id = ? AND w.closed_at IS NULL", outlet)
            ?: period("w.outlet_id = ? ORDER BY w.opened_at DESC LIMIT 1", outlet)
    }

    private fun Tx.periods(outlet: UUID, zone: ZoneId): List<DashPeriod> {
        val today = java.time.LocalDate.now(zone)
        return query("SELECT id, opened_at, closed_at FROM work_periods WHERE outlet_id = ? ORDER BY opened_at DESC LIMIT 30", outlet) {
            val opened = it.getTimestamp("opened_at").time; val closed = it.getTimestamp("closed_at")?.time
            val d = Instant.ofEpochMilli(opened).atZone(zone).toLocalDate()
            val label = when {
                closed == null -> "Today (open)"
                d == today -> "Today"
                d == today.minusDays(1) -> "Yesterday"
                else -> "${d.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)}, ${d.dayOfMonth} ${d.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)}"
            }
            DashPeriod("wp:${it.uuid("id")}", label, opened, closed)
        }
    }

    /** A business day of one outlet, as the counter's dashboard shows it. [periodId] is "wp:<uuid>" or null for the default day. */
    suspend fun forDay(scope: Scope, outlet: UUID, periodId: String?, now: Long = System.currentTimeMillis()): DashboardV2 = db.tx(scope) {
        val cfg = outletCfg(outlet)
        val targets = targets(listOf(outlet))
        val wanted = periodId?.removePrefix("wp:")?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val wp = pickPeriod(outlet, wanted)
            ?: return@tx DashboardV2(outlet = cfg.name, updatedAt = now, avgTarget = targets.first, discountCapBps = targets.second)
        val s = with(day) { summaryIn(outlet, wp) }
        val span = daySpan(outlet, wp, now)
        val periods = periods(outlet, cfg.zone)
        val open = wp.closedAt == null
        val modes = modes(span)
        val cashSales = modes["CASH"]?.first ?: 0L
        val cashOut = long("SELECT COALESCE(SUM(amount), 0) FROM expense_vouchers WHERE work_period_id = ? AND mode = 'CASH' AND NOT deleted", wp.id)
        val floor = if (open) floor(listOf(outlet)) else Floor(0, 0, 0, tables(listOf(outlet)))
        val cmp = compareDay(outlet, wp, cfg.zone, now)
        DashboardV2(
            outlet = cfg.name, periodId = "wp:${wp.id}", periodLabel = periods.firstOrNull { it.id == "wp:${wp.id}" }?.label.orEmpty(),
            from = wp.openedAt, to = wp.closedAt ?: now, updatedAt = now, dayOpen = open, openedAt = wp.openedAt, openedBy = wp.openedBy,
            net = s.netTotal, gross = s.grossSales, bills = s.billCount.toLong(),
            compareNet = cmp?.first, compareLabel = cmp?.second.orEmpty(),
            avg = DashMath.avg(s.netTotal, s.billCount.toLong()), avgTarget = targets.first,
            runningOrders = floor.orders, runningValue = floor.value, tablesBusy = floor.busy, tablesTotal = floor.tables,
            discount = s.discount, discountPctBps = DashMath.pctBps(s.discount, s.grossSales), discountCapBps = targets.second,
            cancelledItems = s.cancelledItems.toLong(), cancelledValue = s.cancelledValue, voids = s.voidCount.toLong(), voidValue = s.voidAmount,
            tax = s.tax, netAfterTax = s.netTotal - s.tax, gstSlabLabel = DashMath.slabLabel(slabs(span)),
            byMode = DashMath.modes(modes),
            cashKnown = true, openingCash = wp.openingCash, cashSales = cashSales, cashOut = cashOut,
            otherCash = s.expectedCash - wp.openingCash - cashSales + cashOut, expectedCash = s.expectedCash,
            hourly = DashMath.hours(hours(span, cfg.zone)), topItems = topItems(span), cancelLog = cancels(span), channelMix = DashMath.channels(channels(span)),
            periods = periods,
        )
    }

    /**
     * A date range over [outlets] (the website's view). The live floor is filled only when the range reaches the present;
     * the cash drawer only for one outlet whose day is open now, from that day's summary.
     */
    suspend fun forRange(scope: Scope, outlets: List<UUID>, from: Long, to: Long, now: Long = System.currentTimeMillis()): DashboardV2 = db.tx(scope) {
        require(outlets.isNotEmpty())
        val cfgs = outlets.map { outletCfg(it) }
        val zone = cfgs.first().zone
        val targets = targets(outlets)
        val span = rangeSpan(outlets, Instant.ofEpochMilli(from), Instant.ofEpochMilli(to))
        val h = head(span)
        val voids = one("SELECT COUNT(*), COALESCE(SUM(total), 0) FROM bills b WHERE ${span.bills} AND b.status = 'VOID'", *span.args.toTypedArray()) { it.getLong(1) to it.getLong(2) }!!
        val cancelled = one("""SELECT COALESCE(SUM(i.qty), 0), COALESCE(SUM(i.qty * i.unit_price), 0) FROM order_items i
                               WHERE i.outlet_id = ANY(?) AND i.status = 'CANCELLED' AND i.cancelled_at >= ? AND i.cancelled_at <= ?""",
            uuids(outlets), span.from, span.to) { it.getLong(1) to it.getLong(2) }!!
        val modes = modes(span)
        val live = to >= now - 5 * 60_000
        val openDays = if (live) outlets.mapNotNull { o -> with(day) { period("w.outlet_id = ? AND w.closed_at IS NULL", o) }?.let { o to it } } else emptyList()
        val floor = if (live) floor(outlets) else Floor(0, 0, 0, tables(outlets))

        var cashKnown = false; var opening = 0L; var expected = 0L; var cashSales = 0L; var cashOut = 0L
        val single = openDays.singleOrNull()?.takeIf { outlets.size == 1 }
        if (single != null) {
            val (o, wp) = single
            val s = with(day) { summaryIn(o, wp) }
            cashKnown = true; opening = wp.openingCash; expected = s.expectedCash
            cashSales = s.byMode.firstOrNull { it.first == "CASH" }?.second ?: 0
            cashOut = long("SELECT COALESCE(SUM(amount), 0) FROM expense_vouchers WHERE work_period_id = ? AND mode = 'CASH' AND NOT deleted", wp.id)
        }

        // a day (or less) against the same window a week earlier; longer ranges against the window just before
        val len = to - from
        val isDay = len <= 26 * 3_600_000L
        val shift = if (isDay) 7 * 86_400_000L else len + 1
        val base = head(rangeSpan(outlets, Instant.ofEpochMilli(from - shift), Instant.ofEpochMilli(to - shift)))
        val dow = Instant.ofEpochMilli(from).atZone(zone).dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)
        val compareLabel = if (isDay) "vs last $dow" + (if (live) ", same time" else "") else "vs previous ${(len + 3_600_000) / 86_400_000} days"

        DashboardV2(
            outlet = cfgs.joinToString(" + ") { it.name }, periodId = "range:$from-$to", from = from, to = to, updatedAt = now,
            // open only when a day is really open (not merely because the range reaches now)
            dayOpen = openDays.isNotEmpty(), openedAt = single?.second?.openedAt, openedBy = single?.second?.openedBy.orEmpty(),
            net = h.net, gross = h.gross, bills = h.bills,
            compareNet = if (base.bills > 0) base.net else null, compareLabel = if (base.bills > 0) compareLabel else "",
            avg = DashMath.avg(h.net, h.bills), avgTarget = targets.first,
            runningOrders = floor.orders, runningValue = floor.value, tablesBusy = floor.busy, tablesTotal = floor.tables,
            discount = h.discount, discountPctBps = DashMath.pctBps(h.discount, h.gross), discountCapBps = targets.second,
            cancelledItems = cancelled.first, cancelledValue = cancelled.second, voids = voids.first, voidValue = voids.second,
            tax = h.tax, netAfterTax = h.net - h.tax, gstSlabLabel = DashMath.slabLabel(slabs(span)),
            byMode = DashMath.modes(modes),
            cashKnown = cashKnown, openingCash = opening, cashSales = cashSales, cashOut = cashOut,
            otherCash = if (cashKnown) expected - opening - cashSales + cashOut else 0, expectedCash = expected,
            hourly = DashMath.hours(hours(span, zone)), topItems = topItems(span), cancelLog = cancels(span), channelMix = DashMath.channels(channels(span)),
        )
    }

    // ---------------------------------------------------------------- the shared pieces

    internal class Head(val net: Long, val gross: Long, val bills: Long, val discount: Long, val tax: Long)

    /** Paid-bill totals of a span: the same sums as [Day.summaryIn]. */
    internal fun Tx.head(span: Span): Head =
        one("""SELECT COALESCE(SUM(total), 0), COALESCE(SUM(items_gross + charges), 0), COUNT(*), COALESCE(SUM(discount), 0), COALESCE(SUM(cgst + sgst + igst), 0)
               FROM bills b WHERE ${span.bills} AND b.status = 'PAID'""", *span.args.toTypedArray()) {
            Head(it.getLong(1), it.getLong(2), it.getLong(3), it.getLong(4), it.getLong(5))
        }!!

    /** Payments of paid bills by mode: amount and number of bills. A day uses the payments taken that day, as the Z report does. */
    private fun Tx.modes(span: Span): Map<String, Pair<Long, Long>> {
        val m = LinkedHashMap<String, Pair<Long, Long>>()
        val where = if (span.period != null) "p.work_period_id = ?" else span.bills
        query("""SELECT p.mode, SUM(p.amount), COUNT(DISTINCT p.bill_id) FROM payments p JOIN bills b ON b.id = p.bill_id
                 WHERE $where AND b.status = 'PAID' GROUP BY p.mode""", *span.args.toTypedArray()) { m[it.getString(1)] = it.getLong(2) to it.getLong(3) }
        return m
    }

    private fun Tx.channels(span: Span): Map<String, Pair<Long, Long>> {
        val m = LinkedHashMap<String, Pair<Long, Long>>()
        query("SELECT order_type, SUM(total), COUNT(*) FROM bills b WHERE ${span.bills} AND b.status = 'PAID' GROUP BY order_type", *span.args.toTypedArray()) {
            m[it.getString(1)] = it.getLong(2) to it.getLong(3)
        }
        return m
    }

    private fun Tx.hours(span: Span, zone: ZoneId): Map<Int, Pair<Long, Long>> {
        val m = HashMap<Int, Pair<Long, Long>>()
        query("""SELECT EXTRACT(HOUR FROM b.created_at AT TIME ZONE ?)::int, SUM(total), COUNT(*) FROM bills b WHERE ${span.bills} AND b.status = 'PAID' GROUP BY 1""",
            zone.id, *span.args.toTypedArray()) { m[it.getInt(1)] = it.getLong(2) to it.getLong(3) }
        return m
    }

    /** Top 10 by quantity; value before discount and tax, free (NC) items count no value. */
    private fun Tx.topItems(span: Span): List<DashItem> =
        query("""SELECT i.name, SUM(i.qty), SUM(CASE WHEN i.is_nc THEN 0 ELSE i.qty * i.unit_price END) FROM order_items i
                 JOIN bill_orders bo ON bo.order_id = i.order_id JOIN bills b ON b.id = bo.bill_id
                 WHERE ${span.bills} AND b.status = 'PAID' AND i.status = 'ACTIVE' GROUP BY i.menu_item_id, i.name ORDER BY 2 DESC, 3 DESC, 1 LIMIT 10""",
            *span.args.toTypedArray()) { DashItem(it.getString(1), it.getLong(2), it.getLong(3)) }

    /** GST rates actually charged. */
    private fun Tx.slabs(span: Span): Set<Int> =
        query("""SELECT DISTINCT (t->>'taxBps')::int FROM bills b, jsonb_array_elements(b.tax_rows) t
                 WHERE ${span.bills} AND b.status = 'PAID' AND COALESCE((t->>'cgst')::bigint, 0) + COALESCE((t->>'sgst')::bigint, 0) + COALESCE((t->>'igst')::bigint, 0) > 0""",
            *span.args.toTypedArray()) { it.getInt(1) }.filter { it > 0 }.toSet()

    /** The 50 latest cancelled items with who cancelled them and where. */
    private fun Tx.cancels(span: Span): List<DashCancel> {
        val (where, args) = if (span.period != null) "o.work_period_id = ?" to listOf<Any?>(span.period.id)
            else "i.outlet_id = ANY(?) AND i.cancelled_at >= ? AND i.cancelled_at <= ?" to listOf(uuids(span.outlets), span.from, span.to)
        return query("""SELECT COALESCE(i.cancelled_at, i.created_at) AS at, i.name, i.qty, i.qty * i.unit_price AS value, i.cancel_reason,
                               COALESCE(s.name, '') AS by, COALESCE(t.name, o.type) AS place
                        FROM order_items i JOIN orders o ON o.id = i.order_id LEFT JOIN staff s ON s.id = i.cancelled_by LEFT JOIN dining_tables t ON t.id = o.table_id
                        WHERE $where AND i.status = 'CANCELLED' ORDER BY 1 DESC LIMIT 50""", *args.toTypedArray()) {
            val place = it.getString("place")
            DashCancel(it.getTimestamp("at").time, it.getString("name"), it.getLong("qty"), it.getLong("value"), it.getString("cancel_reason"), it.getString("by"),
                if (place.isNotEmpty() && place.all { c -> c.isUpperCase() || c == '_' }) DashMath.typeLabel(place) else place)
        }
    }

    internal class Floor(val orders: Int, val value: Long, val busy: Int, val tables: Int)

    private fun Tx.tables(outlets: List<UUID>) = long("SELECT COUNT(*) FROM dining_tables WHERE outlet_id = ANY(?) AND active", uuids(outlets)).toInt()

    /** Running orders now: count, value of their chargeable items, busy tables. */
    private fun Tx.floor(outlets: List<UUID>): Floor =
        one("""SELECT COUNT(*), COUNT(DISTINCT o.table_id),
                      COALESCE(SUM((SELECT SUM(i.qty * i.unit_price) FROM order_items i WHERE i.order_id = o.id AND i.status = 'ACTIVE' AND NOT i.is_nc)), 0)
               FROM orders o WHERE o.outlet_id = ANY(?) AND o.status IN ('OPEN', 'BILLED')""", uuids(outlets)) {
            Floor(it.getInt(1), it.getLong(3), it.getInt(2), tables(outlets))
        }!!

    /** Average-bill target and discount cap; across outlets the cap is the strictest one. */
    private fun Tx.targets(outlets: List<UUID>): Pair<Long, Int> =
        one("SELECT COALESCE(MAX(avg_bill_target), 0), COALESCE(MIN(discount_cap_bps), 500) FROM outlet_settings WHERE outlet_id = ANY(?)", uuids(outlets)) {
            it.getLong(1) to it.getInt(2)
        }!!

    /**
     * Net sales of the same weekday a week earlier (else the previous day), counted up to the same time into the day
     * while [wp] is still open, so a half-finished day is never compared with a whole one.
     */
    private fun Tx.compareDay(outlet: UUID, wp: WorkPeriod, zone: ZoneId, now: Long): Pair<Long, String>? {
        val date = Instant.ofEpochMilli(wp.openedAt).atZone(zone).toLocalDate()
        class P(val id: UUID, val openedAt: Long)
        val older = query("SELECT id, opened_at FROM work_periods WHERE outlet_id = ? AND opened_at < ? ORDER BY opened_at DESC LIMIT 30",
            outlet, Instant.ofEpochMilli(wp.openedAt)) { P(it.uuid("id")!!, it.getTimestamp("opened_at").time) }
        fun dateOf(p: P) = Instant.ofEpochMilli(p.openedAt).atZone(zone).toLocalDate()
        val (base, label) = older.firstOrNull { dateOf(it) == date.minusDays(7) }?.let { it to "vs last ${date.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)}" }
            ?: older.firstOrNull()?.let { it to "vs previous day" }
            ?: return null
        val open = wp.closedAt == null
        val until = if (open) Instant.ofEpochMilli(base.openedAt + (now - wp.openedAt)) else Instant.parse("9999-12-31T00:00:00Z")
        val net = long("SELECT COALESCE(SUM(total), 0) FROM bills WHERE work_period_id = ? AND status = 'PAID' AND created_at <= ?", base.id, until)
        return net to (if (open) "$label, same time" else label)
    }
}
