package com.tellex.pos.ui.counter

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavHostController
import com.tellex.pos.cloudproto.BillBrief
import com.tellex.pos.cloudproto.BillDto
import com.tellex.pos.cloudproto.VoidReq
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.Perm
import com.tellex.pos.core.PosError
import com.tellex.pos.core.PrintDocs
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.net.Live
import com.tellex.pos.pos.Counter
import com.tellex.pos.pos.CounterStore
import com.tellex.pos.pos.OfflineBiller
import com.tellex.pos.pos.PosApi
import com.tellex.pos.pos.QueuedBill
import com.tellex.pos.pos.StaffSession
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.ApprovalController
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.InfoRow
import com.tellex.pos.ui.components.ListRow
import com.tellex.pos.ui.components.ReasonDialog
import com.tellex.pos.ui.components.StatusPill
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class BillsViewModel @Inject constructor(
    private val api: PosApi,
    private val counter: Counter,
    private val offline: OfflineBiller,
    private val approvals: ApprovalController,
    private val session: StaffSession,
    live: Live,
    store: CounterStore,
    events: AppEvents,
) : BaseViewModel(events) {
    val bills = MutableStateFlow<List<BillBrief>?>(null)
    val loadError = MutableStateFlow<L?>(null)
    val open = MutableStateFlow<BillDto?>(null)
    val queue = store.queue
    val query = MutableStateFlow("")

    init {
        load()
        viewModelScope.launch { live.changes.collect { if ("bills" in it) load() } }
    }

    /** Today's and yesterday's bills (a late night shift crosses midnight). */
    fun load() = launchSafe(single = false, onError = { loadError.value = (it as? PosError)?.msg }) {
        if (counter.offline) throw PosError(L("The bill list needs internet. Bills made offline are listed below.", "बिल सूची के लिए इंटरनेट चाहिए। ऑफ़लाइन बने बिल नीचे हैं।"))
        val now = System.currentTimeMillis()
        bills.value = api.bills(now - 36 * 3_600_000L, now + 60_000, q = query.value)
        loadError.value = null
    }

    fun show(id: UUID) = launchSafe { open.value = api.bill(id) }
    fun reprint(id: UUID) = launchSafe { api.reprintBill(id); events.info(L("Sent to the printer.", "प्रिंटर को भेजा।")) }
    fun reprintOffline(q: QueuedBill) = launchSafe {
        offline.reprint(q.bill, session.current?.name.orEmpty())?.let { events.error(it) } ?: events.info(L("Printed.", "प्रिंट हुआ।"))
    }

    fun void(id: UUID, reason: String) {
        approvals.require(Perm.VOID_BILL) { a ->
            launchSafe {
                api.voidBill(id, VoidReq(reason, approval = a?.token))
                events.info(L("Bill voided.", "बिल रद्द हुआ।"))
                open.value = null; load()
            }
        }
    }
}

/** Recent bills: open one to reprint or void it. Bills made offline and not yet sent are listed too. */
@Composable
fun BillsScreen(nav: NavHostController, vm: BillsViewModel = hiltViewModel()) {
    val bills by vm.bills.collectAsState()
    val loadError by vm.loadError.collectAsState()
    val queue by vm.queue.collectAsState()
    val open by vm.open.collectAsState()
    val q by vm.query.collectAsState()
    LaunchedEffect(q) { if (q.isEmpty() || q.length >= 2) vm.load() }
    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Bills", "बिल")), onBack = { nav.popBackStack() })
        TxField(q, { vm.query.value = it }, tr(L("Search bill no., name or phone", "बिल नंबर, नाम या फ़ोन खोजें")), Modifier.padding(12.dp), maxLen = 30)
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (queue.isNotEmpty()) {
                item { Text(tr(L("Made offline, not sent yet", "ऑफ़लाइन बने, अभी नहीं भेजे")), style = MaterialTheme.typography.titleSmall, color = TxColors.Running) }
                items(queue, key = { "q" + it.bill.id }) { qb ->
                    ListRow(qb.bill.label, listOf(TimeUtil.time(qb.bill.createdAt), PrintDocs.typeLabel(qb.bill.type), qb.bill.tableLabel, qb.message).filter { it.isNotBlank() }.joinToString(" · "),
                        trailing = { Text(Money.format(qb.bill.total), style = MaterialTheme.typography.titleMedium) },
                        onClick = { vm.reprintOffline(qb) })
                }
            }
            when {
                loadError != null -> item { EmptyState(tr(loadError!!)) }
                bills == null -> item { EmptyState("…") }
                bills!!.isEmpty() -> item { EmptyState(tr(L("No bills yet.", "अभी कोई बिल नहीं।"))) }
                else -> items(bills!!, key = { it.id }) { b ->
                    ListRow(b.label, listOf(TimeUtil.time(b.createdAt), PrintDocs.typeLabel(b.type), b.table, b.customer, b.paidModes).filter { it.isNotBlank() }.joinToString(" · "),
                        trailing = {
                            Column(horizontalAlignment = Alignment.End) {
                                Text(Money.format(b.total), style = MaterialTheme.typography.titleMedium)
                                when (b.status) {
                                    "VOID" -> StatusPill(tr(L("Void", "रद्द")), TxColors.Danger, TxColors.DangerSoft)
                                    "UNPAID" -> StatusPill(tr(L("Unpaid", "बाकी")), TxColors.Running, TxColors.RunningSoft)
                                    else -> if (b.offline) StatusPill(tr(L("Offline", "ऑफ़लाइन")), TxColors.Info, TxColors.InfoSoft)
                                }
                            }
                        },
                        onClick = { vm.show(b.id) })
                }
            }
        }
    }
    open?.let { BillDialog(it, vm) }
}

@Composable
private fun BillDialog(b: BillDto, vm: BillsViewModel) {
    var voiding by remember(b.brief.id) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { vm.open.value = null },
        title = { Text("${b.brief.label} · ${Money.format(b.brief.total)}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                b.lines.forEach { l -> InfoRow("${l.qty} × ${l.name}", if (l.isNc) "NC" else Money.format(l.amount)) }
                if (b.discount > 0) InfoRow(tr(L("Discount", "छूट")), "-" + Money.format(b.discount))
                InfoRow(tr(L("Total", "कुल")), Money.format(b.brief.total), bold = true)
                b.payments.forEach { p -> InfoRow(PrintDocs.modeLabel(p.mode), Money.format(p.amount)) }
                if (b.voidReason.isNotBlank()) Text(tr(L("Voided: ${b.voidReason}", "रद्द: ${b.voidReason}")), color = TxColors.Danger)
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (b.brief.status != "VOID") BigButton(tr(L("Void", "रद्द करें")), { voiding = true }, kind = BtnKind.DANGER, height = 48.dp)
                BigButton(tr(T.print), { vm.reprint(b.brief.id) }, kind = BtnKind.BRAND, height = 48.dp)
            }
        },
        dismissButton = { BigButton(tr(T.close), { vm.open.value = null }, kind = BtnKind.NEUTRAL, height = 48.dp) },
    )
    if (voiding) ReasonDialog(tr(L("Void bill ${b.brief.label}", "बिल ${b.brief.label} रद्द करें")),
        listOf(tr(L("Wrong bill", "गलत बिल")), tr(L("Customer did not pay", "ग्राहक ने भुगतान नहीं किया")), tr(L("Duplicate", "दोहरा बिल"))),
        tr(L("Void bill", "बिल रद्द करें")), onConfirm = { r -> voiding = false; vm.void(b.brief.id, r) }, onDismiss = { voiding = false })
}
