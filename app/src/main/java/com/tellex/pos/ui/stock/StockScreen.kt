package com.tellex.pos.ui.stock

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Inventory
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavHostController
import com.tellex.pos.core.L
import com.tellex.pos.data.db.MenuItem
import com.tellex.pos.data.db.StockTxnType
import com.tellex.pos.data.repo.MasterRepository
import com.tellex.pos.data.repo.StockRepository
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ChoiceRow
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.ListRow
import com.tellex.pos.ui.components.StatusPill
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class StockViewModel @Inject constructor(masters: MasterRepository, private val repo: StockRepository, events: AppEvents) : BaseViewModel(events) {
    val items = masters.items.map { l -> l.filter { it.trackStock && it.active } }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    fun adjust(i: MenuItem, qty: Long, type: StockTxnType, reason: String, done: () -> Unit) = launchSafe {
        repo.adjust(i.id, if (type == StockTxnType.IN) qty else -qty, type, reason); events.info(L("Stock updated", "स्टॉक अपडेट हुआ")); done()
    }
}

@Composable
fun StockScreen(nav: NavHostController, vm: StockViewModel = hiltViewModel()) {
    val list by vm.items.collectAsState()
    val busy by vm.busy.collectAsState()
    var sel by remember { mutableStateOf<MenuItem?>(null) }
    var q by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Stock", "स्टॉक")), onBack = { nav.popBackStack() })
        Column(Modifier.padding(12.dp)) {
            TxField(q, { q = it }, tr(T.searchItems), maxLen = 30)
            Text(tr(L("Only items with 'Track stock' ON appear here. Sales reduce stock automatically.", "सिर्फ़ 'स्टॉक रखें' चालू आइटम यहाँ दिखते हैं। बिक्री पर स्टॉक अपने आप घटता है।")), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
        }
        val l = list?.filter { q.isBlank() || it.name.contains(q, true) || it.code.equals(q, true) }
        if (l != null && l.isEmpty()) EmptyState(tr(L("No stock-tracked items. Turn on 'Track stock' in Menu items.", "कोई स्टॉक वाला आइटम नहीं। मेनू आइटम में 'स्टॉक रखें' चालू करें।")), icon = Icons.Default.Inventory)
        else LazyColumn(contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(l.orEmpty(), key = { it.id }) { i ->
                ListRow("${i.code} • ${i.name}", trailing = {
                    Column(horizontalAlignment = Alignment.End) {
                        Text("${i.stockQty}", style = MaterialTheme.typography.headlineSmall)
                        when { i.stockQty <= 0 -> StatusPill(tr(T.outOfStock), TxColors.Danger, TxColors.BrandSoft); i.stockQty <= i.lowStockAlert -> StatusPill(tr(L("Low", "कम")), TxColors.Running, TxColors.RunningSoft) }
                    }
                }, onClick = { sel = i })
            }
        }
    }
    sel?.let { i ->
        var type by remember { mutableStateOf(StockTxnType.IN) }; var qty by remember { mutableStateOf("") }; var reason by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { sel = null },
            title = { Text("${i.name} (${tr(L("now", "अभी"))}: ${i.stockQty})") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChoiceRow(listOf(StockTxnType.IN to tr(L("Stock IN (+)", "स्टॉक आया (+)")), StockTxnType.OUT to tr(L("Stock OUT / waste (−)", "स्टॉक गया / खराब (−)")), StockTxnType.ADJUST to tr(L("Correction (−)", "सुधार (−)"))), type, { type = it })
                    TxField(qty, { qty = it.filter(Char::isDigit).take(6) }, tr(T.qty), keyboard = KeyboardType.Number)
                    TxField(reason, { reason = it }, tr(T.reason), maxLen = 120)
                }
            },
            confirmButton = { BigButton(tr(T.save), { vm.adjust(i, qty.toLongOrNull() ?: 0, type, reason) { sel = null } }, enabled = (qty.toLongOrNull() ?: 0) > 0, loading = busy, height = 52.dp) },
            dismissButton = { BigButton(tr(T.close), { sel = null }, kind = BtnKind.NEUTRAL, height = 52.dp) },
        )
    }
}
