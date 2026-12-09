package com.tellex.pos.ui.counter

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavHostController
import com.tellex.pos.cloudproto.AggActionReq
import com.tellex.pos.cloudproto.AggOrderDto
import com.tellex.pos.cloudproto.OnlineBoard
import com.tellex.pos.cloudproto.StoreToggleReq
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.Perm
import com.tellex.pos.core.PosError
import com.tellex.pos.net.ApiException
import com.tellex.pos.net.Cloud
import com.tellex.pos.net.Live
import com.tellex.pos.pos.OnlineAlarm
import com.tellex.pos.pos.PosApi
import com.tellex.pos.pos.StaffSession
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.ApprovalController
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BarAction
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.ReasonDialog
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
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class OnlineViewModel @Inject constructor(
    private val api: PosApi,
    private val cloud: Cloud,
    private val live: Live,
    private val alarm: OnlineAlarm,
    private val approvals: ApprovalController,
    val session: StaffSession,
    events: AppEvents,
) : BaseViewModel(events) {
    private val _board = MutableStateFlow<OnlineBoard?>(null)
    val board: StateFlow<OnlineBoard?> = _board.asStateFlow()
    val loadError = MutableStateFlow<L?>(null)
    val ringing = alarm.ringing
    private var loading: Job? = null
    /** One key per order and action, kept until it succeeds: a retry after a lost answer is not done twice. */
    private val keys = HashMap<String, String>()

    init {
        viewModelScope.launch { live.changes.collect { if (Live.ALL in it || "online" in it) refresh() } }
        viewModelScope.launch { while (true) { delay(15_000); refresh() } }
    }

    fun refresh() {
        if (loading?.isActive == true) return
        loading = viewModelScope.launch {
            try { _board.value = api.onlineBoard(); loadError.value = null }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: PosError) { loadError.value = e.msg }
            catch (e: Exception) { loadError.value = L("Could not load online orders.", "ऑनलाइन ऑर्डर लोड नहीं हुए।") }
        }
    }

    fun serverNow() = System.currentTimeMillis() + cloud.clockSkew
    fun can(p: Perm) = session.can(p)
    fun mute() = alarm.mute()

    fun accept(o: AggOrderDto, prep: Int) = send(o, "ACCEPT", prep = prep,
        done = L("Accepted. KOT sent to the kitchen.", "स्वीकार किया। KOT किचन को भेजा।"))
    fun ready(o: AggOrderDto) = send(o, "READY", done = L("Marked ready. Bill made as paid online.", "तैयार किया। बिल ऑनलाइन भुगतान से बना।"))
    fun reject(o: AggOrderDto, reason: String) = send(o, "REJECT", reason = reason, done = L("Order rejected.", "ऑर्डर अस्वीकार किया।"))

    private fun send(o: AggOrderDto, action: String, prep: Int = 0, reason: String = "", done: L) = launchSafe {
        val k = "${o.id}:$action"
        val rid = keys.getOrPut(k) { "a-" + UUID.randomUUID() }
        withApproval { approval ->
            api.onlineAction(o.id, AggActionReq(action, prep, reason, rid, approval))
            keys.remove(k); events.info(done); alarm.refresh(); refresh()
        }
    }

    fun setStore(platform: String, open: Boolean) = launchSafe {
        withApproval { approval ->
            api.onlineStore(StoreToggleReq(platform, open, approval))
            events.info(if (open) L("$platform is taking orders again.", "$platform पर फिर से ऑर्डर आएँगे।") else L("$platform is paused.", "$platform रोका गया।"))
            refresh()
        }
    }

    /** Runs [block]; if the cloud says a manager must approve (rejecting, pausing), asks one and runs it with the approval. */
    private suspend fun withApproval(block: suspend (String?) -> Unit) {
        try { block(null) } catch (e: ApiException) {
            val perm = e.perm?.let { runCatching { Perm.valueOf(it) }.getOrNull() } ?: throw e
            approvals.ask(perm) { a -> launchSafe { block(a.token) } }
        }
    }
}

private val PLATFORM = mapOf("ZOMATO" to "Zomato", "SWIGGY" to "Swiggy")
private fun platformName(p: String) = PLATFORM[p] ?: L("Online", "ऑनलाइन").en
private val PREP = listOf(10, 15, 20, 25, 30, 40, 45, 60)
private val OPEN = setOf("NEW", "ACCEPTED", "READY", "DISPATCHED")

@Composable
private fun stateLabel(s: String): Triple<String, androidx.compose.ui.graphics.Color, androidx.compose.ui.graphics.Color> = when (s) {
    "NEW" -> Triple(tr(L("New", "नया")), TxColors.Danger, TxColors.DangerSoft)
    "ACCEPTED" -> Triple(tr(L("Preparing", "बन रहा है")), TxColors.Running, TxColors.RunningSoft)
    "READY" -> Triple(tr(L("Ready", "तैयार")), TxColors.Pay, TxColors.PaySoft)
    "DISPATCHED" -> Triple(tr(L("Picked up", "ले गए")), TxColors.Pay, TxColors.PaySoft)
    "COMPLETED" -> Triple(tr(L("Delivered", "पहुँच गया")), TxColors.Muted, TxColors.Paper)
    "REJECTED" -> Triple(tr(L("Rejected", "अस्वीकार")), TxColors.Muted, TxColors.Paper)
    "CANCELLED" -> Triple(tr(L("Cancelled", "रद्द")), TxColors.Muted, TxColors.Paper)
    "TIMED_OUT" -> Triple(tr(L("Timed out", "समय खत्म")), TxColors.Muted, TxColors.Paper)
    else -> Triple(s, TxColors.Muted, TxColors.Paper)
}

/** Zomato / Swiggy orders on the counter: accept with a preparation time, reject with a reason, mark food ready. */
@Composable
fun OnlineScreen(nav: NavHostController, vm: OnlineViewModel = hiltViewModel()) {
    val board by vm.board.collectAsState()
    val err by vm.loadError.collectAsState()
    val busy by vm.busy.collectAsState()
    val ringing by vm.ringing.collectAsState()
    var now by remember { mutableLongStateOf(vm.serverNow()) }
    var rejecting by remember { mutableStateOf<AggOrderDto?>(null) }
    LaunchedEffect(Unit) { vm.refresh(); while (true) { delay(1_000); now = vm.serverNow() } }

    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Zomato & Swiggy", "Zomato और Swiggy")), onBack = { nav.popBackStack() }) {
            if (ringing) BarAction(tr(L("Mute", "आवाज़ बंद")), Icons.AutoMirrored.Filled.VolumeOff) { vm.mute() }
            BarAction(tr(L("Refresh", "रीफ़्रेश")), Icons.Filled.Refresh) { vm.refresh() }
        }
        val b = board
        when {
            b == null && err != null -> EmptyState(tr(err!!), action = { BigButton(tr(T.retry), { vm.refresh() }, kind = BtnKind.NEUTRAL) })
            b == null -> EmptyState("…")
            !b.connected -> EmptyState(tr(L("Zomato / Swiggy is not connected. The owner connects it in the website: Integrations.",
                "Zomato / Swiggy जुड़ा नहीं है। मालिक वेबसाइट में जोड़ें: Integrations।")))
            else -> {
                if (!b.enabled) Banner(tr(L("Receiving orders is switched off in the website.", "वेबसाइट में ऑर्डर लेना बंद है।")))
                else if (b.status == "FAILED") Banner(tr(L("The integrator is not answering. Orders may be late. ${b.statusMsg}".trim(), "इंटीग्रेटर जवाब नहीं दे रहा। ऑर्डर देर से आ सकते हैं।")))
                StoreRow(b, vm.can(Perm.REJECT_ONLINE_ORDER) || vm.can(Perm.ACCEPT_ONLINE_ORDER), onSet = vm::setStore)
                val open = b.orders.filter { it.state in OPEN || it.issue.isNotBlank() }
                val done = b.orders.filter { it !in open }
                if (open.isEmpty() && done.isEmpty()) EmptyState(tr(L("No online orders right now.", "अभी कोई ऑनलाइन ऑर्डर नहीं।")))
                else LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(open, key = { it.id }) { o ->
                        OrderCard(o, now, b.prepMinutes, canAct = vm.can(Perm.ACCEPT_ONLINE_ORDER), busy = busy,
                            onAccept = { vm.accept(o, it) }, onReject = { rejecting = o }, onReady = { vm.ready(o) })
                    }
                    if (done.isNotEmpty()) item { Text(tr(L("Finished in the last few hours", "पिछले कुछ घंटों में पूरे हुए")), style = MaterialTheme.typography.titleMedium, color = TxColors.Muted) }
                    items(done, key = { it.id }) { o -> OrderCard(o, now, b.prepMinutes, canAct = false, busy = false, {}, {}, {}) }
                }
            }
        }
    }
    rejecting?.let { o ->
        ReasonDialog(
            tr(L("Reject ${platformName(o.platform)} order ${o.externalId}?", "${platformName(o.platform)} ऑर्डर ${o.externalId} अस्वीकार करें?")),
            listOf(tr(L("Items out of stock", "आइटम खत्म")), tr(L("Kitchen is too busy", "किचन बहुत व्यस्त")), tr(L("Restaurant is closing", "रेस्टोरेंट बंद हो रहा"))),
            tr(L("Reject order", "ऑर्डर अस्वीकार करें")),
            onConfirm = { vm.reject(o, it); rejecting = null }, onDismiss = { rejecting = null },
        )
    }
}

@Composable
private fun Banner(text: String) {
    Text(text, color = TxColors.Danger, style = MaterialTheme.typography.bodyLarge,
        modifier = Modifier.fillMaxWidth().background(TxColors.DangerSoft).padding(horizontal = 16.dp, vertical = 8.dp))
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun StoreRow(b: OnlineBoard, canSet: Boolean, onSet: (String, Boolean) -> Unit) {
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("ZOMATO", "SWIGGY").forEach { p ->
            val open = b.storeOpen[p] != false
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusPill("${platformName(p)} " + tr(if (open) L("open", "चालू") else L("paused", "रुका")), if (open) TxColors.Pay else TxColors.Danger, if (open) TxColors.PaySoft else TxColors.DangerSoft)
                if (canSet) { Spacer(Modifier.width(6.dp)); BigButton(tr(if (open) L("Pause", "रोकें") else L("Resume", "चालू करें")), { onSet(p, !open) }, kind = BtnKind.NEUTRAL, height = 40.dp) }
            }
        }
        if (b.autoAccept) StatusPill(tr(L("Auto-accept on", "अपने-आप स्वीकार चालू")), TxColors.Info, TxColors.InfoSoft)
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun OrderCard(o: AggOrderDto, now: Long, defaultPrep: Int, canAct: Boolean, busy: Boolean, onAccept: (Int) -> Unit, onReject: () -> Unit, onReady: () -> Unit) {
    var prep by remember(o.id) { mutableStateOf(if (defaultPrep in PREP) defaultPrep else 20) }
    val (label, fg, bg) = stateLabel(o.state)
    Surface(shape = MaterialTheme.shapes.large, color = TxColors.Surface, border = BorderStroke(if (o.state == "NEW") 3.dp else 1.dp, if (o.state == "NEW") TxColors.Danger else TxColors.Line)) {
        Column(Modifier.padding(14.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(platformName(o.platform), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(8.dp))
                Text("#${o.externalId}", color = TxColors.Muted, modifier = Modifier.weight(1f))
                StatusPill(label, fg, bg)
            }
            val mins = ((now - o.receivedAt) / 60_000).coerceAtLeast(0)
            Text(listOfNotNull(tr(L("$mins min ago", "$mins मिनट पहले")), tr(L("Cash on delivery", "डिलीवरी पर कैश")).takeIf { o.paymentMode == "COD" }, o.actedBy.ifBlank { null },
                o.billLabel.ifBlank { null }?.let { tr(L("Bill $it", "बिल $it")) }).joinToString(" · "), color = TxColors.Muted, style = MaterialTheme.typography.bodyMedium)
            o.items.forEach { i ->
                Column {
                    Text("${i.qty} × ${i.name}" + if (i.options.isNotEmpty()) " (${i.options.joinToString { it.name }})" else "", style = MaterialTheme.typography.bodyLarge)
                    if (i.note.isNotBlank()) Text("“${i.note}”", style = MaterialTheme.typography.bodyMedium, color = TxColors.Running)
                }
            }
            if (o.note.isNotBlank()) Text(tr(L("Note: ", "नोट: ")) + o.note, color = TxColors.Running, style = MaterialTheme.typography.bodyMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(listOf(o.customerName, if (o.riderName.isNotBlank()) tr(L("Rider ", "राइडर ")) + o.riderName else "").filter { it.isNotBlank() }.joinToString(" · "),
                    color = TxColors.Muted, modifier = Modifier.weight(1f))
                Text(Money.format(o.total), style = MaterialTheme.typography.titleMedium)
            }
            if (o.cancelReason.isNotBlank() && o.state in setOf("CANCELLED", "REJECTED")) Text(tr(L("Reason: ", "कारण: ")) + o.cancelReason, color = TxColors.Muted)
            if (o.issue.isNotBlank()) Text(o.issue, color = TxColors.Danger, modifier = Modifier.fillMaxWidth().background(TxColors.DangerSoft, MaterialTheme.shapes.small).padding(8.dp))
            if (canAct && o.state == "NEW") {
                val left = o.acceptBy?.let { ((it - now) / 1000).coerceAtLeast(0) }
                if (left != null) Text(tr(L("Answer in ${left / 60}:${(left % 60).toString().padStart(2, '0')}", "${left / 60}:${(left % 60).toString().padStart(2, '0')} में जवाब दें")),
                    color = if (left < 60) TxColors.Danger else TxColors.Muted, fontWeight = FontWeight.Bold)
                Text(tr(L("Preparation time", "बनने का समय")), style = MaterialTheme.typography.bodyMedium, color = TxColors.Muted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    PREP.forEach { m -> FilterChip(prep == m, { prep = m }, label = { Text(tr(L("$m min", "$m मिनट"))) }) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    BigButton(tr(L("Reject", "अस्वीकार")), onReject, Modifier.weight(1f), kind = BtnKind.DANGER, enabled = !busy, height = 52.dp)
                    BigButton(tr(L("Accept", "स्वीकार")), { onAccept(prep) }, Modifier.weight(2f), loading = busy, height = 52.dp)
                }
            }
            if (canAct && o.state == "ACCEPTED") BigButton(tr(L("Food ready", "खाना तैयार")), onReady, Modifier.fillMaxWidth(), kind = BtnKind.INFO, loading = busy, height = 52.dp)
        }
    }
}
