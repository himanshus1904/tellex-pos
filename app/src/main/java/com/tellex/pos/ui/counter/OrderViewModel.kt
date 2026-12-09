package com.tellex.pos.ui.counter

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.tellex.pos.cloudproto.MenuPricer
import com.tellex.pos.cloudproto.OrderDto
import com.tellex.pos.cloudproto.ReasonReq
import com.tellex.pos.cloudproto.SellItemDto
import com.tellex.pos.cloudproto.SellMenu
import com.tellex.pos.cloudproto.SubmitReq
import com.tellex.pos.core.L
import com.tellex.pos.core.Perm
import com.tellex.pos.core.PosError
import com.tellex.pos.net.Live
import com.tellex.pos.net.NetworkException
import com.tellex.pos.pos.CartLine
import com.tellex.pos.pos.Counter
import com.tellex.pos.pos.DraftStore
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
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

/**
 * Taking an order (counter and waiter phone): pick items, then send them to the kitchen (online) or, at the counter,
 * go straight to the bill. Lines not yet sent are kept on the device, with the request id that makes a resend safe.
 */
@HiltViewModel
class OrderViewModel @Inject constructor(
    saved: SavedStateHandle,
    private val api: PosApi,
    private val counter: Counter,
    private val drafts: DraftStore,
    private val live: Live,
    private val approvals: ApprovalController,
    val session: StaffSession,
    events: AppEvents,
) : BaseViewModel(events) {
    val type: String = saved.get<String>("type") ?: "DINE_IN"
    val tableId: UUID? = saved.get<String>("tableId")?.takeIf { it.isNotBlank() }?.let { runCatching { UUID.fromString(it) }.getOrNull() }
    private var orderId: UUID? = saved.get<String>("orderId")?.takeIf { it.isNotBlank() }?.let { runCatching { UUID.fromString(it) }.getOrNull() }
    private val draftKey = when { tableId != null -> "t:$tableId"; orderId != null -> "o:$orderId"; else -> "n:$type" }

    private val _menu = MutableStateFlow<SellMenu?>(null)
    val menu: StateFlow<SellMenu?> = _menu.asStateFlow()
    var pricer: MenuPricer? = null; private set
    private val _order = MutableStateFlow<OrderDto?>(null)
    val order: StateFlow<OrderDto?> = _order.asStateFlow()
    private val _cart = MutableStateFlow<List<CartLine>>(emptyList())
    val cart: StateFlow<List<CartLine>> = _cart.asStateFlow()
    val loadError = MutableStateFlow<L?>(null)
    val choosing = MutableStateFlow<SellItemDto?>(null)
    /** Set when the screen should close (KOT sent). */
    val done = MutableStateFlow(false)
    private var requestId: String = UUID.randomUUID().toString()
    /** A send with [requestId] was made and its answer lost: the kitchen may already have it. */
    private var tried = false

    init {
        drafts.load(draftKey)?.let { d -> _cart.value = d.lines; requestId = d.requestId; tried = d.tried }
        load()
        viewModelScope.launch { live.changes.collect { if ("menu" in it) reloadMenu() else if ("floor" in it && orderId != null) reloadOrder() } }
    }

    fun load() = launchSafe(onError = { loadError.value = (it as? PosError)?.msg ?: L("Could not load the menu.", "मेनू नहीं खुला।") }) {
        loadError.value = null
        setMenu(counter.menu())
        // a table that got an order meanwhile: show it so nothing is billed twice
        if (orderId == null && tableId != null) {
            val f = runCatching { counter.floor() }.getOrNull()
            orderId = f?.tables?.firstOrNull { it.id == tableId }?.order?.id
        }
        reloadOrderNow()
    }

    private fun setMenu(m: SellMenu) { _menu.value = m; pricer = MenuPricer(m) }
    private fun reloadMenu() { viewModelScope.launch { runCatching { setMenu(counter.menu()) } } }
    private fun reloadOrder() { viewModelScope.launch { runCatching { reloadOrderNow() } } }
    private suspend fun reloadOrderNow() { orderId?.let { _order.value = counter.order(it) } }

    private fun saveDraft() = drafts.save(draftKey, _cart.value, requestId, tried)

    /** Tap on an item: adds one, or asks for its size / add-ons first. */
    fun tap(item: SellItemDto) {
        val p = pricer ?: return
        if (!item.available) { events.error(L("${item.name} is out of stock.", "${item.name} स्टॉक में नहीं है।")); return }
        if (p.needsChoice(item)) { choosing.value = item; return }
        addChosen(item, null, emptyList())
    }

    fun addChosen(item: SellItemDto, variantId: UUID?, addonIds: List<UUID>) {
        if (locked()) { choosing.value = null; return }
        val p = pricer ?: return
        try {
            val priced = p.price(orderType(), item.id, variantId, addonIds)
            val addonsText = priced.addons.joinToString(", ") { "+ ${it.name}" }
            val ids = priced.addons.map { UUID.fromString(it.id) }   // menu order, so the same choice always merges
            val same = _cart.value.indexOfFirst { it.itemId == item.id && it.variantId == variantId && it.addonIds == ids && it.note.isBlank() }
            _cart.value = if (same >= 0) _cart.value.mapIndexed { i, l -> if (i == same) l.copy(qty = (l.qty + 1).coerceAtMost(999)) else l }
            else _cart.value + CartLine(UUID.randomUUID().toString(), item.id, variantId, ids, 1, "", item.name, item.nameHi,
                priced.variant?.name.orEmpty(), addonsText, priced.unitPrice, item.isVeg)
            choosing.value = null
            saveDraft()
        } catch (e: PosError) { events.error(e.msg) }
    }

    /** A cart whose send may have reached the cloud must not change before it is sent again (a resend returns the first result). */
    private fun locked(): Boolean {
        if (tried) events.error(L("This order may already be in the kitchen. Send it again first (it will not repeat), then change it.",
            "यह ऑर्डर शायद किचन पहुँच चुका है। पहले फिर से भेजें (दोहराया नहीं जाएगा), फिर बदलें।"))
        return tried
    }

    fun setQty(key: String, qty: Int) {
        if (locked()) return
        _cart.value = if (qty <= 0) _cart.value.filterNot { it.key == key } else _cart.value.map { if (it.key == key) it.copy(qty = qty.coerceAtMost(999)) else it }
        saveDraft()
    }

    fun setNote(key: String, note: String) {
        if (locked()) return
        _cart.value = _cart.value.map { if (it.key == key) it.copy(note = note.trim().take(80)) else it }
        saveDraft()
    }

    fun clearCart() { _cart.value = emptyList(); requestId = UUID.randomUUID().toString(); tried = false; drafts.clear(draftKey) }

    fun orderType(): String = _order.value?.order?.type ?: type

    /** Sends the new lines to the kitchen. Safe to tap again after a failure: the same request is never applied twice. */
    fun send() = launchSafe {
        val lines = _cart.value
        if (lines.isEmpty()) throw PosError(L("Add at least one item.", "कम से कम एक आइटम जोड़ें।"))
        if (counter.offline) throw PosError(L("No internet: the order cannot be sent to the kitchen now. At the counter, use Bill to bill and print here.",
            "इंटरनेट नहीं: ऑर्डर अभी किचन नहीं भेज सकते। काउंटर पर बिल दबाकर यहीं बिल और प्रिंट करें।"))
        try {
            val r = api.submit(SubmitReq(orderType(), tableId ?: _order.value?.order?.tableId, _order.value?.order?.id, lines.map { it.toLineIn() }, requestId))
            orderId = r.orderId
            clearCart()
            events.info(L("Sent to the kitchen.", "किचन भेज दिया।"))
            done.value = true
        } catch (e: NetworkException) {
            tried = true; saveDraft()
            throw PosError(L("Not sent: no internet. Tap Send again when it is back; it will not be sent twice.",
                "नहीं भेजा: इंटरनेट नहीं। इंटरनेट आने पर फिर से भेजें दबाएँ; दो बार नहीं जाएगा।"))
        }
    }

    /** At the counter: bill what is on the order plus the new lines. Returns true when the bill screen should open. */
    fun prepareBill(): Boolean {
        val o = _order.value
        if (o == null && _cart.value.isEmpty()) { events.error(L("Add at least one item.", "कम से कम एक आइटम जोड़ें।")); return false }
        counter.pending = PendingBill(orderType(), tableId ?: o?.order?.tableId, o, _cart.value, requestId, draftKey, tried)
        return true
    }

    fun requestBill() = launchSafe {
        val id = _order.value?.order?.id ?: throw PosError(L("Send the order first.", "पहले ऑर्डर भेजें।"))
        api.requestBill(id)
        events.info(L("The counter was told to bring the bill.", "काउंटर को बिल लाने के लिए बता दिया।"))
    }

    /** Free and busy tables to move this order to (busy = the two orders are merged). */
    val tables = MutableStateFlow<List<com.tellex.pos.cloudproto.FloorTable>>(emptyList())
    fun loadTables() = launchSafe(single = false) { tables.value = counter.floor().tables.filter { it.id != _order.value?.order?.tableId } }

    /** Moves the whole order to [table]; onto a busy table it is merged with the order there (needs permission or a manager). */
    fun moveTo(table: UUID) {
        val o = _order.value?.order ?: return
        approvals.require(Perm.MOVE_TABLE) { a ->
            launchSafe {
                if (counter.offline) throw PosError(L("Moving tables needs internet.", "टेबल बदलने के लिए इंटरनेट चाहिए।"))
                api.move(o.id, com.tellex.pos.cloudproto.MoveReq(table, approval = a?.token))
                events.info(L("Moved.", "टेबल बदल दी।"))
                done.value = true
            }
        }
    }

    /** Cancels [qty] of a line already sent to the kitchen (needs permission or a manager). */
    fun cancelItem(itemId: UUID, qty: Int, reason: String) {
        approvals.require(Perm.CANCEL_ITEM) { a ->
            launchSafe {
                api.cancelItem(itemId, ReasonReq(reason, a?.token, _order.value?.order?.version, qty = qty))
                events.info(L("Item cancelled.", "आइटम रद्द हुआ।"))
                reloadOrderNow()
            }
        }
    }
}
