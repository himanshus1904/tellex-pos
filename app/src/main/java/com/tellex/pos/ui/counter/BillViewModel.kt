package com.tellex.pos.ui.counter

import androidx.lifecycle.SavedStateHandle
import com.tellex.pos.cloudproto.BillDto
import com.tellex.pos.cloudproto.CreateBillReq
import com.tellex.pos.cloudproto.CustomerRow
import com.tellex.pos.cloudproto.DiscountIn
import com.tellex.pos.cloudproto.InfoReq
import com.tellex.pos.cloudproto.OfflinePay
import com.tellex.pos.cloudproto.OrderDto
import com.tellex.pos.cloudproto.PayReq
import com.tellex.pos.cloudproto.PreviewReq
import com.tellex.pos.cloudproto.PreviewRes
import com.tellex.pos.cloudproto.QuickBillReq
import com.tellex.pos.cloudproto.SettleReq
import com.tellex.pos.cloudproto.SubmitReq
import com.tellex.pos.core.BillLine
import com.tellex.pos.core.ChargeLine
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.Perm
import com.tellex.pos.core.PosError
import com.tellex.pos.net.ApiException
import com.tellex.pos.net.NetworkException
import com.tellex.pos.pos.Approval
import com.tellex.pos.pos.Counter
import com.tellex.pos.pos.CounterStore
import com.tellex.pos.pos.DraftStore
import com.tellex.pos.pos.OfflineBiller
import com.tellex.pos.pos.OfflineDraft
import com.tellex.pos.pos.OfflinePreview
import com.tellex.pos.pos.PendingBill
import com.tellex.pos.pos.PosApi
import com.tellex.pos.pos.StaffSession
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.ApprovalController
import com.tellex.pos.ui.BaseViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import javax.inject.Inject

/** The bill as shown, whichever way it was worked out (cloud preview, a printed bill, or the counter offline). */
data class Totals(
    val lines: List<BillLine>, val charges: List<ChargeLine>, val itemsGross: Long, val discount: Long, val taxable: Long,
    val cgst: Long, val sgst: Long, val igst: Long, val roundOff: Long, val total: Long, val ncValue: Long,
) {
    companion object {
        fun of(p: PreviewRes) = Totals(p.lines, p.charges, p.itemsGross, p.discount, p.taxable, p.cgst, p.sgst, p.igst, p.roundOff, p.total, p.ncValue)
        fun of(b: BillDto) = Totals(b.lines, b.charges, b.itemsGross, b.discount, b.taxable, b.cgst, b.sgst, b.igst, b.roundOff, b.brief.total, b.ncValue)
        fun of(p: OfflinePreview) = p.calc.tax.let { t -> Totals(p.calc.lines, p.calc.charges, t.itemsGross, t.discount, t.taxable, t.cgst, t.sgst, t.igst, t.roundOff, t.grandTotal, p.calc.ncValue) }
    }
}

/** One payment being entered. [amount] in paise. */
data class PayLine(val mode: String, val amount: Long, val reference: String = "")

enum class BillMode { LOADING, PREVIEW, PRINTED, OFFLINE, FAILED }

/**
 * Billing at the counter. Online: the cloud previews, saves, prints and takes payment (a bill can also be printed first
 * and paid later). Offline: [OfflineBiller] bills from the counter's copy and prints here. Every call that saves money
 * carries an id made once for this screen, so a retry after a dropped connection can never charge twice.
 */
@HiltViewModel
class BillViewModel @Inject constructor(
    saved: SavedStateHandle,
    private val api: PosApi,
    private val counter: Counter,
    private val offlineBiller: OfflineBiller,
    private val store: CounterStore,
    private val drafts: DraftStore,
    private val approvals: ApprovalController,
    val session: StaffSession,
    events: AppEvents,
) : BaseViewModel(events) {
    private var orderIds: List<UUID> = saved.get<String>("orders").orEmpty().split(",").filter { it.isNotBlank() }.mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
    private var pending: PendingBill? = if (orderIds.isEmpty()) counter.pending else null
    private val payRequestId = UUID.randomUUID().toString()
    private val offlineBillId = UUID.randomUUID()
    private var versions: Map<String, Int> = emptyMap()
    private var orders: List<OrderDto> = emptyList()
    private var billId: UUID? = null

    private val _mode = MutableStateFlow(BillMode.LOADING)
    val mode: StateFlow<BillMode> = _mode.asStateFlow()
    private val _totals = MutableStateFlow<Totals?>(null)
    val totals: StateFlow<Totals?> = _totals.asStateFlow()
    val title = MutableStateFlow("")
    val problem = MutableStateFlow<L?>(null)
    val finished = MutableStateFlow(false)

    // what the cashier entered
    val discount = MutableStateFlow<DiscountIn?>(null)
    val discountReason = MutableStateFlow("")
    val customerName = MutableStateFlow("")
    val customerPhone = MutableStateFlow("")
    /** The customer account paid against (credit / wallet), online only. */
    val account = MutableStateFlow<CustomerRow?>(null)
    val found = MutableStateFlow<List<CustomerRow>>(emptyList())
    /** Manager approvals given on this screen, by what they allow (a discount, credit over the limit). */
    private val granted = HashMap<Perm, Approval>()
    /** The cart's send to the kitchen may have reached the cloud (answer lost) or did: billed offline, the cloud matches its lines. */
    private var maybeSent = pending?.tried == true

    init { load() }

    fun load() = launchSafe(onError = { problem.value = (it as? PosError)?.msg; if (_totals.value == null) _mode.value = BillMode.FAILED }) {
        problem.value = null
        if (counter.offline) { loadOffline(); return@launchSafe }
        val p = pending
        if (p != null && p.cart.isNotEmpty() && orderIds.isEmpty()) {
            // the new lines go to the kitchen first (one KOT per section); then the order is billed like any other
            val r = try {
                api.submit(SubmitReq(p.type, p.tableId, p.order?.order?.id, p.cart.map { it.toLineIn() }, p.requestId))
            } catch (e: NetworkException) {
                // it may or may not have reached the cloud; billed here, the cloud matches the lines it already has
                maybeSent = true
                problem.value = L("Could not confirm the order with the cloud. If you bill here, the kitchen slip asks the kitchen to check it was not already made.",
                    "क्लाउड से ऑर्डर की पुष्टि नहीं हुई। यहाँ बिल करने पर किचन पर्ची पर लिखा होगा कि जाँच लें कि पहले नहीं बना।")
                loadOffline(); return@launchSafe
            }
            // the lines are in the cloud now; the cart is kept only so an offline fallback bills all of it (the cloud matches it)
            drafts.clear(p.draftKey)
            counter.pending = null
            maybeSent = true
            orderIds = listOf(r.orderId)
        } else if (p != null && orderIds.isEmpty()) orderIds = listOfNotNull(p.order?.order?.id)
        if (orderIds.isEmpty()) throw PosError(L("Nothing to bill.", "बिल के लिए कुछ नहीं।"))
        try { loadOnline() } catch (e: NetworkException) { loadOffline() }
    }

    private suspend fun loadOnline() {
        orders = orderIds.map { api.order(it) }
        versions = orders.associate { it.order.id.toString() to it.order.version }
        title.value = orders.joinToString(" + ") { it.tableName ?: "#${it.order.no}" }
        orders.firstOrNull()?.let { if (customerName.value.isBlank()) { customerName.value = it.order.customerName; customerPhone.value = it.order.customerPhone } }
        val printed = orders.mapNotNull { it.order.billId }.distinct()
        if (printed.size == 1 && orders.size == 1) {
            billId = printed.first()
            _totals.value = Totals.of(api.bill(printed.first()))
            _mode.value = BillMode.PRINTED
        } else {
            if (printed.isNotEmpty()) throw PosError(L("One of these orders already has a bill. Bill it on its own.", "इनमें से एक ऑर्डर का बिल बन चुका है। उसे अलग से बिल करें।"))
            _totals.value = Totals.of(api.preview(PreviewReq(orderIds, discount.value)))
            _mode.value = BillMode.PREVIEW
        }
    }

    private fun offlineDraft(): OfflineDraft {
        val p = pending
        if (orderIds.any { it.toString() in store.state.value.unconfirmed })
            throw PosError(L("This bill may already be saved online, but the answer did not arrive. Wait for the internet to check before billing it again.",
                "यह बिल शायद ऑनलाइन सेव हो चुका है, पर जवाब नहीं आया। फिर से बिल करने से पहले इंटरनेट आने का इंतज़ार करें।"))
        // from a cart: the order as it was before the cart was sent (a newer copy may already hold the cart's lines)
        val order = if (p != null) p.order else orderIds.singleOrNull()?.let { id -> store.running.value.firstOrNull { it.order.id == id } }
        if (orderIds.size > 1) throw PosError(L("Tables can be billed together only with internet. Bill them one by one.", "टेबल एक साथ सिर्फ़ इंटरनेट से बिल होती हैं। एक-एक करके बिल करें।"))
        if (p == null && order == null) throw PosError(L("This order is not on this counter. Wait for the internet.", "यह ऑर्डर इस काउंटर पर नहीं है। इंटरनेट का इंतज़ार करें।"))
        return OfflineDraft(
            type = order?.order?.type ?: p!!.type, tableId = order?.order?.tableId ?: p?.tableId, order = order, cart = p?.cart.orEmpty().map { it.toLineIn() },
            discount = discount.value, discountReason = discountReason.value, customerName = customerName.value, customerPhone = customerPhone.value,
            submitRequestId = p?.requestId.orEmpty(), maybeSent = maybeSent,
        )
    }

    private fun loadOffline() {
        val d = offlineDraft()
        title.value = d.order?.tableName ?: d.order?.let { "#${it.order.no}" } ?: com.tellex.pos.core.PrintDocs.typeLabel(d.type)
        _totals.value = Totals.of(offlineBiller.preview(d))
        _mode.value = BillMode.OFFLINE
    }

    /** Applies the discount typed (null = none) and works the bill out again. */
    fun applyDiscount(d: DiscountIn?, reason: String) = launchSafe {
        discount.value = d?.takeIf { it.value > 0 }; discountReason.value = reason.trim(); granted.remove(Perm.HIGH_DISCOUNT)
        when (_mode.value) {
            BillMode.PREVIEW -> _totals.value = Totals.of(api.preview(PreviewReq(orderIds, discount.value)))
            BillMode.OFFLINE -> _totals.value = Totals.of(offlineBiller.preview(offlineDraft()))
            else -> throw PosError(L("The bill is already printed. Void it to change the discount.", "बिल छप चुका है। छूट बदलने के लिए बिल रद्द करें।"))
        }
    }

    /** Takes [pays] and closes the bill. Asks a manager first when the discount needs one. */
    fun pay(pays: List<PayLine>) {
        val t = _totals.value ?: return
        if (pays.isEmpty() || pays.sumOf { it.amount } != t.total) {
            events.error(L("Payments must add up to ${Money.format(t.total)}.", "भुगतान ${Money.format(t.total)} के बराबर होना चाहिए।")); return
        }
        if (_mode.value == BillMode.OFFLINE && needsOfflineApproval(t)) {
            approvals.ask(Perm.HIGH_DISCOUNT) { a -> granted[Perm.HIGH_DISCOUNT] = a; doPay(pays) }
            return
        }
        doPay(pays)
    }

    private fun needsOfflineApproval(t: Totals): Boolean {
        if (t.discount == 0L || session.can(Perm.HIGH_DISCOUNT) || granted[Perm.HIGH_DISCOUNT] != null) return false
        val max = store.pack.value?.rules?.cashierMaxDiscountBps ?: return false
        return t.itemsGross > 0 && t.discount * 10_000 / t.itemsGross > max
    }

    private fun doPay(pays: List<PayLine>) = launchSafe {
        when (_mode.value) {
            BillMode.OFFLINE -> {
                val user = session.current ?: throw PosError(L("Sign in again.", "फिर से साइन इन करें।"))
                val out = offlineBiller.bill(offlineBillId, offlineDraft(), pays.map { OfflinePay(it.mode, it.amount, it.reference) }, user, granted[Perm.HIGH_DISCOUNT]?.approverId)
                pending?.let { drafts.clear(it.draftKey) }
                counter.pending = null
                events.info(L("Bill ${out.bill.label} saved on this counter. It will be sent when the internet is back.",
                    "बिल ${out.bill.label} इस काउंटर पर सेव हुआ। इंटरनेट आने पर भेज दिया जाएगा।"))
                out.printProblems.forEach { events.error(it) }
                finished.value = true
            }
            BillMode.PREVIEW -> withApproval {
                saveCustomer()
                guarded { api.quickBill(QuickBillReq(orderIds, discount.value, discountReason.value, pays.map(::payReq), payRequestId,
                    discountApproval = granted[Perm.HIGH_DISCOUNT]?.token, creditApproval = granted[Perm.CREDIT_OVER_LIMIT]?.token, versions = versions)) }
                done()
            }
            BillMode.PRINTED -> withApproval {
                guarded { api.settle(billId!!, SettleReq(pays.map(::payReq), payRequestId, granted[Perm.CREDIT_OVER_LIMIT]?.token)) }
                done()
            }
            else -> {}
        }
    }

    /** Prints the bill now; payment is taken later (dine-in). */
    fun printBill() = launchSafe {
        if (_mode.value != BillMode.PREVIEW) return@launchSafe
        withApproval {
            saveCustomer()
            billId = guarded { api.createBill(CreateBillReq(orderIds, discount.value, discountReason.value, granted[Perm.HIGH_DISCOUNT]?.token, print = true, versions = versions)).id }
            _totals.value = Totals.of(api.bill(billId!!))
            _mode.value = BillMode.PRINTED
            events.info(L("Bill printed. Take the payment when the customer pays.", "बिल छपा। ग्राहक के भुगतान पर पैसे लें।"))
        }
    }

    fun reprint() = launchSafe { billId?.let { api.reprintBill(it); events.info(L("Sent to the printer.", "प्रिंटर को भेजा।")) } }

    /** Runs [block]; if the cloud says a manager must approve (a high discount, credit over the limit), asks one and runs it again. */
    private suspend fun withApproval(block: suspend () -> Unit) {
        try { block() } catch (e: ApiException) {
            val perm = e.perm?.let { runCatching { Perm.valueOf(it) }.getOrNull() } ?: throw e
            // approved and still refused (or the one-time approval was used up): show why; the next tap asks again
            if (granted.remove(perm) != null) throw e
            approvals.ask(perm) { a -> granted[perm] = a; launchSafe { withApproval(block) } }
        }
    }

    /**
     * An online bill or payment: until the cloud answers, these orders are not billed offline (a lost answer may hide
     * a bill that was saved). Any answer from the cloud, yes or no, clears that.
     */
    private suspend fun <T> guarded(block: suspend () -> T): T {
        store.markUnconfirmed(orderIds)
        try { return block().also { store.confirmed(orderIds) } }
        catch (e: ApiException) { store.confirmed(orderIds); throw e }
    }

    private fun payReq(p: PayLine) = PayReq(p.mode, p.amount, p.reference, if (p.mode == "CREDIT" || p.mode == "WALLET") account.value?.id else null)

    /** Finds customer accounts by name or phone (for credit / wallet). */
    fun search(q: String) = launchSafe(single = false) {
        found.value = if (q.trim().length < 3) emptyList() else api.customers(q.trim()).filter { it.active }.take(20)
    }

    fun pickAccount(c: CustomerRow?) {
        account.value = c; found.value = emptyList()
        if (c != null) { if (customerName.value.isBlank()) customerName.value = c.name; if (customerPhone.value.isBlank()) customerPhone.value = c.phone }
    }

    private suspend fun saveCustomer() {
        val o = orders.singleOrNull() ?: return
        val name = customerName.value.trim(); val phone = customerPhone.value.filter(Char::isDigit)
        if (name == o.order.customerName && phone == o.order.customerPhone) return
        if (phone.isNotEmpty() && phone.length != 10) throw PosError(L("Enter a 10-digit mobile number.", "10 अंकों का मोबाइल नंबर डालें।"))
        api.info(o.order.id, InfoReq(customerName = name, customerPhone = phone, address = o.address, riderId = o.riderId, platformRef = o.order.platformRef,
            guests = o.guests, customerId = o.customerId, version = versions[o.order.id.toString()]))
        // the order's version moved on: the bill must expect the new one
        orders = listOf(api.order(o.order.id))
        versions = orders.associate { it.order.id.toString() to it.order.version }
    }

    private fun done() {
        counter.pending = null
        events.info(L("Paid.", "भुगतान हो गया।"))
        finished.value = true
    }

    /** Largest discount the cashier may give alone (for the hint), in basis points. */
    fun cashierLimitBps(): Int? = store.pack.value?.rules?.cashierMaxDiscountBps
}
