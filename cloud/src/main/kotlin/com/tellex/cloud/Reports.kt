package com.tellex.cloud

import com.tellex.pos.cloudproto.*

import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable class Amount(val key: String, val amount: Long, val count: Long = 0)
@Serializable class ItemSale(val name: String, val qty: Long, val amount: Long)
@Serializable class Dashboard(
    val sales: Long, val bills: Long, val discount: Long, val tax: Long, val voids: Long, val voidAmount: Long, val unpaid: Long,
    val byMode: List<Amount>, val byType: List<Amount>, val byDay: List<Amount>, val byHour: List<Amount>, val topItems: List<ItemSale>,
    val gst: List<GstRow>, val outlets: List<OutletHealth>,
    /** The same tiles and charts as the tablet's dashboard (shared [DashboardV2] contract). */
    val v2: DashboardV2? = null,
)
@Serializable class GstRow(val rateBps: Int, val taxable: Long, val cgst: Long, val sgst: Long, val igst: Long)
@Serializable class OutletHealth(val id: String, val name: String, val device: String?, val lastSeen: Long?, val lastPush: Long?, val rows: Long, val plan: String, val planExpires: String?)
@Serializable class BillRow(val outlet: String, val id: String, val label: String, val at: Long, val type: String, val table: String, val customer: String,
    val total: Long, val status: String, val platformRef: String = "")

/** Owner-portal reports, computed from the rows the devices uploaded. Times are Indian Standard Time. */
class Reports(private val db: Db, private val outlets: Outlets) {
    private val tz = "Asia/Kolkata"
    private val at = "(b.data->>'createdAt')::bigint"
    private fun n(col: String) = "COALESCE((b.data->>'$col')::bigint, 0)"

    /** Outlets the account may read (one, or "all" of them). */
    private suspend fun allowed(me: Me, which: String): List<UUID> = db.tx(me.scope) {
        if (which == "all") query("SELECT outlet_id FROM outlet_members WHERE account_id = ?", me.id) { it.uuid("outlet_id")!! }
        else {
            val id = runCatching { UUID.fromString(which) }.getOrNull() ?: throw bad("Choose an outlet.")
            with(outlets) { role(me, id) }; listOf(id)
        }
    }.ifEmpty { throw notFound("No outlets yet.") }

    private fun arr(ids: List<UUID>) = ids.joinToString(",", "{", "}")

    suspend fun dashboard(me: Me, which: String, from: Long, to: Long): Dashboard {
        if (to < from || to - from > 400L * 86_400_000) throw bad("Choose a period of up to 400 days.")
        val ids = allowed(me, which)
        return db.tx(me.scope) {
            val w = "b.outlet_id = ANY(?::uuid[]) AND b.tbl = 'bills' AND NOT b.deleted AND $at BETWEEN ? AND ?"
            val a = arr(ids)
            val head = one("""SELECT
                    COALESCE(SUM(CASE WHEN b.data->>'status' = 'PAID' THEN ${n("total")} END), 0),
                    COUNT(*) FILTER (WHERE b.data->>'status' = 'PAID'),
                    COALESCE(SUM(CASE WHEN b.data->>'status' = 'PAID' THEN ${n("discount")} END), 0),
                    COALESCE(SUM(CASE WHEN b.data->>'status' = 'PAID' THEN ${n("cgst")} + ${n("sgst")} + ${n("igst")} END), 0),
                    COUNT(*) FILTER (WHERE b.data->>'status' = 'VOID'),
                    COALESCE(SUM(CASE WHEN b.data->>'status' = 'VOID' THEN ${n("total")} END), 0),
                    COUNT(*) FILTER (WHERE b.data->>'status' = 'UNPAID')
                  FROM sync_rows b WHERE $w""", a, from, to) { r -> LongArray(7) { r.getLong(it + 1) } }!!
            val byMode = query("""SELECT p.data->>'mode', SUM((p.data->>'amount')::bigint), COUNT(*) FROM sync_rows p
                    JOIN sync_rows b ON b.outlet_id = p.outlet_id AND b.tbl = 'bills' AND b.row_key = p.data->>'billId' AND NOT b.deleted AND b.data->>'status' = 'PAID'
                    WHERE p.outlet_id = ANY(?::uuid[]) AND p.tbl = 'payments' AND NOT p.deleted AND $at BETWEEN ? AND ? GROUP BY 1 ORDER BY 2 DESC""", a, from, to) {
                Amount(it.getString(1), it.getLong(2), it.getLong(3))
            }
            val paid = "$w AND b.data->>'status' = 'PAID'"
            val byType = query("SELECT b.data->>'orderType', SUM(${n("total")}), COUNT(*) FROM sync_rows b WHERE $paid GROUP BY 1 ORDER BY 2 DESC", a, from, to) { Amount(it.getString(1), it.getLong(2), it.getLong(3)) }
            val byDay = query("""SELECT to_char(to_timestamp($at / 1000.0) AT TIME ZONE '$tz', 'YYYY-MM-DD') d, SUM(${n("total")}), COUNT(*) FROM sync_rows b WHERE $paid GROUP BY 1 ORDER BY 1""", a, from, to) {
                Amount(it.getString(1), it.getLong(2), it.getLong(3))
            }
            val byHour = query("""SELECT EXTRACT(HOUR FROM to_timestamp($at / 1000.0) AT TIME ZONE '$tz')::int h, SUM(${n("total")}), COUNT(*) FROM sync_rows b WHERE $paid GROUP BY 1 ORDER BY 1""", a, from, to) {
                Amount(it.getInt(1).toString(), it.getLong(2), it.getLong(3))
            }
            val items = query("""SELECT i->>'name', SUM((i->>'qty')::bigint), SUM((i->>'amount')::bigint) FROM sync_rows b, jsonb_array_elements(COALESCE((b.data->>'itemsJson')::jsonb, '[]'::jsonb)) i
                    WHERE $paid GROUP BY 1 ORDER BY 3 DESC LIMIT 20""", a, from, to) { ItemSale(it.getString(1), it.getLong(2), it.getLong(3)) }
            val gst = query("""SELECT (t->>'taxBps')::int, SUM((t->>'taxable')::bigint), SUM((t->>'cgst')::bigint), SUM((t->>'sgst')::bigint), SUM((t->>'igst')::bigint)
                    FROM sync_rows b, jsonb_array_elements(COALESCE((b.data->>'taxRowsJson')::jsonb, '[]'::jsonb)) t WHERE $paid GROUP BY 1 ORDER BY 1""", a, from, to) {
                GstRow(it.getInt(1), it.getLong(2), it.getLong(3), it.getLong(4), it.getLong(5))
            }
            val health = query("""SELECT o.id, o.name, d.name AS dname, d.last_seen, c.last_push_at, COALESCE(c.rows_total, 0) AS rows, o.plan, o.plan_expires FROM outlets o
                    LEFT JOIN devices d ON d.id = o.main_device LEFT JOIN sync_cursors c ON c.device_id = o.main_device WHERE o.id = ANY(?::uuid[]) ORDER BY o.name""", a) {
                OutletHealth(it.uuid("id").toString(), it.getString("name"), it.getString("dname"), it.getTimestamp("last_seen")?.time, it.getTimestamp("last_push_at")?.time,
                    it.getLong("rows"), it.getString("plan"), it.getDate("plan_expires")?.toString())
            }
            Dashboard(head[0], head[1], head[2], head[3], head[4], head[5], head[6], byMode, byType, byDay, byHour, items, gst, health,
                v2 = v2(ids, from, to, System.currentTimeMillis(), health.joinToString(" + ") { it.name }))
        }
    }

    /**
     * [DashboardV2] over a time range for one or more outlets, built from synced rows with the same rules as the tablet's
     * DashboardRepository: PAID bills only, cash first, peaks = top two hours, Direct before aggregators.
     * The live floor (running orders, busy tables) and the cash drawer only make sense "now", so they are filled
     * only when the range reaches the present; the drawer only for a single outlet with an open day.
     */
    internal fun Tx.v2(ids: List<UUID>, from: Long, to: Long, now: Long, outletName: String): DashboardV2 {
        val a = arr(ids)
        val paid = "b.outlet_id = ANY(?::uuid[]) AND b.tbl = 'bills' AND NOT b.deleted AND $at BETWEEN ? AND ? AND b.data->>'status' = 'PAID'"
        val h = one("""SELECT COALESCE(SUM(${n("total")}), 0), COUNT(*), COALESCE(SUM(${n("itemsGross")} + ${n("charges")}), 0), COALESCE(SUM(${n("discount")}), 0),
                COALESCE(SUM(${n("cgst")} + ${n("sgst")} + ${n("igst")}), 0) FROM sync_rows b WHERE $paid""", a, from, to) { r -> LongArray(5) { r.getLong(it + 1) } }!!
        val (net, bills, gross, discount, tax) = h.toList()
        val voids = one("SELECT COUNT(*), COALESCE(SUM(${n("total")}), 0) FROM sync_rows b WHERE b.outlet_id = ANY(?::uuid[]) AND b.tbl = 'bills' AND NOT b.deleted AND $at BETWEEN ? AND ? AND b.data->>'status' = 'VOID'",
            a, from, to) { it.getLong(1) to it.getLong(2) }!!

        val modes = LinkedHashMap<String, Pair<Long, Long>>()
        query("""SELECT p.data->>'mode', SUM((p.data->>'amount')::bigint), COUNT(DISTINCT p.data->>'billId') FROM sync_rows p
                JOIN sync_rows b ON b.outlet_id = p.outlet_id AND b.tbl = 'bills' AND b.row_key = p.data->>'billId' AND NOT b.deleted AND b.data->>'status' = 'PAID'
                WHERE p.outlet_id = ANY(?::uuid[]) AND p.tbl = 'payments' AND NOT p.deleted AND $at BETWEEN ? AND ? GROUP BY 1""", a, from, to) {
            modes[it.getString(1) ?: "OTHER"] = it.getLong(2) to it.getLong(3)
        }
        val types = LinkedHashMap<String, Pair<Long, Long>>()
        query("SELECT b.data->>'orderType', SUM(${n("total")}), COUNT(*) FROM sync_rows b WHERE $paid GROUP BY 1", a, from, to) { types[it.getString(1) ?: "OTHER"] = it.getLong(2) to it.getLong(3) }
        val hours = HashMap<Int, Pair<Long, Long>>()
        query("SELECT EXTRACT(HOUR FROM to_timestamp($at / 1000.0) AT TIME ZONE '$tz')::int, SUM(${n("total")}), COUNT(*) FROM sync_rows b WHERE $paid GROUP BY 1", a, from, to) {
            hours[it.getInt(1)] = it.getLong(2) to it.getLong(3)
        }
        val top = query("""SELECT i->>'name', SUM(COALESCE((i->>'qty')::bigint, 0)), SUM(COALESCE((i->>'amount')::bigint, 0))
                FROM sync_rows b, jsonb_array_elements(COALESCE((b.data->>'itemsJson')::jsonb, '[]'::jsonb)) i
                WHERE $paid GROUP BY 1 ORDER BY 2 DESC, 3 DESC LIMIT 10""", a, from, to) { DashItem(it.getString(1) ?: "", it.getLong(2), it.getLong(3)) }
        val rates = query("""SELECT DISTINCT (t->>'taxBps')::int FROM sync_rows b, jsonb_array_elements(COALESCE((b.data->>'taxRowsJson')::jsonb, '[]'::jsonb)) t
                WHERE $paid AND COALESCE((t->>'cgst')::bigint, 0) + COALESCE((t->>'sgst')::bigint, 0) + COALESCE((t->>'igst')::bigint, 0) > 0""", a, from, to) { it.getInt(1) }.filter { it > 0 }.toSet()

        // cancelled items (by when they were cancelled), with who and where
        val cAt = "COALESCE((i.data->>'cancelledAt')::bigint, (i.data->>'createdAt')::bigint)"
        val cancelWhere = "i.outlet_id = ANY(?::uuid[]) AND i.tbl = 'order_items' AND NOT i.deleted AND i.data->>'status' = 'CANCELLED' AND $cAt BETWEEN ? AND ?"
        val cancelTotals = one("SELECT COALESCE(SUM((i.data->>'qty')::bigint), 0), COALESCE(SUM((i.data->>'qty')::bigint * (i.data->>'unitPrice')::bigint), 0) FROM sync_rows i WHERE $cancelWhere",
            a, from, to) { it.getLong(1) to it.getLong(2) }!!
        val cancels = query("""SELECT $cAt, i.data->>'name', (i.data->>'qty')::bigint, (i.data->>'qty')::bigint * (i.data->>'unitPrice')::bigint, i.data->>'cancelReason',
                       u.data->>'name', COALESCE(t.data->>'name', o.data->>'type')
                FROM sync_rows i
                LEFT JOIN sync_rows u ON u.outlet_id = i.outlet_id AND u.tbl = 'users' AND u.row_key = i.data->>'cancelledBy'
                LEFT JOIN sync_rows o ON o.outlet_id = i.outlet_id AND o.tbl = 'orders' AND o.row_key = i.data->>'orderId'
                LEFT JOIN sync_rows t ON t.outlet_id = i.outlet_id AND t.tbl = 'dining_tables' AND t.row_key = o.data->>'tableId'
                WHERE $cancelWhere ORDER BY 1 DESC LIMIT 50""", a, from, to) { r ->
            val place = r.getString(7) ?: ""
            DashCancel(r.getLong(1), r.getString(2) ?: "", r.getLong(3), r.getLong(4), r.getString(5) ?: "", r.getString(6) ?: "",
                if (place.isNotEmpty() && place.all { it.isUpperCase() || it == '_' }) DashMath.typeLabel(place) else place)
        }

        // live floor: only when the range reaches the present
        val live = to >= now - 5 * 60_000
        var runningOrders = 0; var runningValue = 0L; var busy = 0; var tablesTotal = 0
        if (live) {
            one("""WITH o AS (SELECT outlet_id, row_key, data->>'tableId' AS tid FROM sync_rows WHERE outlet_id = ANY(?::uuid[]) AND tbl = 'orders' AND NOT deleted AND data->>'status' IN ('OPEN','BILLED'))
                    SELECT (SELECT COUNT(*) FROM o), (SELECT COUNT(DISTINCT (outlet_id, tid)) FROM o WHERE tid IS NOT NULL),
                           (SELECT COALESCE(SUM((i.data->>'qty')::bigint * (i.data->>'unitPrice')::bigint), 0) FROM sync_rows i JOIN o ON i.outlet_id = o.outlet_id AND i.data->>'orderId' = o.row_key
                             WHERE i.tbl = 'order_items' AND NOT i.deleted AND i.data->>'status' = 'ACTIVE' AND COALESCE(i.data->>'isNc', '0') IN ('0', 'false'))""", a) {
                runningOrders = it.getInt(1); busy = it.getInt(2); runningValue = it.getLong(3)
            }
            tablesTotal = long("SELECT COUNT(*) FROM sync_rows WHERE outlet_id = ANY(?::uuid[]) AND tbl = 'dining_tables' AND NOT deleted AND COALESCE(data->>'active', '1') IN ('1', 'true')", a).toInt()
        }

        // cash drawer: one outlet with an open day, same formula as the tablet (opening float + cash ledger movement)
        var cashKnown = false; var opening = 0L; var expected = 0L; var cashOut = 0L; var openedAt: Long? = null
        if (live && ids.size == 1) {
            one("""SELECT row_key, (data->>'openingCash')::bigint, (data->>'openedAt')::bigint FROM sync_rows WHERE outlet_id = ?::uuid AND tbl = 'work_periods' AND NOT deleted
                    AND data->>'closedAt' IS NULL ORDER BY (data->>'openedAt')::bigint DESC LIMIT 1""", ids[0].toString()) { Triple(it.getString(1), it.getLong(2), it.getLong(3)) }?.let { (wpId, oc, oa) ->
                val move = long("""SELECT COALESCE(SUM(COALESCE((data->>'debit')::bigint, 0) - COALESCE((data->>'credit')::bigint, 0)), 0) FROM sync_rows
                        WHERE outlet_id = ?::uuid AND tbl = 'ledger_entries' AND NOT deleted AND data->>'account' = 'Cash' /* Accounts.CASH on the tablet */ AND (data->>'date')::bigint BETWEEN ? AND ?""", ids[0].toString(), oa, now)
                cashOut = long("""SELECT COALESCE(SUM((data->>'amount')::bigint), 0) FROM sync_rows WHERE outlet_id = ?::uuid AND tbl = 'expense_vouchers' AND NOT deleted
                        AND data->>'workPeriodId' = ? AND data->>'mode' = 'CASH' AND COALESCE(data->>'deleted', '0') IN ('0', 'false')""", ids[0].toString(), wpId)
                cashKnown = true; opening = oc; expected = oc + move; openedAt = oa
            }
        }
        val cashSales = if (cashKnown) long("""SELECT COALESCE(SUM((p.data->>'amount')::bigint), 0) FROM sync_rows p
                JOIN sync_rows b ON b.outlet_id = p.outlet_id AND b.tbl = 'bills' AND b.row_key = p.data->>'billId' AND NOT b.deleted AND b.data->>'status' = 'PAID'
                WHERE p.outlet_id = ?::uuid AND p.tbl = 'payments' AND NOT p.deleted AND p.data->>'mode' = 'CASH' AND (p.data->>'createdAt')::bigint >= ?""", ids[0].toString(), openedAt!!) else (modes["CASH"]?.first ?: 0)

        // comparison: a day (or less) against the same window a week earlier; longer ranges against the window just before
        val len = to - from
        val day = len <= 26 * 3_600_000L
        val shift = if (day) 7 * 86_400_000L else len + 1
        val base = one("SELECT COALESCE(SUM(${n("total")}), 0), COUNT(*) FROM sync_rows b WHERE $paid", a, from - shift, to - shift) { it.getLong(1) to it.getLong(2) }!!
        val dow = java.time.Instant.ofEpochMilli(from).atZone(java.time.ZoneId.of(tz)).dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.ENGLISH)
        val compareLabel = if (day) "vs last $dow" + (if (live) ", same time" else "") else "vs previous ${(len + 3_600_000) / 86_400_000} days"

        val settings = if (ids.size == 1) one("SELECT data FROM sync_rows WHERE outlet_id = ?::uuid AND tbl = 'pos_settings' AND NOT deleted LIMIT 1", ids[0].toString()) {
            json.parseToJsonElement(it.getString(1)) as? kotlinx.serialization.json.JsonObject
        } else null
        fun setting(k: String) = (settings?.get(k) as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()

        return DashboardV2(
            outlet = outletName, periodId = "range:$from-$to", periodLabel = "", from = from, to = to, updatedAt = now,
            dayOpen = live, openedAt = openedAt,
            net = net, gross = gross, bills = bills,
            compareNet = if (base.second > 0) base.first else null, compareLabel = if (base.second > 0) compareLabel else "",
            avg = DashMath.avg(net, bills), avgTarget = setting("avgBillTarget") ?: 0,
            runningOrders = runningOrders, runningValue = runningValue, tablesBusy = busy, tablesTotal = tablesTotal,
            discount = discount, discountPctBps = DashMath.pctBps(discount, gross), discountCapBps = (setting("discountCapBps") ?: 500).toInt(),
            cancelledItems = cancelTotals.first, cancelledValue = cancelTotals.second, voids = voids.first, voidValue = voids.second,
            tax = tax, netAfterTax = net - tax, gstSlabLabel = DashMath.slabLabel(rates),
            byMode = DashMath.modes(modes),
            cashKnown = cashKnown, openingCash = opening, cashSales = cashSales, cashOut = cashOut,
            otherCash = if (cashKnown) expected - opening - cashSales + cashOut else 0, expectedCash = expected,
            hourly = DashMath.hours(hours), topItems = top, cancelLog = cancels, channelMix = DashMath.channels(types),
        )
    }

    suspend fun bills(me: Me, which: String, from: Long, to: Long, q: String, status: String?): List<BillRow> {
        val ids = allowed(me, which)
        val query = q.trim().take(40)
        if (status != null && status !in setOf("PAID", "UNPAID", "VOID")) throw bad("Unknown status.")
        return db.tx(me.scope) {
            query("""SELECT o.name, b.row_key, b.data FROM sync_rows b JOIN outlets o ON o.id = b.outlet_id
                     WHERE b.outlet_id = ANY(?::uuid[]) AND b.tbl = 'bills' AND NOT b.deleted AND $at BETWEEN ? AND ?
                       AND (?::text IS NULL OR b.data->>'status' = ?::text)
                       AND (? = '' OR b.data->>'billLabel' ILIKE '%' || ? || '%' OR b.data->>'customerName' ILIKE '%' || ? || '%' OR b.data->>'customerPhone' LIKE '%' || ? || '%' OR b.data->>'platformRef' ILIKE '%' || ? || '%')
                     ORDER BY $at DESC LIMIT 500""", arr(ids), from, to, status, status, query, query, query, query, query) { r ->
                val d = json.parseToJsonElement(r.getString("data")) as kotlinx.serialization.json.JsonObject
                fun s(k: String) = (d[k] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                BillRow(r.getString(1), r.getString(2), s("billLabel"), s("createdAt").toLongOrNull() ?: 0, s("orderType"), s("tableLabel"), s("customerName"),
                    s("total").toLongOrNull() ?: 0, s("status"), s("platformRef"))
            }
        }
    }
}
