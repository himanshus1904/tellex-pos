package com.tellex.pos.ui.counter

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Print
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.navigation.NavHostController
import com.tellex.pos.cloudproto.DiscountIn
import com.tellex.pos.core.Bps
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.ui.Routes
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ChoiceRow
import com.tellex.pos.ui.components.Divider
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.InfoRow
import com.tellex.pos.ui.components.MoneyField
import com.tellex.pos.ui.components.SectionCard
import com.tellex.pos.ui.components.StatusPill
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.theme.LocalBrand
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr


@Composable
fun BillScreen(nav: NavHostController, vm: BillViewModel = hiltViewModel()) {
    val mode by vm.mode.collectAsState()
    val totals by vm.totals.collectAsState()
    val busy by vm.busy.collectAsState()
    val title by vm.title.collectAsState()
    val problem by vm.problem.collectAsState()
    val finished by vm.finished.collectAsState()
    LaunchedEffect(finished) { if (finished) nav.popBackStack(Routes.HOME, inclusive = false) }

    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Bill", "बिल")) + if (title.isNotBlank()) " · $title" else "", onBack = { nav.popBackStack() }) {
            if (mode == BillMode.PRINTED) TextButton(vm::reprint) { Text(tr(L("Reprint", "फिर से प्रिंट")), color = LocalBrand.current.onPrimaryDark) }
        }
        if (mode == BillMode.OFFLINE) Text(
            tr(L("No internet: this bill is saved and printed on this counter, and sent later. Cash, card or UPI only.",
                "इंटरनेट नहीं: यह बिल इसी काउंटर पर सेव और प्रिंट होगा, बाद में भेजा जाएगा। सिर्फ़ कैश, कार्ड या UPI।")),
            color = TxColors.Danger, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        )
        problem?.let { Text(tr(it), color = TxColors.Danger, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
        val t = totals
        when {
            mode == BillMode.FAILED -> EmptyState(tr(problem ?: L("Could not open the bill.", "बिल नहीं खुला।")), action = { BigButton(tr(T.retry), { vm.load() }, kind = BtnKind.NEUTRAL) })
            t == null -> EmptyState("…")
            else -> BoxWithConstraints(Modifier.fillMaxSize()) {
                val wide = maxWidth > 760.dp
                val summary: @Composable (Modifier) -> Unit = { m -> Column(m.verticalScroll(rememberScrollState()).padding(12.dp)) { BillSummary(t, vm, mode) } }
                val pay: @Composable (Modifier) -> Unit = { m -> Column(m.verticalScroll(rememberScrollState()).padding(12.dp)) { PayPanel(t.total, mode, busy, vm) } }
                if (wide) Row(Modifier.fillMaxSize()) { summary(Modifier.weight(1f)); pay(Modifier.weight(1f)) }
                else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    Column(Modifier.padding(12.dp)) { BillSummary(t, vm, mode) }
                    Column(Modifier.padding(12.dp)) { PayPanel(t.total, mode, busy, vm) }
                }
            }
        }
    }
}

@Composable
private fun BillSummary(t: Totals, vm: BillViewModel, mode: BillMode) {
    var discountOpen by remember { mutableStateOf(false) }
    val name by vm.customerName.collectAsState()
    val phone by vm.customerPhone.collectAsState()
    SectionCard(title = tr(L("Items", "आइटम"))) {
        t.lines.forEach { l ->
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("${l.qty} × ${l.name}", style = MaterialTheme.typography.bodyLarge)
                    if (l.detail.isNotBlank()) Text(l.detail, style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                }
                Text(if (l.isNc) "NC" else Money.format(l.amount), style = MaterialTheme.typography.bodyLarge)
            }
        }
        Divider()
        InfoRow(tr(L("Items total", "आइटम कुल")), Money.format(t.itemsGross))
        if (t.discount > 0) InfoRow(tr(L("Discount", "छूट")), "-" + Money.format(t.discount), color = TxColors.Pay)
        t.charges.forEach { InfoRow(it.label, Money.format(it.amount)) }
        if (t.cgst + t.sgst > 0) { InfoRow("CGST", Money.format(t.cgst)); InfoRow("SGST", Money.format(t.sgst)) }
        if (t.igst > 0) InfoRow("IGST", Money.format(t.igst))
        if (t.roundOff != 0L) InfoRow(tr(L("Round off", "राउंड ऑफ़")), Money.format(t.roundOff))
        InfoRow(tr(L("To pay", "देय राशि")), Money.format(t.total), bold = true)
        if (t.ncValue > 0) InfoRow(tr(L("Free (NC) items", "फ्री (NC) आइटम")), Money.format(t.ncValue), color = TxColors.Muted)
        if (mode != BillMode.PRINTED) TextButton({ discountOpen = true }) { Text(tr(if (t.discount > 0) L("Change discount", "छूट बदलें") else L("Add discount", "छूट जोड़ें"))) }
        else StatusPill(tr(L("Bill printed: waiting for payment", "बिल छपा: भुगतान बाकी")), TxColors.Info, TxColors.InfoSoft)
    }
    Spacer(Modifier.height(12.dp))
    if (mode != BillMode.PRINTED) SectionCard(title = tr(L("Customer (optional)", "ग्राहक (वैकल्पिक)"))) {
        TxField(name, { vm.customerName.value = it }, tr(T.name), maxLen = 60)
        TxField(phone, { vm.customerPhone.value = it.filter(Char::isDigit).take(10) }, tr(T.mobile), keyboard = KeyboardType.Phone, maxLen = 10)
    }
    if (mode == BillMode.PREVIEW || mode == BillMode.PRINTED) { Spacer(Modifier.height(12.dp)); AccountPicker(vm) }
    if (discountOpen) DiscountDialog(vm, onDismiss = { discountOpen = false })
}

/** A customer account to put the bill on credit or pay from the wallet (needs internet: balances live in the cloud). */
@Composable
private fun AccountPicker(vm: BillViewModel) {
    val account by vm.account.collectAsState()
    val found by vm.found.collectAsState()
    var q by remember { mutableStateOf("") }
    SectionCard(title = tr(L("Credit / wallet account", "उधार / वॉलेट खाता"))) {
        val a = account
        if (a != null) {
            InfoRow(a.name, a.phone, bold = true)
            if (a.isCredit) InfoRow(tr(L("Due now", "अभी बकाया")), Money.format(a.outstanding) + if (a.creditLimit > 0) " / " + Money.format(a.creditLimit) else "")
            InfoRow(tr(L("Wallet", "वॉलेट")), Money.format(a.wallet))
            TextButton({ vm.pickAccount(null) }) { Text(tr(L("Remove", "हटाएँ"))) }
        } else {
            TxField(q, { q = it; vm.search(it) }, tr(L("Search name or phone", "नाम या फ़ोन खोजें")), maxLen = 30)
            found.forEach { c ->
                com.tellex.pos.ui.components.ListRow(c.name, listOf(c.phone, if (c.isCredit) tr(L("Credit", "उधार")) else "", if (c.wallet > 0) "Wallet " + Money.format(c.wallet) else "")
                    .filter { it.isNotBlank() }.joinToString(" · "), onClick = { vm.pickAccount(c); q = "" })
            }
        }
    }
}

@Composable
private fun DiscountDialog(vm: BillViewModel, onDismiss: () -> Unit) {
    val current by vm.discount.collectAsState()
    var kind by remember { mutableStateOf(current?.kind ?: "PERCENT") }
    var value by remember { mutableStateOf(current?.let { if (it.kind == "PERCENT") Bps.format(it.value.toInt()).removeSuffix("%") else Money.plain(it.value) }.orEmpty()) }
    var reason by remember { mutableStateOf(vm.discountReason.value) }
    val parsed: Long? = when (kind) { "PERCENT" -> Bps.parse(value)?.toLong(); else -> Money.parse(value) }
    val limit = vm.cashierLimitBps()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(L("Discount", "छूट"))) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ChoiceRow(listOf("PERCENT" to "%", "FLAT" to "₹"), kind, { kind = it; value = "" })
                if (kind == "PERCENT") TxField(value, { value = it }, tr(L("Percent", "प्रतिशत")), keyboard = KeyboardType.Decimal, maxLen = 6)
                else MoneyField(value, { value = it }, tr(L("Amount", "राशि")))
                TxField(reason, { reason = it }, tr(L("Reason", "कारण")), maxLen = 120)
                if (limit != null) Text(tr(L("Above ${Bps.format(limit)} needs a manager.", "${Bps.format(limit)} से ज़्यादा पर मैनेजर चाहिए।")), color = TxColors.Muted)
            }
        },
        confirmButton = {
            BigButton(tr(L("Apply", "लगाएँ")), {
                vm.applyDiscount(parsed?.takeIf { it > 0 }?.let { DiscountIn(kind, it) }, reason); onDismiss()
            }, enabled = value.isBlank() || (parsed != null && (parsed == 0L || reason.isNotBlank())), height = 48.dp)
        },
        dismissButton = {
            Row {
                if (current != null) BigButton(tr(L("Remove", "हटाएँ")), { vm.applyDiscount(null, ""); onDismiss() }, kind = BtnKind.DANGER, height = 48.dp)
                Spacer(Modifier.width(8.dp))
                BigButton(tr(T.close), onDismiss, kind = BtnKind.NEUTRAL, height = 48.dp)
            }
        },
    )
}

/** Payment: one tap for the whole amount by cash, UPI or card; or split across modes. Cash shows the change to return. */
@Composable
private fun PayPanel(total: Long, mode: BillMode, busy: Boolean, vm: BillViewModel) {
    val account by vm.account.collectAsState()
    val MODES = listOf("CASH", "UPI", "CARD") +
        listOfNotNull("CREDIT".takeIf { mode != BillMode.OFFLINE && account?.isCredit == true }, "WALLET".takeIf { mode != BillMode.OFFLINE && (account?.wallet ?: 0) > 0 })
    var split by remember(total) { mutableStateOf(listOf<PayLine>()) }
    var tendered by remember(total) { mutableStateOf("") }
    var reference by remember(total) { mutableStateOf("") }
    SectionCard(title = tr(L("Payment", "भुगतान"))) {
        Text(Money.format(total), style = MaterialTheme.typography.displaySmall, modifier = Modifier.align(Alignment.CenterHorizontally))
        Spacer(Modifier.height(8.dp))
        MoneyField(tendered, { tendered = it }, tr(L("Cash received (for change)", "मिला कैश (बाकी लौटाने के लिए)")))
        val got = Money.parse(tendered)
        if (got != null && got >= total) Text(tr(L("Return ${Money.format(got - total)}", "${Money.format(got - total)} लौटाएँ")), style = MaterialTheme.typography.titleLarge, color = TxColors.Pay)
        else if (got != null && got in 1 until total) Text(tr(L("Short by ${Money.format(total - got)}", "${Money.format(total - got)} कम")), color = TxColors.Danger)
        TxField(reference, { reference = it }, tr(L("UPI / card reference (optional)", "UPI / कार्ड रेफ़रेंस (वैकल्पिक)")), maxLen = 40)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MODES.forEach { m ->
                BigButton(tr(modeName(m)), { vm.pay(listOf(PayLine(m, total, if (m == "CASH") "" else reference.trim()))) }, Modifier.weight(1f),
                    kind = if (m == "CASH") BtnKind.PAY else BtnKind.BRAND, loading = busy, enabled = total > 0)
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(tr(L("Split payment", "भुगतान बाँटें")), style = MaterialTheme.typography.titleMedium)
        split.forEachIndexed { i, p ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr(modeName(p.mode)), Modifier.weight(1f))
                Text(Money.format(p.amount), style = MaterialTheme.typography.titleMedium)
                IconButton({ split = split.filterIndexed { j, _ -> j != i } }) { Icon(Icons.Filled.Delete, "remove") }
            }
        }
        val left = total - split.sumOf { it.amount }
        var part by remember(total, split.size) { mutableStateOf(if (left > 0) Money.plain(left) else "") }
        if (left > 0) {
            MoneyField(part, { part = it }, tr(L("Amount", "राशि")))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MODES.forEach { m ->
                    BigButton(tr(modeName(m)), {
                        val a = Money.parse(part)
                        if (a != null && a in 1..left) split = split + PayLine(m, a, if (m == "CASH") "" else reference.trim())
                    }, Modifier.weight(1f), kind = BtnKind.NEUTRAL, height = 48.dp)
                }
            }
        } else if (split.isNotEmpty()) BigButton(tr(L("Take ${split.size} payments", "${split.size} भुगतान लें")), { vm.pay(split) }, Modifier.fillMaxWidth(), loading = busy)
        if (mode == BillMode.PREVIEW) {
            Spacer(Modifier.height(12.dp))
            BigButton(tr(L("Print bill, pay later", "बिल छापें, भुगतान बाद में")), vm::printBill, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, icon = Icons.Filled.Print, enabled = !busy)
        }
    }
}

private fun modeName(m: String) = when (m) {
    "CASH" -> L("Cash", "कैश"); "UPI" -> L("UPI", "UPI"); "CARD" -> L("Card", "कार्ड"); "CREDIT" -> L("Credit", "उधार"); "WALLET" -> L("Wallet", "वॉलेट"); else -> L(m, m)
}
