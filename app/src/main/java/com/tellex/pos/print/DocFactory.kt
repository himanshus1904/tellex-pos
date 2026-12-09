package com.tellex.pos.print

import com.tellex.pos.core.Block
import com.tellex.pos.core.DocBuilder
import com.tellex.pos.core.ReceiptDoc

import com.tellex.pos.data.db.addons
import com.tellex.pos.data.db.fullName

import com.tellex.pos.core.Bps
import com.tellex.pos.core.Money
import com.tellex.pos.core.TaxMode
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.Bill
import com.tellex.pos.data.db.BillStatus
import com.tellex.pos.data.db.ItemStatus
import com.tellex.pos.data.db.OrderItem
import com.tellex.pos.data.db.OrderType
import com.tellex.pos.data.db.PayMode
import com.tellex.pos.domain.model.BillLine
import com.tellex.pos.domain.model.ChargeLine
import com.tellex.pos.domain.model.TaxRowDto
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

fun OrderType.printLabel() = when (this) {
    OrderType.DINE_IN -> "Dine-In"; OrderType.TAKEAWAY -> "Takeaway"; OrderType.DELIVERY -> "Home Delivery"
    OrderType.SWIGGY -> "Swiggy"; OrderType.ZOMATO -> "Zomato"; OrderType.EXPRESS -> "Counter"
}

fun PayMode.printLabel() = when (this) {
    PayMode.CASH -> "Cash"; PayMode.CARD -> "Card"; PayMode.UPI -> "UPI"; PayMode.CREDIT -> "Credit"; PayMode.WALLET -> "Wallet"; PayMode.ONLINE -> "Online"
}

@Singleton
class DocFactory @Inject constructor(private val db: AppDatabase) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun kot(kotId: Long, reprint: Boolean): ReceiptDoc? {
        val kot = db.orders().kot(kotId) ?: return null
        val order = db.orders().get(kot.orderId) ?: return null
        val items = db.orders().itemsOfKot(kotId).filter { it.status == ItemStatus.ACTIVE }
        if (items.isEmpty()) return null
        return kotDoc(kot.kotNo, kot.kitchenId, order.type, order.tableId, order.orderNo, order.waiterId ?: kot.createdBy, kot.createdAt, items, if (reprint) "REPRINT" else if (kot.isNc) "NC - FREE (${kot.ncReason})" else null, order.platformRef)
    }

    suspend fun cancelSlip(kotId: Long, items: List<OrderItem>, reason: String): ReceiptDoc? {
        val kot = db.orders().kot(kotId) ?: return null
        val order = db.orders().get(kot.orderId) ?: return null
        if (items.isEmpty()) return null
        return kotDoc(kot.kotNo, kot.kitchenId, order.type, order.tableId, order.orderNo, order.waiterId ?: kot.createdBy, System.currentTimeMillis(), items, "CANCELLED: $reason", order.platformRef, cancel = true)
    }

    private suspend fun kotDoc(
        kotNo: Long, kitchenId: Long?, type: OrderType, tableId: Long?, orderNo: Long, waiterId: Long, at: Long,
        items: List<OrderItem>, banner: String?, platformRef: String, cancel: Boolean = false,
    ): ReceiptDoc {
        val kitchen = kitchenId?.let { db.masters().kitchen(it)?.name } ?: "Kitchen"
        val table = tableId?.let { db.masters().table(it)?.name }
        val waiter = db.users().get(waiterId)?.name ?: ""
        val d = DocBuilder()
        if (cancel) d.text("*** CANCEL ***", 2, true, 1, inverted = true)
        d.center("KOT - $kitchen", 1, true)
        d.lr("KOT #$kotNo", TimeUtil.time(at), 1, true)
        d.lr(if (table != null) "Table: $table" else "${type.printLabel()} #$orderNo", TimeUtil.date(at), 1, true)
        if (platformRef.isNotBlank()) d.text("${type.printLabel()} ID: $platformRef", 0, true)
        if (waiter.isNotBlank()) d.text("By: $waiter")
        banner?.let { d.text(it, 1, true, 1, inverted = !cancel) }
        d.hr()
        items.forEach { i ->
            d.cols(listOf("${i.qty}", i.fullName), listOf(1f, 6f), listOf(0, 0), bold = true, size = 1)
            if (i.nameHi.isNotBlank()) d.cols(listOf("", i.nameHi + if (i.variantName.isNotBlank()) " (${i.variantName})" else ""), listOf(1f, 6f), listOf(0, 0), size = 1)
            i.addons().forEach { a -> d.cols(listOf("", "+ ${a.name}"), listOf(1f, 6f), listOf(0, 0), bold = true) }
            if (i.note.isNotBlank()) d.cols(listOf("", "» ${i.note}"), listOf(1f, 6f), listOf(0, 0), bold = true)
        }
        d.hr()
        d.lr("Items: ${items.size}", "Qty: ${items.sumOf { it.qty }}", 0, true)
        return d.build()
    }

    suspend fun bill(billId: Long, duplicate: Boolean): ReceiptDoc? {
        val b = db.bills().get(billId) ?: return null
        val p = db.settings().profile() ?: return null
        val payments = db.bills().payments(billId)
        val lines: List<BillLine> = json.decodeFromString(b.itemsJson)
        val charges: List<ChargeLine> = json.decodeFromString(b.chargesJson)
        val rows: List<TaxRowDto> = json.decodeFromString(b.taxRowsJson)
        val cashier = db.users().get(b.createdBy)?.name ?: ""
        val sym = p.currencySymbol
        val d = DocBuilder()
        if (b.status == BillStatus.VOID) d.text("*** CANCELLED BILL ***", 1, true, 1, inverted = true)
        if (duplicate) d.center("DUPLICATE", 1, true)
        if (p.logoPath != null) d.logo()
        d.center(p.name, 2, true)
        if (p.address.isNotBlank()) d.center(p.address)
        if (p.phone.isNotBlank()) d.center("Ph: ${p.phone}")
        if (p.gstin.isNotBlank()) d.center("GSTIN: ${p.gstin}")
        if (p.fssai.isNotBlank()) d.center("FSSAI: ${p.fssai}")
        d.center(
            when { p.taxMode == TaxMode.GST_REGULAR && p.gstin.isNotBlank() -> "TAX INVOICE"; p.taxMode == TaxMode.COMPOSITION -> "BILL OF SUPPLY"; else -> "BILL" },
            1, true,
        )
        d.hr()
        d.lr("Bill: ${b.billLabel}", TimeUtil.date(b.createdAt), 0, true)
        d.lr("${b.orderType.printLabel()}: ${b.tableLabel}", TimeUtil.time(b.createdAt))
        if (cashier.isNotBlank()) d.text("Cashier: $cashier")
        if (b.customerName.isNotBlank() || b.customerPhone.isNotBlank()) d.text("Customer: ${b.customerName} ${b.customerPhone}".trim())
        if (b.customerGstin.isNotBlank()) d.text("Cust. GSTIN: ${b.customerGstin}")
        d.hr()
        d.cols(listOf("Item", "Qty", "Rate", "Amount"), listOf(5f, 1.4f, 2.4f, 2.8f), listOf(0, 2, 2, 2), bold = true)
        d.hr()
        lines.forEach { l ->
            d.cols(listOf(l.name + if (l.isNc) " (NC)" else "", "${l.qty}", Money.plain(l.rate), if (l.isNc) "0.00" else Money.plain(l.amount)), listOf(5f, 1.4f, 2.4f, 2.8f), listOf(0, 2, 2, 2))
            if (l.detail.isNotBlank()) d.cols(listOf("  " + l.detail, "", "", ""), listOf(5f, 1.4f, 2.4f, 2.8f), listOf(0, 2, 2, 2))
        }
        d.hr()
        d.lr("Sub Total (${lines.sumOf { it.qty }} items)", Money.plain(b.itemsGross))
        if (b.discount > 0) d.lr("Discount ${b.discountLabel}".trim(), "-" + Money.plain(b.discount))
        charges.forEach { d.lr(it.label, Money.plain(it.amount)) }
        if (p.taxMode == TaxMode.GST_REGULAR) {
            if (p.priceInclusive) d.text("(Prices are inclusive of GST)", 0, false, 0)
            d.lr("Taxable Value", Money.plain(b.taxable))
            rows.filter { it.taxBps > 0 }.forEach { r ->
                if (r.igst > 0) d.lr("IGST @${Bps.format(r.taxBps)}", Money.plain(r.igst))
                else {
                    d.lr("CGST @${Bps.format(r.taxBps / 2)}", Money.plain(r.cgst))
                    d.lr("SGST @${Bps.format(r.taxBps / 2)}", Money.plain(r.sgst))
                }
            }
        }
        if (b.roundOff != 0L) d.lr("Round Off", Money.plain(b.roundOff))
        d.hr(false)
        d.lr("TOTAL", Money.format(b.total, sym), 2, true)
        d.hr(false)
        if (b.ncValue > 0) d.text("Complimentary items value: ${Money.plain(b.ncValue)}")
        if (payments.isNotEmpty()) {
            d.text("Paid: " + payments.joinToString(", ") { "${it.mode.printLabel()} ${Money.plain(it.amount)}" })
        } else if (b.status == BillStatus.UNPAID && p.printUpiQrOnBill && p.upiId.isNotBlank()) {
            d.center("Scan & pay with any UPI app", 0, true)
            d.qr(upiUri(p.upiId, p.upiName.ifBlank { p.name }, b.total, b.billLabel))
        }
        if (b.status == BillStatus.VOID) d.text("Cancelled: ${b.voidReason}", 0, true)
        d.feed()
        if (p.taxMode == TaxMode.GST_REGULAR && p.gstin.isNotBlank()) d.center("SAC: 996331")
        if (p.billFooter.isNotBlank()) d.center(p.billFooter, 0, true)
        d.center("Powered by Tellex POS")
        return d.build()
    }

    companion object {
        /** NPCI UPI deep-link. Amount is fixed so customer cannot change it. */
        fun upiUri(vpa: String, name: String, amountPaise: Long, note: String): String {
            fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
            return "upi://pay?pa=${enc(vpa)}&pn=${enc(name.take(40))}&am=${Money.plain(amountPaise)}&cu=INR&tn=${enc("Bill $note")}"
        }
    }

    fun testPage(printerName: String, widthMm: Int): ReceiptDoc = DocBuilder()
        .center("TELLEX POS", 2, true)
        .center("Printer test", 1, true)
        .hr()
        .lr("Printer", printerName)
        .lr("Paper", "${widthMm}mm")
        .lr("Rupee", "₹1,25,000.00")
        .text("हिंदी: पनीर टिक्का, दाल मखनी")
        .hr()
        .center("If you can read this, printing works!", 0, true)
        .build()
}
