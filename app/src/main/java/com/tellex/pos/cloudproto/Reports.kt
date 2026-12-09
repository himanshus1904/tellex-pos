package com.tellex.pos.cloudproto

import com.tellex.pos.core.L
import kotlinx.serialization.Serializable

// ---------------------------------------------------------------- reports (v3)
// Built by the cloud from the outlet's records; shown on the website (all 25) and on the counter (the cashier's few).
// Cells are display strings: money as plain rupees ("1234.50"), counts as digits, so CSV and Excel keep numbers numeric.

enum class ReportGroup(val label: L) {
    SALES(L("Sales", "बिक्री")),
    CONTROL(L("Cancellations & free", "रद्द और फ्री")),
    ACCOUNTS(L("Accounts & tax", "हिसाब और टैक्स")),
    STOCK(L("Stock & others", "स्टॉक और अन्य")),
}

enum class ReportType(val group: ReportGroup, val label: L, val cashier: Boolean = false) {
    SALES_SUMMARY(ReportGroup.SALES, L("Overall sales (day-wise)", "कुल बिक्री (दिन अनुसार)"), cashier = true),
    ITEM_SALES(ReportGroup.SALES, L("Item-wise sales", "आइटम अनुसार बिक्री"), cashier = true),
    CATEGORY_SALES(ReportGroup.SALES, L("Category-wise sales", "कैटेगरी अनुसार बिक्री")),
    PAYMENT_MODES(ReportGroup.SALES, L("Payment mode summary", "भुगतान तरीका सारांश"), cashier = true),
    ORDER_TYPES(ReportGroup.SALES, L("Dine-in / parcel / delivery / online", "डाइन-इन / पार्सल / डिलीवरी / ऑनलाइन"), cashier = true),
    AGGREGATOR(ReportGroup.SALES, L("Swiggy / Zomato orders", "स्विगी / ज़ोमैटो ऑर्डर")),
    PAID_BILLS(ReportGroup.SALES, L("Paid bills", "भुगतान हुए बिल"), cashier = true),
    WAITER_SALES(ReportGroup.SALES, L("Staff-wise sales", "स्टाफ अनुसार बिक्री")),
    HOURLY(ReportGroup.SALES, L("Hourly sales", "घंटे अनुसार बिक्री")),
    VOID_BILLS(ReportGroup.CONTROL, L("Cancelled (void) bills", "रद्द बिल")),
    CANCELLED_ITEMS(ReportGroup.CONTROL, L("Cancelled items", "रद्द आइटम")),
    CANCELLED_KOTS(ReportGroup.CONTROL, L("Cancelled KOTs", "रद्द KOT")),
    DELETED_KOTS(ReportGroup.CONTROL, L("Deleted KOTs", "हटाए गए KOT")),
    NC_KOTS(ReportGroup.CONTROL, L("Non-chargeable (free) KOTs", "फ्री (NC) KOT")),
    DISCOUNTS(ReportGroup.CONTROL, L("Discounts given", "दी गई छूट")),
    TAX(ReportGroup.ACCOUNTS, L("GST tax report", "GST टैक्स रिपोर्ट")),
    DAY_BOOK(ReportGroup.ACCOUNTS, L("General day book", "दैनिक बही (डे बुक)")),
    TRIAL_BALANCE(ReportGroup.ACCOUNTS, L("Account balances", "खाता बैलेंस")),
    CREDITORS(ReportGroup.ACCOUNTS, L("Credit customers outstanding", "उधार ग्राहक बकाया")),
    EXPENSES(ReportGroup.ACCOUNTS, L("Expenses", "खर्च")),
    DELIVERY_COLLECTION(ReportGroup.STOCK, L("Delivery person collections", "डिलीवरी बॉय कलेक्शन")),
    STOCK_CURRENT(ReportGroup.STOCK, L("Current stock", "मौजूदा स्टॉक")),
    STOCK_IN(ReportGroup.STOCK, L("Stock in", "स्टॉक आवक")),
    STOCK_OUT(ReportGroup.STOCK, L("Stock out", "स्टॉक जावक")),
    AUDIT(ReportGroup.STOCK, L("Activity log", "गतिविधि लॉग")),
}

@Serializable class ReportCol(val title: String, val type: String = TEXT, val weight: Float = 1f) {
    companion object { const val TEXT = "TEXT"; const val MONEY = "MONEY"; const val NUMBER = "NUMBER" }
}

@Serializable class ReportTable(
    val type: String,
    val title: String,
    val cols: List<ReportCol>,
    val rows: List<List<String>>,
    val totals: List<String>? = null,
    val note: String = "",
    /** The rows stopped at the limit: narrow the dates to see all of them. */
    val truncated: Boolean = false,
    val outlets: String = "",
    val from: Long = 0,
    val to: Long = 0,
)

/** One line per report for the picker. */
@Serializable class ReportInfo(val type: String, val group: String, val groupLabel: String, val label: String, val labelHi: String, val cashier: Boolean)

object ReportCatalog {
    fun all(): List<ReportInfo> = ReportType.entries.map { ReportInfo(it.name, it.group.name, it.group.label.en, it.label.en, it.label.hi, it.cashier) }
}

/**
 * A report on a thermal printer. The paper is narrow, so it keeps the first column, the first count column and the last
 * money column (item / qty / amount; mode / bills / amount; bill / amount), plus the totals line.
 */
object ReportPrint {
    fun columns(t: ReportTable): List<Int> {
        val count = t.cols.indexOfFirst { it.type == ReportCol.NUMBER }.takeIf { it > 0 }
        val money = t.cols.indexOfLast { it.type == ReportCol.MONEY }.takeIf { it > 0 }
        return listOfNotNull(0, count, money).distinct()
    }

    fun doc(t: ReportTable, outletName: String, zone: java.time.ZoneId, now: Long = System.currentTimeMillis()): com.tellex.pos.core.ReceiptDoc {
        val b = com.tellex.pos.core.DocBuilder()
        val fmt = java.time.format.DateTimeFormatter.ofPattern("dd-MM-yyyy hh:mm a", java.util.Locale.ENGLISH).withZone(zone)
        b.center(outletName, bold = true).center(t.title, size = 1, bold = true)
        b.center(fmt.format(java.time.Instant.ofEpochMilli(t.from)) + " to " + fmt.format(java.time.Instant.ofEpochMilli(t.to)))
        b.hr()
        val cols = columns(t)
        val weights = cols.mapIndexed { i, _ -> if (i == 0) 2.2f else 1f }
        val aligns = cols.mapIndexed { i, _ -> if (i == 0) 0 else 2 }
        b.cols(cols.map { t.cols[it].title }, weights, aligns, bold = true)
        b.hr()
        t.rows.take(300).forEach { r -> b.cols(cols.map { r.getOrElse(it) { "" } }, weights, aligns) }
        if (t.rows.size > 300) b.text("… ${t.rows.size - 300} more rows on the website")
        t.totals?.let { tot -> b.hr(); b.cols(cols.map { tot.getOrElse(it) { "" } }, weights, aligns, bold = true) }
        if (t.truncated) b.text("Only the first rows are shown. Choose fewer days.")
        b.hr().center("Printed " + fmt.format(java.time.Instant.ofEpochMilli(now))).feed(2)
        return b.build()
    }
}
