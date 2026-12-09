package com.tellex.pos.ui.day

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavHostController
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.repo.BackupRepository
import com.tellex.pos.data.repo.DayRepository
import com.tellex.pos.data.repo.DaySummary
import com.tellex.pos.data.repo.SettingsRepository
import com.tellex.pos.print.PrintManager
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ConfirmDialog
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.FormColumn
import com.tellex.pos.ui.components.InfoRow
import com.tellex.pos.ui.components.MoneyField
import com.tellex.pos.ui.components.SectionCard
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class DayEndViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val day: DayRepository,
    private val backup: BackupRepository,
    private val settings: SettingsRepository,
    private val printer: PrintManager,
    events: AppEvents,
) : BaseViewModel(events) {
    val summary = MutableStateFlow<DaySummary?>(null)
    val closed = MutableStateFlow<DaySummary?>(null)
    val noDay = MutableStateFlow(false)

    fun load() = viewModelScope.launch {
        val wp = day.current.first()
        if (wp == null) noDay.value = true else summary.value = day.summary(wp)
    }

    fun printX() = launchSafe { summary.value?.let { printer.enqueueDoc("X Report", day.zReport(it)); events.info(L("Sent to printer", "प्रिंटर को भेजा")) } }

    fun close(counted: String, note: String) = launchSafe {
        val c = Money.parse(counted.ifBlank { "0" }) ?: throw com.tellex.pos.core.PosError(L("Enter the cash counted.", "गिना हुआ कैश लिखें।"))
        val s = day.closeDay(c, note)
        closed.value = s
        val auto = backup.autoBackup()
        events.info(if (auto) L("Day closed. Backup saved.", "दिन बंद। बैकअप सेव हुआ।") else L("Day closed.", "दिन बंद हो गया।"))
        val email = settings.posNow().reportEmail
        if (email.isNotBlank()) emailReport(email, s)
    }

    private fun emailReport(to: String, s: DaySummary) {
        val body = buildString {
            appendLine("Day end report"); appendLine("Opened: ${TimeUtil.dateTime(s.wp.openedAt)}"); s.wp.closedAt?.let { appendLine("Closed: ${TimeUtil.dateTime(it)}") }
            appendLine("Bills: ${s.billCount}"); appendLine("Net sales: ${Money.format(s.netTotal)}"); appendLine("Discount: ${Money.format(s.discount)}"); appendLine("Tax: ${Money.format(s.tax)}")
            s.byMode.forEach { appendLine("${it.first}: ${Money.format(it.second)}") }
            appendLine("Cancelled bills: ${s.voidCount} (${Money.format(s.voidAmount)})"); appendLine("Expected cash: ${Money.format(s.expectedCash)}")
            s.wp.countedCash?.let { appendLine("Counted cash: ${Money.format(it)}  Difference: ${Money.format(it - s.expectedCash)}") }
        }
        val i = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).apply {
            putExtra(Intent.EXTRA_EMAIL, arrayOf(to)); putExtra(Intent.EXTRA_SUBJECT, "Tellex day end ${TimeUtil.date(s.wp.openedAt)}"); putExtra(Intent.EXTRA_TEXT, body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { ctx.startActivity(i) }
    }
}

@Composable
fun DayEndScreen(nav: NavHostController, vm: DayEndViewModel = hiltViewModel()) {
    val s by vm.summary.collectAsState()
    val closed by vm.closed.collectAsState()
    val noDay by vm.noDay.collectAsState()
    val busy by vm.busy.collectAsState()
    var counted by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { vm.load() }
    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(T.endDay), onBack = { nav.popBackStack() })
        if (noDay && closed == null) { EmptyState(tr(T.dayClosed)); return@Column }
        val sum = closed ?: s ?: return@Column
        FormColumn {
            if (closed != null) SectionCard { Text(tr(L("Day closed successfully. Z report sent to printer.", "दिन सफलतापूर्वक बंद। Z रिपोर्ट प्रिंटर को भेजी।")), style = MaterialTheme.typography.titleMedium, color = TxColors.Pay) }
            SectionCard(title = "${tr(L("Since", "से"))} ${TimeUtil.dateTime(sum.wp.openedAt)}") {
                InfoRow(tr(L("Bills", "बिल")), "${sum.billCount}")
                InfoRow(tr(L("Gross sales", "कुल बिक्री")), Money.format(sum.grossSales))
                InfoRow(tr(T.discount), "-" + Money.format(sum.discount))
                InfoRow(tr(T.tax), Money.format(sum.tax))
                InfoRow(tr(L("Net sales", "शुद्ध बिक्री")), Money.format(sum.netTotal), bold = true)
                sum.byMode.forEach { InfoRow("  ${it.first}", Money.format(it.second)) }
                InfoRow(tr(L("Cancelled bills", "रद्द बिल")), "${sum.voidCount} • ${Money.format(sum.voidAmount)}", color = TxColors.Danger)
                InfoRow(tr(L("Cancelled items", "रद्द आइटम")), "${sum.cancelledItems} • ${Money.format(sum.cancelledValue)}", color = TxColors.Danger)
                InfoRow(tr(L("Free (NC) items", "फ्री (NC) आइटम")), Money.format(sum.ncValue))
            }
            SectionCard(title = tr(L("Cash drawer", "गल्ला"))) {
                InfoRow(tr(L("Opening cash", "शुरुआती कैश")), Money.format(sum.wp.openingCash))
                InfoRow(tr(L("Cash in / out today", "आज कैश आया / गया")), Money.format(sum.cashIn))
                InfoRow(tr(L("Expected cash in drawer", "गल्ले में होना चाहिए")), Money.format(sum.expectedCash), bold = true)
                sum.wp.countedCash?.let { InfoRow(tr(L("Counted", "गिना")), Money.format(it), bold = true); InfoRow(tr(L("Difference", "अंतर")), Money.format(it - sum.expectedCash), bold = true, color = if (it == sum.expectedCash) TxColors.Pay else TxColors.Danger) }
            }
            if (closed == null) {
                if (sum.runningOrders > 0) SectionCard { Text(tr(L("%d orders are still running / unpaid. Settle or cancel them before closing.", "%d ऑर्डर अभी चल रहे / बकाया हैं। बंद करने से पहले पूरा या रद्द करें।"), sum.runningOrders), color = TxColors.Danger, style = MaterialTheme.typography.titleMedium) }
                SectionCard {
                    MoneyField(counted, { counted = it }, tr(L("Cash counted in drawer", "गल्ले में गिना कैश")))
                    TxField(note, { note = it }, tr(T.note), maxLen = 200)
                    BigButton(tr(L("Print X report (day stays open)", "X रिपोर्ट प्रिंट (दिन खुला रहेगा)")), { vm.printX() }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL)
                    BigButton(tr(T.endDay), { confirm = true }, Modifier.fillMaxWidth(), kind = BtnKind.BRAND, enabled = sum.runningOrders == 0, loading = busy, height = 64.dp)
                }
            } else BigButton(tr(T.done), { nav.popBackStack() }, Modifier.fillMaxWidth(), height = 64.dp)
        }
    }
    if (confirm) ConfirmDialog(tr(T.endDay), tr(L("Close the day now? You can start a new day after this.", "अभी दिन बंद करें? इसके बाद नया दिन शुरू कर सकते हैं।")), tr(T.endDay), { confirm = false; vm.close(counted, note) }, { confirm = false })
}
