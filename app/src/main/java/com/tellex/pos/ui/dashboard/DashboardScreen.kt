package com.tellex.pos.ui.dashboard

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewModelScope
import com.tellex.pos.cloudproto.DashboardV2
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.PosError
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.repo.DashboardRepository
import com.tellex.pos.data.repo.DayRepository
import com.tellex.pos.core.Perm
import com.tellex.pos.domain.Session
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ChartColors
import com.tellex.pos.ui.components.ChartLegend
import com.tellex.pos.ui.components.ChartSlice
import com.tellex.pos.ui.components.ColumnChart
import com.tellex.pos.ui.components.ColumnPoint
import com.tellex.pos.ui.components.DonutChart
import com.tellex.pos.ui.components.HBarList
import com.tellex.pos.ui.components.KpiTile
import com.tellex.pos.ui.components.SectionHeader
import com.tellex.pos.ui.components.StackBar
import com.tellex.pos.ui.components.StatusPill
import com.tellex.pos.ui.components.TxCard
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class DashboardViewModel @Inject constructor(
    private val repo: DashboardRepository,
    private val day: DayRepository,
    private val db: AppDatabase,
    private val session: Session,
    events: AppEvents,
) : BaseViewModel(events) {
    val data = MutableStateFlow<DashboardV2?>(null)
    val failed = MutableStateFlow(false)
    /** null = follow the open (or latest) day; otherwise a work-period id the user picked. */
    val chosen = MutableStateFlow<String?>(null)
    private var ticker: Job? = null

    fun can(p: Perm) = session.can(p)

    fun choose(id: String?) { chosen.value = id; refresh() }

    fun refresh() = viewModelScope.launch {
        try { data.value = repo.build(chosen.value); failed.value = false }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { android.util.Log.e("Tellex", "dashboard", e); failed.value = data.value == null }
    }

    /** Live while on screen: a light poll (the queries are indexed aggregates over one day). */
    fun startLive() {
        if (ticker?.isActive == true) return
        ticker = viewModelScope.launch { while (isActive) { refresh().join(); delay(if (data.value?.dayOpen == true) 20_000 else 120_000) } }
    }
    fun stopLive() { ticker?.cancel(); ticker = null }

    fun printX() = launchSafe {
        if (!session.can(Perm.VIEW_REPORTS)) throw PosError(L("You do not have access to reports.", "आपके पास रिपोर्ट की अनुमति नहीं है।"))
        val wp = db.workPeriods().current() ?: throw PosError(L("No day is open.", "कोई दिन खुला नहीं है।"))
        day.printX(wp); events.info(L("Sent to printer", "प्रिंटर को भेजा"))
    }
}

@Composable
fun DashboardPane(vm: DashboardViewModel = hiltViewModel()) {
    val d by vm.data.collectAsState()
    val failed by vm.failed.collectAsState()
    val busy by vm.busy.collectAsState()
    DisposableEffect(Unit) { vm.startLive(); onDispose { vm.stopLive() } }

    val cur = d
    if (cur == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (failed) Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(tr(L("Could not load the dashboard.", "डैशबोर्ड लोड नहीं हुआ।")), color = TxColors.Muted)
                Spacer(Modifier.height(12.dp)); BigButton(tr(L("Try again", "फिर कोशिश करें")), { vm.refresh() }, kind = BtnKind.NEUTRAL)
            } else CircularProgressIndicator(color = TxColors.Brand)
        }
        return
    }

    val aiVm: com.tellex.pos.ui.ai.AiChatViewModel = hiltViewModel()
    val aiOn by aiVm.available.collectAsState(false)
    var chat by rememberSaveable { mutableStateOf(false) }
    if (chat && aiOn) com.tellex.pos.ui.ai.AiChatPanel(onClose = { chat = false },
        context = mapOf("screen" to "sales dashboard", "period" to cur.periodLabel, "day_open" to cur.dayOpen.toString()), vm = aiVm)

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Header(cur, busy, onPick = vm::choose, onPrint = vm::printX, onAi = if (aiOn) ({ chat = true }) else null)
        if (cur.periodId.isEmpty()) {
            TxCard { Text(tr(L("No sales yet. Start the day to see the dashboard.", "अभी कोई बिक्री नहीं। डैशबोर्ड देखने के लिए दिन शुरू करें।")), color = TxColors.Muted) }
            return@Column
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val cols = when { maxWidth >= 1100.dp -> 6; maxWidth >= 640.dp -> 3; else -> 2 }
            Kpis(cur, cols)
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth >= 900.dp) {
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) { PaymentsCard(cur) }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) { HourlyCard(cur); ListsCard(cur) }
                }
            } else Column(verticalArrangement = Arrangement.spacedBy(14.dp)) { PaymentsCard(cur); HourlyCard(cur); ListsCard(cur) }
        }
    }
}

@Composable
private fun Header(d: DashboardV2, busy: Boolean, onPick: (String?) -> Unit, onPrint: () -> Unit, onAi: (() -> Unit)?) {
    var open by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f)) {
            Text(tr(L("Sales dashboard", "बिक्री डैशबोर्ड")), style = MaterialTheme.typography.titleLarge, color = TxColors.Ink)
            Text((if (d.dayOpen) "● " else "") + tr(L("Updated ", "अपडेट ")) + TimeUtil.time(d.updatedAt), style = MaterialTheme.typography.bodySmall, color = if (d.dayOpen) TxColors.Pay else TxColors.Muted)
        }
        Box {
            OutlinedButton({ open = true }, enabled = d.periods.isNotEmpty()) { Text(d.periodLabel.ifEmpty { "—" } + "  ▾", maxLines = 1) }
            DropdownMenu(open, { open = false }) {
                d.periods.forEach { p -> DropdownMenuItem({ Text(p.label) }, { open = false; onPick(if (p.id == d.periods.firstOrNull()?.id) null else p.id) }) }
            }
        }
        if (d.dayOpen) BigButton(tr(L("Print X", "X प्रिंट")), onPrint, kind = BtnKind.NEUTRAL, loading = busy, height = 48.dp)
        if (onAi != null) BigButton("✦ " + tr(L("Ask AI", "AI से पूछें")), onAi, kind = BtnKind.BRAND, height = 48.dp)
    }
}

@Composable
private fun Kpis(d: DashboardV2, cols: Int) {
    val tiles = mutableListOf<@Composable (Modifier) -> Unit>()
    val change = d.compareNet?.takeIf { it > 0 }?.let { (d.net - it) * 100.0 / it }
    tiles += { m ->
        KpiTile(tr(L("Net sales", "कुल बिक्री")), Money.short(d.net), m,
            foot = listOf(d.compareLabel.removeSuffix(", same time"), "${d.bills} " + tr(L("bills", "बिल"))).filter { it.isNotBlank() }.joinToString(" · "),
            badge = change?.let { (if (it > 0) "+" else "") + String.format(java.util.Locale.ROOT, "%.1f%%", it) },
            badgeFg = if ((change ?: 0.0) < -0.05) TxColors.Danger else if ((change ?: 0.0) > 0.05) TxColors.Pay else TxColors.Muted,
            badgeBg = if ((change ?: 0.0) < -0.05) TxColors.DangerSoft else if ((change ?: 0.0) > 0.05) TxColors.PaySoft else TxColors.Paper)
    }
    tiles += { m ->
        val hit = d.avg >= d.avgTarget
        KpiTile(tr(L("Average bill", "औसत बिल")), Money.format(d.avg), m,
            foot = if (d.avgTarget > 0) tr(L("Target ", "लक्ष्य ")) + Money.short(d.avgTarget) else tr(L("Per paid bill", "हर बिल का औसत")),
            badge = if (d.avgTarget > 0) tr(if (hit) L("On target", "लक्ष्य पूरा") else L("Below target", "लक्ष्य से कम")) else null,
            badgeFg = if (hit) TxColors.Pay else TxColors.Running, badgeBg = if (hit) TxColors.PaySoft else TxColors.RunningSoft)
    }
    tiles += { m ->
        if (d.dayOpen) KpiTile(tr(L("Running now", "अभी चालू")), Money.short(d.runningValue), m,
            foot = "${d.runningOrders} " + tr(if (d.runningOrders == 1) L("order", "ऑर्डर") else L("orders", "ऑर्डर")),
            badge = if (d.tablesTotal > 0) "${d.tablesBusy}/${d.tablesTotal} " + tr(L("tables", "टेबल")) else null, badgeFg = TxColors.Brand, badgeBg = TxColors.BrandSoft)
        else KpiTile(tr(L("Day", "दिन")), d.periodLabel, m, foot = d.openedAt?.let { tr(L("Opened ", "शुरू ")) + TimeUtil.time(it) + if (d.openedBy.isNotBlank()) " · ${d.openedBy}" else "" })
    }
    tiles += { m ->
        val over = d.discountCapBps > 0 && d.discountPctBps > d.discountCapBps
        KpiTile(tr(L("Discounts", "छूट")), Money.format(d.discount), m, foot = pct(d.discountPctBps) + " " + tr(L("of sales", "बिक्री का")),
            badge = if (d.discountCapBps > 0) tr(L("Cap ", "सीमा ")) + "<" + pct(d.discountCapBps) else null,
            badgeFg = if (over) TxColors.Running else TxColors.Muted, badgeBg = if (over) TxColors.RunningSoft else TxColors.Paper, accent = if (over) TxColors.Running else null)
    }
    tiles += { m ->
        val bad = d.cancelledItems > 0 || d.voids > 0
        KpiTile("⚠ " + tr(L("Cancelled", "रद्द")), Money.short(d.cancelledValue), m,
            foot = "${d.cancelledItems} " + tr(L("items", "आइटम")) + " · ${d.voids} " + tr(L("voided", "बिल रद्द")) + if (d.voidValue > 0) " (${Money.short(d.voidValue)})" else "",
            accent = if (bad) TxColors.Danger else null)
    }
    tiles += { m ->
        KpiTile(tr(L("GST & net", "GST और नेट")), Money.format(d.tax), m, foot = tr(L("Net ", "नेट ")) + Money.format(d.netAfterTax),
            badge = d.gstSlabLabel.ifBlank { null }, badgeFg = TxColors.Muted, badgeBg = TxColors.Paper)
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        tiles.chunked(cols).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                row.forEach { it(Modifier.weight(1f)) }
                repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun PaymentsCard(d: DashboardV2) {
    val total = d.byMode.sumOf { it.amount }
    val slices = d.byMode.mapIndexed { i, m -> ChartSlice(m.key, modeName(m.key, m.label), m.amount, ChartColors.of(ChartColors.MODE, m.key, i)) }
    val cash = d.byMode.firstOrNull { it.key == "CASH" }?.amount ?: 0
    TxCard {
        SectionHeader(tr(L("Payments & cash drawer", "भुगतान और कैश")), tr(L("Mode split and drawer check", "मोड अनुसार और गल्ले की जाँच")),
            trailing = if (total > 0) ({ StatusPill("${Math.round(cash * 100.0 / total)}% " + tr(L("cash", "कैश")), TxColors.Running, TxColors.RunningSoft) }) else null)
        Spacer(Modifier.height(12.dp))
        if (total <= 0) { Text(tr(L("No payments yet", "अभी कोई भुगतान नहीं")), color = TxColors.Muted); return@TxCard }
        BoxWithConstraints {
            val describe = slices.joinToString(", ") { "${it.label} ${Money.short(it.amount)}" }
            if (maxWidth >= 420.dp) Row(verticalAlignment = Alignment.CenterVertically) {
                DonutChart(slices, Money.short(total), tr(L("Collected", "प्राप्त")), size = 170.dp, describe = describe)
                Spacer(Modifier.width(16.dp))
                ChartLegend(slices, Money::short, Modifier.weight(1f))
            } else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                DonutChart(slices, Money.short(total), tr(L("Collected", "प्राप्त")), size = 170.dp, describe = describe)
                Spacer(Modifier.height(12.dp)); ChartLegend(slices, Money::short, Modifier.fillMaxWidth())
            }
        }
        if (d.cashKnown) {
            Spacer(Modifier.height(14.dp))
            Box(Modifier.fillMaxWidth().background(TxColors.PaySoft, MaterialTheme.shapes.medium).padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(tr(L("Expected cash in drawer", "गल्ले में अपेक्षित कैश")), style = MaterialTheme.typography.titleSmall, color = TxColors.Ink)
                        Text(cashBreakup(d), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                    }
                    Text(Money.format(d.expectedCash), style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"), color = TxColors.Pay, fontWeight = FontWeight.Bold)
                }
            }
        }
        if (d.channelMix.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            val all = d.channelMix.sumOf { it.amount }.coerceAtLeast(1)
            val agg = d.channelMix.filter { it.key in com.tellex.pos.cloudproto.DashMath.AGGREGATORS }.sumOf { it.amount }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr(L("Order channel mix", "ऑर्डर चैनल")), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = TxColors.Ink)
                Text(tr(L("Direct ", "डायरेक्ट ")) + "${Math.round((all - agg) * 100.0 / all)}% · " + tr(L("Aggregators ", "एग्रीगेटर ")) + "${Math.round(agg * 100.0 / all)}%",
                    style = MaterialTheme.typography.bodySmall, color = TxColors.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(8.dp))
            StackBar(d.channelMix.mapIndexed { i, c -> ChartSlice(c.key, c.label.ifBlank { c.key }, c.amount, ChartColors.of(ChartColors.CHANNEL, c.key, i)) })
        }
    }
}

@Composable
private fun HourlyCard(d: DashboardV2) {
    var bills by rememberSaveable { mutableStateOf(false) }
    val peaks = d.hourly.filter { it.peak }
    TxCard {
        SectionHeader(tr(L("Hourly sales rush", "घंटेवार बिक्री")),
            if (peaks.isEmpty()) null else tr(L("Peaks: ", "पीक: ")) + peaks.joinToString(" & ") { hourLabel(it.hour) + " (" + Money.short(it.sales) + ")" },
            trailing = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    BigButton("₹ " + tr(L("Sales", "बिक्री")), { bills = false }, kind = if (!bills) BtnKind.BRAND else BtnKind.NEUTRAL, height = 40.dp)
                    BigButton(tr(L("Bills", "बिल")), { bills = true }, kind = if (bills) BtnKind.BRAND else BtnKind.NEUTRAL, height = 40.dp)
                }
            })
        Spacer(Modifier.height(12.dp))
        if (d.hourly.isEmpty()) { Text(tr(L("No bills yet", "अभी कोई बिल नहीं")), color = TxColors.Muted); return@TxCard }
        ColumnChart(
            d.hourly.map { ColumnPoint(hourLabel(it.hour), if (bills) it.bills else it.sales, it.peak) },
            axisFmt = { if (bills) it.toString() else compactRupees(it) },
            describe = d.hourly.joinToString(", ") { hourLabel(it.hour) + " " + if (bills) "${it.bills}" else Money.short(it.sales) },
        )
    }
}

@Composable
private fun ListsCard(d: DashboardV2) {
    var cancel by rememberSaveable { mutableStateOf(false) }
    TxCard {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BigButton(tr(L("Top items", "टॉप आइटम")) + " (${d.topItems.size})", { cancel = false }, Modifier.weight(1f), kind = if (!cancel) BtnKind.BRAND else BtnKind.NEUTRAL, height = 44.dp)
            BigButton(tr(L("Cancelled log", "रद्द लॉग")) + " (${d.cancelLog.size})", { cancel = true }, Modifier.weight(1f), kind = if (cancel) BtnKind.BRAND else BtnKind.NEUTRAL, height = 44.dp)
        }
        Spacer(Modifier.height(12.dp))
        if (!cancel) {
            if (d.topItems.isEmpty()) Text(tr(L("No items sold yet", "अभी कोई आइटम नहीं बिका")), color = TxColors.Muted)
            else HBarList(d.topItems.map { Triple(it.name, "${it.qty} " + tr(L("qty", "नग")) + " · " + Money.short(it.amount), it.qty) })
        } else {
            if (d.cancelLog.isEmpty()) Text(tr(L("Nothing cancelled. 👍", "कुछ रद्द नहीं हुआ। 👍")), color = TxColors.Muted)
            else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                d.cancelLog.forEach { c ->
                    Column(Modifier.fillMaxWidth().background(TxColors.Paper, MaterialTheme.shapes.medium).padding(12.dp)) {
                        Row {
                            Text("${c.qty} × ${c.item}", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = TxColors.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(Money.short(c.value), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = TxColors.Danger)
                        }
                        Text(listOf(TimeUtil.time(c.at), c.table, if (c.by.isNotBlank()) tr(L("by ", "द्वारा ")) + c.by else "", if (c.reason.isNotBlank()) "“${c.reason}”" else "")
                            .filter { it.isNotBlank() }.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun cashBreakup(d: DashboardV2): String {
    val parts = mutableListOf(Money.short(d.openingCash) + " " + tr(L("float", "शुरुआती")), "+ " + Money.short(d.cashSales) + " " + tr(L("cash sales", "कैश बिक्री")))
    if (d.otherCash != 0L) parts += (if (d.otherCash > 0) "+ " else "− ") + Money.short(kotlin.math.abs(d.otherCash)) + " " + tr(L("other", "अन्य"))
    if (d.cashOut > 0) parts += "− " + Money.short(d.cashOut) + " " + tr(L("expenses", "खर्च"))
    return parts.joinToString(" ")
}

@Composable
private fun modeName(key: String, label: String): String = when (key) {
    "CASH" -> tr(L("Cash", "कैश")); "CARD" -> tr(L("Card", "कार्ड")); "UPI" -> "UPI"; "ONLINE" -> tr(L("Online", "ऑनलाइन"))
    "CREDIT" -> tr(L("Credit", "उधार")); "WALLET" -> tr(L("Wallet", "वॉलेट")); else -> label.ifBlank { key }
}

private fun pct(bps: Int): String = if (bps % 100 == 0) "${bps / 100}%" else String.format(java.util.Locale.ROOT, "%.1f%%", bps / 100.0)
private fun hourLabel(h: Int): String = when { h == 0 -> "12AM"; h < 12 -> "${h}AM"; h == 12 -> "12PM"; else -> "${h - 12}PM" }
private fun compactRupees(paise: Long): String {
    val r = paise / 100
    return when {
        r >= 1_00_00_000 -> "₹" + trimDec(r / 1_00_00_000.0) + "Cr"
        r >= 1_00_000 -> "₹" + trimDec(r / 1_00_000.0) + "L"
        r >= 1000 -> "₹" + trimDec(r / 1000.0) + "k"
        else -> "₹$r"
    }
}
private fun trimDec(v: Double): String = String.format(java.util.Locale.ROOT, "%.1f", v).removeSuffix(".0")
