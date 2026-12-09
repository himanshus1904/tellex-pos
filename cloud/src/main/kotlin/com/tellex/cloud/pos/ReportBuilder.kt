package com.tellex.cloud.pos

import com.tellex.cloud.Db
import com.tellex.cloud.Scope
import com.tellex.cloud.Tx
import com.tellex.cloud.csvCell
import com.tellex.pos.cloudproto.DashMath
import com.tellex.pos.cloudproto.ReportCol
import com.tellex.pos.cloudproto.ReportCol.Companion.MONEY
import com.tellex.pos.cloudproto.ReportCol.Companion.NUMBER
import com.tellex.pos.cloudproto.ReportTable
import com.tellex.pos.cloudproto.ReportType
import com.tellex.pos.core.Bps
import com.tellex.pos.core.Money
import java.sql.ResultSet
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * The 25 reports, over one outlet or several and a date range. Bills count by the time they were made; payments,
 * cancellations, KOTs, stock and ledger lines by their own time. With several outlets, list reports gain an Outlet column
 * and summaries add the outlets up. Lists stop at [LIMIT] rows (flagged), so a year of bills cannot exhaust the server.
 */
class ReportBuilder(private val db: Db) {
    companion object { const val LIMIT = 5000 }

    private class Ctx(val tx: Tx, val outlets: List<UUID>, val names: Map<UUID, String>, val from: Instant, val to: Instant, val zone: ZoneId) {
        val multi get() = outlets.size > 1
        private val dt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(zone)
        private val d = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(zone)
        fun dt(rs: ResultSet, col: String) = rs.getTimestamp(col)?.toInstant()?.let { dt.format(it) }.orEmpty()
        fun date(rs: ResultSet, col: String) = rs.getTimestamp(col)?.toInstant()?.let { d.format(it) }.orEmpty()
        fun outlet(rs: ResultSet) = names[rs.getObject("outlet_id") as UUID].orEmpty()
    }

    private fun m(v: Long) = Money.plain(v)

    suspend fun run(scope: Scope, type: ReportType, outlets: List<UUID>, from: Long, to: Long): ReportTable = db.tx(scope) {
        require(outlets.isNotEmpty())
        val names = query("SELECT id, name FROM outlets WHERE id = ANY(?)", uuids(outlets)) { (it.getObject(1) as UUID) to it.getString(2) }.toMap()
        val zone = outletCfg(outlets.first()).zone
        val c = Ctx(this, outlets, names, Instant.ofEpochMilli(from), Instant.ofEpochMilli(to), zone)
        val t = c.build(type)
        ReportTable(type.name, type.label.en, t.cols, t.rows, t.totals, t.note, t.truncated, outlets.mapNotNull { names[it] }.joinToString(" + "), from, to)
    }

    /** CSV that opens cleanly in Excel: numbers stay numbers, text never runs as a formula. */
    fun csv(t: ReportTable): String = buildString {
        append(t.cols.joinToString(",") { csvCell(it.title) }).append("\r\n")
        (t.rows + listOfNotNull(t.totals)).forEach { r -> append(r.joinToString(",") { csvCell(it) }).append("\r\n") }
    }

    private class Out(val cols: List<ReportCol>, val rows: List<List<String>>, val totals: List<String>? = null, val note: String = "", val truncated: Boolean = false)

    /** Runs a list query with the row limit; [map] turns one row into cells. */
    private fun <T> Ctx.list(sql: String, vararg args: Any?, map: (ResultSet) -> T): Pair<List<T>, Boolean> {
        val r = tx.query("$sql LIMIT ${LIMIT + 1}", *args, map = map)
        return r.take(LIMIT) to (r.size > LIMIT)
    }

    private fun Ctx.withOutlet(cols: List<ReportCol>) = if (multi) listOf(ReportCol("Outlet")) + cols else cols
    private fun Ctx.withOutlet(rs: ResultSet, cells: List<String>) = if (multi) listOf(outlet(rs)) + cells else cells
    private fun Ctx.blank(totals: List<String>) = if (multi) listOf("TOTAL") + listOf("") + totals.drop(1) else totals

    private fun Ctx.build(type: ReportType): Out {
        val o = tx.uuids(outlets)
        val bills = "b.outlet_id = ANY(?) AND b.created_at >= ? AND b.created_at <= ?"
        return when (type) {
            ReportType.SALES_SUMMARY -> {
                class DayRow(val d: String, val n: Long, val gross: Long, val disc: Long, val tax: Long, val round: Long, val net: Long)
                val r = tx.query("""SELECT to_char(b.created_at AT TIME ZONE ?, 'YYYY-MM-DD'), COUNT(*), SUM(items_gross + charges), SUM(discount), SUM(cgst + sgst + igst),
                                           SUM(round_off), SUM(total)
                                    FROM bills b WHERE $bills AND b.status = 'PAID' GROUP BY 1 ORDER BY 1""", zone.id, o, from, to) {
                    DayRow(it.getString(1), it.getLong(2), it.getLong(3), it.getLong(4), it.getLong(5), it.getLong(6), it.getLong(7))
                }
                Out(listOf(ReportCol("Date"), ReportCol("Bills", NUMBER), ReportCol("Gross", MONEY), ReportCol("Discount", MONEY), ReportCol("Tax", MONEY),
                           ReportCol("Round off", MONEY), ReportCol("Net", MONEY)),
                    r.map { listOf(it.d, "${it.n}", m(it.gross), m(it.disc), m(it.tax), m(it.round), m(it.net)) },
                    listOf("TOTAL", "${r.sumOf { it.n }}", m(r.sumOf { it.gross }), m(r.sumOf { it.disc }), m(r.sumOf { it.tax }), m(r.sumOf { it.round }), m(r.sumOf { it.net })),
                    "Paid bills by the date they were made. Net = gross - discount + tax + round off.")
            }
            ReportType.ITEM_SALES, ReportType.CATEGORY_SALES -> {
                val byCat = type == ReportType.CATEGORY_SALES
                val key = if (byCat) "COALESCE(c.name, '-')" else "i.name || CASE WHEN i.variant_name <> '' THEN ' (' || i.variant_name || ')' ELSE '' END"
                val r = tx.query("""SELECT $key AS k, SUM(i.qty), SUM(CASE WHEN i.is_nc THEN 0 ELSE i.qty * i.unit_price END)
                                    FROM order_items i JOIN bill_orders bo ON bo.order_id = i.order_id JOIN bills b ON b.id = bo.bill_id
                                    LEFT JOIN menu_items mi ON mi.id = i.menu_item_id LEFT JOIN menu_categories c ON c.id = mi.category_id
                                    WHERE $bills AND b.status = 'PAID' AND i.status = 'ACTIVE' GROUP BY 1 ORDER BY 3 DESC, 2 DESC, 1""", o, from, to) {
                    Triple(it.getString(1), it.getLong(2), it.getLong(3))
                }
                Out(listOf(ReportCol(if (byCat) "Category" else "Item", weight = 2f), ReportCol("Qty", NUMBER), ReportCol("Amount", MONEY)),
                    r.map { listOf(it.first, "${it.second}", m(it.third)) }, listOf("TOTAL", "${r.sumOf { it.second }}", m(r.sumOf { it.third })),
                    "Amount before discount and tax. Free (NC) items count in quantity only.")
            }
            ReportType.PAYMENT_MODES -> {
                val r = tx.query("""SELECT p.mode, COUNT(DISTINCT p.bill_id), SUM(p.amount) FROM payments p JOIN bills b ON b.id = p.bill_id
                                    WHERE $bills AND b.status = 'PAID' GROUP BY p.mode ORDER BY 3 DESC""", o, from, to) { Triple(it.getString(1), it.getLong(2), it.getLong(3)) }
                Out(listOf(ReportCol("Mode"), ReportCol("Bills", NUMBER), ReportCol("Amount", MONEY)),
                    r.map { listOf(DashMath.modeLabel(it.first), "${it.second}", m(it.third)) }, listOf("TOTAL", "", m(r.sumOf { it.third })),
                    "A bill paid two ways counts under both modes.")
            }
            ReportType.ORDER_TYPES -> {
                val r = tx.query("SELECT order_type, COUNT(*), SUM(total) FROM bills b WHERE $bills AND b.status = 'PAID' GROUP BY 1 ORDER BY 3 DESC", o, from, to) {
                    Triple(it.getString(1), it.getLong(2), it.getLong(3))
                }
                Out(listOf(ReportCol("Type"), ReportCol("Bills", NUMBER), ReportCol("Amount", MONEY)),
                    r.map { listOf(DashMath.typeLabel(it.first), "${it.second}", m(it.third)) }, listOf("TOTAL", "${r.sumOf { it.second }}", m(r.sumOf { it.third })))
            }
            ReportType.AGGREGATOR -> {
                var sum = 0L
                val (r, more) = list("""SELECT b.outlet_id, b.order_type, b.created_at, b.bill_label, b.platform_ref, b.table_label, b.total FROM bills b
                                       WHERE $bills AND b.status = 'PAID' AND b.order_type IN ('SWIGGY', 'ZOMATO') ORDER BY b.order_type, b.created_at""", o, from, to) {
                    sum += it.getLong("total")
                    withOutlet(it, listOf(DashMath.typeLabel(it.getString("order_type")), dt(it, "created_at"), it.getString("bill_label"),
                        it.getString("platform_ref").ifBlank { it.getString("table_label") }, m(it.getLong("total"))))
                }
                Out(withOutlet(listOf(ReportCol("Platform"), ReportCol("Date"), ReportCol("Bill"), ReportCol("Order ID", weight = 1.5f), ReportCol("Amount", MONEY))),
                    r, blank(listOf("TOTAL", "", "${r.size} orders", "", m(sum))), truncated = more)
            }
            ReportType.PAID_BILLS, ReportType.VOID_BILLS -> {
                val void = type == ReportType.VOID_BILLS
                var sum = 0L
                val (r, more) = list("""SELECT b.outlet_id, b.bill_label, b.created_at, b.table_label, b.order_type, b.customer_name, b.total, b.void_reason, b.offline,
                                              COALESCE(s.name, '') AS void_by,
                                              (SELECT string_agg(p.mode, '+' ORDER BY p.mode) FROM payments p WHERE p.bill_id = b.id) AS modes
                                       FROM bills b LEFT JOIN staff s ON s.id = b.void_by WHERE $bills AND b.status = ? ORDER BY b.created_at""",
                    o, from, to, if (void) "VOID" else "PAID") {
                    sum += it.getLong("total")
                    val place = it.getString("table_label").ifBlank { DashMath.typeLabel(it.getString("order_type")) }
                    val label = it.getString("bill_label") + if (it.getBoolean("offline")) " (offline)" else ""
                    withOutlet(it, listOf(label, dt(it, "created_at"), place, it.getString("customer_name"), m(it.getLong("total"))) +
                        if (void) listOf(it.getString("void_reason"), it.getString("void_by")) else listOf(it.getString("modes").orEmpty()))
                }
                val cols = listOf(ReportCol("Bill"), ReportCol("Date", weight = 1.5f), ReportCol("Table/Type"), ReportCol("Customer"), ReportCol("Amount", MONEY)) +
                    if (void) listOf(ReportCol("Reason", weight = 1.5f), ReportCol("By")) else listOf(ReportCol("Paid by"))
                Out(withOutlet(cols), r, blank(listOf("TOTAL", "${r.size} bills", "", "", m(sum)) + if (void) listOf("", "") else listOf("")), truncated = more)
            }
            ReportType.WAITER_SALES -> {
                val r = tx.query("""SELECT COALESCE(s.name, '-'), COUNT(*), SUM(x.total) FROM (
                                        SELECT DISTINCT b.id, b.total, COALESCE(od.waiter_id, od.created_by) AS who FROM bills b
                                        JOIN bill_orders bo ON bo.bill_id = b.id JOIN orders od ON od.id = bo.order_id
                                        WHERE $bills AND b.status = 'PAID') x
                                    LEFT JOIN staff s ON s.id = x.who GROUP BY x.who, s.name ORDER BY 3 DESC""", o, from, to) { Triple(it.getString(1), it.getLong(2), it.getLong(3)) }
                Out(listOf(ReportCol("Staff"), ReportCol("Bills", NUMBER), ReportCol("Amount", MONEY)), r.map { listOf(it.first, "${it.second}", m(it.third)) },
                    note = "The waiter who took the order (else who opened it). A group bill counts once for each of its staff.")
            }
            ReportType.HOURLY -> {
                val r = tx.query("""SELECT EXTRACT(HOUR FROM b.created_at AT TIME ZONE ?)::int, COUNT(*), SUM(total) FROM bills b
                                    WHERE $bills AND b.status = 'PAID' GROUP BY 1 ORDER BY 1""", zone.id, o, from, to) { Triple(it.getInt(1), it.getLong(2), it.getLong(3)) }
                Out(listOf(ReportCol("Hour"), ReportCol("Bills", NUMBER), ReportCol("Amount", MONEY)),
                    r.map { listOf("%02d:00-%02d:00".format(it.first, (it.first + 1) % 24), "${it.second}", m(it.third)) },
                    listOf("TOTAL", "${r.sumOf { it.second }}", m(r.sumOf { it.third })))
            }
            ReportType.CANCELLED_ITEMS -> {
                var qty = 0L; var value = 0L
                val (r, more) = list("""SELECT i.outlet_id, i.cancelled_at, i.name, i.qty, i.qty * i.unit_price AS value, i.cancel_reason, COALESCE(s.name, '') AS by,
                                              COALESCE(t.name, od.type) AS place
                                       FROM order_items i JOIN orders od ON od.id = i.order_id LEFT JOIN staff s ON s.id = i.cancelled_by LEFT JOIN dining_tables t ON t.id = od.table_id
                                       WHERE i.outlet_id = ANY(?) AND i.status = 'CANCELLED' AND i.cancelled_at >= ? AND i.cancelled_at <= ? ORDER BY i.cancelled_at""", o, from, to) {
                    qty += it.getLong("qty"); value += it.getLong("value")
                    withOutlet(it, listOf(dt(it, "cancelled_at"), it.getString("name"), "${it.getLong("qty")}", m(it.getLong("value")), it.getString("cancel_reason"),
                        it.getString("by"), place(it.getString("place"))))
                }
                Out(withOutlet(listOf(ReportCol("Time", weight = 1.5f), ReportCol("Item", weight = 1.5f), ReportCol("Qty", NUMBER), ReportCol("Value", MONEY),
                    ReportCol("Reason", weight = 1.5f), ReportCol("By"), ReportCol("Table"))), r, blank(listOf("TOTAL", "", "$qty", m(value), "", "", "")), truncated = more)
            }
            ReportType.CANCELLED_KOTS, ReportType.DELETED_KOTS, ReportType.NC_KOTS -> {
                val where = when (type) { ReportType.CANCELLED_KOTS -> "k.status = 'CANCELLED'"; ReportType.DELETED_KOTS -> "k.status = 'DELETED'"; else -> "k.is_nc" }
                var value = 0L
                val (r, more) = list("""SELECT k.outlet_id, k.kot_no, k.created_at, COALESCE(t.name, od.type) AS place,
                                              (SELECT string_agg(i.qty || 'x ' || i.name, ', ' ORDER BY i.line_seq) FROM order_items i WHERE i.kot_id = k.id) AS items,
                                              (SELECT COALESCE(SUM(i.qty * i.unit_price), 0) FROM order_items i WHERE i.kot_id = k.id) AS value,
                                              CASE WHEN k.is_nc THEN k.nc_reason ELSE k.reason END AS why, COALESCE(a.name, c.name, '') AS by
                                       FROM kots k JOIN orders od ON od.id = k.order_id LEFT JOIN dining_tables t ON t.id = od.table_id
                                       LEFT JOIN staff a ON a.id = k.approver_id LEFT JOIN staff c ON c.id = k.created_by
                                       WHERE k.outlet_id = ANY(?) AND $where AND k.created_at >= ? AND k.created_at <= ? ORDER BY k.created_at""", o, from, to) {
                    value += it.getLong("value")
                    withOutlet(it, listOf("${it.getLong("kot_no")}", dt(it, "created_at"), place(it.getString("place")), it.getString("items").orEmpty(),
                        m(it.getLong("value")), it.getString("why"), it.getString("by")))
                }
                Out(withOutlet(listOf(ReportCol("KOT", NUMBER), ReportCol("Time", weight = 1.5f), ReportCol("Table"), ReportCol("Items", weight = 2.5f), ReportCol("Value", MONEY),
                    ReportCol("Reason", weight = 1.5f), ReportCol("Approved by"))), r, blank(listOf("TOTAL", "${r.size} KOTs", "", "", m(value), "", "")), truncated = more)
            }
            ReportType.DISCOUNTS -> {
                var sum = 0L
                val (r, more) = list("""SELECT b.outlet_id, b.bill_label, b.created_at, b.discount_label, b.discount, b.discount_reason, COALESCE(s.name, '') AS cashier
                                       FROM bills b LEFT JOIN staff s ON s.id = b.created_by WHERE $bills AND b.status = 'PAID' AND b.discount > 0 ORDER BY b.created_at""", o, from, to) {
                    sum += it.getLong("discount")
                    withOutlet(it, listOf(it.getString("bill_label"), dt(it, "created_at"), it.getString("discount_label"), m(it.getLong("discount")),
                        it.getString("discount_reason"), it.getString("cashier")))
                }
                Out(withOutlet(listOf(ReportCol("Bill"), ReportCol("Date", weight = 1.5f), ReportCol("Discount"), ReportCol("Amount", MONEY), ReportCol("Reason", weight = 1.5f),
                    ReportCol("Cashier"))), r, blank(listOf("TOTAL", "${r.size} bills", "", m(sum), "", "")), truncated = more)
            }
            ReportType.TAX -> {
                class TaxRow(val kind: String, val bps: Int, val taxable: Long, val cgst: Long, val sgst: Long, val igst: Long)
                val r = tx.query("""SELECT CASE WHEN b.customer_gstin <> '' THEN 'B2B' ELSE 'B2C' END, (t->>'taxBps')::int,
                                           SUM((t->>'taxable')::bigint), SUM((t->>'cgst')::bigint), SUM((t->>'sgst')::bigint), SUM((t->>'igst')::bigint)
                                    FROM bills b, jsonb_array_elements(b.tax_rows) t WHERE $bills AND b.status = 'PAID' GROUP BY 1, 2 ORDER BY 1 DESC, 2""", o, from, to) {
                    TaxRow(it.getString(1), it.getInt(2), it.getLong(3), it.getLong(4), it.getLong(5), it.getLong(6))
                }
                val n = tx.long("SELECT COUNT(*) FROM bills b WHERE $bills AND b.status = 'PAID'", o, from, to)
                Out(listOf(ReportCol("Type / GST rate", weight = 1.5f), ReportCol("Taxable", MONEY), ReportCol("CGST", MONEY), ReportCol("SGST", MONEY), ReportCol("IGST", MONEY), ReportCol("Total tax", MONEY)),
                    r.map { listOf("${it.kind} ${Bps.format(it.bps)}", m(it.taxable), m(it.cgst), m(it.sgst), m(it.igst), m(it.cgst + it.sgst + it.igst)) },
                    listOf("TOTAL", m(r.sumOf { it.taxable }), m(r.sumOf { it.cgst }), m(r.sumOf { it.sgst }), m(r.sumOf { it.igst }), m(r.sumOf { it.cgst + it.sgst + it.igst })),
                    "$n paid bills. B2B = bills with the customer's GSTIN. Restaurant service SAC 996331.")
            }
            ReportType.DAY_BOOK -> {
                val names = accountNames()
                var dr = 0L; var cr = 0L
                val (r, more) = list("""SELECT outlet_id, at, narration, account, debit, credit FROM ledger_entries
                                       WHERE outlet_id = ANY(?) AND at >= ? AND at <= ? ORDER BY at, id""", o, from, to) {
                    dr += it.getLong("debit"); cr += it.getLong("credit")
                    withOutlet(it, listOf(dt(it, "at"), it.getString("narration"), names(it.getString("account")),
                        it.getLong("debit").takeIf { v -> v != 0L }?.let(::m).orEmpty(), it.getLong("credit").takeIf { v -> v != 0L }?.let(::m).orEmpty()))
                }
                Out(withOutlet(listOf(ReportCol("Date", weight = 1.5f), ReportCol("Particulars", weight = 2f), ReportCol("Account", weight = 1.5f), ReportCol("Debit", MONEY), ReportCol("Credit", MONEY))),
                    r, blank(listOf("TOTAL", "", "", m(dr), m(cr))), truncated = more)
            }
            ReportType.TRIAL_BALANCE -> {
                val names = accountNames()
                class BalRow(val acc: String, val open: Long, val dr: Long, val cr: Long)
                val r = tx.query("""SELECT account, SUM(CASE WHEN at < ? THEN debit - credit ELSE 0 END), SUM(CASE WHEN at >= ? THEN debit ELSE 0 END),
                                           SUM(CASE WHEN at >= ? THEN credit ELSE 0 END)
                                    FROM ledger_entries WHERE outlet_id = ANY(?) AND at <= ? GROUP BY account ORDER BY account""", from, from, from, o, to) {
                    BalRow(it.getString(1), it.getLong(2), it.getLong(3), it.getLong(4))
                }.sortedBy { names(it.acc).lowercase() }
                Out(listOf(ReportCol("Account", weight = 2f), ReportCol("Opening", MONEY), ReportCol("Debit", MONEY), ReportCol("Credit", MONEY), ReportCol("Closing", MONEY)),
                    r.map { listOf(names(it.acc), m(it.open), m(it.dr), m(it.cr), m(it.open + it.dr - it.cr)) },
                    listOf("TOTAL", m(r.sumOf { it.open }), m(r.sumOf { it.dr }), m(r.sumOf { it.cr }), m(r.sumOf { it.open + it.dr - it.cr })),
                    "Positive = debit balance (money with you, or owed to you). The totals of a balanced book are zero.")
            }
            ReportType.CREDITORS -> {
                var due = 0L
                val (r, more) = list("""SELECT a.outlet_id, c.name, c.phone, a.credit_limit, a.outstanding FROM customer_accounts a JOIN customers c ON c.id = a.customer_id
                                       WHERE a.outlet_id = ANY(?) AND a.outstanding <> 0 ORDER BY a.outstanding DESC, c.name""", o) {
                    due += it.getLong("outstanding")
                    withOutlet(it, listOf(it.getString("name"), it.getString("phone"), if (it.getLong("credit_limit") == 0L) "No limit" else m(it.getLong("credit_limit")), m(it.getLong("outstanding"))))
                }
                Out(withOutlet(listOf(ReportCol("Customer", weight = 1.5f), ReportCol("Mobile"), ReportCol("Limit"), ReportCol("Due", MONEY))), r,
                    blank(listOf("TOTAL", "", "", m(due))), "As of now (not filtered by the dates).", more)
            }
            ReportType.EXPENSES -> {
                var sum = 0L
                val (r, more) = list("""SELECT v.outlet_id, v.spent_at, v.voucher_no, h.name AS head, v.paid_to, v.mode, v.amount, v.note FROM expense_vouchers v
                                       JOIN expense_heads h ON h.id = v.head_id WHERE v.outlet_id = ANY(?) AND NOT v.deleted AND v.spent_at >= ? AND v.spent_at <= ?
                                       ORDER BY v.spent_at, v.voucher_no""", o, from, to) {
                    sum += it.getLong("amount")
                    withOutlet(it, listOf(date(it, "spent_at"), "${it.getLong("voucher_no")}", it.getString("head"), it.getString("paid_to"), it.getString("mode"),
                        m(it.getLong("amount")), it.getString("note")))
                }
                Out(withOutlet(listOf(ReportCol("Date"), ReportCol("No", NUMBER), ReportCol("Head"), ReportCol("Paid to"), ReportCol("Mode"), ReportCol("Amount", MONEY),
                    ReportCol("Note", weight = 1.5f))), r, blank(listOf("TOTAL", "", "", "", "", m(sum), "")), truncated = more)
            }
            ReportType.DELIVERY_COLLECTION -> {
                class RiderRow(val name: String, val n: Long, val value: Long, val cash: Long)
                val r = tx.query("""SELECT d.name, COUNT(*), SUM(b.total), SUM((SELECT COALESCE(SUM(p.amount), 0) FROM payments p WHERE p.bill_id = b.id AND p.mode = 'CASH'))
                                    FROM bills b JOIN delivery_persons d ON d.id = b.delivery_person_id WHERE $bills AND b.status = 'PAID'
                                    GROUP BY d.id, d.name ORDER BY 3 DESC""", o, from, to) { RiderRow(it.getString(1), it.getLong(2), it.getLong(3), it.getLong(4)) }
                Out(listOf(ReportCol("Delivery person", weight = 1.5f), ReportCol("Orders", NUMBER), ReportCol("Bill value", MONEY), ReportCol("Cash collected", MONEY)),
                    r.map { listOf(it.name, "${it.n}", m(it.value), m(it.cash)) },
                    listOf("TOTAL", "${r.sumOf { it.n }}", m(r.sumOf { it.value }), m(r.sumOf { it.cash })))
            }
            ReportType.STOCK_CURRENT -> {
                val (r, more) = list("""SELECT s.outlet_id, mi.code, mi.name, s.stock_qty, mi.low_stock_alert FROM menu_items mi
                                       JOIN outlet_item_settings s ON s.item_id = mi.id AND s.outlet_id = ANY(?)
                                       WHERE mi.track_stock AND mi.active AND NOT s.hidden ORDER BY s.stock_qty, mi.name""", o) {
                    val q = it.getLong("stock_qty")
                    withOutlet(it, listOf(it.getString("code"), it.getString("name"), "$q", if (q <= 0) "OUT" else if (q <= it.getLong("low_stock_alert")) "LOW" else "OK"))
                }
                Out(withOutlet(listOf(ReportCol("Code"), ReportCol("Item", weight = 2f), ReportCol("Stock", NUMBER), ReportCol("Status"))), r,
                    note = "Items with stock tracking on. As of now (not filtered by the dates).", truncated = more)
            }
            ReportType.STOCK_IN, ReportType.STOCK_OUT -> {
                val cond = if (type == ReportType.STOCK_IN) "t.qty > 0" else "t.qty < 0"
                var qty = 0L
                val (r, more) = list("""SELECT t.outlet_id, t.created_at, mi.name, t.type, t.qty, t.reason, COALESCE(s.name, '') AS by FROM stock_txns t
                                       JOIN menu_items mi ON mi.id = t.item_id LEFT JOIN staff s ON s.id = t.created_by
                                       WHERE t.outlet_id = ANY(?) AND $cond AND t.created_at >= ? AND t.created_at <= ? ORDER BY t.created_at""", o, from, to) {
                    qty += it.getLong("qty")
                    withOutlet(it, listOf(dt(it, "created_at"), it.getString("name"), it.getString("type"), "${it.getLong("qty")}", it.getString("reason"), it.getString("by")))
                }
                Out(withOutlet(listOf(ReportCol("Time", weight = 1.5f), ReportCol("Item", weight = 1.5f), ReportCol("Type"), ReportCol("Qty", NUMBER), ReportCol("Reason / bill", weight = 1.5f),
                    ReportCol("By"))), r, blank(listOf("TOTAL", "", "", "$qty", "", "")), truncated = more)
            }
            ReportType.AUDIT -> {
                val (r, more) = list("""SELECT outlet_id, at, actor_name, approver_name, action, entity, entity_id, details FROM cloud_audit
                                       WHERE outlet_id = ANY(?) AND at >= ? AND at <= ? ORDER BY at DESC, id DESC""", o, from, to) {
                    val rec = it.getString("entity")?.takeIf { e -> e.isNotBlank() }?.let { e -> "$e#${it.getString("entity_id").orEmpty().take(8)}" }.orEmpty()
                    withOutlet(it, listOf(dt(it, "at"), it.getString("actor_name").orEmpty(), it.getString("approver_name").orEmpty(), it.getString("action"), rec,
                        it.getString("details").orEmpty()))
                }
                Out(withOutlet(listOf(ReportCol("Time", weight = 1.5f), ReportCol("By"), ReportCol("Approved by"), ReportCol("Action", weight = 1.3f), ReportCol("Record"),
                    ReportCol("Details", weight = 3f))), r, note = "Newest first.", truncated = more)
            }
        }
    }

    private fun place(raw: String) = if (raw.isNotEmpty() && raw.all { it.isUpperCase() || it == '_' }) DashMath.typeLabel(raw) else raw

    /** Ledger account keys (Customer:<id>, Expense:<id>, Online:SWIGGY) as readable names. */
    private fun Ctx.accountNames(): (String) -> String {
        val cust = tx.query("SELECT DISTINCT c.id, c.name FROM customers c JOIN customer_accounts a ON a.customer_id = c.id WHERE a.outlet_id = ANY(?)", tx.uuids(outlets)) {
            it.getObject(1).toString() to it.getString(2)
        }.toMap()
        val heads = tx.query("SELECT h.id, h.name FROM expense_heads h JOIN outlets o ON o.business_id = h.business_id WHERE o.id = ANY(?)", tx.uuids(outlets)) {
            it.getObject(1).toString() to it.getString(2)
        }.toMap()
        return { a ->
            when {
                a.startsWith("Customer:") -> "Customer: " + (cust[a.removePrefix("Customer:")] ?: "removed")
                a.startsWith("Expense:") -> "Expense: " + (heads[a.removePrefix("Expense:")] ?: "removed")
                a.startsWith("Online:") -> "Online - " + DashMath.typeLabel(a.removePrefix("Online:"))
                else -> a
            }
        }
    }
}
