package com.tellex.pos.ui.customers

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavHostController
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.PosError
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.db.Customer
import com.tellex.pos.data.db.PayMode
import com.tellex.pos.data.repo.CustomerRepository
import com.tellex.pos.data.repo.LedgerLine
import com.tellex.pos.data.repo.SettingsRepository
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BarAction
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ChoiceRow
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.FormColumn
import com.tellex.pos.ui.components.InfoRow
import com.tellex.pos.ui.components.ListRow
import com.tellex.pos.ui.components.MoneyField
import com.tellex.pos.ui.components.SectionCard
import com.tellex.pos.ui.components.StatusPill
import com.tellex.pos.ui.components.SwitchRow
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.reports.DateRange
import com.tellex.pos.ui.reports.DateRangePicker
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class CustomersViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val repo: CustomerRepository,
    private val settings: SettingsRepository,
    events: AppEvents,
) : BaseViewModel(events) {
    val query = MutableStateFlow("")
    val list = query.flatMapLatest { repo.search(it) }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val ledger = MutableStateFlow<Pair<Long, List<LedgerLine>>?>(null)

    fun customerFlow(id: Long) = repo.flow(id)
    fun save(c: Customer, done: (Long) -> Unit) = launchSafe { val id = repo.save(c); events.info(L("Saved", "सेव हो गया")); done(id) }
    fun receive(id: Long, amount: String, mode: PayMode, note: String, done: () -> Unit) = launchSafe {
        val a = Money.parse(amount) ?: throw PosError(L("Enter amount received.", "मिली हुई राशि लिखें।"))
        val no = repo.receivePayment(id, a, mode, note); events.info(L("Receipt #$no saved", "रसीद #$no सेव हुई")); done()
    }
    fun topUp(id: Long, amount: String, mode: PayMode, done: () -> Unit) = launchSafe {
        val a = Money.parse(amount) ?: throw PosError(L("Enter top-up amount.", "टॉप-अप राशि लिखें।"))
        val total = repo.topUpWallet(id, a, mode, settings.posNow().walletBonusBps); events.info(L("Wallet credited ${Money.format(total)}", "वॉलेट में ${Money.format(total)} जुड़े")); done()
    }
    fun loadLedger(id: Long, r: DateRange) = launchSafe(single = false) { ledger.value = repo.ledger(id, r.from, r.to) }
    fun importCsv(uri: Uri) = launchSafe {
        val text = withContext(Dispatchers.IO) { ctx.contentResolver.openInputStream(uri)?.use { String(it.readBytes().take(2_000_000).toByteArray()) } } ?: throw PosError(L("Could not open file.", "फ़ाइल नहीं खुली।"))
        val (n, errors) = repo.importCsv(text)
        if (errors.isNotEmpty()) throw PosError(L("Import stopped. " + errors.take(5).joinToString("; "), "इम्पोर्ट रुका। " + errors.take(5).joinToString("; ")))
        events.info(L("$n customers imported", "$n ग्राहक जोड़े गए"))
    }
}

@Composable
fun CustomersScreen(nav: NavHostController, vm: CustomersViewModel = hiltViewModel()) {
    val list by vm.list.collectAsState()
    val q by vm.query.collectAsState()
    var edit by remember { mutableStateOf<Customer?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) vm.importCsv(uri) }
    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Customers & credit", "ग्राहक और उधार")), onBack = { nav.popBackStack() }) {
            BarAction(tr(L("Import", "इम्पोर्ट")), Icons.Default.UploadFile) { pick.launch(arrayOf("text/*", "*/*")) }
            BarAction(tr(T.add), Icons.Default.Add) { edit = Customer(name = "", phone = "", createdAt = 0) }
        }
        Column(Modifier.padding(12.dp)) {
            TxField(q, { vm.query.value = it }, tr(L("Search name / mobile", "नाम / मोबाइल खोजें")), maxLen = 30)
            Text("CSV: name,mobile,address,gstin,credit(Y/N),credit_limit", style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
        }
        val l = list
        if (l != null && l.isEmpty()) EmptyState(tr(L("No customers yet", "अभी कोई ग्राहक नहीं")), icon = Icons.Default.People)
        else LazyColumn(contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(l.orEmpty(), key = { it.id }) { c ->
                ListRow(c.name, c.phone, trailing = {
                    Column(horizontalAlignment = Alignment.End) {
                        if (c.outstanding != 0L) Text("${tr(L("Due", "बकाया"))} ${Money.format(c.outstanding)}", color = TxColors.Danger, style = MaterialTheme.typography.titleSmall)
                        if (c.walletBalance > 0) Text("${tr(T.wallet)} ${Money.format(c.walletBalance)}", color = TxColors.Pay, style = MaterialTheme.typography.bodyMedium)
                        if (c.isCredit) StatusPill(tr(T.credit), TxColors.Info, TxColors.InfoSoft)
                    }
                }, onClick = { nav.navigate("customer/${c.id}") })
            }
        }
    }
    edit?.let { c -> CustomerEditDialog(vm, c) { edit = null } }
}

@Composable
private fun CustomerEditDialog(vm: CustomersViewModel, c: Customer, onDismiss: () -> Unit) {
    val busy by vm.busy.collectAsState()
    var name by remember { mutableStateOf(c.name) }; var phone by remember { mutableStateOf(c.phone) }
    var address by remember { mutableStateOf(c.address) }; var gstin by remember { mutableStateOf(c.gstin) }
    var credit by remember { mutableStateOf(c.isCredit) }; var limit by remember { mutableStateOf(Money.toInput(c.creditLimit.takeIf { it > 0 })) }
    var consent by remember { mutableStateOf(c.msgConsentAt != null) }; var optOut by remember { mutableStateOf(c.msgOptOut) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(L("Customer", "ग्राहक"))) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TxField(name, { name = it }, tr(T.name), maxLen = 60)
                TxField(phone, { phone = it.filter(Char::isDigit).take(10) }, tr(T.mobile), keyboard = KeyboardType.Phone)
                TxField(address, { address = it }, tr(T.address), singleLine = false, maxLen = 200)
                TxField(gstin, { gstin = it.uppercase().take(15) }, tr(L("GSTIN (for business bills)", "GSTIN (बिज़नेस बिल के लिए)")))
                SwitchRow(tr(L("Allow credit (udhaar)", "उधार की अनुमति")), credit, { credit = it })
                if (credit) MoneyField(limit, { limit = it }, tr(L("Credit limit (blank = no limit)", "उधार सीमा (खाली = कोई सीमा नहीं)")))
                SwitchRow(tr(L("Agreed to get messages (WhatsApp / SMS)", "मैसेज पाने के लिए सहमति (WhatsApp / SMS)")), consent && !optOut, { consent = it; if (it) optOut = false }, enabled = !optOut)
                SwitchRow(tr(L("Never send messages (customer asked to stop)", "कभी मैसेज न भेजें (ग्राहक ने मना किया)")), optOut, { optOut = it; if (it) consent = false })
            }
        },
        confirmButton = { BigButton(tr(T.save), { vm.save(c.copy(name = name, phone = phone, address = address, gstin = gstin, isCredit = credit, creditLimit = Money.parse(limit) ?: 0,
            msgConsentAt = if (consent && !optOut) (c.msgConsentAt ?: System.currentTimeMillis()) else null, msgOptOut = optOut)) { onDismiss() } }, enabled = name.isNotBlank() && phone.length == 10, loading = busy, height = 52.dp) },
        dismissButton = { BigButton(tr(T.close), onDismiss, kind = BtnKind.NEUTRAL, height = 52.dp) },
    )
}

@Composable
fun CustomerDetailScreen(nav: NavHostController, id: Long, vm: CustomersViewModel = hiltViewModel()) {
    val c by remember(id) { vm.customerFlow(id) }.collectAsState(initial = null)
    val ledger by vm.ledger.collectAsState()
    val busy by vm.busy.collectAsState()
    var range by remember { mutableStateOf(DateRange.thisMonth()) }
    var dlg by remember { mutableStateOf<String?>(null) }
    var edit by remember { mutableStateOf(false) }
    LaunchedEffect(range, c?.outstanding) { vm.loadLedger(id, range) }
    val cust = c ?: return
    Column(Modifier.fillMaxSize()) {
        TxTopBar(cust.name, onBack = { nav.popBackStack() }, subtitle = cust.phone) { BarAction(tr(T.edit), Icons.Default.Add) { edit = true } }
        FormColumn {
            SectionCard {
                InfoRow(tr(L("Credit due", "उधार बकाया")), Money.format(cust.outstanding), bold = true, color = if (cust.outstanding > 0) TxColors.Danger else TxColors.Ink)
                if (cust.creditLimit > 0) InfoRow(tr(L("Credit limit", "उधार सीमा")), Money.format(cust.creditLimit))
                InfoRow(tr(L("Wallet balance", "वॉलेट बैलेंस")), Money.format(cust.walletBalance), bold = true, color = TxColors.Pay)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    BigButton(tr(L("Receive payment", "भुगतान लें")), { dlg = "receive" }, Modifier.weight(1f), enabled = cust.outstanding > 0)
                    BigButton(tr(L("Top-up wallet", "वॉलेट रिचार्ज")), { dlg = "topup" }, Modifier.weight(1f), kind = BtnKind.INFO)
                }
            }
            SectionCard(title = tr(L("Credit ledger", "उधार खाता"))) {
                DateRangePicker(range) { range = it }
                ledger?.let { (opening, lines) ->
                    InfoRow(tr(L("Opening balance", "शुरुआती बकाया")), Money.format(opening))
                    lines.forEach { l -> InfoRow("${TimeUtil.date(l.date)}  ${l.narration}", (if (l.debit > 0) "+" + Money.plain(l.debit) else "-" + Money.plain(l.credit)) + "  = " + Money.plain(l.balance)) }
                    if (lines.isEmpty()) Text(tr(L("No entries in this period", "इस अवधि में कोई एंट्री नहीं")), color = TxColors.Muted)
                }
            }
        }
    }
    if (edit) CustomerEditDialog(vm, cust) { edit = false }
    dlg?.let { kind ->
        var amount by remember { mutableStateOf(if (kind == "receive") Money.toInput(cust.outstanding) else "") }
        var mode by remember { mutableStateOf(PayMode.CASH) }
        var note by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { dlg = null },
            title = { Text(if (kind == "receive") tr(L("Receive payment", "भुगतान लें")) else tr(L("Top-up wallet", "वॉलेट रिचार्ज"))) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    MoneyField(amount, { amount = it }, tr(T.amount))
                    ChoiceRow(listOf(PayMode.CASH to tr(T.cash), PayMode.UPI to tr(T.upi), PayMode.CARD to tr(T.card)), mode, { mode = it })
                    if (kind == "receive") TxField(note, { note = it }, tr(T.note), maxLen = 100)
                }
            },
            confirmButton = { BigButton(tr(T.save), { if (kind == "receive") vm.receive(id, amount, mode, note) { dlg = null } else vm.topUp(id, amount, mode) { dlg = null } }, loading = busy, height = 52.dp) },
            dismissButton = { BigButton(tr(T.close), { dlg = null }, kind = BtnKind.NEUTRAL, height = 52.dp) },
        )
    }
}

@Suppress("unused") private val fw = Modifier.fillMaxWidth()
