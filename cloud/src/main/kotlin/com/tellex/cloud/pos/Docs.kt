package com.tellex.cloud.pos

import com.tellex.cloud.Tx
import com.tellex.cloud.json
import com.tellex.cloud.uuid
import com.tellex.pos.core.AddonPickDto
import com.tellex.pos.core.BillLine
import com.tellex.pos.core.Bps
import com.tellex.pos.core.ChargeLine
import com.tellex.pos.core.DocBuilder
import com.tellex.pos.core.Money
import com.tellex.pos.core.ReceiptDoc
import com.tellex.pos.core.TaxMode
import com.tellex.pos.core.TaxRowDto
import com.tellex.pos.core.TimeUtil
import kotlinx.serialization.builtins.ListSerializer
import java.time.ZoneId
import java.util.UUID

/** The printed documents, built from the cloud tables. Same layout as the tablet's DocFactory. */
internal object Docs {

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

    class Profile(
        val name: String, val address: String, val phone: String, val gstin: String, val fssai: String, val zone: ZoneId,
        val taxMode: TaxMode, val priceInclusive: Boolean, val upiId: String, val upiName: String, val printUpiQr: Boolean, val footer: String,
    )

    fun Tx.profile(outlet: UUID): Profile =
        one("""SELECT name, address, phone, gstin, fssai, timezone, tax_mode, price_inclusive, upi_id, upi_name, print_upi_qr, bill_footer
               FROM outlets WHERE id = ?""", outlet) {
            Profile(it.getString("name"), it.getString("address"), it.getString("phone"), it.getString("gstin"), it.getString("fssai"),
                TimeUtil.zoneOf(it.getString("timezone")), runCatching { TaxMode.valueOf(it.getString("tax_mode")) }.getOrDefault(TaxMode.GST_REGULAR),
                it.getBoolean("price_inclusive"), it.getString("upi_id"), it.getString("upi_name"), it.getBoolean("print_upi_qr"), it.getString("bill_footer"))
        } ?: rule("Outlet not found.", "आउटलेट नहीं मिला।")

    private val addonList = ListSerializer(AddonPickDto.serializer())

    private class KotItem(val qty: Int, val name: String, val nameHi: String, val variant: String, val addons: List<AddonPickDto>, val note: String)

    /**
     * A KOT for its kitchen. [onlyItems] prints just those lines (a cancel slip); [banner] goes under the header
     * ("REPRINT", "NC - FREE", "CANCELLED: reason").
     */
    fun Tx.kot(outlet: UUID, kotId: UUID, banner: String? = null, onlyItems: Collection<UUID>? = null, cancel: Boolean = false): ReceiptDoc? {
        val zone = profile(outlet).zone
        class K(val no: Long, val kitchen: String, val type: String, val table: String?, val orderNo: Long, val by: String, val at: Long, val platformRef: String,
                val isNc: Boolean, val ncReason: String)
        val k = one("""SELECT k.kot_no, COALESCE(kt.name, 'Kitchen') AS kitchen, o.type, t.name AS table_name, o.order_no,
                              COALESCE(w.name, s.name, '') AS by_name, k.created_at, o.platform_ref, k.is_nc, k.nc_reason
                       FROM kots k JOIN orders o ON o.id = k.order_id LEFT JOIN kitchens kt ON kt.id = k.kitchen_id
                       LEFT JOIN dining_tables t ON t.id = o.table_id LEFT JOIN staff w ON w.id = o.waiter_id LEFT JOIN staff s ON s.id = k.created_by
                       WHERE k.id = ? AND k.outlet_id = ?""", kotId, outlet) {
            K(it.getLong("kot_no"), it.getString("kitchen"), it.getString("type"), it.getString("table_name"), it.getLong("order_no"), it.getString("by_name"),
                it.getTimestamp("created_at").time, it.getString("platform_ref"), it.getBoolean("is_nc"), it.getString("nc_reason"))
        } ?: return null
        val items = query("""SELECT id, qty, name, name_hi, variant_name, addons::text AS addons, note, status FROM order_items WHERE kot_id = ? ORDER BY line_seq""", kotId) {
            Triple(it.uuid("id")!!, it.getString("status"), KotItem(it.getInt("qty"), it.getString("name"), it.getString("name_hi"), it.getString("variant_name"),
                runCatching { json.decodeFromString(addonList, it.getString("addons")) }.getOrDefault(emptyList()), it.getString("note")))
        }.filter { (id, status, _) -> if (onlyItems != null) id in onlyItems else status == "ACTIVE" }.map { it.third }
        if (items.isEmpty()) return null
        val at = if (cancel) System.currentTimeMillis() else k.at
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
        items.forEach { i ->
            d.cols(listOf("${i.qty}", if (i.variant.isBlank()) i.name else "${i.name} (${i.variant})"), w, a, bold = true, size = 1)
            if (i.nameHi.isNotBlank()) d.cols(listOf("", i.nameHi + if (i.variant.isNotBlank()) " (${i.variant})" else ""), w, a, size = 1)
            i.addons.forEach { x -> d.cols(listOf("", "+ ${x.name}"), w, a, bold = true) }
            if (i.note.isNotBlank()) d.cols(listOf("", "» ${i.note}"), w, a, bold = true)
        }
        d.hr()
        d.lr("Items: ${items.size}", "Qty: ${items.sumOf { it.qty }}", 0, true)
        return d.build()
    }

    fun Tx.bill(outlet: UUID, billId: UUID, duplicate: Boolean): ReceiptDoc? {
        val p = profile(outlet)
        class B(val label: String, val type: String, val table: String, val at: Long, val cashier: String, val cName: String, val cPhone: String, val cGstin: String,
                val gross: Long, val discount: Long, val discountLabel: String, val taxable: Long, val roundOff: Long, val total: Long, val nc: Long,
                val status: String, val voidReason: String, val items: String, val charges: String, val taxRows: String)
        val b = one("""SELECT b.*, COALESCE(s.name, '') AS cashier FROM bills b LEFT JOIN staff s ON s.id = b.created_by WHERE b.id = ? AND b.outlet_id = ?""", billId, outlet) {
            B(it.getString("bill_label"), it.getString("order_type"), it.getString("table_label"), it.getTimestamp("created_at").time, it.getString("cashier"),
                it.getString("customer_name"), it.getString("customer_phone"), it.getString("customer_gstin"), it.getLong("items_gross"), it.getLong("discount"),
                it.getString("discount_label"), it.getLong("taxable"), it.getLong("round_off"), it.getLong("total"), it.getLong("nc_value"), it.getString("status"),
                it.getString("void_reason"), it.getString("items"), it.getString("charge_lines"), it.getString("tax_rows"))
        } ?: return null
        val lines = json.decodeFromString(ListSerializer(BillLine.serializer()), b.items)
        val charges = json.decodeFromString(ListSerializer(ChargeLine.serializer()), b.charges)
        val rows = json.decodeFromString(ListSerializer(TaxRowDto.serializer()), b.taxRows)
        val pays = query("SELECT mode, SUM(amount) FROM payments WHERE bill_id = ? GROUP BY mode ORDER BY mode", billId) { it.getString(1) to it.getLong(2) }
        val d = DocBuilder()
        if (b.status == "VOID") d.text("*** CANCELLED BILL ***", 1, true, 1, inverted = true)
        if (duplicate) d.center("DUPLICATE", 1, true)
        d.center(p.name, 2, true)
        if (p.address.isNotBlank()) d.center(p.address)
        if (p.phone.isNotBlank()) d.center("Ph: ${p.phone}")
        if (p.gstin.isNotBlank()) d.center("GSTIN: ${p.gstin}")
        if (p.fssai.isNotBlank()) d.center("FSSAI: ${p.fssai}")
        d.center(when { p.taxMode == TaxMode.GST_REGULAR && p.gstin.isNotBlank() -> "TAX INVOICE"; p.taxMode == TaxMode.COMPOSITION -> "BILL OF SUPPLY"; else -> "BILL" }, 1, true)
        d.hr()
        d.lr("Bill: ${b.label}", TimeUtil.date(b.at, p.zone), 0, true)
        d.lr("${typeLabel(b.type)}: ${b.table}", TimeUtil.time(b.at, p.zone))
        if (b.cashier.isNotBlank()) d.text("Cashier: ${b.cashier}")
        if (b.cName.isNotBlank() || b.cPhone.isNotBlank()) d.text("Customer: ${b.cName} ${b.cPhone}".trim())
        if (b.cGstin.isNotBlank()) d.text("Cust. GSTIN: ${b.cGstin}")
        d.hr()
        val w = listOf(5f, 1.4f, 2.4f, 2.8f); val a = listOf(0, 2, 2, 2)
        d.cols(listOf("Item", "Qty", "Rate", "Amount"), w, a, bold = true)
        d.hr()
        lines.forEach { l ->
            d.cols(listOf(l.name + if (l.isNc) " (NC)" else "", "${l.qty}", Money.plain(l.rate), if (l.isNc) "0.00" else Money.plain(l.amount)), w, a)
            if (l.detail.isNotBlank()) d.cols(listOf("  " + l.detail, "", "", ""), w, a)
        }
        d.hr()
        d.lr("Sub Total (${lines.sumOf { it.qty }} items)", Money.plain(b.gross))
        if (b.discount > 0) d.lr("Discount ${b.discountLabel}".trim(), "-" + Money.plain(b.discount))
        charges.forEach { d.lr(it.label, Money.plain(it.amount)) }
        if (p.taxMode == TaxMode.GST_REGULAR) {
            if (p.priceInclusive) d.text("(Prices are inclusive of GST)")
            d.lr("Taxable Value", Money.plain(b.taxable))
            rows.filter { it.taxBps > 0 }.forEach { r ->
                if (r.igst > 0) d.lr("IGST @${Bps.format(r.taxBps)}", Money.plain(r.igst))
                else { d.lr("CGST @${Bps.format(r.taxBps / 2)}", Money.plain(r.cgst)); d.lr("SGST @${Bps.format(r.taxBps / 2)}", Money.plain(r.sgst)) }
            }
        }
        if (b.roundOff != 0L) d.lr("Round Off", Money.plain(b.roundOff))
        d.hr(false)
        d.lr("TOTAL", Money.format(b.total), 2, true)
        d.hr(false)
        if (b.nc > 0) d.text("Complimentary items value: ${Money.plain(b.nc)}")
        if (pays.isNotEmpty()) d.text("Paid: " + pays.joinToString(", ") { "${modeLabel(it.first)} ${Money.plain(it.second)}" })
        else if (b.status == "UNPAID" && p.printUpiQr && p.upiId.isNotBlank()) {
            d.center("Scan & pay with any UPI app", 0, true)
            d.qr(upiUri(p.upiId, p.upiName.ifBlank { p.name }, b.total, b.label))
        }
        if (b.status == "VOID") d.text("Cancelled: ${b.voidReason}", 0, true)
        d.feed()
        if (p.taxMode == TaxMode.GST_REGULAR && p.gstin.isNotBlank()) d.center("SAC: 996331")
        if (p.footer.isNotBlank()) d.center(p.footer, 0, true)
        d.center("Powered by Tellex POS")
        return d.build()
    }

    fun Tx.receipt(outlet: UUID, receiptId: UUID): ReceiptDoc? {
        val p = profile(outlet)
        return one("""SELECT r.receipt_no, r.amount, r.mode, r.reference, r.note, r.due_after, r.created_at, c.name, c.phone
                      FROM customer_receipts r JOIN customers c ON c.id = r.customer_id WHERE r.id = ? AND r.outlet_id = ?""", receiptId, outlet) {
            val no = it.getLong("receipt_no"); val note = it.getString("note"); val ref = it.getString("reference")
            DocBuilder().center(p.name, 1, true).center("PAYMENT RECEIPT", 1, true).hr()
                .lr("Receipt #$no", TimeUtil.dateTime(it.getTimestamp("created_at").time, p.zone)).lr("Customer", it.getString("name")).lr("Mobile", it.getString("phone")).hr()
                .lr("Received (${modeLabel(it.getString("mode"))})", Money.format(it.getLong("amount")), 1, true)
                .apply { if (ref.isNotBlank()) lr("Reference", ref) }
                .lr("Balance due", Money.format(it.getLong("due_after")))
                .apply { if (note.isNotBlank()) text("Note: $note") }.feed().center("Thank you").build()
        }
    }

    fun Tx.voucher(outlet: UUID, voucherId: UUID): ReceiptDoc? {
        val p = profile(outlet)
        return one("""SELECT v.voucher_no, v.spent_at, v.amount, v.mode, v.paid_to, v.note, v.deleted, h.name AS head
                      FROM expense_vouchers v JOIN expense_heads h ON h.id = v.head_id WHERE v.id = ? AND v.outlet_id = ?""", voucherId, outlet) {
            val note = it.getString("note")
            DocBuilder().center(p.name, 1, true).center("PAYMENT VOUCHER", 1, true)
                .apply { if (it.getBoolean("deleted")) text("*** CANCELLED ***", 1, true, 1, inverted = true) }.hr()
                .lr("Voucher #${it.getLong("voucher_no")}", TimeUtil.date(it.getTimestamp("spent_at").time, p.zone)).lr("Head", it.getString("head"))
                .lr("Paid to", it.getString("paid_to")).lr("Mode", modeLabel(it.getString("mode")))
                .apply { if (note.isNotBlank()) text("Note: $note") }.hr().lr("AMOUNT", Money.format(it.getLong("amount")), 1, true)
                .feed(2).lr("Paid by ________", "Received ________").build()
        }
    }

    /** The X report (day still open) or Z report (day closed): the same numbers as the day-end screen. */
    fun Tx.dayReport(outlet: UUID, s: DaySummary): ReceiptDoc {
        val p = profile(outlet)
        val z = s.wp.closedAt != null
        val d = DocBuilder()
        d.center(p.name, 1, true)
        d.center(if (z) "DAY END REPORT (Z)" else "RUNNING REPORT (X)", 1, true)
        d.hr()
        d.lr("Opened", TimeUtil.dateTime(s.wp.openedAt, p.zone))
        s.wp.closedAt?.let { d.lr("Closed", TimeUtil.dateTime(it, p.zone)) }
        d.hr()
        d.lr("Bills", "${s.billCount}")
        d.lr("Gross Sales", Money.plain(s.grossSales))
        d.lr("Discount", "-" + Money.plain(s.discount))
        d.lr("Tax", Money.plain(s.tax))
        d.lr("NET TOTAL", Money.plain(s.netTotal), 1, true)
        d.hr()
        d.text("Payment modes", 0, true)
        s.byMode.forEach { (m, a) -> d.lr(modeLabel(m), Money.plain(a)) }
        d.hr()
        d.lr("Cancelled bills", "${s.voidCount} / ${Money.plain(s.voidAmount)}")
        d.lr("Cancelled items", "${s.cancelledItems} / ${Money.plain(s.cancelledValue)}")
        d.lr("Free (NC) items value", Money.plain(s.ncValue))
        if (!z && (s.unpaidCount > 0 || s.runningOrders > 0)) d.lr("Unpaid bills / running orders", "${s.unpaidCount} / ${s.runningOrders}")
        d.hr()
        d.lr("Opening Cash", Money.plain(s.wp.openingCash))
        d.lr("Cash movement", Money.plain(s.cashIn))
        d.lr("Expected Cash", Money.plain(s.expectedCash), 0, true)
        s.wp.countedCash?.let {
            d.lr("Counted Cash", Money.plain(it), 0, true)
            d.lr("Difference", Money.plain(it - s.expectedCash), 0, true)
        }
        d.feed()
        d.center("Printed ${TimeUtil.dateTime(System.currentTimeMillis(), p.zone)}")
        return d.build()
    }

    fun testPage(printerName: String, paperMm: Int): ReceiptDoc = DocBuilder()
        .center("TELLEX POS", 2, true).center("Printer test", 1, true).hr()
        .lr("Printer", printerName).lr("Paper", "${paperMm}mm").lr("Rupee", "₹1,25,000.00")
        .text("हिंदी: पनीर टिक्का, दाल मखनी").hr()
        .center("If you can read this, printing works!", 0, true).build()
}
