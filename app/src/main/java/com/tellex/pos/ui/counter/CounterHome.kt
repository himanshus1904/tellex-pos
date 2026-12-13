package com.tellex.pos.ui.counter

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CallMerge
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.DeliveryDining
import androidx.compose.material.icons.filled.EventAvailable
import androidx.compose.material.icons.filled.Payments
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ShoppingBag
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavHostController
import com.tellex.pos.cloudproto.Floor
import com.tellex.pos.cloudproto.FloorTable
import com.tellex.pos.cloudproto.OrderBrief
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.Perm
import com.tellex.pos.core.PrintDocs
import com.tellex.pos.device.DeviceStore
import com.tellex.pos.net.Cloud
import com.tellex.pos.net.Live
import com.tellex.pos.pos.Counter
import com.tellex.pos.pos.CounterStore
import com.tellex.pos.pos.CounterSync
import com.tellex.pos.pos.QueuedBill
import com.tellex.pos.pos.SignIn
import com.tellex.pos.pos.StaffSession
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.Routes
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BarActions
import com.tellex.pos.ui.components.BarItem
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.ListRow
import com.tellex.pos.ui.components.StatusPill
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val api: com.tellex.pos.pos.PosApi,
    private val counter: Counter,
    private val cloud: Cloud,
    private val live: Live,
    private val store: CounterStore,
    private val sync: CounterSync,
    private val signIn: SignIn,
    val session: StaffSession,
    device: DeviceStore,
    events: AppEvents,
) : BaseViewModel(events) {
    private val _floor = MutableStateFlow<Floor?>(null)
    val floor: StateFlow<Floor?> = _floor.asStateFlow()
    private val _offline = MutableStateFlow(counter.offline)
    val offline: StateFlow<Boolean> = _offline.asStateFlow()
    val loadError = MutableStateFlow<L?>(null)
    val queue: StateFlow<List<QueuedBill>> = store.queue
    val registration = device.registration
    val entitlement = device.entitlement
    private var loading: Job? = null

    init {
        viewModelScope.launch { live.changes.collect { if (Live.ALL in it || "floor" in it || "bills" in it || "day" in it) refresh() } }
        viewModelScope.launch { cloud.online.collect { refresh() } }
        // offline: the floor comes from the counter's copy, which changes when bills are made or the copy is refreshed
        viewModelScope.launch { combine(store.running, store.queue, store.pack) { _, _, _ -> }.collect { if (counter.offline) refresh() } }
        viewModelScope.launch { while (true) { delay(20_000); refresh() } }
    }

    fun refresh() {
        if (loading?.isActive == true) return
        loading = viewModelScope.launch {
            try {
                _floor.value = counter.floor(); loadError.value = null
            } catch (e: com.tellex.pos.core.PosError) {
                if (_floor.value == null) loadError.value = e.msg
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                if (_floor.value == null) loadError.value = L("Could not load tables.", "टेबल लोड नहीं हुईं।")
            }
            _offline.value = counter.offline
        }
    }

    fun can(p: Perm) = session.can(p)

    val heads = MutableStateFlow<List<com.tellex.pos.cloudproto.ExpenseHeadRow>>(emptyList())
    fun loadHeads() = launchSafe(single = false) { heads.value = api.expenseHeads().filter { it.active } }

    /** Cash paid out of the drawer (milk, vegetables, gas). [requestId] is made once per dialog so a retry is not counted twice. */
    fun addExpense(head: java.util.UUID, amount: Long, mode: String, paidTo: String, note: String, requestId: String, onDone: () -> Unit) = launchSafe {
        if (counter.offline) throw com.tellex.pos.core.PosError(L("Expenses need internet.", "खर्च के लिए इंटरनेट चाहिए।"))
        if (amount <= 0) throw com.tellex.pos.core.PosError(L("Enter the amount.", "राशि लिखें।"))
        api.addExpense(com.tellex.pos.cloudproto.ExpenseReq(com.tellex.pos.cloudproto.ExpenseIn(head, java.time.Instant.now(), amount, mode, paidTo.trim(), note.trim()), requestId))
        events.info(L("Expense saved.", "खर्च सेव हुआ।")); onDone()
    }
    fun sendNow() = sync.poke()
    fun signOut() = launchSafe { signIn.signOut() }
}

/**
 * The counter's (and the waiter phone's) home: the floor with every table and its running order, other running orders
 * (takeaway, delivery, Swiggy, Zomato), and the way into a new order or a quick bill. Shows whether the device is online
 * and how many offline bills are waiting to be sent.
 */
@Composable
fun CounterHome(nav: NavHostController, waiter: Boolean = false, onLang: (() -> Unit)? = null, vm: HomeViewModel = hiltViewModel()) {
    val floor by vm.floor.collectAsState()
    val offline by vm.offline.collectAsState()
    val loadError by vm.loadError.collectAsState()
    val queue by vm.queue.collectAsState()
    val user by vm.session.user.collectAsState()
    val reg by vm.registration.collectAsState()
    val ent by vm.entitlement.collectAsState()
    var tab by rememberSaveable { mutableStateOf(0) }
    var showQueue by remember { mutableStateOf(false) }
    var showExpense by remember { mutableStateOf(false) }
    var showAbout by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { vm.refresh() }
    val canBill = !waiter && vm.can(Perm.BILL_AND_PAY)

    Column(Modifier.fillMaxSize()) {
        TxTopBar(reg?.outletName ?: tr(T.appName), subtitle = listOfNotNull(user?.name, reg?.label).joinToString(" · ")) {
            BarActions(listOfNotNull(
                if (!waiter && queue.isNotEmpty()) BarItem(tr(L("${queue.size} to send", "${queue.size} भेजने हैं")), Icons.Filled.CloudUpload) { showQueue = true } else null,
                if (!waiter && ent?.addons?.contains("ONLINE") == true) BarItem(tr(L("Online", "ऑनलाइन")), Icons.Filled.DeliveryDining) { nav.navigate(Routes.ONLINE) } else null,
                if (!waiter) BarItem(tr(L("Bills", "बिल")), Icons.AutoMirrored.Filled.ReceiptLong) { nav.navigate(Routes.BILLS) } else null,
                if (!waiter && vm.can(Perm.EXPENSES)) BarItem(tr(L("Expense", "खर्च")), Icons.Filled.Payments) { vm.loadHeads(); showExpense = true } else null,
                if (!waiter && vm.can(Perm.MANAGE_DAY)) BarItem(tr(L("Day", "दिन")), Icons.Filled.EventAvailable) { nav.navigate(Routes.DAY) } else null,
                if (!waiter && (vm.can(Perm.VIEW_REPORTS) || vm.can(Perm.BILL_AND_PAY) || vm.can(Perm.MANAGE_DAY)))
                    BarItem(tr(L("Sales", "बिक्री")), Icons.Filled.BarChart) { nav.navigate(Routes.INSIGHTS) } else null,
                BarItem(tr(L("Sign out", "साइन आउट")), Icons.AutoMirrored.Filled.Logout) { vm.signOut() },
            ))
        }
        Row(Modifier.fillMaxWidth().background(if (offline) TxColors.DangerSoft else TxColors.PaySoft).padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (offline) tr(L("No internet. Bills are saved on this counter and sent later.", "इंटरनेट नहीं। बिल इस काउंटर पर सेव होकर बाद में भेजे जाएँगे।"))
                    .takeIf { !waiter } ?: tr(L("No internet. Orders cannot be sent.", "इंटरनेट नहीं। ऑर्डर नहीं भेज सकते।"))
                else tr(L("Online", "ऑनलाइन")),
                color = if (offline) TxColors.Danger else TxColors.Pay, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f),
            )
            if (floor != null && !floor!!.dayOpen && !waiter) StatusPill(tr(L("Day not started", "दिन शुरू नहीं हुआ")), TxColors.Running, TxColors.RunningSoft)
            TextButton({ showAbout = true }) { Text(tr(L("About ${com.tellex.pos.core.Brand.PRODUCT}", "डाइनएक्स के बारे में")), color = TxColors.Muted) }
        }
        if (!waiter) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            // on a phone the three buttons share the width, so they go without icons rather than break a word in two
            val phone = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp < 600
            if (canBill) BigButton(tr(L("Quick bill", "क्विक बिल")), { nav.navigate(Routes.order("EXPRESS")) }, Modifier.weight(1f), icon = Icons.Filled.Bolt.takeUnless { phone }, height = 52.dp)
            BigButton(tr(L("Takeaway", "टेकअवे")), { nav.navigate(Routes.order("TAKEAWAY")) }, Modifier.weight(1f), kind = BtnKind.BRAND, icon = Icons.Filled.ShoppingBag.takeUnless { phone }, height = 52.dp)
            BigButton(tr(L("Delivery", "डिलीवरी")), { nav.navigate(Routes.order("DELIVERY")) }, Modifier.weight(1f), kind = BtnKind.NEUTRAL, height = 52.dp)
        }
        val f = floor
        when {
            f == null && loadError != null -> EmptyState(tr(loadError!!), action = { BigButton(tr(T.retry), { vm.refresh() }, kind = BtnKind.NEUTRAL, icon = Icons.Filled.Refresh) })
            f == null -> EmptyState("…")
            else -> {
                TabRow(tab) {
                    Tab(tab == 0, { tab = 0 }, text = { Text(tr(L("Tables", "टेबल"))) })
                    Tab(tab == 1, { tab = 1 }, text = { Text(tr(L("Other orders (${f.others.size})", "बाकी ऑर्डर (${f.others.size})"))) })
                }
                if (tab == 0) TablesGrid(f, canBill && !offline, onTable = { t ->
                    val o = t.order
                    when {
                        o == null -> nav.navigate(Routes.order("DINE_IN", tableId = t.id))
                        o.billId != null && canBill -> nav.navigate(Routes.bill(listOf(o.id)))
                        else -> nav.navigate(Routes.order(o.type, tableId = t.id, orderId = o.id))
                    }
                }, onGroup = { ids -> nav.navigate(Routes.bill(ids)) })
                else OthersList(f.others) { o ->
                    if (o.billId != null && canBill) nav.navigate(Routes.bill(listOf(o.id))) else nav.navigate(Routes.order(o.type, orderId = o.id))
                }
            }
        }
    }
    if (showAbout) com.tellex.pos.ui.components.AboutDialog(reg, onDismiss = { showAbout = false })
    if (showExpense) ExpenseDialog(vm, onDismiss = { showExpense = false })
    if (showQueue) QueueDialog(queue, offline, onSend = { vm.sendNow() }, onDismiss = { showQueue = false })
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun TablesGrid(f: Floor, canGroup: Boolean, onTable: (FloorTable) -> Unit, onGroup: (List<java.util.UUID>) -> Unit) {
    var groupMode by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf(setOf<java.util.UUID>()) }
    if (f.tables.isEmpty()) { EmptyState(tr(L("No tables yet. Add them in the website: Floor.", "अभी कोई टेबल नहीं। वेबसाइट में जोड़ें: फ़्लोर।"))); return }
    Column(Modifier.fillMaxSize()) {
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (canGroup) {
                if (!groupMode) BigButton(tr(L("Bill tables together", "टेबल साथ में बिल करें")), { groupMode = true; picked = emptySet() }, kind = BtnKind.NEUTRAL, icon = Icons.Filled.CallMerge, height = 44.dp)
                else {
                    BigButton(tr(L("Bill ${picked.size} tables", "${picked.size} टेबल का बिल")), {
                        groupMode = false; onGroup(f.tables.filter { it.id in picked }.mapNotNull { it.order?.id })
                    }, enabled = picked.size >= 2, kind = BtnKind.INFO, height = 44.dp)
                    BigButton(tr(T.cancel), { groupMode = false }, kind = BtnKind.NEUTRAL, icon = Icons.Filled.Close, height = 44.dp)
                }
            }
        }
        val areaNames = f.areas.associate { it.id to it.name }
        val byArea = f.tables.groupBy { it.areaId }
        LazyVerticalGrid(GridCells.Adaptive(104.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            byArea.forEach { (areaId, tables) ->
                if (byArea.size > 1) item(span = { GridItemSpan(maxLineSpan) }, key = "a$areaId") {
                    Text(areaNames[areaId].orEmpty().uppercase(), style = MaterialTheme.typography.titleMedium, color = TxColors.Muted, modifier = Modifier.padding(top = 4.dp))
                }
                items(tables, key = { it.id }) { t ->
                    val selectable = t.order != null && t.order.billId == null && t.order.status == "OPEN"
                    TableTile(t, selected = t.id in picked, dim = groupMode && !selectable) {
                        if (groupMode) { if (selectable) picked = if (t.id in picked) picked - t.id else picked + t.id } else onTable(t)
                    }
                }
            }
        }
    }
}

@Composable
private fun TableTile(t: FloorTable, selected: Boolean, dim: Boolean, onClick: () -> Unit) {
    val o = t.order
    val billed = o?.billId != null
    val (bg, fg, border) = when {
        o == null -> Triple(TxColors.Surface, TxColors.Ink, TxColors.Line)
        billed -> Triple(TxColors.InfoSoft, TxColors.Info, TxColors.Info)
        else -> Triple(TxColors.RunningSoft, TxColors.Running, TxColors.Running)
    }
    Surface(
        onClick = onClick, shape = MaterialTheme.shapes.large, color = if (selected) TxColors.PaySoft else bg,
        border = BorderStroke(if (selected) 4.dp else 2.dp, if (selected) TxColors.Pay else if (o?.billRequested == true && !billed) TxColors.Danger else border),
        modifier = Modifier.heightIn(min = 104.dp).alpha(if (dim) 0.35f else 1f),
    ) {
        Column(Modifier.padding(12.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Text(t.name, style = MaterialTheme.typography.headlineSmall, color = TxColors.Ink, textAlign = TextAlign.Center)
            Spacer(Modifier.height(4.dp))
            if (o == null) Text(tr(L("Free", "खाली")), style = MaterialTheme.typography.bodyMedium, color = TxColors.Muted)
            else {
                Text(Money.short(o.billTotal ?: o.amount), style = MaterialTheme.typography.titleMedium, color = fg)
                Text(if (billed) tr(L("Bill printed", "बिल छपा")) else tr(L("${minutes(o.since)} min", "${minutes(o.since)} मिनट")), style = MaterialTheme.typography.bodySmall, color = fg)
                if (o.readyKots > 0) Text(tr(L("Food ready", "खाना तैयार")), style = MaterialTheme.typography.labelSmall, color = TxColors.Pay)
                if (o.billRequested && !billed) Text(tr(L("BILL ASKED", "बिल माँगा")), style = MaterialTheme.typography.labelSmall, color = Color.White,
                    modifier = Modifier.padding(top = 2.dp).background(TxColors.Danger, MaterialTheme.shapes.small).padding(horizontal = 6.dp, vertical = 1.dp))
            }
        }
    }
}

private fun minutes(since: Long) = ((System.currentTimeMillis() - since) / 60_000).coerceAtLeast(0)

@Composable
private fun OthersList(list: List<OrderBrief>, onOpen: (OrderBrief) -> Unit) {
    if (list.isEmpty()) { EmptyState(tr(L("No other running orders.", "कोई और चालू ऑर्डर नहीं।"))); return }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        list.forEach { o ->
            val who = listOf(o.customerName, o.platformRef).filter { it.isNotBlank() }.joinToString(" · ")
            ListRow(
                "${PrintDocs.typeLabel(o.type)} #${o.no}", listOf(who, "${minutes(o.since)} min").filter { it.isNotBlank() }.joinToString(" · "),
                trailing = {
                    Column(horizontalAlignment = Alignment.End) {
                        Text(Money.format(o.billTotal ?: o.amount), style = MaterialTheme.typography.titleMedium)
                        if (o.billId != null) Text(tr(L("Bill printed", "बिल छपा")), color = TxColors.Info, style = MaterialTheme.typography.bodySmall)
                    }
                },
                onClick = { onOpen(o) },
            )
        }
    }
}

@Composable
private fun ExpenseDialog(vm: HomeViewModel, onDismiss: () -> Unit) {
    val heads by vm.heads.collectAsState()
    val busy by vm.busy.collectAsState()
    val requestId = remember { java.util.UUID.randomUUID().toString() }
    var head by remember { mutableStateOf<java.util.UUID?>(null) }
    var amount by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf("CASH") }
    var paidTo by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(L("Expense", "खर्च"))) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                com.tellex.pos.ui.components.Dropdown(tr(L("For", "किसलिए")), heads.map { it.id to it.name }, head, { head = it })
                com.tellex.pos.ui.components.MoneyField(amount, { amount = it }, tr(L("Amount", "राशि")))
                com.tellex.pos.ui.components.ChoiceRow(listOf("CASH" to tr(L("Cash", "कैश")), "UPI" to "UPI", "CARD" to tr(L("Card", "कार्ड"))), mode, { mode = it })
                com.tellex.pos.ui.components.TxField(paidTo, { paidTo = it }, tr(L("Paid to", "किसे दिया")), maxLen = 60)
                com.tellex.pos.ui.components.TxField(note, { note = it }, tr(L("Note (optional)", "नोट (वैकल्पिक)")), maxLen = 200)
            }
        },
        confirmButton = {
            BigButton(tr(T.save), { head?.let { h -> vm.addExpense(h, Money.parse(amount) ?: 0, mode, paidTo, note, requestId, onDismiss) } },
                enabled = head != null && (Money.parse(amount) ?: 0) > 0, loading = busy, height = 48.dp)
        },
        dismissButton = { BigButton(tr(T.close), onDismiss, kind = BtnKind.NEUTRAL, height = 48.dp) },
    )
}

@Composable
private fun QueueDialog(queue: List<QueuedBill>, offline: Boolean, onSend: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(L("Bills waiting to be sent", "भेजने के लिए बचे बिल"))) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(tr(L("These bills were made without internet. They are safe on this counter and are sent by themselves when the internet is back.",
                    "ये बिल इंटरनेट के बिना बने। ये इस काउंटर पर सुरक्षित हैं और इंटरनेट आने पर अपने-आप भेज दिए जाएँगे।")), color = TxColors.Muted)
                queue.forEach { q ->
                    ListRow(q.bill.label, if (q.status == QueuedBill.FAILED) q.message else tr(L("Waiting", "बाकी")),
                        trailing = { Text(Money.format(q.bill.total), style = MaterialTheme.typography.titleMedium) })
                }
            }
        },
        confirmButton = { BigButton(tr(L("Send now", "अभी भेजें")), { onSend(); onDismiss() }, enabled = !offline, height = 48.dp) },
        dismissButton = { BigButton(tr(T.close), onDismiss, kind = BtnKind.NEUTRAL, height = 48.dp) },
    )
}
