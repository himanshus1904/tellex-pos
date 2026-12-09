package com.tellex.cloud.ai

import com.tellex.cloud.Db
import com.tellex.cloud.ai.AiTools.Companion.s
import com.tellex.pos.core.Money
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * The assistant's flexible query: one measure, grouped one way, over a date range, with optional filters.
 * The model only picks names from fixed lists; every SQL fragment below is a constant and every value (outlets, dates,
 * time zone, filters) a bound parameter, so no model text ever becomes SQL. Runs with a 5 s statement timeout and
 * returns at most 200 rows.
 *
 * The figures follow the same rules as the reports: paid bills by the time they were made, item values before
 * discount with free (NC) items at zero, cancellations by when they were cancelled, expenses by their date.
 */
object Analyze {
    private enum class Src { BILLS, PAYMENTS, ITEMS, CANCELS, EXPENSES }

    /** [time] is the row's moment (timestamptz); every source's alias `r` has an `outlet_id`. */
    private class Source(val from: String, val where: String, val time: String, val groups: Map<String, String>, val filters: Map<String, String>)
    private class Measure(val src: Src, val sql: String, val money: Boolean, val additive: Boolean = true)

    val ORDER_TYPES = listOf("DINE_IN", "TAKEAWAY", "DELIVERY", "SWIGGY", "ZOMATO", "EXPRESS")
    val MODES = listOf("CASH", "CARD", "UPI", "ONLINE", "CREDIT", "WALLET")
    val GROUPS = listOf("none", "day", "weekday", "hour", "month", "order_type", "payment_mode", "item", "category", "staff", "reason", "expense_head", "outlet")
    private val TIME_GROUPS = setOf("day", "weekday", "hour", "month")

    /** Time groups take the time zone as their one bound parameter (`?`). */
    private fun timeGroups(t: String): Map<String, String> {
        val ts = "($t AT TIME ZONE ?::text)"
        return mapOf("day" to "to_char($ts, 'YYYY-MM-DD')", "weekday" to "to_char($ts, 'ID') || ' ' || to_char($ts, 'Dy')",
            "hour" to "to_char($ts, 'HH24') || ':00'", "month" to "to_char($ts, 'YYYY-MM')", "outlet" to "o.name", "none" to "'total'")
    }
    private const val ITEM_NAME = "r.name || CASE WHEN r.variant_name <> '' THEN ' (' || r.variant_name || ')' ELSE '' END"
    private const val CATEGORY = "COALESCE((SELECT c.name FROM menu_items mi JOIN menu_categories c ON c.id = mi.category_id WHERE mi.id = r.menu_item_id), '(not on menu)')"
    private const val WAITER = "COALESCE((SELECT s.name FROM orders od JOIN staff s ON s.id = COALESCE(od.waiter_id, od.created_by) WHERE od.id = r.order_id), '-')"

    private val SOURCES: Map<Src, Source> = mapOf(
        Src.BILLS to Source("bills r", "r.status = 'PAID'", "r.created_at",
            timeGroups("r.created_at") + mapOf("order_type" to "r.order_type", "staff" to "COALESCE((SELECT s.name FROM staff s WHERE s.id = r.created_by), '-')"),
            mapOf("order_type" to "r.order_type = ?")),
        Src.PAYMENTS to Source("payments r JOIN bills b ON b.id = r.bill_id", "b.status = 'PAID'", "b.created_at",
            timeGroups("b.created_at") + mapOf("payment_mode" to "r.mode", "order_type" to "b.order_type"),
            mapOf("payment_mode" to "r.mode = ?", "order_type" to "b.order_type = ?")),
        Src.ITEMS to Source("order_items r JOIN bill_orders bo ON bo.order_id = r.order_id JOIN bills b ON b.id = bo.bill_id",
            "b.status = 'PAID' AND r.status = 'ACTIVE'", "b.created_at",
            timeGroups("b.created_at") + mapOf("item" to ITEM_NAME, "category" to CATEGORY, "order_type" to "b.order_type", "staff" to WAITER),
            mapOf("item" to "r.name ILIKE '%' || ? || '%'", "order_type" to "b.order_type = ?")),
        Src.CANCELS to Source("order_items r", "r.status = 'CANCELLED'", "r.cancelled_at",
            timeGroups("r.cancelled_at") + mapOf("item" to ITEM_NAME, "category" to CATEGORY, "reason" to "COALESCE(NULLIF(r.cancel_reason, ''), '-')",
                "staff" to "COALESCE((SELECT s.name FROM staff s WHERE s.id = r.cancelled_by), '-')"),
            mapOf("item" to "r.name ILIKE '%' || ? || '%'")),
        Src.EXPENSES to Source("expense_vouchers r", "NOT r.deleted", "r.spent_at",
            timeGroups("r.spent_at") + mapOf("payment_mode" to "r.mode", "expense_head" to "(SELECT h.name FROM expense_heads h WHERE h.id = r.head_id)"),
            mapOf("payment_mode" to "r.mode = ?")),
    )

    private val M: Map<String, Measure> = mapOf(
        "sales" to Measure(Src.BILLS, "SUM(r.total)", money = true),
        "bills" to Measure(Src.BILLS, "COUNT(*)", money = false),
        "avg_bill" to Measure(Src.BILLS, "SUM(r.total) / NULLIF(COUNT(*), 0)", money = true, additive = false),
        "discount" to Measure(Src.BILLS, "SUM(r.discount)", money = true),
        "gst" to Measure(Src.BILLS, "SUM(r.cgst + r.sgst + r.igst)", money = true),
        "payments" to Measure(Src.PAYMENTS, "SUM(r.amount)", money = true),
        "item_qty" to Measure(Src.ITEMS, "SUM(r.qty)", money = false),
        "item_sales" to Measure(Src.ITEMS, "SUM(CASE WHEN r.is_nc THEN 0 ELSE r.qty * r.unit_price END)", money = true),
        "nc_qty" to Measure(Src.ITEMS, "SUM(CASE WHEN r.is_nc THEN r.qty ELSE 0 END)", money = false),
        "cancelled_qty" to Measure(Src.CANCELS, "SUM(r.qty)", money = false),
        "cancelled_value" to Measure(Src.CANCELS, "SUM(r.qty * r.unit_price)", money = true),
        "expenses" to Measure(Src.EXPENSES, "SUM(r.amount)", money = true),
    )
    val MEASURES: Collection<String> get() = M.keys

    /** The statement for [a] and its bound values, in order. Internal for tests. */
    internal class Plan(val sql: String, val args: List<Any?>, val money: Boolean, val additive: Boolean)

    internal fun plan(a: JsonObject, outlets: List<UUID>, from: Instant, to: Instant, zone: String): Plan {
        val mName = a.s("measure") ?: throw ToolError("measure is required. One of: ${M.keys.joinToString()}")
        val m = M[mName] ?: throw ToolError("Unknown measure '$mName'. One of: ${M.keys.joinToString()}")
        val src = SOURCES.getValue(m.src)
        val g = a.s("group_by") ?: "none"
        val groupSql = src.groups[g] ?: throw ToolError("$mName cannot be grouped by '$g'. Choose one of: ${src.groups.keys.joinToString()}")
        val filterSql = ArrayList<String>(); val values = ArrayList<Any?>()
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
            append(" JOIN outlets o ON o.id = r.outlet_id WHERE r.outlet_id = ANY(?::uuid[]) AND ").append(src.where)
            append(" AND ").append(src.time).append(" BETWEEN ? AND ?")
            filterSql.forEach { append(" AND ").append(it) }
            if (g != "none") append(" GROUP BY 1")
            append(" ORDER BY ").append(order).append(" LIMIT 201")
        }
        val args = buildList<Any?> {
            repeat(groupSql.count { it == '?' }) { add(zone) }   // the time zone, once per use in the group expression
            add(AiTools.arr(outlets)); add(from); add(to); addAll(values)
        }
        return Plan(sql, args, m.money, m.additive)
    }

    suspend fun run(db: Db, ctx: AiCtx, outlets: List<UUID>, range: Pair<LocalDate, LocalDate>, a: JsonObject): JsonObject {
        val (f, t) = AiTools.millis(ctx, range.first, range.second)
        val p = plan(a, outlets, Instant.ofEpochMilli(f), Instant.ofEpochMilli(t), ctx.zone.id)
        val rows = try {
            db.tx(ctx.scope) {
                update("SET LOCAL statement_timeout = '5s'")
                query(p.sql, *p.args.toTypedArray()) { (it.getString(1) ?: "(none)") to (it.getObject(2)?.let { v -> (v as Number).toLong() }) }
            }
        } catch (e: java.sql.SQLException) {
            if (e.sqlState == "57014") throw ToolError("That query took too long. Use a shorter date range or a coarser grouping.")
            throw e
        }
        fun fmt(v: Long?) = when { v == null -> "—"; p.money -> Money.format(v); else -> v.toString() }
        return buildJsonObject {
            put("measure", a.s("measure")); put("group_by", a.s("group_by") ?: "none"); put("from", range.first.toString()); put("to", range.second.toString())
            putJsonArray("rows") { rows.take(200).forEach { (k, v) -> add(buildJsonObject { put("key", k); put("value", fmt(v)) }) } }
            if (rows.size > 200) put("truncated", "Only the first 200 groups are shown.")
            if (p.additive && rows.size in 2..200) put("total", fmt(rows.sumOf { it.second ?: 0L }))
            if (rows.isEmpty()) put("note", "Nothing found for this range and filters.")
        }
    }
}
