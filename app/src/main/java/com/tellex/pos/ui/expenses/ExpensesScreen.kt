package com.tellex.pos.ui.expenses

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.Wallet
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
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavHostController
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.PosError
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.db.ExpenseHead
import com.tellex.pos.data.db.ExpenseVoucher
import com.tellex.pos.data.db.PayMode
import com.tellex.pos.data.repo.ExpenseRepository
import com.tellex.pos.core.Perm
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.ApprovalController
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BarAction
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ChoiceRow
import com.tellex.pos.ui.components.Dropdown
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.ListRow
import com.tellex.pos.ui.components.MoneyField
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.reports.DateRange
import com.tellex.pos.ui.reports.DateRangePicker
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ExpensesViewModel @Inject constructor(private val repo: ExpenseRepository, private val approvals: ApprovalController, events: AppEvents) : BaseViewModel(events) {
    val range = MutableStateFlow(DateRange.today())
    val heads = repo.heads.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val vouchers = range.flatMapLatest { repo.vouchers(it.from, it.to) }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    fun saveHead(h: ExpenseHead, done: () -> Unit) = launchSafe { repo.saveHead(h); done() }
    fun save(v: ExpenseVoucher?, headId: Long?, amount: String, mode: PayMode, paidTo: String, note: String, done: () -> Unit) {
        val a = Money.parse(amount)
        if (headId == null || a == null) { events.error(L("Choose head and enter amount.", "खर्च का प्रकार चुनें और राशि लिखें।")); return }
        if (v == null) launchSafe { repo.create(headId, System.currentTimeMillis(), a, mode, paidTo, note); events.info(L("Expense saved", "खर्च सेव हुआ")); done() }
        else approvals.require(Perm.EDIT_EXPENSE) { t -> launchSafe { repo.update(v.id, headId, v.date, a, mode, paidTo, note, t); events.info(L("Expense updated", "खर्च बदला गया")); done() } }
    }
    fun delete(v: ExpenseVoucher, done: () -> Unit) = approvals.require(Perm.EDIT_EXPENSE) { t -> launchSafe { repo.delete(v.id, t); events.info(L("Expense deleted", "खर्च हटाया")); done() } }
    fun print(v: ExpenseVoucher) = launchSafe { repo.print(v.id) }
}

@Composable
fun ExpensesScreen(nav: NavHostController, vm: ExpensesViewModel = hiltViewModel()) {
    val list by vm.vouchers.collectAsState()
    val heads by vm.heads.collectAsState()
    val range by vm.range.collectAsState()
    var edit by remember { mutableStateOf<ExpenseVoucher?>(null) }
    var creating by remember { mutableStateOf(false) }
    var headDlg by remember { mutableStateOf(false) }
    val headName = heads.associate { it.id to it.name }
    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Expenses", "खर्च")), onBack = { nav.popBackStack() }) {
            BarAction(tr(L("Heads", "प्रकार")), Icons.Default.Category) { headDlg = true }
            BarAction(tr(T.add), Icons.Default.Add) { if (heads.isEmpty()) headDlg = true else creating = true }
        }
        Column(Modifier.padding(12.dp)) { DateRangePicker(range) { vm.range.value = it } }
        val l = list
        if (l != null && l.isEmpty()) EmptyState(tr(L("No expenses in this period", "इस अवधि में कोई खर्च नहीं")), icon = Icons.Default.Wallet, action = { BigButton(tr(T.add), { if (heads.isEmpty()) headDlg = true else creating = true }, icon = Icons.Default.Add) })
        else LazyColumn(contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item { Text("${tr(T.total)}: ${Money.format(l.orEmpty().sumOf { it.amount })}", style = MaterialTheme.typography.titleMedium) }
            items(l.orEmpty(), key = { it.id }) { v ->
                ListRow("#${v.voucherNo} • ${headName[v.headId] ?: ""}", listOf(TimeUtil.date(v.date), v.paidTo, v.mode.name, v.note).filter { it.isNotBlank() }.joinToString(" • "),
                    trailing = { Text(Money.format(v.amount), style = MaterialTheme.typography.titleMedium) }, onClick = { edit = v })
            }
        }
    }
    if (creating || edit != null) {
        val v = edit
        var head by remember(v) { mutableStateOf(v?.headId ?: heads.firstOrNull()?.id) }
        var amount by remember(v) { mutableStateOf(Money.toInput(v?.amount)) }
        var mode by remember(v) { mutableStateOf(v?.mode ?: PayMode.CASH) }
        var paidTo by remember(v) { mutableStateOf(v?.paidTo ?: "") }
        var note by remember(v) { mutableStateOf(v?.note ?: "") }
        val close = { creating = false; edit = null }
        AlertDialog(
            onDismissRequest = close,
            title = { Text(if (v == null) tr(L("New expense", "नया खर्च")) else "#${v.voucherNo}") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Dropdown(tr(L("Expense head", "खर्च का प्रकार")), heads.filter { it.active }.map { it.id to it.name }, head, { head = it })
                    MoneyField(amount, { amount = it }, tr(T.amount))
                    ChoiceRow(listOf(PayMode.CASH to tr(T.cash), PayMode.UPI to tr(T.upi), PayMode.CARD to tr(T.card)), mode, { mode = it })
                    TxField(paidTo, { paidTo = it }, tr(L("Paid to", "किसको दिया")), maxLen = 60)
                    TxField(note, { note = it }, tr(T.note), maxLen = 200)
                    if (v != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        BigButton(tr(T.print), { vm.print(v) }, Modifier.weight(1f), kind = BtnKind.NEUTRAL, height = 48.dp)
                        BigButton(tr(T.delete), { vm.delete(v) { close() } }, Modifier.weight(1f), kind = BtnKind.DANGER, height = 48.dp)
                    }
                }
            },
            confirmButton = { BigButton(tr(T.save), { vm.save(v, head, amount, mode, paidTo, note) { close() } }, height = 52.dp) },
            dismissButton = { BigButton(tr(T.close), close, kind = BtnKind.NEUTRAL, height = 52.dp) },
        )
    }
    if (headDlg) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { headDlg = false },
            title = { Text(tr(L("Expense heads", "खर्च के प्रकार"))) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    heads.forEach { h -> Row(verticalAlignment = Alignment.CenterVertically) { Text(h.name, Modifier.weight(1f)); Text(if (h.active) "" else tr(T.inactive), color = TxColors.Danger) } }
                    ChoiceRow(listOf("Vegetables", "Gas", "Salary", "Rent", "Electricity", "Milk", "Grocery").filter { s -> heads.none { it.name.equals(s, true) } }.map { it to it }, name, { name = it })
                    TxField(name, { name = it }, tr(L("New head name", "नए प्रकार का नाम")), maxLen = 40)
                }
            },
            confirmButton = { BigButton(tr(T.add), { vm.saveHead(ExpenseHead(name = name)) { name = "" } }, enabled = name.isNotBlank(), height = 52.dp) },
            dismissButton = { BigButton(tr(T.close), { headDlg = false }, kind = BtnKind.NEUTRAL, height = 52.dp) },
        )
    }
}

@Suppress("unused") private val e = PosError::class
