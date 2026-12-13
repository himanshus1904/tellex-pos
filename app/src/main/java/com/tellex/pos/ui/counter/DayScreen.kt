package com.tellex.pos.ui.counter

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavHostController
import com.tellex.pos.cloudproto.DayRes
import com.tellex.pos.cloudproto.DaySummary
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.PosError
import com.tellex.pos.core.PrintDocs
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.pos.Counter
import com.tellex.pos.pos.CounterStore
import com.tellex.pos.pos.PosApi
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ConfirmDialog
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.InfoRow
import com.tellex.pos.ui.components.MoneyField
import com.tellex.pos.ui.components.SectionCard
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import javax.inject.Inject

@HiltViewModel
class DayViewModel @Inject constructor(private val api: PosApi, private val counter: Counter, store: CounterStore, events: AppEvents) : BaseViewModel(events) {
    val day = MutableStateFlow<DayRes?>(null)
    val closed = MutableStateFlow<DaySummary?>(null)
    val loadError = MutableStateFlow<L?>(null)
    val queue = store.queue

    init { load() }

    fun load() = launchSafe(onError = { loadError.value = (it as? PosError)?.msg }) {
        if (counter.offline) throw PosError(L("Starting and closing the day needs internet. Billing goes on without it.", "दिन शुरू और बंद करने के लिए इंटरनेट चाहिए। बिलिंग बिना इंटरनेट भी चलती है।"))
        loadError.value = null
        day.value = api.day()
    }

    fun open(cash: Long) = launchSafe { api.openDay(cash); events.info(L("Day started.", "दिन शुरू हुआ।")); day.value = api.day() }
    fun xReport() = launchSafe { api.xReport(); events.info(L("X report sent to the printer.", "X रिपोर्ट प्रिंटर को भेजी।")) }
    fun close(counted: Long, note: String) = launchSafe {
        closed.value = api.closeDay(counted, note)
        events.info(L("Day closed. Z report printed.", "दिन बंद हुआ। Z रिपोर्ट छपी।"))
        day.value = api.day()
    }
}

/** Start the day with the opening cash, print the X report, close the day with the counted cash (Z report). */
@Composable
fun DayScreen(nav: NavHostController, vm: DayViewModel = hiltViewModel()) {
    val day by vm.day.collectAsState()
    val closed by vm.closed.collectAsState()
    val loadError by vm.loadError.collectAsState()
    val busy by vm.busy.collectAsState()
    val queue by vm.queue.collectAsState()
    var cash by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var confirmClose by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Day", "दिन")), onBack = { nav.popBackStack() })
        val d = day
        when {
            d == null && loadError != null -> EmptyState(tr(loadError!!), action = { BigButton(tr(T.retry), { vm.load() }, kind = BtnKind.NEUTRAL) })
            d == null -> EmptyState("…")
            else -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                closed?.let { Summary(tr(L("Closed day", "बंद हुआ दिन")), it) }
                val cur = d.current
                if (cur == null) SectionCard(title = tr(L("Start the day", "दिन शुरू करें"))) {
                    MoneyField(cash, { cash = it }, tr(L("Cash in the drawer now", "अभी दराज़ में कैश")))
                    BigButton(tr(L("Start day", "दिन शुरू करें")), { vm.open(Money.parse(cash) ?: 0) }, Modifier.fillMaxWidth(), loading = busy)
                } else {
                    d.summary?.let { Summary(tr(L("Today so far", "आज अब तक")), it) }
                    BigButton(tr(L("Print X report", "X रिपोर्ट छापें")), vm::xReport, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, enabled = !busy)
                    SectionCard(title = tr(L("Close the day", "दिन बंद करें"))) {
                        if (d.pendingDevices.isNotEmpty() || queue.isNotEmpty()) Text(
                            tr(L("Some counters still have bills made offline: ${(d.pendingDevices + listOfNotNull(if (queue.isNotEmpty()) "this counter: ${queue.size}" else null)).distinct().joinToString(", ")}. " +
                                "If you close now they will be added to today's report as late bills when they arrive.",
                                "कुछ काउंटर पर ऑफ़लाइन बने बिल बाकी हैं। अभी बंद करने पर वे आने पर आज की रिपोर्ट में देर से आए बिल के रूप में जुड़ेंगे।")),
                            color = TxColors.Danger)
                        MoneyField(cash, { cash = it }, tr(L("Cash counted in the drawer", "दराज़ में गिना कैश")))
                        TxField(note, { note = it }, tr(L("Note (optional)", "नोट (वैकल्पिक)")), maxLen = 200)
                        BigButton(tr(L("Close day", "दिन बंद करें")), { confirmClose = true }, Modifier.fillMaxWidth(), kind = BtnKind.DANGER, enabled = Money.parse(cash) != null && !busy)
                    }
                }
            }
        }
    }
    if (confirmClose) ConfirmDialog(tr(L("Close the day?", "दिन बंद करें?")),
        tr(L("The Z report will be printed. Orders still running or unpaid must be settled or cancelled before the day can close.", "Z रिपोर्ट छपेगी। चालू या भुगतान-बाकी ऑर्डर पहले पूरे या रद्द करने होंगे, तभी दिन बंद होगा।")),
        tr(L("Close day", "दिन बंद करें")), onConfirm = { confirmClose = false; vm.close(Money.parse(cash) ?: 0, note) }, onDismiss = { confirmClose = false }, danger = true)
}

@Composable
private fun Summary(title: String, s: DaySummary) {
    SectionCard(title = title) {
        InfoRow(tr(L("Started", "शुरू")), TimeUtil.time(s.wp.openedAt) + " · " + s.wp.openedBy)
        InfoRow(tr(L("Bills", "बिल")), "${s.billCount}")
        InfoRow(tr(L("Sales", "बिक्री")), Money.format(s.netTotal), bold = true)
        InfoRow(tr(L("Discount", "छूट")), Money.format(s.discount))
        InfoRow(tr(L("Tax", "टैक्स")), Money.format(s.tax))
        s.byMode.forEach { (m, a) -> InfoRow(PrintDocs.modeLabel(m), Money.format(a)) }
        if (s.voidCount > 0) InfoRow(tr(L("Voided bills", "रद्द बिल")), "${s.voidCount} · ${Money.format(s.voidAmount)}", color = TxColors.Danger)
        if (s.unpaidCount > 0) InfoRow(tr(L("Unpaid bills", "बिना भुगतान बिल")), "${s.unpaidCount}", color = TxColors.Danger)
        if (s.runningOrders > 0) InfoRow(tr(L("Running orders", "चालू ऑर्डर")), "${s.runningOrders}")
        if (s.offlineBills > 0) InfoRow(tr(L("Bills made offline", "ऑफ़लाइन बने बिल")), "${s.offlineBills}")
        if (s.lateBills > 0) InfoRow(tr(L("Uploaded after close", "बंद होने के बाद आए")), "${s.lateBills} · ${Money.format(s.lateAmount)}", color = TxColors.Running)
        InfoRow(tr(L("Cash expected", "अपेक्षित कैश")), Money.format(s.expectedCash), bold = true)
        s.wp.countedCash?.let { c ->
            InfoRow(tr(L("Cash counted", "गिना कैश")), Money.format(c))
            val diff = c - s.expectedCash
            if (diff != 0L) InfoRow(tr(if (diff < 0) L("Short", "कम") else L("Extra", "ज़्यादा")), Money.format(kotlin.math.abs(diff)), color = TxColors.Danger)
        }
        Spacer(Modifier.height(4.dp))
    }
}
