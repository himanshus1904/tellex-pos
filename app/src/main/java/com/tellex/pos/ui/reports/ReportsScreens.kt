package com.tellex.pos.ui.reports

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Assessment
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavHostController
import com.tellex.pos.core.L
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.repo.ColType
import com.tellex.pos.data.repo.ReportGroup
import com.tellex.pos.data.repo.ReportRepository
import com.tellex.pos.data.repo.ReportTable
import com.tellex.pos.data.repo.ReportType
import com.tellex.pos.core.Perm
import com.tellex.pos.domain.Session
import com.tellex.pos.print.DocBuilder
import com.tellex.pos.print.PrintManager
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BarAction
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.ListRow
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

/** Cashiers see only sales-type reports; owner/manager see everything. */
private val cashierReports = setOf(ReportType.SALES_SUMMARY, ReportType.PAYMENT_MODES, ReportType.ITEM_SALES, ReportType.PAID_BILLS, ReportType.ORDER_TYPES)

@HiltViewModel
class ReportsListViewModel @Inject constructor(val session: Session, events: AppEvents) : BaseViewModel(events)

@Composable
fun ReportsPane(nav: NavHostController, vm: ReportsListViewModel = hiltViewModel()) {
    val full = vm.session.can(Perm.VIEW_REPORTS)
    val types = ReportType.entries.filter { full || it in cashierReports }
    LazyVerticalGrid(
        GridCells.Adaptive(300.dp), Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ReportGroup.entries.forEach { g ->
            val inGroup = types.filter { it.group == g }
            if (inGroup.isEmpty()) return@forEach
            item(span = { GridItemSpan(maxLineSpan) }, key = g.name) { Text(tr(g.label), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 8.dp)) }
            items(inGroup, key = { it.name }) { t -> ListRow(tr(t.label), leading = { androidx.compose.material3.Icon(Icons.Default.Assessment, null, tint = TxColors.Brand) }, onClick = { nav.navigate("report/${t.name}") }) }
        }
        if (!full) item(span = { GridItemSpan(maxLineSpan) }) { Text(tr(L("More reports are available to the owner / manager.", "और रिपोर्ट मालिक / मैनेजर देख सकते हैं।")), color = TxColors.Muted) }
    }
}

@HiltViewModel
class ReportViewModel @Inject constructor(
    saved: SavedStateHandle,
    @ApplicationContext private val ctx: Context,
    private val repo: ReportRepository,
    private val printer: PrintManager,
    session: Session,
    events: AppEvents,
) : BaseViewModel(events) {
    val type = ReportType.valueOf(saved.get<String>("type")!!)
    val range = MutableStateFlow(DateRange.today())
    val table = MutableStateFlow<ReportTable?>(null)

    init {
        if (!session.can(Perm.VIEW_REPORTS) && type !in cashierReports) {
            events.error(L("You don't have access to this report.", "आपको यह रिपोर्ट देखने की अनुमति नहीं है।"))
        } else viewModelScope.launch { range.collectLatest { r -> launchSafe(single = false) { table.value = null; table.value = repo.run(type, r.from, r.to) } } }
    }

    fun print() = launchSafe {
        val t = table.value ?: return@launchSafe
        val d = DocBuilder().center(t.title, 1, true).center(range.value.label()).hr()
        // thermal paper is narrow: print first column + last money column
        val moneyIdx = t.cols.indexOfLast { it.type == ColType.MONEY }.takeIf { it > 0 }
        val numIdx = t.cols.indexOfFirst { it.type == ColType.NUMBER }.takeIf { it > 0 && it != moneyIdx }
        val idx = listOfNotNull(0, numIdx, moneyIdx)
        d.cols(idx.map { t.cols[it].title }, idx.mapIndexed { i, _ -> if (i == 0) 3f else 1.5f }, idx.mapIndexed { i, _ -> if (i == 0) 0 else 2 }, bold = true)
        d.hr()
        t.rows.take(300).forEach { r -> d.cols(idx.map { r[it] }, idx.mapIndexed { i, _ -> if (i == 0) 3f else 1.5f }, idx.mapIndexed { i, _ -> if (i == 0) 0 else 2 }) }
        t.totals?.let { tot -> d.hr(); d.cols(idx.map { tot[it] }, idx.mapIndexed { i, _ -> if (i == 0) 3f else 1.5f }, idx.mapIndexed { i, _ -> if (i == 0) 0 else 2 }, bold = true) }
        d.feed().center("Printed ${TimeUtil.dateTime(System.currentTimeMillis())}")
        printer.enqueueDoc(t.title, d.build())
        events.info(L("Sent to printer", "प्रिंटर को भेजा"))
    }

    fun shareCsv() = launchSafe(single = false) {
        val t = table.value ?: return@launchSafe
        val uri = withContext(Dispatchers.IO) {
            val dir = File(ctx.cacheDir, "shared").apply { mkdirs() }
            val f = File(dir, "${type.name.lowercase()}_${TimeUtil.fileStamp()}.csv")
            f.writeText("﻿" + repo.toCsv(t))
            FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        }
        val send = Intent(Intent.ACTION_SEND).apply { type = "text/csv"; putExtra(Intent.EXTRA_STREAM, uri); putExtra(Intent.EXTRA_SUBJECT, "${t.title} ${range.value.label()}"); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        ctx.startActivity(Intent.createChooser(send, "Share report").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

@Composable
fun ReportScreen(nav: NavHostController, vm: ReportViewModel = hiltViewModel()) {
    val t by vm.table.collectAsState()
    val range by vm.range.collectAsState()
    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(vm.type.label), onBack = { nav.popBackStack() }, subtitle = range.label()) {
            BarAction(tr(T.print), Icons.Default.Print) { vm.print() }
            BarAction(tr(T.share), Icons.Default.Share) { vm.shareCsv() }
        }
        Column(Modifier.padding(12.dp)) { DateRangePicker(range) { vm.range.value = it } }
        val table = t
        when {
            table == null -> EmptyState("…")
            table.rows.isEmpty() -> EmptyState(tr(L("No data for these dates", "इन तारीखों में कोई डेटा नहीं")), icon = Icons.Default.Assessment)
            else -> ReportTableView(table)
        }
    }
}

@Composable
fun ReportTableView(t: ReportTable) {
    val h = rememberScrollState()
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
    // Fit columns to the screen; only scroll sideways when there are genuinely too many columns.
    val totalWeight = t.cols.sumOf { it.weight.toDouble() }.toFloat()
    val minTotal = t.cols.sumOf { (if (it.type == ColType.TEXT) 110 * it.weight else 92f).toDouble() }.toFloat()
    val avail = maxWidth.value
    val widths = t.cols.map { c ->
        val fit = avail >= minTotal || t.cols.size <= 4
        val share = if (fit) avail * c.weight / totalWeight else (if (c.type == ColType.TEXT) 110 * c.weight else 92f)
        share.dp
    }
    Column(Modifier.fillMaxSize()) {
        if (t.note.isNotBlank()) Text(t.note, style = MaterialTheme.typography.bodySmall, color = TxColors.Muted, modifier = Modifier.padding(bottom = 6.dp))
        Column(Modifier.horizontalScroll(h)) {
            Row(Modifier.background(TxColors.Ink).padding(vertical = 10.dp)) {
                t.cols.forEachIndexed { i, c -> Text(c.title, Modifier.width(widths[i]).padding(horizontal = 6.dp), color = androidx.compose.ui.graphics.Color.White, fontWeight = FontWeight.Bold, textAlign = if (c.type == ColType.TEXT) TextAlign.Start else TextAlign.End) }
            }
            LazyColumn(Modifier.weight(1f, fill = false)) {
                itemsIndexed(t.rows) { ri, r ->
                    Row(Modifier.background(if (ri % 2 == 0) TxColors.Surface else TxColors.Paper).padding(vertical = 10.dp)) {
                        t.cols.forEachIndexed { i, c -> Text(r.getOrElse(i) { "" }, Modifier.width(widths[i]).padding(horizontal = 6.dp), style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"), textAlign = if (c.type == ColType.TEXT) TextAlign.Start else TextAlign.End) }
                    }
                }
                t.totals?.let { tot ->
                    item {
                        Row(Modifier.background(TxColors.PaySoft).padding(vertical = 12.dp)) {
                            t.cols.forEachIndexed { i, c -> Text(tot.getOrElse(i) { "" }, Modifier.width(widths[i]).padding(horizontal = 6.dp), fontWeight = FontWeight.Bold, textAlign = if (c.type == ColType.TEXT) TextAlign.Start else TextAlign.End) }
                        }
                    }
                }
            }
        }
    }
}
}

@Suppress("unused") private val fw = Modifier.fillMaxWidth()
