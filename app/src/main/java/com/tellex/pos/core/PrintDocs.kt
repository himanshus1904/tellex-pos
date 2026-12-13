package com.tellex.pos.core

import kotlinx.serialization.Serializable
import java.time.ZoneId

/** The outlet's printed header and bill options (from the website: Outlet profile). Shared by the cloud and offline counters. */
@Serializable
data class ShopProfile(
    val name: String, val address: String = "", val phone: String = "", val gstin: String = "", val fssai: String = "",
    val timezone: String = "Asia/Kolkata", val taxMode: String = TaxMode.GST_REGULAR.name, val priceInclusive: Boolean = false,
    val upiId: String = "", val upiName: String = "", val printUpiQr: Boolean = false, val footer: String = "",
) {
    val zone: ZoneId get() = TimeUtil.zoneOf(timezone)
    val mode: TaxMode get() = runCatching { TaxMode.valueOf(taxMode) }.getOrDefault(TaxMode.GST_REGULAR)
}

/** A bill as printed. [pays] is mode → amount (empty while unpaid). */
data class BillPrint(
    val label: String, val type: String, val table: String, val at: Long, val cashier: String,
    val customerName: String, val customerPhone: String, val customerGstin: String,
    val gross: Long, val discount: Long, val discountLabel: String, val taxable: Long, val roundOff: Long, val total: Long, val nc: Long,
    val status: String, val voidReason: String, val lines: List<BillLine>, val charges: List<ChargeLine>, val taxRows: List<TaxRowDto>,
    val pays: List<Pair<String, Long>>,
)

class KotPrintLine(val qty: Int, val name: String, val nameHi: String, val variant: String, val addons: List<String>, val note: String)

/** A KOT as printed. [table] null = not a table order (shows the order type and number). */
data class KotPrint(
    val no: Long, val kitchen: String, val type: String, val table: String?, val orderNo: Long, val by: String, val at: Long,
    val platformRef: String, val isNc: Boolean, val ncReason: String, val items: List<KotPrintLine>,
)

/**
 * The layout of bills and KOTs: one implementation, used by the cloud (print jobs) and by a counter billing offline, so
 * a bill looks the same whichever printed it.
 */
object PrintDocs {

    fun typeLabel(t: String) = when (t) {
        "DINE_IN" -> "Dine-In"; "TAKEAWAY" -> "Takeaway"; "DELIVERY" -> "Home Delivery"
        "SWIGGY" -> "Swiggy"; "ZOMATO" -> "Zomato"; "EXPRESS" -> "Counter"; else -> t
    }

    fun modeLabel(m: String) = when (m) {
        "CASH" -> "Cash"; "CARD" -> "Card"; "UPI" -> "UPI"; "CREDIT" -> "Credit"; "WALLET" -> "Wallet"; "ONLINE" -> "Online"; else -> m
    }

    /** NPCI UPI link with a fixed amount, so the customer cannot change it. */
    fun upiUri(vpa: String, name: String, amountPaise: Long, note: String): String {
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
        return "upi://pay?pa=${enc(vpa)}&pn=${enc(name.take(40))}&am=${Money.plain(amountPaise)}&cu=INR&tn=${enc("Bill $note")}"
    }

    /** [cancel] prints a "do not cook" slip; [banner] goes under the header ("REPRINT", "NC - FREE", "CANCELLED: reason"). */
    fun kot(k: KotPrint, zone: ZoneId, banner: String? = null, cancel: Boolean = false, now: Long = System.currentTimeMillis()): ReceiptDoc? {
        if (k.items.isEmpty()) return null
        val at = if (cancel) now else k.at
        val d = DocBuilder()
        if (cancel) d.text("*** CANCEL ***", 2, true, 1, inverted = true)
        d.center("KOT - ${k.kitchen}", 1, true)
        d.lr("KOT #${k.no}", TimeUtil.time(at, zone), 1, true)
        d.lr(if (k.table != null) "Table: ${k.table}" else "${typeLabel(k.type)} #${k.orderNo}", TimeUtil.date(at, zone), 1, true)
        if (k.platformRef.isNotBlank()) d.text("${typeLabel(k.type)} ID: ${k.platformRef}", 0, true)
        if (k.by.isNotBlank()) d.text("By: ${k.by}")
        (banner ?: if (k.isNc) "NC - FREE (${k.ncReason})" else null)?.let { d.text(it, 1, true, 1, inverted = !cancel) }
        d.hr()
        val w = listOf(1f, 6f); val a = listOf(0, 0)
        k.items.forEach { i ->
            d.cols(listOf("${i.qty}", if (i.variant.isBlank()) i.name else "${i.name} (${i.variant})"), w, a, bold = true, size = 1)
            if (i.nameHi.isNotBlank()) d.cols(listOf("", i.nameHi + if (i.variant.isNotBlank()) " (${i.variant})" else ""), w, a, size = 1)
            i.addons.forEach { x -> d.cols(listOf("", "+ $x"), w, a, bold = true) }
            if (i.note.isNotBlank()) d.cols(listOf("", "» ${i.note}"), w, a, bold = true)
        }
        d.hr()
        d.lr("Items: ${k.items.size}", "Qty: ${k.items.sumOf { it.qty }}", 0, true)
        return d.build()
    }

    fun bill(p: ShopProfile, b: BillPrint, duplicate: Boolean): ReceiptDoc {
        val zone = p.zone
        val mode = p.mode
        val d = DocBuilder()
        if (b.status == "VOID") d.text("*** CANCELLED BILL ***", 1, true, 1, inverted = true)
        if (duplicate) d.center("DUPLICATE", 1, true)
        d.center(p.name, 2, true)
        if (p.address.isNotBlank()) d.center(p.address)
        if (p.phone.isNotBlank()) d.center("Ph: ${p.phone}")
        if (p.gstin.isNotBlank()) d.center("GSTIN: ${p.gstin}")
        if (p.fssai.isNotBlank()) d.center("FSSAI: ${p.fssai}")
        d.center(when { mode == TaxMode.GST_REGULAR && p.gstin.isNotBlank() -> "TAX INVOICE"; mode == TaxMode.COMPOSITION -> "BILL OF SUPPLY"; else -> "BILL" }, 1, true)
        d.hr()
        d.lr("Bill: ${b.label}", TimeUtil.date(b.at, zone), 0, true)
        d.lr("${typeLabel(b.type)}: ${b.table}", TimeUtil.time(b.at, zone))
        if (b.cashier.isNotBlank()) d.text("Cashier: ${b.cashier}")
        if (b.customerName.isNotBlank() || b.customerPhone.isNotBlank()) d.text("Customer: ${b.customerName} ${b.customerPhone}".trim())
        if (b.customerGstin.isNotBlank()) d.text("Cust. GSTIN: ${b.customerGstin}")
        d.hr()
        val w = listOf(5f, 1.4f, 2.4f, 2.8f); val a = listOf(0, 2, 2, 2)
        d.cols(listOf("Item", "Qty", "Rate", "Amount"), w, a, bold = true)
        d.hr()
        b.lines.forEach { l ->
            d.cols(listOf(l.name + if (l.isNc) " (NC)" else "", "${l.qty}", Money.plain(l.rate), if (l.isNc) "0.00" else Money.plain(l.amount)), w, a)
            if (l.detail.isNotBlank()) d.cols(listOf("  " + l.detail, "", "", ""), w, a)
        }
        d.hr()
        d.lr("Sub Total (${b.lines.sumOf { it.qty }} items)", Money.plain(b.gross))
        if (b.discount > 0) d.lr("Discount ${b.discountLabel}".trim(), "-" + Money.plain(b.discount))
        b.charges.forEach { d.lr(it.label, Money.plain(it.amount)) }
        if (mode == TaxMode.GST_REGULAR) {
            if (p.priceInclusive) d.text("(Prices are inclusive of GST)")
            d.lr("Taxable Value", Money.plain(b.taxable))
            b.taxRows.filter { it.taxBps > 0 }.forEach { r ->
                if (r.igst > 0) d.lr("IGST @${Bps.format(r.taxBps)}", Money.plain(r.igst))
                else { d.lr("CGST @${Bps.format(r.taxBps / 2)}", Money.plain(r.cgst)); d.lr("SGST @${Bps.format(r.taxBps / 2)}", Money.plain(r.sgst)) }
            }
        }
        if (b.roundOff != 0L) d.lr("Round Off", Money.plain(b.roundOff))
        d.hr(false)
        d.lr("TOTAL", Money.format(b.total), 2, true)
        d.hr(false)
        if (b.nc > 0) d.text("Complimentary items value: ${Money.plain(b.nc)}")
        if (b.pays.isNotEmpty()) d.text("Paid: " + b.pays.joinToString(", ") { "${modeLabel(it.first)} ${Money.plain(it.second)}" })
        else if (b.status == "UNPAID" && p.printUpiQr && p.upiId.isNotBlank()) {
            d.center("Scan & pay with any UPI app", 0, true)
            d.qr(upiUri(p.upiId, p.upiName.ifBlank { p.name }, b.total, b.label))
        }
        if (b.status == "VOID") d.text("Cancelled: ${b.voidReason}", 0, true)
        d.feed()
        if (mode == TaxMode.GST_REGULAR && p.gstin.isNotBlank()) d.center("SAC: 996331")
        if (p.footer.isNotBlank()) d.center(p.footer, 0, true)
        Brand.receiptLines().forEach { d.center(it) }
        return d.build()
    }
}
