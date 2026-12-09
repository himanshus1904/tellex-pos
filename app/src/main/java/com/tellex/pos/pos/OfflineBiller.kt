package com.tellex.pos.pos

import com.tellex.pos.cloudproto.CounterPack
import com.tellex.pos.cloudproto.DiscountIn
import com.tellex.pos.cloudproto.LineIn
import com.tellex.pos.cloudproto.MenuPricer
import com.tellex.pos.cloudproto.OfflineBillUp
import com.tellex.pos.cloudproto.OfflineLine
import com.tellex.pos.cloudproto.OfflinePay
import com.tellex.pos.cloudproto.OfflineSeries
import com.tellex.pos.cloudproto.OrderDto
import com.tellex.pos.core.BillCalc
import com.tellex.pos.core.BillItem
import com.tellex.pos.core.BillMath
import com.tellex.pos.core.BillPrint
import com.tellex.pos.core.Bps
import com.tellex.pos.core.Discount
import com.tellex.pos.core.KotPrint
import com.tellex.pos.core.KotPrintLine
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.Perm
import com.tellex.pos.core.PosError
import com.tellex.pos.core.PrintDocs
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.station.PrintStation
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** What the cashier is billing while offline: a cached running [order], new [cart] lines, or both. */
class OfflineDraft(
    val type: String,
    val tableId: UUID? = null,
    val order: OrderDto? = null,
    val cart: List<LineIn> = emptyList(),
    val discount: DiscountIn? = null,
    val discountReason: String = "",
    val customerName: String = "",
    val customerPhone: String = "",
    /** Set when the cart's lines were (or may have been) sent to the kitchen already: see [OfflineBillUp.submitRequestId]. */
    val submitRequestId: String = "",
    /** True when that send was tried and its answer was lost (the kitchen may have the KOT already). */
    val maybeSent: Boolean = false,
)

/** The bill as it will print, before it is saved. */
class OfflinePreview(val lines: List<OfflineLine>, val calc: BillCalc, val newLines: List<OfflineLine>) {
    val total: Long get() = calc.tax.grandTotal
}

/**
 * The arithmetic of an offline bill, with no Android or storage in it so it can be unit-tested: lines priced from the
 * counter's copy of the menu ([MenuPricer]) and summed with [BillMath], both shared with the cloud, so the cloud gets
 * the same total when the bill is uploaded.
 */
object OfflineMath {
    private val NEW_SALE_TYPES = setOf("DINE_IN", "TAKEAWAY", "DELIVERY", "EXPRESS")
    private val AGGREGATORS = setOf("SWIGGY", "ZOMATO")

    private fun rule(en: String, hi: String): Nothing = throw PosError(L(en, hi))

    fun discountOf(d: DiscountIn?): Discount? = when (d?.kind) {
        null, "" -> null
        "PERCENT" -> { if (d.value !in 0..10_000) rule("Enter a valid discount.", "सही छूट लिखें।"); Discount.Percent(d.value.toInt()).takeIf { d.value > 0 } }
        "FLAT" -> { if (d.value !in 0..Money.MAX_PAISE) rule("Enter a valid discount.", "सही छूट लिखें।"); Discount.Flat(d.value).takeIf { d.value > 0 } }
        else -> rule("Enter a valid discount.", "सही छूट लिखें।")
    }

    /** The same mapping the cloud uses when it checks an uploaded bill (cloud/pos/Offline.kt). */
    fun billItems(lines: List<OfflineLine>): List<BillItem> = lines.mapIndexed { i, l ->
        BillItem("$i", l.itemId?.toString(), l.variantId?.toString(), l.name, l.nameHi, l.variantName, l.isVeg, l.unitPrice, l.taxBps, l.qty, l.isNc, true,
            l.addons.joinToString(", ") { "+ ${it.name}" })
    }

    fun preview(pack: CounterPack, d: OfflineDraft): OfflinePreview {
        val type = d.order?.order?.type ?: d.type
        if (d.order == null && type !in NEW_SALE_TYPES)
            rule("Swiggy and Zomato orders cannot be made offline.", "Swiggy और Zomato ऑर्डर ऑफ़लाइन नहीं बन सकते।")
        if (type == "DINE_IN" && d.order == null && d.tableId == null) rule("Choose a table.", "टेबल चुनें।")
        d.order?.order?.let { o ->
            if (o.status != "OPEN") rule("This order is already billed. Wait for the internet to come back.", "इस ऑर्डर का बिल बन चुका है। इंटरनेट आने का इंतज़ार करें।")
            if (type in AGGREGATORS && o.platformRef.isBlank()) {
                val p = type.lowercase().replaceFirstChar(Char::uppercase)
                rule("Enter the $p order ID first.", "पहले $p ऑर्डर ID लिखें।")
            }
        }
        if (d.cart.size > 200 || d.cart.any { it.qty !in 1..999 }) rule("Check the quantities.", "मात्रा जाँचें।")

        val cached = d.order?.items.orEmpty().filter { it.status == "ACTIVE" }.map { i ->
            OfflineLine(i.id, i.itemId, i.variantId, i.name, i.nameHi, i.variant, i.isVeg, i.unitPrice, i.taxBps, i.qty, i.note, i.addons, null, i.isNc)
        }
        val pricer = MenuPricer(pack.menu)
        val added = d.cart.map { l ->
            val p = pricer.price(type, l.itemId, l.variantId, l.addonIds)
            val item = pricer.item(l.itemId)!!
            OfflineLine(null, item.id, p.variant?.id, item.name, item.nameHi, p.variant?.name.orEmpty(), item.isVeg, p.unitPrice,
                item.taxBps ?: pack.rules.defaultTaxBps, l.qty, l.note.trim().take(80), p.addons, item.kitchenId, false)
        }
        val lines = cached + added
        if (lines.isEmpty()) rule("No items to bill.", "बिल के लिए कोई आइटम नहीं।")
        val calc = BillMath.compute(pack.rules, listOf(type), billItems(lines), discountOf(d.discount))
        return OfflinePreview(lines, calc, added)
    }

    /** Checks before saving; [canHighDiscount] = the cashier or a manager who approved may give more than the limit. */
    fun checkPay(pack: CounterPack, d: OfflineDraft, pv: OfflinePreview, payments: List<OfflinePay>, canHighDiscount: Boolean) {
        val tax = pv.calc.tax
        if (tax.discount > 0) {
            if (d.discountReason.isBlank()) rule("Please enter a reason for the discount.", "छूट का कारण लिखें।")
            if (BillMath.discountBps(tax) > pack.rules.cashierMaxDiscountBps && !canHighDiscount)
                rule("This discount needs a manager's approval.", "इस छूट के लिए मैनेजर की मंज़ूरी चाहिए।")
        }
        if (payments.isEmpty() || payments.size > 10) rule("Add the payment.", "भुगतान जोड़ें।")
        if (payments.any { it.mode !in OfflineSeries.PAY_MODES })
            rule("Without internet only cash, card or UPI can be taken.", "इंटरनेट के बिना सिर्फ़ कैश, कार्ड या UPI ले सकते हैं।")
        if (payments.any { it.amount <= 0 }) rule("Enter the amount.", "राशि लिखें।")
        if (payments.sumOf { it.amount } != tax.grandTotal)
            rule("Payments must add up to ${Money.format(tax.grandTotal)}.", "भुगतान ${Money.format(tax.grandTotal)} के बराबर होना चाहिए।")
    }

    fun make(
        id: UUID, pack: CounterPack, d: OfflineDraft, pv: OfflinePreview, payments: List<OfflinePay>, staffId: UUID, approverId: UUID?,
        fy: String, no: Long, at: Long, tableLabel: String,
    ): OfflineBillUp {
        val t = pv.calc.tax
        val disc = discountOf(d.discount)
        return OfflineBillUp(
            id = id, series = pack.series, fy = fy, billNo = no, label = OfflineSeries.label(pack.series, fy, no),
            createdAt = at, settledAt = at, staffId = staffId, approverId = approverId, workPeriodId = pack.day?.takeIf { it.closedAt == null }?.id,
            type = d.order?.order?.type ?: d.type, tableId = d.order?.order?.tableId ?: d.tableId, tableLabel = tableLabel.take(120),
            orderId = d.order?.order?.id,
            customerName = d.customerName.trim().take(60).ifBlank { d.order?.order?.customerName.orEmpty() },
            customerPhone = d.customerPhone.filter(Char::isDigit).take(15).ifBlank { d.order?.order?.customerPhone.orEmpty() },
            lines = pv.lines,
            discountKind = if (disc == null) "" else d.discount!!.kind, discountValue = if (disc == null) 0 else d.discount!!.value,
            discountLabel = (disc as? Discount.Percent)?.let { Bps.format(it.bps) }.orEmpty(), discountReason = d.discountReason.trim().take(120),
            itemsGross = t.itemsGross, discount = t.discount, charges = pv.calc.charges, taxable = t.taxable, cgst = t.cgst, sgst = t.sgst, igst = t.igst,
            roundOff = t.roundOff, total = t.grandTotal, ncValue = pv.calc.ncValue, billLines = pv.calc.lines, taxRows = BillMath.taxRows(t),
            payments = payments.map { OfflinePay(it.mode, it.amount, it.reference.trim().take(40)) },
            submitRequestId = d.submitRequestId.takeIf { d.cart.isNotEmpty() }.orEmpty(),
        )
    }

    fun billPrint(b: OfflineBillUp, cashier: String): BillPrint = BillPrint(
        b.label, b.type, b.tableLabel, b.settledAt, cashier, b.customerName, b.customerPhone, "",
        b.itemsGross, b.discount, b.discountLabel, b.taxable, b.roundOff, b.total, b.ncValue, "PAID", "",
        b.billLines, b.charges, b.taxRows, b.payments.groupBy { it.mode }.map { (m, ps) -> m to ps.sumOf { it.amount } },
    )

    /** One KOT per kitchen for the lines added at the counter (a cached order's lines were sent to the kitchen already). */
    fun kots(b: OfflineBillUp, newLines: List<OfflineLine>, kitchens: Map<UUID?, String>, cashier: String): List<Pair<UUID?, KotPrint>> =
        newLines.groupBy { it.kitchenId }.map { (k, ls) ->
            k to KotPrint(b.billNo, kitchens[k] ?: "Kitchen", b.type, b.tableLabel.ifBlank { null }, b.billNo, cashier, b.createdAt, "", false, "",
                ls.map { KotPrintLine(it.qty, it.name, it.nameHi, it.variantName, it.addons.map { a -> a.name }, it.note) })
        }
}

/** A saved offline bill and anything that went wrong printing it (the bill is saved either way). */
class OfflineOutcome(val bill: OfflineBillUp, val printProblems: List<L>)

/**
 * Bills at the counter while the internet is down. The bill is saved on the device (with its number in this counter's
 * own series) before anything prints, then printed on this counter's printers and later uploaded by [Uploader].
 */
@Singleton
class OfflineBiller @Inject constructor(
    private val store: CounterStore,
    private val station: PrintStation,
) {
    private fun rule(en: String, hi: String): Nothing = throw PosError(L(en, hi))

    /** The cloud's time as best this device knows it. */
    fun now(): Long = System.currentTimeMillis() + store.state.value.clockSkew

    /** Null when offline billing is possible now; otherwise why not. */
    fun blocked(): L? {
        val pack = store.pack.value ?: return L("This counter has no copy of the menu yet. Connect to the internet once.", "इस काउंटर पर अभी मेनू की कॉपी नहीं है। एक बार इंटरनेट से जोड़ें।")
        if (!pack.entitlement.usable) return L("Billing is paused for this outlet. ${pack.entitlement.reason}".trim(), "इस आउटलेट पर बिलिंग रुकी है।")
        val last = maxOf(store.state.value.lastContact, pack.serverTime)
        // a clock set back would date bills wrongly and dodge the time limit below
        if (System.currentTimeMillis() < store.state.value.lastContact - 5 * 60_000)
            return L("This device's date and time are behind. Set the correct date and time to keep billing.", "इस डिवाइस की तारीख और समय पीछे हैं। बिलिंग जारी रखने के लिए सही तारीख और समय सेट करें।")
        if (System.currentTimeMillis() - last > pack.offlineLimitHours * 3_600_000L)
            return L("No internet for more than ${pack.offlineLimitHours} hours. Connect to keep billing.", "${pack.offlineLimitHours} घंटे से ज़्यादा इंटरनेट नहीं। बिलिंग जारी रखने के लिए इंटरनेट जोड़ें।")
        if (pack.series.isBlank()) return L("This counter has no bill series. Connect to the internet once.", "इस काउंटर की बिल सीरीज़ नहीं है। एक बार इंटरनेट से जोड़ें।")
        return null
    }

    fun preview(d: OfflineDraft): OfflinePreview {
        blocked()?.let { throw PosError(it) }
        checkConfirmed(d)
        return OfflineMath.preview(store.pack.value!!, d)
    }

    /** An order whose online bill or payment got no answer may be billed already: wait for the cloud. */
    private fun checkConfirmed(d: OfflineDraft) {
        val id = d.order?.order?.id ?: return
        if (id.toString() in store.state.value.unconfirmed)
            rule("This table's bill may already be saved online, but the answer did not arrive. Wait for the internet to check before billing it again.",
                "इस टेबल का बिल शायद ऑनलाइन सेव हो चुका है, पर जवाब नहीं आया। फिर से बिल करने से पहले इंटरनेट आने का इंतज़ार करें।")
    }

    /**
     * Saves and prints. [id] is made once per bill screen and reused on a retry, so a double tap never makes two
     * bills. [approverId] = the manager who approved a discount above the limit with their PIN here.
     */
    suspend fun bill(id: UUID, d: OfflineDraft, payments: List<OfflinePay>, staff: SignedIn, approverId: UUID?): OfflineOutcome {
        blocked()?.let { throw PosError(it) }
        checkConfirmed(d)
        if (!staff.can(Perm.BILL_AND_PAY)) rule("You cannot take payments.", "आप भुगतान नहीं ले सकते।")
        val pack = store.pack.value!!
        val pv = OfflineMath.preview(pack, d)
        OfflineMath.checkPay(pack, d, pv, payments, staff.can(Perm.HIGH_DISCOUNT) || approverId != null)

        val at = now()
        val fy = TimeUtil.financialYear(at, pack.profile.zone)
        val tableLabel = d.order?.tableName ?: d.tableId?.let { t -> pack.tables.firstOrNull { it.id == t }?.name }.orEmpty()
        val added = store.addBill(id, d.order?.order?.id, pack.series, fy, if (fy == pack.fy) pack.lastNo else 0) { no ->
            OfflineMath.make(id, pack, d, pv, payments, staff.id, approverId, fy, no, at, tableLabel)
        }
        val bill = added.bill
        // a retry of a bill already saved: nothing new is made or printed
        if (!added.isNew) return OfflineOutcome(bill, listOf(L("Bill ${bill.label} was already saved. To print it again use Bills.", "बिल ${bill.label} पहले ही सेव है। फिर से प्रिंट के लिए बिल खोलें।")))

        val problems = ArrayList<L>()
        val kitchens = pack.kitchens.associate<_, UUID?, String> { it.id to it.name }
        OfflineMath.kots(bill, pv.newLines, kitchens, staff.name).forEach { (k, kot) ->
            // lines that may have reached the kitchen through the cloud already are marked so the kitchen checks first
            val banner = if (d.maybeSent) "OFFLINE - CHECK NOT ALREADY MADE" else "OFFLINE"
            PrintDocs.kot(kot, pack.profile.zone, banner = banner)?.let { doc ->
                station.printLocal(pack, doc, kitchenId = k, copies = pack.rules.kotCopies)?.let(problems::add)
            }
        }
        // always printed offline: the customer has no other copy (no bill link until it is uploaded)
        val doc = PrintDocs.bill(pack.profile, OfflineMath.billPrint(bill, staff.name), duplicate = false)
        station.printLocal(pack, doc, copies = pack.rules.billCopies, openDrawer = bill.payments.any { it.mode == "CASH" })?.let(problems::add)
        return OfflineOutcome(bill, problems)
    }

    /** Prints a saved offline bill again (marked duplicate). */
    suspend fun reprint(b: OfflineBillUp, cashier: String): L? {
        val pack = store.pack.value ?: return L("No printer set up on this counter.", "इस काउंटर पर प्रिंटर सेट नहीं है।")
        return station.printLocal(pack, PrintDocs.bill(pack.profile, OfflineMath.billPrint(b, cashier), duplicate = true))
    }
}
