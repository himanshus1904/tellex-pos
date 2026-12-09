package com.tellex.pos.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CallMerge
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.TableRestaurant
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.data.db.OrderType
import com.tellex.pos.core.Perm
import com.tellex.pos.ui.Routes
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun TablesPane(nav: NavHostController, vm: HomeViewModel) {
    val areas by vm.areas.collectAsState()
    var groupMode by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf(setOf<Long>()) }
    val list = areas ?: return
    if (list.isEmpty() || list.all { it.tables.isEmpty() }) {
        EmptyState(tr(T.noTables), icon = Icons.Default.TableRestaurant); return
    }
    Column(Modifier.fillMaxSize()) {
        // legend + actions
        androidx.compose.foundation.layout.FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Legend(TxColors.Surface, TxColors.Line, tr(T.free))
            Legend(TxColors.RunningSoft, TxColors.Running, tr(T.running))
            Legend(TxColors.InfoSoft, TxColors.Info, tr(T.billPrinted))
            if (vm.can(Perm.BILL_AND_PAY)) {
                if (!groupMode) BigButton(tr(T.groupBill), { groupMode = true; picked = emptySet() }, kind = BtnKind.NEUTRAL, icon = Icons.Default.CallMerge, height = 48.dp)
                else BigButton(tr(T.cancel), { groupMode = false }, kind = BtnKind.NEUTRAL, icon = Icons.Default.Close, height = 48.dp)
            }
        }
        if (groupMode) {
            Surface(color = TxColors.InfoSoft, modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr(T.selectTablesForGroup), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = TxColors.Info)
                    BigButton(tr(L("Bill %d tables", "%d टेबल का बिल"), picked.size), {
                        val orderIds = list.flatMap { it.tables }.filter { it.table.id in picked }.mapNotNull { it.order?.id }
                        groupMode = false
                        nav.navigate(Routes.billing(orderIds))
                    }, enabled = picked.size >= 2, kind = BtnKind.INFO, icon = Icons.Default.ReceiptLong, height = 48.dp)
                }
            }
        }
        LazyVerticalGrid(
            GridCells.Adaptive(104.dp), Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            list.forEach { area ->
                if (list.size > 1) item(span = { GridItemSpan(maxLineSpan) }, key = "a${area.area.id}") {
                    Text(area.area.name.uppercase(), style = MaterialTheme.typography.titleMedium, color = TxColors.Muted, modifier = Modifier.padding(top = 4.dp))
                }
                items(area.tables, key = { it.table.id }) { tv ->
                    val selectable = tv.state == TableState.RUNNING && tv.unsent == 0
                    TableTile(tv, selected = tv.table.id in picked, dim = groupMode && !selectable) {
                        if (groupMode) {
                            if (selectable) picked = if (tv.table.id in picked) picked - tv.table.id else picked + tv.table.id
                        } else if (tv.state == TableState.BILLED && tv.order?.billId != null && vm.can(Perm.BILL_AND_PAY)) {
                            nav.navigate(Routes.billing(billId = tv.order.billId))
                        } else {
                            nav.navigate(Routes.order(OrderType.DINE_IN, tableId = tv.table.id))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Legend(bg: Color, border: Color, text: String) {
    Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Surface(color = bg, border = BorderStroke(2.dp, border), shape = MaterialTheme.shapes.extraSmall, modifier = Modifier.size(20.dp)) {}
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun TableTile(tv: TableView, selected: Boolean, dim: Boolean, onClick: () -> Unit) {
    val (bg, fg, border) = when (tv.state) {
        TableState.FREE -> Triple(TxColors.Surface, TxColors.Ink, TxColors.Line)
        TableState.RUNNING -> Triple(TxColors.RunningSoft, TxColors.Running, TxColors.Running)
        TableState.BILLED -> Triple(TxColors.InfoSoft, TxColors.Info, TxColors.Info)
    }
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.large,
        color = if (selected) TxColors.PaySoft else bg,
        border = BorderStroke(if (selected) 4.dp else 2.dp, if (selected) TxColors.Pay else if (tv.state == TableState.RUNNING && tv.order?.billRequestedAt != null) TxColors.Danger else border),
        modifier = Modifier.heightIn(min = 104.dp).alpha(if (dim) 0.35f else 1f),
        tonalElevation = 0.dp,
    ) {
        Column(Modifier.padding(12.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Text(tv.table.name, style = MaterialTheme.typography.headlineSmall, color = TxColors.Ink, textAlign = TextAlign.Center)
            Spacer(Modifier.height(4.dp))
            when (tv.state) {
                TableState.FREE -> Text(tr(T.free), style = MaterialTheme.typography.bodyMedium, color = TxColors.Muted)
                else -> {
                    Text(Money.short(tv.amount), style = MaterialTheme.typography.titleMedium, color = fg)
                    Text(
                        if (tv.state == TableState.BILLED) tr(T.billPrinted) else tr(T.minutesAgo, tv.minutes.toInt()),
                        style = MaterialTheme.typography.bodySmall, color = fg,
                    )
                    if (tv.unsent > 0) Text(tr(L("%d not sent", "%d नहीं भेजे"), tv.unsent), style = MaterialTheme.typography.labelSmall, color = TxColors.Danger)
                    if (tv.state == TableState.RUNNING && tv.order?.billRequestedAt != null)
                        Text(tr(L("BILL ASKED", "बिल माँगा")), style = MaterialTheme.typography.labelSmall, color = androidx.compose.ui.graphics.Color.White,
                            modifier = Modifier.padding(top = 2.dp).background(TxColors.Danger, MaterialTheme.shapes.small).padding(horizontal = 6.dp, vertical = 1.dp))
                }
            }
        }
    }
}

