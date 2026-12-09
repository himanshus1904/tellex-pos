package com.tellex.pos.data.repo

import com.tellex.pos.core.Bps
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.domain.Accounts
import com.tellex.pos.domain.model.TaxRowDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

enum class ColType { TEXT, MONEY, NUMBER }
data class ReportCol(val title: String, val type: ColType = ColType.TEXT, val weight: Float = 1f)
data class ReportTable(val title: String, val cols: List<ReportCol>, val rows: List<List<String>>, val totals: List<String>? = null, val note: String = "")

enum class ReportGroup(val label: L) { SALES(L("Sales (POS)", "बिक्री (POS)")), CONTROL(L("Cancellations & Free", "रद्द और फ्री")), ACCOUNTS(L("Accounts & Tax", "हिसाब और टैक्स")), STOCK(L("Stock & Others", "स्टॉक और अन्य")) }

enum class ReportType(val group: ReportGroup, val label: L) {
    SALES_SUMMARY(ReportGroup.SALES, L("Overall sales (day-wise)", "कुल बिक्री (दिन अनुसार)")),
    ITEM_SALES(ReportGroup.SALES, L("Item-wise sales", "आइटम अनुसार बिक्री")),
    CATEGORY_SALES(ReportGroup.SALES, L("Category-wise sales", "कैटेगरी अनुसार बिक्री")),
    PAYMENT_MODES(ReportGroup.SALES, L("Payment mode summary", "भुगतान तरीका सारांश")),
    ORDER_TYPES(ReportGroup.SALES, L("Dine-in / Parcel / Delivery / Online", "डाइन-इन / पार्सल / डिलीवरी / ऑनलाइन")),
    AGGREGATOR(ReportGroup.SALES, L("Swiggy / Zomato settlement", "स्विगी / ज़ोमैटो हिसाब")),
    PAID_BILLS(ReportGroup.SALES, L("Paid bills", "भुगतान हुए बिल")),
    WAITER_SALES(ReportGroup.SALES, L("Staff-wise sales", "स्टाफ अनुसार बिक्री")),
    HOURLY(ReportGroup.SALES, L("Hourly sales", "घंटे अनुसार बिक्री")),
    VOID_BILLS(ReportGroup.CONTROL, L("Cancelled / deleted bills", "रद्द / हटाए गए बिल")),
    CANCELLED_ITEMS(ReportGroup.CONTROL, L("Cancelled items", "रद्द आइटम")),
    CANCELLED_KOTS(ReportGroup.CONTROL, L("Cancelled KOTs", "रद्द KOT")),
    DELETED_KOTS(ReportGroup.CONTROL, L("Deleted KOTs", "हटाए गए KOT")),
    NC_KOTS(ReportGroup.CONTROL, L("Non-chargeable (free) KOTs", "फ्री (NC) KOT")),
    DISCOUNTS(ReportGroup.CONTROL, L("Discounts given", "दी गई छूट")),
    TAX(ReportGroup.ACCOUNTS, L("GST tax report", "GST टैक्स रिपोर्ट")),
    DAY_BOOK(ReportGroup.ACCOUNTS, L("General day book", "दैनिक बही (डे बुक)")),
    TRIAL_BALANCE(ReportGroup.ACCOUNTS, L("General ledger (account balances)", "खाता बही (बैलेंस)")),
    CREDITORS(ReportGroup.ACCOUNTS, L("Credit customers outstanding", "उधार ग्राहक बकाया")),
    EXPENSES(ReportGroup.ACCOUNTS, L("Expenses report", "खर्च रिपोर्ट")),
    DELIVERY_COLLECTION(ReportGroup.STOCK, L("Delivery person collections", "डिलीवरी बॉय कलेक्शन")),
    STOCK_CURRENT(ReportGroup.STOCK, L("Current stock", "मौजूदा स्टॉक")),
    STOCK_IN(ReportGroup.STOCK, L("Stock in report", "स्टॉक आवक रिपोर्ट")),
    STOCK_OUT(ReportGroup.STOCK, L("Stock out report", "स्टॉक जावक रिपोर्ट")),
    AUDIT(ReportGroup.STOCK, L("Activity log (audit)", "गतिविधि लॉग (ऑडिट)")),
}

@Singleton
class ReportRepository @Inject constructor(private val db: AppDatabase) {
    private val json = Json { ignoreUnknownKeys = true }

    private fun rows(sql: String, vararg args: Any): List<List<Any?>> = db.query(sql, args).use { c ->
        val out = ArrayList<List<Any?>>()
        while (c.moveToNext()) out += (0 until c.columnCount).map { i ->
            when (c.getType(i)) {
                android.database.Cursor.FIELD_TYPE_NULL -> null
                android.database.Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                android.database.Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                else -> c.getString(i)
            }
        }
        out
    }

    private fun m(v: Any?) = Money.plain((v as? Long) ?: 0L)
    private fun n(v: Any?) = ((v as? Long) ?: 0L).toString()
    private fun s(v: Any?) = v?.toString() ?: ""
    private fun sumCol(rs: List<List<Any?>>, i: Int) = rs.sumOf { (it[i] as? Long) ?: 0L }

    suspend fun run(type: ReportType, from: Long, to: Long): ReportTable = withContext(Dispatchers.IO) {
        val title = type.label.en
        when (type) {
            ReportType.SALES_SUMMARY -> {
                val r = rows("SELECT date(createdAt/1000,'unixepoch','localtime') d, COUNT(*), SUM(itemsGross+charges), SUM(discount), SUM(cgst+sgst+igst), SUM(total) FROM bills WHERE status='PAID' AND createdAt BETWEEN ? AND ? GROUP BY d ORDER BY d", from, to)
                ReportTable(title, listOf(ReportCol("Date"), ReportCol("Bills", ColType.NUMBER), ReportCol("Gross", ColType.MONEY), ReportCol("Discount", ColType.MONEY), ReportCol("Tax", ColType.MONEY), ReportCol("Net", ColType.MONEY)),
                    r.map { listOf(s(it[0]), n(it[1]), m(it[2]), m(it[3]), m(it[4]), m(it[5])) },
                    listOf("TOTAL", sumCol(r, 1).toString(), Money.plain(sumCol(r, 2)), Money.plain(sumCol(r, 3)), Money.plain(sumCol(r, 4)), Money.plain(sumCol(r, 5))))
            }
            ReportType.ITEM_SALES, ReportType.CATEGORY_SALES -> {
                val byCat = type == ReportType.CATEGORY_SALES
                val sql = if (byCat) """SELECT COALESCE(c.name,'-'), SUM(i.qty), SUM(CASE WHEN i.isNc=0 THEN i.qty*i.unitPrice ELSE 0 END) FROM order_items i
                        JOIN bill_orders bo ON bo.orderId = i.orderId JOIN bills b ON b.id = bo.billId LEFT JOIN menu_items mi ON mi.id = i.menuItemId LEFT JOIN categories c ON c.id = mi.categoryId
                        WHERE b.status='PAID' AND i.status='ACTIVE' AND b.createdAt BETWEEN ? AND ? GROUP BY c.id ORDER BY 3 DESC"""
                else """SELECT i.name, SUM(i.qty), SUM(CASE WHEN i.isNc=0 THEN i.qty*i.unitPrice ELSE 0 END) FROM order_items i
                        JOIN bill_orders bo ON bo.orderId = i.orderId JOIN bills b ON b.id = bo.billId
                        WHERE b.status='PAID' AND i.status='ACTIVE' AND b.createdAt BETWEEN ? AND ? GROUP BY i.menuItemId, i.name ORDER BY 3 DESC"""
                val r = rows(sql, from, to)
                ReportTable(title, listOf(ReportCol(if (byCat) "Category" else "Item", weight = 2f), ReportCol("Qty", ColType.NUMBER), ReportCol("Amount", ColType.MONEY)),
                    r.map { listOf(s(it[0]), n(it[1]), m(it[2])) }, listOf("TOTAL", sumCol(r, 1).toString(), Money.plain(sumCol(r, 2))), "Amount before discount & tax")
            }
            ReportType.PAYMENT_MODES -> {
                val r = rows("SELECT p.mode, COUNT(DISTINCT p.billId), SUM(p.amount) FROM payments p JOIN bills b ON b.id=p.billId WHERE b.status='PAID' AND p.createdAt BETWEEN ? AND ? GROUP BY p.mode ORDER BY 3 DESC", from, to)
                ReportTable(title, listOf(ReportCol("Mode"), ReportCol("Bills", ColType.NUMBER), ReportCol("Amount", ColType.MONEY)), r.map { listOf(s(it[0]), n(it[1]), m(it[2])) }, listOf("TOTAL", "", Money.plain(sumCol(r, 2))))
            }
            ReportType.ORDER_TYPES -> {
                val r = rows("SELECT orderType, COUNT(*), SUM(total) FROM bills WHERE status='PAID' AND createdAt BETWEEN ? AND ? GROUP BY orderType ORDER BY 3 DESC", from, to)
                ReportTable(title, listOf(ReportCol("Type"), ReportCol("Bills", ColType.NUMBER), ReportCol("Amount", ColType.MONEY)), r.map { listOf(s(it[0]), n(it[1]), m(it[2])) }, listOf("TOTAL", sumCol(r, 1).toString(), Money.plain(sumCol(r, 2))))
            }
            ReportType.AGGREGATOR -> {
                val r = rows("SELECT orderType, createdAt, billLabel, CASE WHEN platformRef != '' THEN platformRef ELSE tableLabel END, total FROM bills WHERE status='PAID' AND orderType IN ('SWIGGY','ZOMATO') AND createdAt BETWEEN ? AND ? ORDER BY orderType, createdAt", from, to)
                ReportTable(title, listOf(ReportCol("Platform"), ReportCol("Date"), ReportCol("Bill"), ReportCol("Order ID", weight = 1.5f), ReportCol("Amount", ColType.MONEY)),
                    r.map { listOf(s(it[0]), TimeUtil.dateTime(it[1] as Long), s(it[2]), s(it[3]), m(it[4])) }, listOf("TOTAL", "", "${r.size} orders", "", Money.plain(sumCol(r, 4))))
            }
            ReportType.PAID_BILLS, ReportType.VOID_BILLS -> {
                val void = type == ReportType.VOID_BILLS
                val r = rows("SELECT billLabel, createdAt, tableLabel, customerName, total, voidReason, (SELECT name FROM users WHERE id = b.voidBy) FROM bills b WHERE status = ? AND createdAt BETWEEN ? AND ? ORDER BY createdAt", if (void) "VOID" else "PAID", from, to)
                val cols = mutableListOf(ReportCol("Bill"), ReportCol("Date", weight = 1.5f), ReportCol("Table/Type"), ReportCol("Customer"), ReportCol("Amount", ColType.MONEY))
                if (void) { cols += ReportCol("Reason", weight = 1.5f); cols += ReportCol("By") }
                ReportTable(title, cols, r.map { listOf(s(it[0]), TimeUtil.dateTime(it[1] as Long), s(it[2]), s(it[3]), m(it[4])) + if (void) listOf(s(it[5]), s(it[6])) else emptyList() },
                    listOf("TOTAL", "${r.size} bills", "", "", Money.plain(sumCol(r, 4))) + if (void) listOf("", "") else emptyList())
            }
            ReportType.WAITER_SALES -> {
                val r = rows("""SELECT COALESCE(u.name,'-'), COUNT(DISTINCT b.id), SUM(b.total) FROM bills b JOIN bill_orders bo ON bo.billId=b.id JOIN orders o ON o.id=bo.orderId LEFT JOIN users u ON u.id = o.waiterId
                    WHERE b.status='PAID' AND b.createdAt BETWEEN ? AND ? GROUP BY o.waiterId ORDER BY 3 DESC""", from, to)
                ReportTable(title, listOf(ReportCol("Staff"), ReportCol("Bills", ColType.NUMBER), ReportCol("Amount", ColType.MONEY)), r.map { listOf(s(it[0]), n(it[1]), m(it[2])) }, note = "Group bills count once per staff")
            }
            ReportType.HOURLY -> {
                val r = rows("SELECT strftime('%H', createdAt/1000, 'unixepoch', 'localtime') h, COUNT(*), SUM(total) FROM bills WHERE status='PAID' AND createdAt BETWEEN ? AND ? GROUP BY h ORDER BY h", from, to)
                ReportTable(title, listOf(ReportCol("Hour"), ReportCol("Bills", ColType.NUMBER), ReportCol("Amount", ColType.MONEY)), r.map { val h = s(it[0]).toIntOrNull() ?: 0; listOf("%02d:00-%02d:00".format(h, (h + 1) % 24), n(it[1]), m(it[2])) }, listOf("TOTAL", sumCol(r, 1).toString(), Money.plain(sumCol(r, 2))))
            }
            ReportType.CANCELLED_ITEMS -> {
                val r = rows("""SELECT i.cancelledAt, i.name, i.qty, i.qty*i.unitPrice, i.cancelReason, (SELECT name FROM users WHERE id=i.cancelledBy), COALESCE((SELECT name FROM dining_tables WHERE id=o.tableId), o.type)
                    FROM order_items i JOIN orders o ON o.id = i.orderId WHERE i.status='CANCELLED' AND i.cancelledAt BETWEEN ? AND ? ORDER BY i.cancelledAt""", from, to)
                ReportTable(title, listOf(ReportCol("Time", weight = 1.5f), ReportCol("Item", weight = 1.5f), ReportCol("Qty", ColType.NUMBER), ReportCol("Value", ColType.MONEY), ReportCol("Reason", weight = 1.5f), ReportCol("By"), ReportCol("Table")),
                    r.map { listOf(TimeUtil.dateTime((it[0] as? Long) ?: 0), s(it[1]), n(it[2]), m(it[3]), s(it[4]), s(it[5]), s(it[6])) }, listOf("TOTAL", "", sumCol(r, 2).toString(), Money.plain(sumCol(r, 3)), "", "", ""))
            }
            ReportType.CANCELLED_KOTS, ReportType.DELETED_KOTS, ReportType.NC_KOTS -> {
                val where = when (type) { ReportType.CANCELLED_KOTS -> "k.status='CANCELLED'"; ReportType.DELETED_KOTS -> "k.status='DELETED'"; else -> "k.isNc=1" }
                val r = rows("""SELECT k.kotNo, k.createdAt, COALESCE((SELECT name FROM dining_tables WHERE id=o.tableId), o.type),
                    (SELECT GROUP_CONCAT(qty || 'x ' || name, ', ') FROM order_items WHERE kotId = k.id),
                    (SELECT SUM(qty*unitPrice) FROM order_items WHERE kotId = k.id), CASE WHEN k.isNc=1 THEN k.ncReason ELSE k.reason END,
                    (SELECT name FROM users WHERE id = COALESCE(k.actorId, k.createdBy))
                    FROM kots k JOIN orders o ON o.id = k.orderId WHERE $where AND k.createdAt BETWEEN ? AND ? ORDER BY k.createdAt""", from, to)
                ReportTable(title, listOf(ReportCol("KOT", ColType.NUMBER), ReportCol("Time", weight = 1.5f), ReportCol("Table"), ReportCol("Items", weight = 2.5f), ReportCol("Value", ColType.MONEY), ReportCol("Reason", weight = 1.5f), ReportCol("Approved by")),
                    r.map { listOf(n(it[0]), TimeUtil.dateTime(it[1] as Long), s(it[2]), s(it[3]), m(it[4]), s(it[5]), s(it[6])) }, listOf("TOTAL", "${r.size}", "", "", Money.plain(sumCol(r, 4)), "", ""))
            }
            ReportType.DISCOUNTS -> {
                val r = rows("SELECT billLabel, createdAt, discountLabel, discount, discountReason, (SELECT name FROM users WHERE id=b.createdBy) FROM bills b WHERE status='PAID' AND discount > 0 AND createdAt BETWEEN ? AND ? ORDER BY createdAt", from, to)
                ReportTable(title, listOf(ReportCol("Bill"), ReportCol("Date", weight = 1.5f), ReportCol("%"), ReportCol("Discount", ColType.MONEY), ReportCol("Reason", weight = 1.5f), ReportCol("Cashier")),
                    r.map { listOf(s(it[0]), TimeUtil.dateTime(it[1] as Long), s(it[2]), m(it[3]), s(it[4]), s(it[5])) }, listOf("TOTAL", "", "", Money.plain(sumCol(r, 3)), "", ""))
            }
            ReportType.TAX -> {
                val r = rows("SELECT taxRowsJson, customerGstin FROM bills WHERE status='PAID' AND createdAt BETWEEN ? AND ?", from, to)
                data class Acc(var taxable: Long = 0, var cgst: Long = 0, var sgst: Long = 0, var igst: Long = 0)
                val map = sortedMapOf<String, Acc>()
                r.forEach { row ->
                    val b2b = s(row[1]).isNotBlank()
                    json.decodeFromString<List<TaxRowDto>>(s(row[0])).forEach { t ->
                        val a = map.getOrPut("${if (b2b) "B2B" else "B2C"} ${Bps.format(t.taxBps)}") { Acc() }
                        a.taxable += t.taxable; a.cgst += t.cgst; a.sgst += t.sgst; a.igst += t.igst
                    }
                }
                val list = map.entries.toList()
                ReportTable(title, listOf(ReportCol("Type / GST rate", weight = 1.5f), ReportCol("Taxable", ColType.MONEY), ReportCol("CGST", ColType.MONEY), ReportCol("SGST", ColType.MONEY), ReportCol("IGST", ColType.MONEY), ReportCol("Total tax", ColType.MONEY)),
                    list.map { (k, a) -> listOf(k, Money.plain(a.taxable), Money.plain(a.cgst), Money.plain(a.sgst), Money.plain(a.igst), Money.plain(a.cgst + a.sgst + a.igst)) },
                    listOf("TOTAL", Money.plain(list.sumOf { it.value.taxable }), Money.plain(list.sumOf { it.value.cgst }), Money.plain(list.sumOf { it.value.sgst }), Money.plain(list.sumOf { it.value.igst }), Money.plain(list.sumOf { it.value.cgst + it.value.sgst + it.value.igst })),
                    "${r.size} paid bills. Charges are taxed at the default rate. SAC 996331.")
            }
            ReportType.DAY_BOOK -> {
                val names = accountNames()
                val r = rows("SELECT date, narration, account, debit, credit FROM ledger_entries WHERE date BETWEEN ? AND ? ORDER BY date, id", from, to)
                ReportTable(title, listOf(ReportCol("Date", weight = 1.5f), ReportCol("Particulars", weight = 2f), ReportCol("Account", weight = 1.5f), ReportCol("Debit", ColType.MONEY), ReportCol("Credit", ColType.MONEY)),
                    r.map { listOf(TimeUtil.dateTime(it[0] as Long), s(it[1]), names(s(it[2])), if ((it[3] as Long) == 0L) "" else m(it[3]), if ((it[4] as Long) == 0L) "" else m(it[4])) },
                    listOf("TOTAL", "", "", Money.plain(sumCol(r, 3)), Money.plain(sumCol(r, 4))))
            }
            ReportType.TRIAL_BALANCE -> {
                val names = accountNames()
                val r = rows("""SELECT account, SUM(CASE WHEN date < ? THEN debit-credit ELSE 0 END), SUM(CASE WHEN date BETWEEN ? AND ? THEN debit ELSE 0 END),
                    SUM(CASE WHEN date BETWEEN ? AND ? THEN credit ELSE 0 END) FROM ledger_entries WHERE date <= ? GROUP BY account ORDER BY account""", from, from, to, from, to, to)
                ReportTable(title, listOf(ReportCol("Account", weight = 2f), ReportCol("Opening", ColType.MONEY), ReportCol("Debit", ColType.MONEY), ReportCol("Credit", ColType.MONEY), ReportCol("Closing", ColType.MONEY)),
                    r.map { val o = it[1] as Long; val d = it[2] as Long; val c = it[3] as Long; listOf(names(s(it[0])), Money.plain(o), Money.plain(d), Money.plain(c), Money.plain(o + d - c)) },
                    listOf("TOTAL", "", Money.plain(sumCol(r, 2)), Money.plain(sumCol(r, 3)), ""), "Positive closing = debit balance (money with you / owed to you).")
            }
            ReportType.CREDITORS -> {
                val r = rows("SELECT name, phone, creditLimit, outstanding FROM customers WHERE outstanding != 0 ORDER BY outstanding DESC")
                ReportTable(title, listOf(ReportCol("Customer", weight = 1.5f), ReportCol("Mobile"), ReportCol("Limit", ColType.MONEY), ReportCol("Due", ColType.MONEY)), r.map { listOf(s(it[0]), s(it[1]), m(it[2]), m(it[3])) }, listOf("TOTAL", "", "", Money.plain(sumCol(r, 3))), "As of now (not date filtered)")
            }
            ReportType.EXPENSES -> {
                val r = rows("SELECT v.date, v.voucherNo, h.name, v.paidTo, v.mode, v.amount, v.note FROM expense_vouchers v JOIN expense_heads h ON h.id=v.headId WHERE v.deleted=0 AND v.date BETWEEN ? AND ? ORDER BY v.date", from, to)
                ReportTable(title, listOf(ReportCol("Date"), ReportCol("No", ColType.NUMBER), ReportCol("Head"), ReportCol("Paid to"), ReportCol("Mode"), ReportCol("Amount", ColType.MONEY), ReportCol("Note", weight = 1.5f)),
                    r.map { listOf(TimeUtil.date(it[0] as Long), n(it[1]), s(it[2]), s(it[3]), s(it[4]), m(it[5]), s(it[6])) }, listOf("TOTAL", "", "", "", "", Money.plain(sumCol(r, 5)), ""))
            }
            ReportType.DELIVERY_COLLECTION -> {
                val r = rows("""SELECT d.name, COUNT(DISTINCT b.id), SUM(b.total), SUM(CASE WHEN p.mode='CASH' THEN p.amount ELSE 0 END) FROM bills b JOIN delivery_persons d ON d.id=b.deliveryPersonId
                    LEFT JOIN payments p ON p.billId=b.id WHERE b.status='PAID' AND b.createdAt BETWEEN ? AND ? GROUP BY d.id ORDER BY 3 DESC""", from, to)
                ReportTable(title, listOf(ReportCol("Delivery person", weight = 1.5f), ReportCol("Orders", ColType.NUMBER), ReportCol("Bill value", ColType.MONEY), ReportCol("Cash collected", ColType.MONEY)), r.map { listOf(s(it[0]), n(it[1]), m(it[2]), m(it[3])) }, listOf("TOTAL", sumCol(r, 1).toString(), Money.plain(sumCol(r, 2)), Money.plain(sumCol(r, 3))))
            }
            ReportType.STOCK_CURRENT -> {
                val r = rows("SELECT code, name, stockQty, lowStockAlert FROM menu_items WHERE trackStock = 1 AND active = 1 ORDER BY stockQty, name")
                ReportTable(title, listOf(ReportCol("Code"), ReportCol("Item", weight = 2f), ReportCol("Stock", ColType.NUMBER), ReportCol("Status")), r.map { val q = it[2] as Long; listOf(s(it[0]), s(it[1]), q.toString(), if (q <= 0) "OUT" else if (q <= (it[3] as Long)) "LOW" else "OK") }, note = "Only items with stock tracking ON")
            }
            ReportType.STOCK_IN, ReportType.STOCK_OUT -> {
                val cond = if (type == ReportType.STOCK_IN) "t.qty > 0" else "t.qty < 0"
                val r = rows("SELECT t.createdAt, m.name, t.type, t.qty, t.reason, (SELECT name FROM users WHERE id=t.createdBy) FROM stock_txns t JOIN menu_items m ON m.id=t.menuItemId WHERE $cond AND t.createdAt BETWEEN ? AND ? ORDER BY t.createdAt", from, to)
                ReportTable(title, listOf(ReportCol("Time", weight = 1.5f), ReportCol("Item", weight = 1.5f), ReportCol("Type"), ReportCol("Qty", ColType.NUMBER), ReportCol("Reason / Bill", weight = 1.5f), ReportCol("By")),
                    r.map { listOf(TimeUtil.dateTime(it[0] as Long), s(it[1]), s(it[2]), n(it[3]), s(it[4]), s(it[5])) }, listOf("TOTAL", "", "", sumCol(r, 3).toString(), "", ""))
            }
            ReportType.AUDIT -> {
                val r = rows("SELECT at, userName, approverName, action, entity || '#' || entityId, details FROM audit_log WHERE at BETWEEN ? AND ? ORDER BY at DESC LIMIT 2000", from, to)
                ReportTable(title, listOf(ReportCol("Time", weight = 1.5f), ReportCol("User"), ReportCol("Approved by"), ReportCol("Action", weight = 1.3f), ReportCol("Record"), ReportCol("Details", weight = 3f)),
                    r.map { listOf(TimeUtil.dateTime(it[0] as Long), s(it[1]), s(it[2]), s(it[3]), s(it[4]), s(it[5])) }, note = "Latest 2000 entries")
            }
        }
    }

    /** Map internal ledger account keys (Customer:12, Expense:3) to readable names. */
    private fun accountNames(): (String) -> String {
        val cust = rows("SELECT id, name FROM customers").associate { (it[0] as Long) to s(it[1]) }
        val heads = rows("SELECT id, name FROM expense_heads").associate { (it[0] as Long) to s(it[1]) }
        return { a ->
            when {
                a.startsWith("Customer:") -> "Customer: " + (cust[a.removePrefix("Customer:").toLongOrNull()] ?: a)
                a.startsWith("Expense:") -> "Expense: " + (heads[a.removePrefix("Expense:").toLongOrNull()] ?: a)
                a.startsWith("Online:") -> "Online - " + a.removePrefix("Online:")
                else -> a
            }
        }
    }

    fun toCsv(t: ReportTable): String {
        fun esc(v: String) = if (v.any { it == ',' || it == '"' || it == '\n' }) "\"" + v.replace("\"", "\"\"") + "\"" else v
        val sb = StringBuilder()
        sb.append(t.cols.joinToString(",") { esc(it.title) }).append("\n")
        t.rows.forEach { r -> sb.append(r.joinToString(",") { esc(it) }).append("\n") }
        t.totals?.let { sb.append(it.joinToString(",") { esc(it) }).append("\n") }
        return sb.toString()
    }

    @Suppress("unused") private val keep = Accounts.CASH
}
