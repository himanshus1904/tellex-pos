package com.tellex.pos.ui.online

import android.media.AudioManager
import android.media.ToneGenerator
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavHostController
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.db.OnlineOrder
import com.tellex.pos.data.repo.OnlineOrderRepository
import com.tellex.pos.core.Perm
import com.tellex.pos.domain.Session
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.ApprovalController
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.FormColumn
import com.tellex.pos.ui.components.ReasonDialog
import com.tellex.pos.ui.components.SectionCard
import com.tellex.pos.ui.components.StatusPill
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class OnlineViewModel @Inject constructor(
    val repo: OnlineOrderRepository,
    private val cloud: com.tellex.pos.sync.cloud.CloudSync,
    masters: com.tellex.pos.data.repo.MasterRepository,
    private val auth: com.tellex.pos.data.repo.AuthRepository,
    private val approvals: ApprovalController,
    val session: Session,
    events: AppEvents,
) : BaseViewModel(events) {
    val orders = repo.recent().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val newCount = repo.newCount.stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    val items = masters.activeItems.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private fun online(block: suspend (String) -> Unit, done: L) = launchSafe {
        val who = auth.authorize(Perm.REJECT_ONLINE_ORDER, null).first.name
        try { block(who); events.info(done) } catch (e: com.tellex.pos.sync.cloud.CloudError) { throw com.tellex.pos.core.PosError(L(e.message, e.message)) }
    }
    fun pause() = online({ cloud.storeToggle(false, it) }, L("Asked Zomato / Swiggy to pause the store", "Zomato / Swiggy को स्टोर रोकने को कहा"))
    fun resume() = online({ cloud.storeToggle(true, it) }, L("Asked Zomato / Swiggy to open the store", "Zomato / Swiggy को स्टोर खोलने को कहा"))
    fun unavailable(codes: List<String>, available: Boolean) = online({ cloud.itemsToggle(codes, available, it) }, L("Sent to Zomato / Swiggy", "Zomato / Swiggy को भेजा"))
    fun pushMenu() = online({ cloud.pushMenu(it) }, L("Menu sent. It may take a few minutes to show on the apps.", "मेनू भेजा। ऐप पर दिखने में कुछ मिनट लग सकते हैं।"))

    fun accept(o: OnlineOrder, prep: Int) = launchSafe(single = false) { repo.accept(o.id, prep); events.info(L("Accepted — KOT sent", "स्वीकार — KOT भेजा")) }
    fun ready(o: OnlineOrder) = launchSafe(single = false) { repo.ready(o.id); events.info(L("Marked food ready", "खाना तैयार")) }
    fun reject(o: OnlineOrder, reason: String) {
        val go = { token: String? -> launchSafe(single = false) { repo.reject(o.id, reason, token); events.info(L("Rejected", "अस्वीकार")) } }
        if (session.can(Perm.REJECT_ONLINE_ORDER)) go(null) else approvals.require(Perm.REJECT_ONLINE_ORDER) { t -> go(t) }
    }
}

/**
 * Over every screen of the main device: a red banner and a repeating alarm while any online order is unanswered.
 * It cannot be silenced, only answered (accept or reject).
 */
@Composable
fun OnlineAlarm(nav: NavHostController, vm: OnlineViewModel = hiltViewModel()) {
    val n by vm.newCount.collectAsState()
    if (n <= 0) return
    LaunchedEffect(n > 0) {
        val tone = runCatching { ToneGenerator(AudioManager.STREAM_ALARM, 100) }.getOrNull()
        try {
            while (true) { tone?.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 1200); delay(4_000) }
        } finally { tone?.release() }
    }
    Row(
        Modifier.fillMaxWidth().background(TxColors.BrandDark).clickable { nav.navigate("online") }.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(tr(L("%d new online order(s) — tap to accept", "%d नए ऑनलाइन ऑर्डर — स्वीकार करने के लिए दबाएँ"), n), color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OnlineOrdersScreen(nav: NavHostController, vm: OnlineViewModel = hiltViewModel()) {
    val orders by vm.orders.collectAsState()
    var rejecting by remember { mutableStateOf<OnlineOrder?>(null) }
    var pickItems by remember { mutableStateOf(false) }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(1_000); now = System.currentTimeMillis() } }
    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Online orders (Zomato / Swiggy)", "ऑनलाइन ऑर्डर (Zomato / Swiggy)")), onBack = { nav.popBackStack() })
        FormColumn {
            if (vm.session.can(Perm.REJECT_ONLINE_ORDER)) SectionCard(title = tr(L("Online store", "ऑनलाइन स्टोर"))) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    BigButton(tr(L("Pause orders", "ऑर्डर रोकें")), { vm.pause() }, kind = BtnKind.DANGER, height = 52.dp)
                    BigButton(tr(L("Take orders again", "फिर से ऑर्डर लें")), { vm.resume() }, kind = BtnKind.NEUTRAL, height = 52.dp)
                    BigButton(tr(L("Item unavailable…", "आइटम उपलब्ध नहीं…")), { pickItems = true }, kind = BtnKind.NEUTRAL, height = 52.dp)
                    BigButton(tr(L("Send menu to apps", "मेनू ऐप्स पर भेजें")), { vm.pushMenu() }, kind = BtnKind.NEUTRAL, height = 52.dp)
                }
            }
            if (orders.isEmpty()) EmptyState(tr(L("No online orders yet. They arrive here once Zomato / Swiggy is connected in the owner app.",
                "अभी कोई ऑनलाइन ऑर्डर नहीं। मालिक ऐप में Zomato / Swiggy जुड़ने पर यहाँ आएँगे।")))
            orders.forEach { o ->
                val d = remember(o.json) { vm.repo.dto(o) }
                SectionCard {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("${o.platform} · ${o.externalId}", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        when (o.state) {
                            "NEW" -> StatusPill(tr(L("New", "नया")), TxColors.Danger, TxColors.BrandSoft)
                            "ACCEPTED" -> StatusPill(tr(L("Preparing", "बन रहा है")), TxColors.Running, TxColors.RunningSoft)
                            "READY", "DISPATCHED", "COMPLETED" -> StatusPill(tr(L("Ready", "तैयार")), TxColors.Pay, TxColors.PaySoft)
                            else -> StatusPill(o.state.lowercase().replaceFirstChar(Char::uppercase).replace('_', ' '), TxColors.Muted, TxColors.Paper)
                        }
                    }
                    Text(TimeUtil.time(o.receivedAt) + " · " + Money.format(o.total) + (if (o.actedBy.isNotBlank()) " · ${o.actedBy}" else "") + (if (d.customerName.isNotBlank()) " · ${d.customerName}" else ""),
                        color = TxColors.Muted)
                    d.items.forEach { i -> Text("${i.qty} × ${i.name}" + if (i.options.isNotEmpty()) "  (" + i.options.joinToString { it.name } + ")" else "", style = MaterialTheme.typography.bodyLarge) }
                    if (d.note.isNotBlank()) Text("» ${d.note}", fontWeight = FontWeight.Bold)
                    if (o.issue.isNotBlank()) Text(o.issue, color = TxColors.Danger, fontWeight = FontWeight.Bold)
                    if (o.state == "NEW") {
                        o.acceptBy?.let { val left = ((it - now) / 1000).coerceAtLeast(0); Text(tr(L("%d seconds left to accept", "स्वीकार करने के लिए %d सेकंड बाकी"), left), color = if (left < 60) TxColors.Danger else TxColors.Running) }
                        Text(tr(L("Accept with preparation time:", "तैयारी के समय के साथ स्वीकार करें:")), style = MaterialTheme.typography.bodySmall)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(10, 15, 20, 30, 45).forEach { m -> BigButton(tr(L("%d min", "%d मिनट"), m), { vm.accept(o, m) }, height = 56.dp) }
                            BigButton(tr(L("Reject", "अस्वीकार")), { rejecting = o }, kind = BtnKind.DANGER, height = 56.dp)
                        }
                    }
                    if (o.state == "ACCEPTED") BigButton(tr(L("Food ready", "खाना तैयार")), { vm.ready(o) }, Modifier.fillMaxWidth(), kind = BtnKind.INFO, height = 56.dp)
                }
            }
        }
    }
    if (pickItems) {
        val all by vm.items.collectAsState()
        var picked by remember { mutableStateOf(emptySet<String>()) }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pickItems = false },
            title = { Text(tr(L("Items not available online", "ऑनलाइन उपलब्ध नहीं आइटम"))) },
            text = {
                androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                    items(all.size) { i -> val it = all[i]
                        com.tellex.pos.ui.components.SwitchRow("${it.code} · ${it.name}", it.code in picked, { on -> picked = if (on) picked + it.code else picked - it.code })
                    }
                }
            },
            confirmButton = { BigButton(tr(L("Mark unavailable", "उपलब्ध नहीं")), { vm.unavailable(picked.toList(), false); pickItems = false }, enabled = picked.isNotEmpty(), kind = BtnKind.DANGER, height = 52.dp) },
            dismissButton = { BigButton(tr(L("Mark available", "उपलब्ध करें")), { vm.unavailable(picked.toList(), true); pickItems = false }, enabled = picked.isNotEmpty(), kind = BtnKind.NEUTRAL, height = 52.dp) },
        )
    }
    rejecting?.let { o ->
        ReasonDialog(tr(L("Reject %s order?", "%s ऑर्डर अस्वीकार करें?"), o.platform), OnlineOrderRepository.REJECT_REASONS, tr(L("Reject", "अस्वीकार")),
            { reason -> vm.reject(o, reason); rejecting = null }, { rejecting = null },
            extra = { Text(tr(L("Rejections can be penalised by the platform. Prefer accepting with a longer time.", "अस्वीकार करने पर प्लेटफ़ॉर्म जुर्माना लगा सकता है। लंबे समय के साथ स्वीकार करना बेहतर है।")), color = TxColors.Danger) })
    }
}
