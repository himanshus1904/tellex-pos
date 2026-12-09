package com.tellex.cloud.ai

import com.tellex.cloud.Db
import com.tellex.cloud.ai.AiTools.Companion.s
import com.tellex.pos.core.Money
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/**
 * The assistant's flexible query: one measure, grouped one way, over a date range, with optional filters.
 * The model only picks names from fixed lists; every SQL fragment below is a constant and every value a bound
 * parameter, so no model text ever becomes SQL. Runs with a 5 s statement timeout and returns at most 200 rows.
 */
object Analyze {
    private enum class Src { BILLS, PAYMENTS, ITEMS, CANCELS, EXPENSES }

    private class Source(val from: String, val where: String, val time: String, val groups: Map<String, String>, val filters: Map<String, String>)
    private class Measure(val src: Src, val sql: String, val money: Boolean, val additive: Boolean = true)

    private const val TZ = "Asia/Kolkata"
    private fun n(e: String) = "COALESCE(($e)::bigint, 0)"

    val ORDER_TYPES = listOf("DINE_IN", "TAKEAWAY", "DELIVERY", "SWIGGY", "ZOMATO", "EXPRESS")
    val MODES = listOf("CASH", "CARD", "UPI", "ONLINE", "CREDIT", "WALLET")
    val GROUPS = listOf("none", "day", "weekday", "hour", "month", "order_type", "payment_mode", "item", "outlet")
    private val TIME_GROUPS = setOf("day", "weekday", "hour", "month")

    private fun timeGroups(t: String): Map<String, String> {
        val ts = "(to_timestamp(($t) / 1000.0) AT TIME ZONE '$TZ')"
        return mapOf("day" to "to_char($ts, 'YYYY-MM-DD')", "weekday" to "to_char($ts, 'ID') || ' ' || to_char($ts, 'Dy')",
            "hour" to "to_char($ts, 'HH24') || ':00'", "month" to "to_char($ts, 'YYYY-MM')", "outlet" to "o.name", "none" to "'total'")
    }

    private val SOURCES: Map<Src, Source> = run {
        val billTime = "(r.data->>'createdAt')::bigint"
        mapOf(
            Src.BILLS to Source("sync_rows r", "r.tbl = 'bills' AND r.data->>'status' = 'PAID'", billTime,
                timeGroups(billTime) + ("order_type" to "r.data->>'orderType'"), mapOf("order_type" to "r.data->>'orderType' = ?")),
            Src.PAYMENTS to Source("sync_rows r JOIN sync_rows b ON b.outlet_id = r.outlet_id AND b.tbl = 'bills' AND b.row_key = r.data->>'billId' AND NOT b.deleted AND b.data->>'status' = 'PAID'",
                "r.tbl = 'payments'", billTime,
                timeGroups(billTime) + mapOf("payment_mode" to "r.data->>'mode'", "order_type" to "b.data->>'orderType'"),
                mapOf("payment_mode" to "r.data->>'mode' = ?", "order_type" to "b.data->>'orderType' = ?")),
            Src.ITEMS to Source("sync_rows r CROSS JOIN LATERAL jsonb_array_elements(COALESCE((r.data->>'itemsJson')::jsonb, '[]'::jsonb)) j",
                "r.tbl = 'bills' AND r.data->>'status' = 'PAID'", billTime,
                timeGroups(billTime) + mapOf("item" to "j->>'name'", "order_type" to "r.data->>'orderType'"),
                mapOf("item" to "j->>'name' ILIKE '%' || ? || '%'", "order_type" to "r.data->>'orderType' = ?")),
            Src.CANCELS to Source("sync_rows r", "r.tbl = 'order_items' AND r.data->>'status' = 'CANCELLED'", "COALESCE((r.data->>'cancelledAt')::bigint, (r.data->>'createdAt')::bigint)",
                timeGroups("COALESCE((r.data->>'cancelledAt')::bigint, (r.data->>'createdAt')::bigint)") + ("item" to "r.data->>'name'"),
                mapOf("item" to "r.data->>'name' ILIKE '%' || ? || '%'")),
            Src.EXPENSES to Source("sync_rows r", "r.tbl = 'expense_vouchers' AND COALESCE(r.data->>'deleted', '0') IN ('0', 'false')", "(r.data->>'date')::bigint",
                timeGroups("(r.data->>'date')::bigint") + ("payment_mode" to "r.data->>'mode'"), mapOf("payment_mode" to "r.data->>'mode' = ?")),
        )
    }

    val MEASURES: Map<String, Any> get() = M
    private val M: Map<String, Measure> = mapOf(
        "sales" to Measure(Src.BILLS, "SUM(${n("r.data->>'total'")})", money = true),
        "bills" to Measure(Src.BILLS, "COUNT(*)", money = false),
        "avg_bill" to Measure(Src.BILLS, "SUM(${n("r.data->>'total'")}) / NULLIF(COUNT(*), 0)", money = true, additive = false),
        "discount" to Measure(Src.BILLS, "SUM(${n("r.data->>'discount'")})", money = true),
        "gst" to Measure(Src.BILLS, "SUM(${n("r.data->>'cgst'")} + ${n("r.data->>'sgst'")} + ${n("r.data->>'igst'")})", money = true),
        "payments" to Measure(Src.PAYMENTS, "SUM(${n("r.data->>'amount'")})", money = true),
        "item_qty" to Measure(Src.ITEMS, "SUM(${n("j->>'qty'")})", money = false),
        "item_sales" to Measure(Src.ITEMS, "SUM(${n("j->>'amount'")})", money = true),
        "cancelled_qty" to Measure(Src.CANCELS, "SUM(${n("r.data->>'qty'")})", money = false),
        "cancelled_value" to Measure(Src.CANCELS, "SUM(${n("r.data->>'qty'")} * ${n("r.data->>'unitPrice'")})", money = true),
        "expenses" to Measure(Src.EXPENSES, "SUM(${n("r.data->>'amount'")})", money = true),
    )

    /** Builds the statement for [a]; public for tests. Returns SQL with ? placeholders (after the outlet array and the time range) and filter values. */
    internal fun plan(a: JsonObject): Triple<String, List<String>, Pair<Boolean, Boolean>> {
        val mName = a.s("measure") ?: throw ToolError("measure is required. One of: ${M.keys.joinToString()}")
        val m = M[mName] ?: throw ToolError("Unknown measure '$mName'. One of: ${M.keys.joinToString()}")
        val src = SOURCES.getValue(m.src)
        val g = a.s("group_by") ?: "none"
        val groupSql = src.groups[g] ?: throw ToolError("$mName cannot be grouped by '$g'. Choose one of: ${src.groups.keys.joinToString()}")
        val filterSql = ArrayList<String>(); val values = ArrayList<String>()
        a.s("order_type")?.takeIf { it.isNotBlank() }?.let { v ->
            if (v !in ORDER_TYPES) throw ToolError("order_type must be one of ${ORDER_TYPES.joinToString()}")
            filterSql += src.filters["order_type"] ?: throw ToolError("order_type cannot filter $mName"); values += v
        }
        a.s("payment_mode")?.takeIf { it.isNotBlank() }?.let { v ->
            if (v !in MODES) throw ToolError("payment_mode must be one of ${MODES.joinToString()}")
            filterSql += src.filters["payment_mode"] ?: throw ToolError("payment_mode cannot filter $mName (use measure 'payments')"); values += v
        }
        a.s("item")?.trim()?.takeIf { it.isNotEmpty() }?.let { v ->
            filterSql += src.filters["item"] ?: throw ToolError("item cannot filter $mName (use item_qty, item_sales or cancelled_*)"); values += v.take(60)
        }
        val order = when (a.s("sort") ?: if (g in TIME_GROUPS) "key" else "value_desc") {
            "key" -> "1"
            "value_asc" -> "2 ASC NULLS LAST, 1"
            "value_desc" -> "2 DESC NULLS LAST, 1"
            else -> throw ToolError("sort must be value_desc, value_asc or key")
        }
        val sql = buildString {
            append("SELECT ").append(groupSql).append(" AS k, ").append(m.sql).append(" AS v FROM ").append(src.from)
            append(" JOIN outlets o ON o.id = r.outlet_id WHERE r.outlet_id = ANY(?::uuid[]) AND NOT r.deleted AND ").append(src.where)
            append(" AND ").append(src.time).append(" BETWEEN ? AND ?")
            filterSql.forEach { append(" AND ").append(it) }
            if (g != "none") append(" GROUP BY 1")
            append(" ORDER BY ").append(order).append(" LIMIT 201")
        }
        return Triple(sql, values, m.money to m.additive)
    }

    suspend fun run(db: Db, ctx: AiCtx, outlets: List<UUID>, range: Pair<LocalDate, LocalDate>, a: JsonObject): JsonObject {
        val (sql, values, kind) = plan(a)
        val (money, additive) = kind
        val tz = ZoneId.of(TZ)
        val from = range.first.atStartOfDay(tz).toInstant().toEpochMilli()
        val to = minOf(range.second.plusDays(1).atStartOfDay(tz).toInstant().toEpochMilli() - 1, ctx.now)
        val rows = try {
            db.tx(ctx.scope) {
                update("SET LOCAL statement_timeout = '5s'")
                query(sql, AiTools.arr(outlets), from, to, *values.toTypedArray()) { (it.getString(1) ?: "(none)") to (it.getObject(2)?.let { v -> (v as Number).toLong() }) }
            }
        } catch (e: java.sql.SQLException) {
            if (e.sqlState == "57014") throw ToolError("That query took too long. Use a shorter date range or a coarser grouping.")
            throw e
        }
        fun fmt(v: Long?) = when { v == null -> "—"; money -> Money.format(v); else -> v.toString() }
        return buildJsonObject {
            put("measure", a.s("measure")); put("group_by", a.s("group_by") ?: "none"); put("from", range.first.toString()); put("to", range.second.toString())
            putJsonArray("rows") { rows.take(200).forEach { (k, v) -> add(buildJsonObject { put("key", k); put("value", fmt(v)) }) } }
            if (rows.size > 200) put("truncated", "Only the first 200 groups are shown.")
            if (additive && rows.size in 2..200) put("total", fmt(rows.sumOf { it.second ?: 0L }))
            if (rows.isEmpty()) put("note", "Nothing found for this range and filters.")
        }
    }
}
