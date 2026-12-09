package com.tellex.pos.ui.waiter

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tellex.pos.core.L
import com.tellex.pos.data.SecretBox
import com.tellex.pos.sync.LanPrefs
import com.tellex.pos.sync.client.LanError
import com.tellex.pos.sync.client.WaiterClient
import com.tellex.pos.sync.server.FloorDto
import com.tellex.pos.sync.server.HelloDto
import com.tellex.pos.sync.server.IdReq
import com.tellex.pos.sync.server.ItemDto
import com.tellex.pos.sync.server.LoginReq
import com.tellex.pos.sync.server.MenuDto
import com.tellex.pos.sync.server.OkDto
import com.tellex.pos.sync.server.OrderDto
import com.tellex.pos.sync.server.SubmitLineDto
import com.tellex.pos.sync.server.SubmitReq
import com.tellex.pos.sync.server.SubmitRes
import com.tellex.pos.sync.server.UserDto
import com.tellex.pos.ui.AppEvents
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.util.UUID
import javax.inject.Inject

enum class WStage { PAIR, STAFF, TABLES, ORDER }

/** What the waiter is adding, kept (encrypted) on the phone until the main device confirms it. */
@Serializable
data class Draft(
    val type: String, val tableId: Long?, val orderId: Long?, val label: String,
    val lines: List<SubmitLineDto> = emptyList(), val requestId: String = UUID.randomUUID().toString(), val pending: Boolean = false,
)

enum class SendState { IDLE, SENDING, PENDING }

@HiltViewModel
class WaiterViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val client: WaiterClient,
    private val prefs: LanPrefs,
    private val events: AppEvents,
) : ViewModel() {
    private val store = ctx.getSharedPreferences("waiter", Context.MODE_PRIVATE)

    private var currentOrderId: Long? = null
    val label = MutableStateFlow("")
    private val _stage = MutableStateFlow(if (client.isPaired()) WStage.STAFF else WStage.PAIR)
    val stage: StateFlow<WStage> = _stage.asStateFlow()
    val online = client.online
    val restaurant = MutableStateFlow(prefs.waiterLink()?.restaurant.orEmpty())
    val staff = MutableStateFlow<List<UserDto>>(emptyList())
    val hello = MutableStateFlow<HelloDto?>(null)
    val floor = MutableStateFlow<FloorDto?>(null)
    val menu = MutableStateFlow<MenuDto?>(null)
    val order = MutableStateFlow<OrderDto?>(null)
    val draft = MutableStateFlow(loadDraft())
    val send = MutableStateFlow(if (draft.value?.pending == true) SendState.PENDING else SendState.IDLE)
    val busy = MutableStateFlow(false)
    val loginError = MutableStateFlow<String?>(null)
    private var liveJob: Job? = null
    private var retryJob: Job? = null

    val phoneName: String = (Build.MODEL ?: "Waiter phone").take(30)

    init { if (client.isPaired()) loadStaff() }

    private fun fail(e: Throwable) {
        if (e is CancellationException) throw e
        val l = (e as? LanError)?.msg ?: L("Something went wrong. Try again.", "कुछ गड़बड़ हुई। दोबारा कोशिश करें।")
        if (e is LanError && e.code == "PAIR") { client.unpair(); _stage.value = WStage.PAIR }
        if (e is LanError && e.code == "LOGIN") { _stage.value = WStage.STAFF; loadStaff() }
        events.error(l)
    }

    private fun act(block: suspend () -> Unit) = viewModelScope.launch {
        busy.value = true
        try { block() } catch (e: Exception) { fail(e) } finally { busy.value = false }
    }

    // ---------- pairing ----------
    fun pairFromQr(text: String, name: String) {
        val u = runCatching { Uri.parse(text) }.getOrNull()
        if (u == null || u.scheme != "tellexpos" || u.host != "pair") { events.error(L("This is not a Tellex pairing code.", "यह Tellex पेयरिंग कोड नहीं है।")); return }
        pair(u.getQueryParameter("h").orEmpty(), u.getQueryParameter("p")?.toIntOrNull() ?: 8686, u.getQueryParameter("s").orEmpty(), name, u.getQueryParameter("b").orEmpty())
    }

    fun pair(host: String, port: Int, secret: String, name: String, boxId: String = "") = act {
        if (!Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(host.trim())) throw LanError(L("Enter the address shown on the main device (like 192.168.1.20).", "मुख्य डिवाइस पर दिखा पता डालें (जैसे 192.168.1.20)।"))
        restaurant.value = client.pair(host.trim(), port, secret.trim().uppercase(), name.ifBlank { phoneName }, boxId)
        events.info(L("Connected to ${restaurant.value}", "${restaurant.value} से जुड़ गया"))
        _stage.value = WStage.STAFF
        loadStaff()
    }

    fun unpair() { client.unpair(); _stage.value = WStage.PAIR; staff.value = emptyList() }

    // ---------- login ----------
    fun loadStaff() = viewModelScope.launch {
        try { staff.value = client.get("/api/staff") } catch (e: Exception) { if (e is LanError && e.code == "PAIR") fail(e) else if (e is LanError) loginError.value = e.msg.en }
    }

    fun login(u: UserDto, pin: String) = act {
        loginError.value = null
        try {
            val h = client.post<LoginReq, HelloDto>("/api/login", LoginReq(u.id, pin))
            if ("TAKE_ORDER" !in h.perms) throw LanError(L("You cannot take orders.", "आप ऑर्डर नहीं ले सकते।"))
            hello.value = h; restaurant.value = h.restaurant
            _stage.value = if (draft.value != null) WStage.ORDER else WStage.TABLES
            startLive(); refreshAll()
            if (draft.value?.pending == true) retryPending()
        } catch (e: LanError) { if (e.code == "WRONG_PIN" || e.code == "LOCKED" || e.status == 401 || e.status == 423) loginError.value = e.msg.en else throw e }
    }

    fun lock() = viewModelScope.launch {
        runCatching { client.call("POST", "/api/logout", "{}") }
        client.staffToken = null; hello.value = null; liveJob?.cancel(); _stage.value = WStage.STAFF; loadStaff()
    }

    // ---------- live data ----------
    private fun startLive() {
        liveJob?.cancel()
        liveJob = viewModelScope.launch {
            client.topics().collect { t ->
                if ("floor" in t || "hello" in t) { refreshFloor(); if (_stage.value == WStage.ORDER) refreshOrder() }
                if ("menu" in t || "hello" in t) refreshMenu()
            }
        }
    }

    fun refreshAll() = viewModelScope.launch { refreshFloor(); refreshMenu(); refreshOrder() }
    private suspend fun refreshFloor() { runCatching { floor.value = client.get("/api/floor") }.onFailure { if (it is LanError && !it.network) fail(it) } }
    private suspend fun refreshMenu() { runCatching { menu.value = client.get("/api/menu") } }
    private suspend fun refreshOrder() {
        val id = draft.value?.orderId ?: currentOrderId ?: run { order.value = null; return }
        runCatching { order.value = client.get("/api/order?id=$id") }.onFailure { if (it is LanError && !it.network) fail(it) }
    }

    // ---------- order ----------

    /** Open a table / order. Keeps an unsent draft for the same table. */
    fun open(type: String, tableId: Long?, orderId: Long?, title: String) {
        val d = draft.value
        if (d != null && (d.tableId != tableId || (tableId == null && d.orderId != orderId)) && d.lines.isNotEmpty()) {
            events.error(L("Send or clear the items for ${d.label} first.", "पहले ${d.label} के आइटम भेजें या हटाएँ।"))
            _stage.value = WStage.ORDER; return
        }
        currentOrderId = orderId
        label.value = title
        if (d == null || d.lines.isEmpty()) saveDraft(Draft(type, tableId, orderId, title))
        order.value = null
        _stage.value = WStage.ORDER
        viewModelScope.launch { refreshOrder() }
    }

    fun backToTables() {
        if (draft.value?.lines.isNullOrEmpty()) saveDraft(null)
        _stage.value = WStage.TABLES
        viewModelScope.launch { refreshFloor() }
    }

    /** Item waiting for its size / add-ons to be chosen. */
    val choosing = MutableStateFlow<ItemDto?>(null)

    fun hasOptions(i: ItemDto): Boolean {
        val m = menu.value ?: return false
        return m.variants.any { it.itemId == i.id } || m.itemGroups[i.id.toString()].orEmpty().isNotEmpty()
    }

    fun add(i: ItemDto) {
        if (draft.value?.pending != false) return
        if (i.out) { events.error(L("${i.name} is out of stock.", "${i.name} स्टॉक में नहीं है।")); return }
        if (hasOptions(i)) { choosing.value = i; return }
        addLine(SubmitLineDto(i.id, 1))
    }

    fun addChosen(i: ItemDto, variantId: Long?, addonIds: List<Long>) {
        choosing.value = null
        addLine(SubmitLineDto(i.id, 1, "", variantId, addonIds))
    }

    private fun addLine(line: SubmitLineDto) {
        val d = draft.value ?: return
        if (d.pending) return
        val lines = d.lines.toMutableList()
        val idx = lines.indexOfLast { it.menuItemId == line.menuItemId && it.note.isEmpty() && it.variantId == line.variantId && it.addonIds == line.addonIds }
        if (idx >= 0) lines[idx] = lines[idx].copy(qty = (lines[idx].qty + 1).coerceAtMost(999)) else lines += line
        saveDraft(d.copy(lines = lines))
    }

    fun setQty(index: Int, qty: Int) {
        val d = draft.value ?: return
        if (d.pending) return
        val lines = d.lines.toMutableList()
        if (index !in lines.indices) return
        if (qty <= 0) lines.removeAt(index) else lines[index] = lines[index].copy(qty = qty.coerceAtMost(999))
        saveDraft(d.copy(lines = lines))
    }

    fun setNote(index: Int, note: String) {
        val d = draft.value ?: return
        if (d.pending || index !in d.lines.indices) return
        saveDraft(d.copy(lines = d.lines.toMutableList().also { it[index] = it[index].copy(note = note.take(80)) }))
    }

    fun clearDraft() { val d = draft.value ?: return; if (!d.pending) saveDraft(d.copy(lines = emptyList(), requestId = UUID.randomUUID().toString())) }

    fun sendKot() {
        val d = draft.value ?: return
        if (d.lines.isEmpty() || send.value == SendState.SENDING) return
        saveDraft(d.copy(pending = true)) // from now on the same requestId is reused until the main device confirms
        trySend()
    }

    private fun trySend() = viewModelScope.launch {
        val d = draft.value ?: return@launch
        send.value = SendState.SENDING
        try {
            val r = client.post<SubmitReq, SubmitRes>("/api/order/submit", SubmitReq(d.requestId, d.type, d.tableId, d.orderId, d.lines))
            currentOrderId = r.orderId
            saveDraft(Draft(d.type, d.tableId, r.orderId, d.label))
            send.value = SendState.IDLE
            events.info(L("KOT sent to kitchen", "KOT किचन भेजा गया"))
            refreshOrder()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (e is LanError && e.network) { send.value = SendState.PENDING; retryPending() }
            else { saveDraft(d.copy(pending = false)); send.value = SendState.IDLE; fail(e) }
        }
    }

    /** Keeps re-sending the same request (same id → never a duplicate KOT) until the main device answers. */
    private fun retryPending() {
        if (retryJob?.isActive == true) return
        retryJob = viewModelScope.launch {
            while (draft.value?.pending == true) {
                delay(4_000)
                if (send.value != SendState.SENDING && client.staffToken != null) trySend().join()
            }
        }
    }

    fun requestBill() = act {
        val id = order.value?.id ?: currentOrderId ?: throw LanError(L("Send the order first.", "पहले ऑर्डर भेजें।"))
        client.post<IdReq, OkDto>("/api/order/request-bill", IdReq(id))
        events.info(L("Bill requested at the counter", "काउंटर पर बिल माँगा गया"))
        refreshOrder()
    }

    // ---------- draft persistence (encrypted) ----------
    private fun saveDraft(d: Draft?) {
        draft.value = d
        if (d == null) store.edit().remove("draft").apply()
        else store.edit().putString("draft", SecretBox.seal(client.json.encodeToString(d))).apply()
    }

    private fun loadDraft(): Draft? = runCatching {
        store.getString("draft", null)?.let { client.json.decodeFromString<Draft>(SecretBox.open(it)) }
    }.getOrNull()?.also { currentOrderId = it.orderId; label.value = it.label }
}
