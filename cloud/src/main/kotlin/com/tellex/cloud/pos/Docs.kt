package com.tellex.cloud.pos

import com.tellex.pos.cloudproto.*
import com.tellex.cloud.Tx
import com.tellex.cloud.json
import com.tellex.cloud.uuid
import com.tellex.pos.core.AddonPickDto
import com.tellex.pos.core.BillLine
import com.tellex.pos.core.Bps
import com.tellex.pos.core.ChargeLine
import com.tellex.pos.core.BillPrint
import com.tellex.pos.core.DocBuilder
import com.tellex.pos.core.KotPrint
import com.tellex.pos.core.KotPrintLine
import com.tellex.pos.core.PrintDocs
import com.tellex.pos.core.ShopProfile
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

    fun typeLabel(t: String) = PrintDocs.typeLabel(t)
    fun modeLabel(m: String) = PrintDocs.modeLabel(m)
    fun upiUri(vpa: String, name: String, amountPaise: Long, note: String) = PrintDocs.upiUri(vpa, name, amountPaise, note)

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

    /** The printed header and bill options; also sent to counters for offline bills. */
    fun Tx.shopProfile(outlet: UUID): ShopProfile =
        one("""SELECT name, address, phone, gstin, fssai, timezone, tax_mode, price_inclusive, upi_id, upi_name, print_upi_qr, bill_footer
               FROM outlets WHERE id = ?""", outlet) {
            ShopProfile(it.getString("name"), it.getString("address"), it.getString("phone"), it.getString("gstin"), it.getString("fssai"),
                it.getString("timezone"), it.getString("tax_mode"), it.getBoolean("price_inclusive"), it.getString("upi_id"), it.getString("upi_name"),
                it.getBoolean("print_upi_qr"), it.getString("bill_footer"))
        } ?: rule("Outlet not found.", "आउटलेट नहीं मिला।")

    private val addonList = ListSerializer(AddonPickDto.serializer())

    /**
     * A KOT for its kitchen. [onlyItems] prints just those lines (a cancel slip); [banner] goes under the header
     * ("REPRINT", "NC - FREE", "CANCELLED: reason").
     */
    fun Tx.kot(outlet: UUID, kotId: UUID, banner: String? = null, onlyItems: Collection<UUID>? = null, cancel: Boolean = false): ReceiptDoc? {
        val zone = profile(outlet).zone
        val items = query("""SELECT id, qty, name, name_hi, variant_name, addons::text AS addons, note, status FROM order_items WHERE kot_id = ? ORDER BY line_seq""", kotId) {
            Triple(it.uuid("id")!!, it.getString("status"), KotPrintLine(it.getInt("qty"), it.getString("name"), it.getString("name_hi"), it.getString("variant_name"),
                runCatching { json.decodeFromString(addonList, it.getString("addons")) }.getOrDefault(emptyList()).map { a -> a.name }, it.getString("note")))
        }.filter { (id, status, _) -> if (onlyItems != null) id in onlyItems else status == "ACTIVE" }.map { it.third }
        val k = one("""SELECT k.kot_no, COALESCE(kt.name, 'Kitchen') AS kitchen, o.type, t.name AS table_name, o.order_no,
                              COALESCE(w.name, s.name, '') AS by_name, k.created_at, o.platform_ref, k.is_nc, k.nc_reason
                       FROM kots k JOIN orders o ON o.id = k.order_id LEFT JOIN kitchens kt ON kt.id = k.kitchen_id
                       LEFT JOIN dining_tables t ON t.id = o.table_id LEFT JOIN staff w ON w.id = o.waiter_id LEFT JOIN staff s ON s.id = k.created_by
                       WHERE k.id = ? AND k.outlet_id = ?""", kotId, outlet) {
            KotPrint(it.getLong("kot_no"), it.getString("kitchen"), it.getString("type"), it.getString("table_name"), it.getLong("order_no"), it.getString("by_name"),
                it.getTimestamp("created_at").time, it.getString("platform_ref"), it.getBoolean("is_nc"), it.getString("nc_reason"), items)
        } ?: return null
        return PrintDocs.kot(k, zone, banner, cancel)
    }

    fun Tx.bill(outlet: UUID, billId: UUID, duplicate: Boolean): ReceiptDoc? {
        val p = shopProfile(outlet)
        val pays = query("SELECT mode, SUM(amount) FROM payments WHERE bill_id = ? GROUP BY mode ORDER BY mode", billId) { it.getString(1) to it.getLong(2) }
        val b = one("""SELECT b.*, COALESCE(s.name, '') AS cashier FROM bills b LEFT JOIN staff s ON s.id = b.created_by WHERE b.id = ? AND b.outlet_id = ?""", billId, outlet) {
            BillPrint(it.getString("bill_label"), it.getString("order_type"), it.getString("table_label"), it.getTimestamp("created_at").time, it.getString("cashier"),
                it.getString("customer_name"), it.getString("customer_phone"), it.getString("customer_gstin"), it.getLong("items_gross"), it.getLong("discount"),
                it.getString("discount_label"), it.getLong("taxable"), it.getLong("round_off"), it.getLong("total"), it.getLong("nc_value"), it.getString("status"),
                it.getString("void_reason"), json.decodeFromString(ListSerializer(BillLine.serializer()), it.getString("items")),
                json.decodeFromString(ListSerializer(ChargeLine.serializer()), it.getString("charge_lines")),
                json.decodeFromString(ListSerializer(TaxRowDto.serializer()), it.getString("tax_rows")), pays)
        } ?: return null
        return PrintDocs.bill(p, b, duplicate)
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
        if (s.offlineBills > 0) d.lr("Bills made offline", "${s.offlineBills}")
        if (s.lateBills > 0) d.lr("Uploaded after close", "${s.lateBills} / ${Money.plain(s.lateAmount)}", 0, true)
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
        .center(com.tellex.pos.core.Brand.PRODUCT.uppercase(), 2, true).center("Printer test", 1, true).hr()
        .lr("Printer", printerName).lr("Paper", "${paperMm}mm").lr("Rupee", "₹1,25,000.00")
        .text("हिंदी: पनीर टिक्का, दाल मखनी").hr()
        .center("If you can read this, printing works!", 0, true).build()
}
