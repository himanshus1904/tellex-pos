package com.tellex.pos.ui.counter

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavHostController
import com.tellex.pos.cloudproto.DashMath
import com.tellex.pos.cloudproto.DashboardV2
import com.tellex.pos.cloudproto.ReportCol
import com.tellex.pos.cloudproto.ReportPrint
import com.tellex.pos.cloudproto.ReportTable
import com.tellex.pos.cloudproto.ReportType
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.Perm
import com.tellex.pos.core.PosError
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.pos.Counter
import com.tellex.pos.pos.CounterStore
import com.tellex.pos.pos.PosApi
import com.tellex.pos.pos.StaffSession
import com.tellex.pos.station.PrintStation
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.InfoRow
import com.tellex.pos.ui.components.SectionCard
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.theme.LocalBrand
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject

/** Calendar ranges a cashier picks from (the outlet's time zone). */
enum class ReportRange(val label: L) {
    TODAY(L("Today", "आज")), YESTERDAY(L("Yesterday", "कल")), WEEK(L("Last 7 days", "पिछले 7 दिन")), MONTH(L("This month", "इस महीने"));

    fun span(zone: ZoneId, now: Long = System.currentTimeMillis()): Pair<Long, Long> {
        val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        fun start(d: LocalDate) = d.atStartOfDay(zone).toInstant().toEpochMilli()
        return when (this) {
            TODAY -> start(today) to now
            YESTERDAY -> start(today.minusDays(1)) to start(today) - 1
            WEEK -> start(today.minusDays(6)) to now
            MONTH -> start(today.withDayOfMonth(1)) to now
        }
    }
}

@HiltViewModel
class InsightsViewModel @Inject constructor(
    private val api: PosApi, private val counter: Counter, private val store: CounterStore, private val station: PrintStation,
    private val session: StaffSession, private val device: com.tellex.pos.device.DeviceStore, events: AppEvents,
) : BaseViewModel(events) {
    val canDashboard get() = session.can(Perm.VIEW_REPORTS)
    val entitlement = device.entitlement
    /** All reports for managers; the cashier's few otherwise. */
    val reports: List<ReportType> get() = if (session.can(Perm.VIEW_REPORTS)) ReportType.entries else ReportType.entries.filter { it.cashier }
    val dash = MutableStateFlow<DashboardV2?>(null)
    val table = MutableStateFlow<ReportTable?>(null)
    val error = MutableStateFlow<L?>(null)
    val type = MutableStateFlow(ReportType.SALES_SUMMARY)
    val range = MutableStateFlow(ReportRange.TODAY)
    private val zone: ZoneId get() = store.pack.value?.profile?.zone ?: TimeUtil.zoneOf("Asia/Kolkata")

    private fun needOnline() {
        if (counter.offline) throw PosError(L("Reports need internet. Billing goes on without it.", "रिपोर्ट के लिए इंटरनेट चाहिए। बिलिंग बिना इंटरनेट भी चलती है।"))
    }

    fun loadDashboard(period: String? = dash.value?.periodId?.takeIf { it.startsWith("wp:") }) = launchSafe(onError = { error.value = (it as? PosError)?.msg }) {
        needOnline(); error.value = null
        dash.value = api.dashboard(period)
    }

    fun run(t: ReportType = type.value, r: ReportRange = range.value) = launchSafe(onError = { error.value = (it as? PosError)?.msg }) {
        needOnline(); error.value = null
        type.value = t; range.value = r
        val (from, to) = r.span(zone)
        table.value = api.report(t.name, from, to)
    }

    fun print() = launchSafe {
        val t = table.value ?: return@launchSafe
        val pack = store.pack.value ?: throw PosError(L("This counter has no printer set up.", "इस काउंटर पर प्रिंटर सेट नहीं है।"))
        station.printLocal(pack, ReportPrint.doc(t, pack.profile.name, zone))?.let { throw PosError(it) }
        events.info(L("Sent to the printer.", "प्रिंटर को भेजा।"))
    }
}

/** The day's dashboard (managers) and the reports this person may see, with a thermal print. */
@Composable
fun InsightsScreen(nav: NavHostController, vm: InsightsViewModel = hiltViewModel()) {
    val ent by vm.entitlement.collectAsState()
    val tabs = buildList {
        if (vm.canDashboard) add(0 to L("Dashboard", "डैशबोर्ड"))
        add(1 to L("Reports", "रिपोर्ट"))
        if (ent?.addons?.contains("AI") == true) add(2 to L("Ask AI", "AI से पूछें"))
    }
    var tab by remember { mutableIntStateOf(tabs.first().first) }
    if (tabs.none { it.first == tab }) tab = tabs.first().first
    val error by vm.error.collectAsState()
    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Sales", "बिक्री")), onBack = { nav.popBackStack() })
        if (tabs.size > 1) TabRow(selectedTabIndex = tabs.indexOfFirst { it.first == tab }) {
            tabs.forEach { (k, label) -> Tab(tab == k, { tab = k }, text = { Text(tr(label)) }) }
        }
        if (tab != 2) error?.let { Text(tr(it), color = TxColors.Danger, modifier = Modifier.padding(16.dp)) }
        when (tab) { 0 -> DashboardTab(vm); 1 -> ReportsTab(vm); else -> AskAiTab() }
    }
}

@Composable
private fun DashboardTab(vm: InsightsViewModel) {
    val d by vm.dash.collectAsState()
    val busy by vm.busy.collectAsState()
    androidx.compose.runtime.LaunchedEffect(Unit) { if (vm.dash.value == null) vm.loadDashboard(null) }
    val dash = d ?: return EmptyState(if (busy) "…" else tr(L("No sales yet.", "अभी कोई बिक्री नहीं।")), action = { BigButton(tr(T.retry), { vm.loadDashboard(null) }, kind = BtnKind.NEUTRAL) })
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // the business day: today or an earlier one
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            dash.periods.take(10).forEach { p -> FilterChip(p.id == dash.periodId, { vm.loadDashboard(p.id) }, label = { Text(p.label) }) }
            FilterChip(false, { vm.loadDashboard(dash.periodId) }, label = { Text(tr(L("Refresh", "रीफ़्रेश"))) })
        }
        SectionCard(title = tr(L("Sales", "बिक्री"))) {
            InfoRow(tr(L("Net sales", "कुल बिक्री")), Money.format(dash.net), bold = true)
            dash.compareNet?.takeIf { it > 0 }?.let { b ->
                val p = ((dash.net - b) * 100 / b).toInt()
                InfoRow(dash.compareLabel, "${if (p >= 0) "▲" else "▼"} ${kotlin.math.abs(p)}% (${Money.format(b)})", color = if (p >= 0) TxColors.Pay else TxColors.Danger)
            }
            InfoRow(tr(L("Bills", "बिल")), "${dash.bills}")
            InfoRow(tr(L("Average bill", "औसत बिल")), Money.format(dash.avg) + if (dash.avgTarget > 0) " / ${Money.format(dash.avgTarget)}" else "")
            if (dash.dayOpen) InfoRow(tr(L("Running now", "अभी चालू")), "${dash.runningOrders} · ${Money.format(dash.runningValue)} · ${dash.tablesBusy}/${dash.tablesTotal}")
        }
        SectionCard(title = tr(L("Sales by hour", "घंटे अनुसार बिक्री"))) { HourBars(dash) }
        SectionCard(title = tr(L("Payments", "भुगतान"))) {
            Shares(dash.byMode.map { Triple(it.label, it.amount, modeColor(it.key)) })
        }
        SectionCard(title = tr(L("Order types", "ऑर्डर प्रकार"))) {
            Shares(dash.channelMix.map { Triple(it.label, it.amount, channelColor(it.key)) })
        }
        SectionCard(title = tr(L("Top items", "टॉप आइटम"))) {
            if (dash.topItems.isEmpty()) Text(tr(L("Nothing yet.", "अभी कुछ नहीं।")), color = TxColors.Muted)
            dash.topItems.forEachIndexed { i, it -> InfoRow("${i + 1}. ${it.name}", "${it.qty} · ${Money.format(it.amount)}", bold = i == 0) }
        }
        SectionCard(title = tr(L("Watch", "ध्यान दें"))) {
            val over = dash.discountCapBps > 0 && dash.discountPctBps > dash.discountCapBps
            InfoRow(tr(L("Discount", "छूट")), "${Money.format(dash.discount)} · ${dash.discountPctBps / 100.0}%", color = if (over) TxColors.Danger else Color.Unspecified)
            InfoRow(tr(L("Cancelled items", "रद्द आइटम")), "${dash.cancelledItems} · ${Money.format(dash.cancelledValue)}")
            InfoRow(tr(L("Removed bills", "रद्द बिल")), "${dash.voids} · ${Money.format(dash.voidValue)}", color = if (dash.voids > 0) TxColors.Danger else Color.Unspecified)
            InfoRow(tr(L("Tax", "टैक्स")), "${Money.format(dash.tax)} · ${dash.gstSlabLabel}")
        }
        if (dash.cashKnown) SectionCard(title = tr(L("Cash drawer", "कैश दराज़"))) {
            InfoRow(tr(L("Opening cash", "शुरुआती कैश")), Money.format(dash.openingCash))
            InfoRow(tr(L("+ Cash sales", "+ कैश बिक्री")), Money.format(dash.cashSales))
            InfoRow(tr(L("− Cash expenses", "− कैश खर्च")), Money.format(dash.cashOut))
            if (dash.otherCash != 0L) InfoRow(tr(L("Other cash (dues, wallet)", "अन्य कैश (बकाया, वॉलेट)")), Money.format(dash.otherCash))
            InfoRow(tr(L("Expected in the drawer", "दराज़ में होना चाहिए")), Money.format(dash.expectedCash), bold = true)
        }
        Text(tr(L("Updated ", "अपडेट ")) + TimeUtil.time(dash.updatedAt), color = TxColors.Muted, style = MaterialTheme.typography.bodySmall)
    }
}

// the same colours as the website (validated palette): a mode or channel keeps its colour whatever its rank
private val S = listOf(Color(0xFF1D4ED8), Color(0xFFF47230), Color(0xFF00B894), Color(0xFFF2A600), Color(0xFFEE7FAC), Color(0xFF008A17))
private fun modeColor(k: String) = S[DashMath.MODE_ORDER.indexOf(k).let { if (it < 0) 5 else it }]
private fun channelColor(k: String) = when (k) { "DINE_IN" -> S[0]; "TAKEAWAY" -> S[2]; "DELIVERY" -> S[5]; "EXPRESS" -> S[4]; "SWIGGY" -> S[1]; "ZOMATO" -> S[3]; else -> S[4] }

/** One bar split by share, then a row per part (colour swatch, name, amount, percent): never colour alone. */
@Composable
private fun Shares(parts: List<Triple<String, Long, Color>>) {
    val total = parts.sumOf { maxOf(0, it.second) }
    if (total <= 0) { Text(tr(L("No sales yet.", "अभी कोई बिक्री नहीं।")), color = TxColors.Muted); return }
    Row(Modifier.fillMaxWidth().height(14.dp).clip(RoundedCornerShape(7.dp)), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        parts.filter { it.second > 0 }.forEach { (_, a, c) -> Box(Modifier.weight(a.toFloat()).fillMaxHeight().background(c)) }
    }
    Spacer(Modifier.height(6.dp))
    parts.filter { it.second > 0 }.forEach { (label, a, c) ->
        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(10.dp).height(10.dp).clip(RoundedCornerShape(3.dp)).background(c))
            Text(label, Modifier.weight(1f).padding(start = 8.dp))
            Text(Money.format(a), fontWeight = FontWeight.SemiBold)
            Text("${(a * 100 / total)}%", Modifier.width(48.dp), textAlign = TextAlign.End, color = TxColors.Muted)
        }
    }
}

/** Columns per hour on one axis; the two peak hours in the brand colour. */
@Composable
private fun HourBars(d: DashboardV2) {
    if (d.hourly.isEmpty()) { Text(tr(L("No sales yet.", "अभी कोई बिक्री नहीं।")), color = TxColors.Muted); return }
    val max = d.hourly.maxOf { it.sales }.coerceAtLeast(1)
    val brand = LocalBrand.current
    val peaks = d.hourly.filter { it.peak }.joinToString { "%02d:00 %s".format(it.hour, Money.format(it.sales)) }
    Canvas(Modifier.fillMaxWidth().height(120.dp).semantics { contentDescription = "Sales by hour. Peaks: $peaks" }) {
        val slot = size.width / d.hourly.size
        val bw = (slot * 0.66f).coerceAtMost(26.dp.toPx())
        d.hourly.forEachIndexed { i, h ->
            val bh = size.height * h.sales / max
            if (bh > 0) drawRoundRect(if (h.peak) brand.primary else brand.column, Offset(slot * i + (slot - bw) / 2, size.height - bh), Size(bw, bh),
                CornerRadius(4.dp.toPx(), 4.dp.toPx()))
        }
        drawLine(Color(0xFFC5CEDB), Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx())
    }
    Row(Modifier.fillMaxWidth()) {
        d.hourly.forEach { h -> Text("%02d".format(h.hour), Modifier.weight(1f), fontSize = 10.sp, textAlign = TextAlign.Center, color = if (h.peak) TxColors.Ink else TxColors.Muted, maxLines = 1) }
    }
    if (peaks.isNotEmpty()) Text(tr(L("Peak: ", "सबसे व्यस्त: ")) + peaks, color = TxColors.Muted, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun ReportsTab(vm: InsightsViewModel) {
    val t by vm.table.collectAsState()
    val type by vm.type.collectAsState()
    val range by vm.range.collectAsState()
    val busy by vm.busy.collectAsState()
    androidx.compose.runtime.LaunchedEffect(Unit) { if (vm.table.value == null) vm.run() }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            vm.reports.forEach { r -> FilterChip(r == type, { vm.run(t = r) }, label = { Text(tr(r.label)) }) }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ReportRange.entries.forEach { r -> FilterChip(r == range, { vm.run(r = r) }, label = { Text(tr(r.label)) }) }
        }
        val table = t
        if (table == null) { EmptyState(if (busy) "…" else ""); return }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(table.title, Modifier.weight(1f), fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
            BigButton(tr(L("Print", "प्रिंट")), vm::print, kind = BtnKind.NEUTRAL, enabled = !busy && table.rows.isNotEmpty(), height = 44.dp)
        }
        if (table.truncated) Text(tr(L("Only the first rows are shown. Choose fewer days.", "सिर्फ़ पहली पंक्तियाँ दिख रही हैं। कम दिन चुनें।")), color = TxColors.Running)
        if (table.rows.isEmpty()) { EmptyState(tr(L("Nothing in these dates.", "इन तारीखों में कुछ नहीं।"))); return }
        ReportGrid(table, Modifier.weight(1f))
        if (table.note.isNotBlank()) Text(table.note, color = TxColors.Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 6.dp))
    }
}

/** The report as a table that scrolls both ways; numbers right-aligned, totals in bold. */
@Composable
private fun ReportGrid(t: ReportTable, modifier: Modifier) {
    val widths = t.cols.map { (it.weight * 110).dp }
    fun align(i: Int) = if (t.cols[i].type == ReportCol.TEXT) TextAlign.Start else TextAlign.End
    @Composable fun line(cells: List<String>, bold: Boolean, bg: Color = Color.Transparent) {
        Row(Modifier.background(bg).padding(vertical = 6.dp)) {
            cells.forEachIndexed { i, v ->
                Text(v, Modifier.width(widths.getOrElse(i) { 110.dp }).padding(horizontal = 6.dp), textAlign = align(i), fontWeight = if (bold) FontWeight.Bold else null,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
    Column(modifier.horizontalScroll(rememberScrollState())) {
        line(t.cols.map { it.title }, bold = true, bg = TxColors.Paper)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            t.rows.forEach { r -> line(r, bold = false); HorizontalDivider(color = TxColors.Line) }
            t.totals?.let { line(it, bold = true, bg = TxColors.Paper) }
        }
    }
}
