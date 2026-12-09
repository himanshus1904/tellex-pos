package com.tellex.pos.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavHostController
import com.tellex.pos.core.Money
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.db.Bill
import com.tellex.pos.data.db.BillStatus
import com.tellex.pos.data.repo.BillingRepository
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.Routes
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.ChoiceRow
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.ListRow
import com.tellex.pos.ui.components.StatusPill
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.reports.DateRange
import com.tellex.pos.ui.reports.DateRangePicker
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class BillsViewModel @Inject constructor(billing: BillingRepository, events: AppEvents) : BaseViewModel(events) {
    val range = MutableStateFlow(DateRange.today())
    val status = MutableStateFlow<BillStatus?>(null)
    val query = MutableStateFlow("")

    @OptIn(ExperimentalCoroutinesApi::class)
    val bills = combine(range, status, query) { r, s, q -> Triple(r, s, q) }
        .flatMapLatest { (r, s, q) -> billing.search(r.from, r.to, s, q.trim()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
}

@Composable
fun BillStatusPill(b: Bill) = when (b.status) {
    BillStatus.PAID -> StatusPill(tr(T.paid), TxColors.Pay, TxColors.PaySoft)
    BillStatus.UNPAID -> StatusPill(tr(T.unpaid), TxColors.Running, TxColors.RunningSoft)
    BillStatus.VOID -> StatusPill(tr(T.voided), TxColors.Danger, TxColors.BrandSoft)
}

@Composable
fun BillsPane(nav: NavHostController, vm: BillsViewModel = hiltViewModel()) {
    val bills by vm.bills.collectAsState()
    val range by vm.range.collectAsState()
    val status by vm.status.collectAsState()
    var q by rememberSaveable { mutableStateOf("") }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Column(Modifier.padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            DateRangePicker(range) { vm.range.value = it }
            ChoiceRow(listOf(null to tr(T.all), BillStatus.UNPAID to tr(T.unpaid), BillStatus.PAID to tr(T.paid), BillStatus.VOID to tr(T.voided)), status, { vm.status.value = it })
            TxField(q, { q = it; vm.query.value = it }, tr(T.search) + " (bill no / table / customer / mobile)", maxLen = 40)
        }
        val list = bills
        if (list != null && list.isEmpty()) EmptyState(tr(T.noBills), icon = Icons.Default.ReceiptLong)
        else LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 24.dp)) {
            item {
                val paid = list.orEmpty().filter { it.status == BillStatus.PAID }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("${list?.size ?: 0} bills", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = TxColors.Muted)
                    Text("${tr(T.paid)}: ${Money.format(paid.sumOf { it.total })}", style = MaterialTheme.typography.titleSmall)
                }
            }
            items(list.orEmpty(), key = { it.id }) { b ->
                ListRow(
                    title = "${b.billLabel}  •  ${b.tableLabel}",
                    sub = listOf(TimeUtil.dateTime(b.createdAt), b.customerName).filter { it.isNotBlank() }.joinToString(" • "),
                    trailing = { Column(horizontalAlignment = Alignment.End) { Text(Money.format(b.total), style = MaterialTheme.typography.titleMedium); BillStatusPill(b) } },
                    onClick = { nav.navigate(Routes.billing(billId = b.id)) },
                )
            }
        }
    }
}
