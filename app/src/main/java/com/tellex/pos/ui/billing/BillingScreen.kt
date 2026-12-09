package com.tellex.pos.ui.billing

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Discount
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavHostController
import com.tellex.pos.core.Bps
import com.tellex.pos.core.Discount
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.TaxMode
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.db.BillStatus
import com.tellex.pos.data.db.OrderType
import com.tellex.pos.data.db.PayMode
import com.tellex.pos.core.Perm
import com.tellex.pos.print.printLabel
import com.tellex.pos.ui.Routes
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BarAction
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ChoiceRow
import com.tellex.pos.ui.components.Divider
import com.tellex.pos.ui.components.InfoRow
import com.tellex.pos.ui.components.MoneyField
import com.tellex.pos.ui.components.ReasonDialog
import com.tellex.pos.ui.components.SwitchRow
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.components.VegMark
import com.tellex.pos.ui.home.BillStatusPill
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr

@Composable
fun BillingScreen(nav: NavHostController, vm: BillingViewModel = hiltViewModel()) {
    val preview by vm.preview.collectAsState()
    val bill by vm.bill.collectAsState()
    val payments by vm.payments.collectAsState()
    val profile by vm.profile.collectAsState()
    val busy by vm.busy.collectAsState()
    val img by vm.previewImage.collectAsState()
    var discountDlg by remember { mutableStateOf(false) }
    var voidDlg by remember { mutableStateOf(false) }
    var doneChange by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(Unit) {
        vm.nav.collect {
            when (it) {
                is BillingNav.Done -> doneChange = it.change
                BillingNav.Back -> nav.popBackStack(Routes.HOME, false)
            }
        }
    }
    BackHandler { nav.popBackStack() }

    val view = vm.view(bill, preview)
    val b = bill
    val orderType = b?.orderType ?: preview?.orders?.firstOrNull()?.type
    val title = when {
        b != null -> "${tr(T.bill)} ${b.billLabel}"
        vm.orderIds.size > 1 -> tr(T.groupBill)
        else -> tr(T.bill)
    }

    Column(Modifier.fillMaxSize()) {
        TxTopBar(title, onBack = { nav.popBackStack() }, subtitle = b?.let { "${it.tableLabel} • ${TimeUtil.dateTime(it.createdAt)}" } ?: preview?.orders?.let { os -> os.joinToString { "#${it.orderNo}" } }) {
            if (b != null) {
                BarAction(tr(T.preview), Icons.Default.Visibility) { vm.showPreview() }
                BarAction(tr(T.share), Icons.Default.Share) { vm.share() }
            }
        }
        if (view == null) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("…") }; return@Column }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 840.dp
            val summary: @Composable (Modifier) -> Unit = { m -> BillSummary(view, profile?.taxMode ?: TaxMode.GST_REGULAR, profile?.priceInclusive == true, b, payments, m) }
            val actions: @Composable (Modifier) -> Unit = { m ->
                Column(m.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    when {
                        b == null -> {
                            if (preview?.unsentCount ?: 0 > 0) Text(tr(L("Some items are not sent to kitchen.", "कुछ आइटम किचन नहीं भेजे गए।")), color = TxColors.Danger)
                            BigButton(
                                if (view.discount > 0) "${tr(T.discount)}: ${Money.format(view.discount)}" else tr(T.discount),
                                { discountDlg = true }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, icon = Icons.Default.Discount,
                            )
                            if (!vm.quick || orderType == OrderType.DELIVERY) {
                                BigButton(tr(T.printBill), { vm.printBill() }, Modifier.fillMaxWidth(), kind = if (vm.quick) BtnKind.NEUTRAL else BtnKind.BRAND, icon = Icons.Default.Print, loading = busy, height = 64.dp)
                                if (orderType == OrderType.DELIVERY) Text(tr(L("Print bill now and take payment when the delivery person returns.", "अभी बिल प्रिंट करें, भुगतान डिलीवरी बॉय के लौटने पर लें।")), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                            }
                            if (vm.quick) PaymentPanel(vm, view.total, orderType, busy)
                        }
                        b.status == BillStatus.UNPAID -> {
                            PaymentPanel(vm, b.total, orderType, busy)
                            Divider()
                            BigButton(tr(T.reprint), { vm.reprint() }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, icon = Icons.Default.Print)
                            if (vm.session.can(Perm.VOID_BILL) || vm.session.can(Perm.BILL_AND_PAY)) BigButton(tr(T.voidBill), { voidDlg = true }, Modifier.fillMaxWidth(), kind = BtnKind.DANGER, icon = Icons.Default.Block)
                        }
                        b.status == BillStatus.PAID -> {
                            Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Default.CheckCircle, null, tint = TxColors.Pay, modifier = Modifier.size(32.dp)); Spacer(Modifier.width(8.dp)); Text(tr(T.paid), style = MaterialTheme.typography.headlineSmall, color = TxColors.Pay) }
                            BigButton(tr(T.reprint), { vm.reprint() }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, icon = Icons.Default.Print)
                            BigButton(tr(T.share), { vm.share() }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, icon = Icons.Default.Share)
                            BigButton(tr(T.voidBill), { voidDlg = true }, Modifier.fillMaxWidth(), kind = BtnKind.DANGER, icon = Icons.Default.Block)
                        }
                        else -> {
                            Text(tr(T.voided), style = MaterialTheme.typography.headlineSmall, color = TxColors.Danger)
                            Text("${tr(T.reason)}: ${b.voidReason}", style = MaterialTheme.typography.bodyLarge)
                            b.voidAt?.let { Text(TimeUtil.dateTime(it), color = TxColors.Muted) }
                            BigButton(tr(T.reprint), { vm.reprint() }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, icon = Icons.Default.Print)
                        }
                    }
                }
            }
            if (wide) Row(Modifier.fillMaxSize()) {
                summary(Modifier.weight(1f).fillMaxHeight())
                VerticalDivider(color = TxColors.Line)
                actions(Modifier.width(440.dp).fillMaxHeight())
            } else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                summary(Modifier.fillMaxWidth().heightIn(max = 2000.dp))
                actions(Modifier.fillMaxWidth().heightIn(max = 3000.dp))
            }
        }
    }

    if (discountDlg) DiscountDialog(vm.discount.value, vm.discountReason.value, onDismiss = { discountDlg = false }) { d, r -> vm.setDiscount(d, r); discountDlg = false }
    if (voidDlg) {
        var reopen by remember { mutableStateOf(true) }
        ReasonDialog(
            tr(T.voidBill), listOf("Wrong items", "Customer left", "Duplicate bill", "Price mistake", "Customer complaint"), tr(T.voidBill),
            onConfirm = { vm.voidBill(it, reopen && b?.status == BillStatus.UNPAID); voidDlg = false }, onDismiss = { voidDlg = false },
            extra = if (b?.status == BillStatus.UNPAID) { { SwitchRow(tr(T.reopenOrder), reopen, { reopen = it }) } } else null,
        )
    }
    doneChange?.let { change ->
        AlertDialog(
            onDismissRequest = {},
            icon = { Icon(Icons.Default.CheckCircle, null, tint = TxColors.Pay, modifier = Modifier.size(64.dp)) },
            title = { Text(tr(T.paymentDone), style = MaterialTheme.typography.headlineSmall) },
            text = {
                if (change > 0) Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                    Text(tr(T.returnChange), style = MaterialTheme.typography.titleMedium)
                    Text(Money.format(change), style = MaterialTheme.typography.displaySmall, color = TxColors.Pay)
                }
            },
            confirmButton = { BigButton(tr(T.done), { doneChange = null; nav.popBackStack(Routes.HOME, false) }, Modifier.fillMaxWidth(), height = 64.dp) },
        )
    }
    img?.let { bmp ->
        AlertDialog(
            onDismissRequest = { vm.previewImage.value = null },
            text = { Box(Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState())) { Image(bmp.asImageBitmap(), "bill", Modifier.fillMaxWidth()) } },
            confirmButton = { BigButton(tr(T.close), { vm.previewImage.value = null }, kind = BtnKind.NEUTRAL, height = 52.dp) },
        )
    }
}

@Composable
private fun BillSummary(v: BillView, mode: TaxMode, inclusive: Boolean, b: com.tellex.pos.data.db.Bill?, payments: List<com.tellex.pos.data.db.Payment>, modifier: Modifier) {
    LazyColumn(modifier.padding(horizontal = 16.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 12.dp)) {
        if (b != null) item { Row(verticalAlignment = Alignment.CenterVertically) { BillStatusPill(b); Spacer(Modifier.width(8.dp)); Text(b.orderType.printLabel(), color = TxColors.Muted) } }
        items(v.lines) { l ->
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                VegMark(l.isVeg, 14.dp); Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(l.name + if (l.isNc) " (${tr(T.ncTag)})" else "", style = MaterialTheme.typography.bodyLarge)
                    Text("${l.qty} × ${Money.plain(l.rate)}", style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                }
                Text(Money.format(l.amount), style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"))
            }
        }
        item {
            Divider()
            Spacer(Modifier.height(6.dp))
            InfoRow(tr(T.subtotal), Money.format(v.itemsGross))
            if (v.discount > 0) InfoRow(tr(T.discount) + (b?.discountLabel?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""), "-" + Money.format(v.discount), color = TxColors.Pay)
            v.charges.forEach { InfoRow(it.label, Money.format(it.amount)) }
            if (mode == TaxMode.GST_REGULAR) {
                if (inclusive) Text(tr(L("Prices include GST", "कीमतों में GST शामिल है")), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                v.rows.filter { it.taxBps > 0 }.forEach { r ->
                    if (r.igst > 0) InfoRow("IGST ${Bps.format(r.taxBps)}", Money.format(r.igst))
                    else { InfoRow("CGST ${Bps.format(r.taxBps / 2)}", Money.format(r.cgst)); InfoRow("SGST ${Bps.format(r.taxBps / 2)}", Money.format(r.sgst)) }
                }
            }
            if (v.roundOff != 0L) InfoRow(tr(T.roundOff), Money.format(v.roundOff))
            if (v.ncValue > 0) InfoRow(tr(L("Free items value", "फ्री आइटम की कीमत")), Money.format(v.ncValue), color = TxColors.Muted)
            Spacer(Modifier.height(8.dp))
            Surface(color = TxColors.PaySoft, shape = MaterialTheme.shapes.large, border = BorderStroke(1.dp, TxColors.Pay)) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr(T.grandTotal), Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                    Text(Money.format(v.total), style = MaterialTheme.typography.displaySmall.copy(fontFeatureSettings = "tnum"), color = TxColors.Pay)
                }
            }
            if (payments.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                payments.forEach { p -> InfoRow("${p.mode.printLabel()} ${p.reference}".trim(), Money.format(p.amount)) }
            }
        }
    }
}

private data class PayLine(val mode: PayMode, val amount: Long, val ref: String = "", val customerId: Long? = null, val customerName: String = "")

@Composable
private fun PaymentPanel(vm: BillingViewModel, total: Long, orderType: OrderType?, busy: Boolean) {
    val isAggregator = orderType == OrderType.SWIGGY || orderType == OrderType.ZOMATO
    var mode by remember(total) { mutableStateOf(if (isAggregator) PayMode.ONLINE else PayMode.CASH) }
    var split by remember { mutableStateOf(false) }
    var lines by remember(total) { mutableStateOf(listOf<PayLine>()) }
    var cashGiven by remember(total) { mutableStateOf("") }
    var ref by remember { mutableStateOf("") }
    var cust by remember { mutableStateOf<com.tellex.pos.data.db.Customer?>(null) }
    var amountText by remember(total) { mutableStateOf("") }
    val profile by vm.profile.collectAsState()

    val paidSoFar = lines.sumOf { it.amount }
    val remaining = total - paidSoFar
    val thisAmount = if (split) Money.parse(amountText) ?: 0 else total

    if (total == 0L) {
        Text(tr(L("Nothing to pay (all items free / fully discounted).", "कुछ भुगतान नहीं (सभी आइटम फ्री / पूरी छूट)।")), style = MaterialTheme.typography.titleMedium)
        BigButton(tr(L("Close bill (₹0)", "बिल बंद करें (₹0)")), { vm.pay(emptyList(), 0) }, Modifier.fillMaxWidth(), loading = busy, height = 68.dp)
        return
    }
    Text(tr(L("Payment", "भुगतान")), style = MaterialTheme.typography.titleLarge)
    val modes = buildList {
        add(PayMode.CASH to tr(T.cash)); add(PayMode.UPI to tr(T.upi)); add(PayMode.CARD to tr(T.card))
        add(PayMode.CREDIT to tr(T.credit)); add(PayMode.WALLET to tr(T.wallet)); add(PayMode.ONLINE to tr(T.online))
    }
    ChoiceRow(modes, mode, { mode = it; cust = null })
    SwitchRow(tr(L("Split payment (pay by 2 or more ways)", "भुगतान बाँटें (2 या ज़्यादा तरीके)")), split, { split = it; lines = emptyList(); amountText = "" })

    if (split) {
        lines.forEachIndexed { i, l ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${l.mode.printLabel()} ${l.customerName}".trim(), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                Text(Money.format(l.amount), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.width(8.dp))
                BigButton(tr(T.delete), { lines = lines.filterIndexed { j, _ -> j != i } }, kind = BtnKind.DANGER, height = 44.dp)
            }
        }
        InfoRow(tr(T.remaining), Money.format(remaining), bold = true, color = if (remaining == 0L) TxColors.Pay else TxColors.Running)
        if (remaining > 0) MoneyField(amountText, { amountText = it }, tr(T.amount))
    }

    when (mode) {
        PayMode.CASH -> if (!split) {
            MoneyField(cashGiven, { cashGiven = it }, tr(T.received))
            val notes = listOf(total) + listOf(10000L, 20000L, 50000L, 200000L).filter { it > total }.take(3)
            ChoiceRow(notes.distinct().map { it to Money.short(it) }, Money.parse(cashGiven) ?: -1, { cashGiven = Money.toInput(it) })
            val given = Money.parse(cashGiven)
            if (given != null && given >= total) InfoRow(tr(T.returnChange), Money.format(given - total), bold = true, color = TxColors.Pay)
            else if (given != null) Text(tr(L("Received amount is less than the bill.", "मिली राशि बिल से कम है।")), color = TxColors.Danger)
        }
        PayMode.UPI -> {
            val p = profile
            val amt = if (split) thisAmount else total
            if (p != null && p.upiId.isNotBlank() && amt > 0) {
                val uri = com.tellex.pos.print.DocFactory.upiUri(p.upiId, p.upiName.ifBlank { p.name }, amt, vm.bill.value?.billLabel ?: "")
                val bmp = remember(uri) { com.tellex.pos.print.ReceiptRenderer.qr(uri, 480) }
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(tr(T.scanToPay), style = MaterialTheme.typography.titleSmall)
                    if (bmp != null) Image(bmp.asImageBitmap(), "UPI QR", Modifier.size(240.dp))
                    Text("${Money.format(amt)} → ${p.upiId}", style = MaterialTheme.typography.titleMedium)
                }
            } else Text(tr(T.upiNotSet), color = TxColors.Muted)
            TxField(ref, { ref = it }, tr(L("UPI ref / UTR (optional)", "UPI रेफ़ / UTR (वैकल्पिक)")), maxLen = 40)
        }
        PayMode.CARD -> TxField(ref, { ref = it }, tr(L("Card last 4 digits / approval code (optional)", "कार्ड के आखिरी 4 अंक / अप्रूवल कोड (वैकल्पिक)")), maxLen = 30)
        PayMode.CREDIT, PayMode.WALLET -> CustomerPicker(vm, creditOnly = mode == PayMode.CREDIT, selected = cust) { cust = it }
        PayMode.ONLINE -> TxField(ref, { ref = it }, tr(L("Reference (optional)", "रेफ़रेंस (वैकल्पिक)")), maxLen = 40)
    }

    fun currentLine(amount: Long) = PayLine(mode, amount, ref.trim(), cust?.id, cust?.name ?: "")
    val needsCustomer = mode == PayMode.CREDIT || mode == PayMode.WALLET
    val customerOk = !needsCustomer || (cust != null && (mode != PayMode.CREDIT || cust!!.isCredit) && (mode != PayMode.WALLET || cust!!.walletBalance >= thisAmount))

    if (split) {
        if (remaining > 0) BigButton(tr(L("Add this payment", "यह भुगतान जोड़ें")), {
            lines = lines + currentLine(thisAmount); amountText = ""; ref = ""
        }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, enabled = thisAmount in 1..remaining && customerOk)
        BigButton(tr(L("Complete payment", "भुगतान पूरा करें")), {
            vm.pay(lines.map { com.tellex.pos.domain.model.PayInput(it.mode, it.amount, it.ref, it.customerId) }, 0)
        }, Modifier.fillMaxWidth(), enabled = remaining == 0L && lines.isNotEmpty(), loading = busy, height = 68.dp)
    } else {
        val given = Money.parse(cashGiven)
        val cashOk = mode != PayMode.CASH || cashGiven.isBlank() || (given != null && given >= total)
        BigButton(
            "${tr(T.paymentDone)} ${Money.format(total)}", {
                val change = if (mode == PayMode.CASH && given != null) given - total else 0
                val r = if (mode == PayMode.CASH && given != null && given > total) "Tendered ${Money.plain(given)}" else ref.trim()
                vm.pay(listOf(com.tellex.pos.domain.model.PayInput(mode, total, r, cust?.id)), change)
            },
            Modifier.fillMaxWidth(), enabled = cashOk && customerOk && total > 0, loading = busy, height = 68.dp,
        )
    }
}

@Composable
private fun CustomerPicker(vm: BillingViewModel, creditOnly: Boolean, selected: com.tellex.pos.data.db.Customer?, onPick: (com.tellex.pos.data.db.Customer) -> Unit) {
    var q by remember { mutableStateOf("") }
    val results by remember(q) { vm.customerSearch(q, creditOnly) }.collectAsState(initial = emptyList())
    if (selected != null) {
        Surface(color = TxColors.PaySoft, shape = MaterialTheme.shapes.medium, border = BorderStroke(1.dp, TxColors.Pay)) {
            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                Text("${selected.name} • ${selected.phone}", style = MaterialTheme.typography.titleSmall)
                if (creditOnly) Text("${tr(L("Due", "बकाया"))}: ${Money.format(selected.outstanding)}" + if (selected.creditLimit > 0) " / ${tr(L("Limit", "सीमा"))} ${Money.format(selected.creditLimit)}" else "", style = MaterialTheme.typography.bodyMedium)
                else Text("${tr(T.wallet)}: ${Money.format(selected.walletBalance)}", style = MaterialTheme.typography.bodyMedium)
                if (creditOnly && !selected.isCredit) Text(tr(L("Not a credit customer. Enable credit in Customers.", "उधार ग्राहक नहीं है। ग्राहक में उधार चालू करें।")), color = TxColors.Danger)
            }
        }
    }
    TxField(q, { q = it }, tr(L("Search customer by name / mobile", "ग्राहक नाम / मोबाइल से खोजें")), maxLen = 30)
    results.filter { !creditOnly || it.isCredit }.take(5).forEach { c ->
        Surface(onClick = { onPick(c) }, shape = MaterialTheme.shapes.medium, border = BorderStroke(1.dp, TxColors.Line), modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
            Row(Modifier.padding(12.dp)) {
                Text("${c.name} • ${c.phone}", Modifier.weight(1f))
                Text(if (creditOnly) Money.format(c.outstanding) else Money.format(c.walletBalance), fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun DiscountDialog(current: Discount?, currentReason: String, onDismiss: () -> Unit, onApply: (Discount?, String) -> Unit) {
    var pct by remember { mutableStateOf(current !is Discount.Flat) }
    var value by remember { mutableStateOf(when (current) { is Discount.Percent -> Bps.format(current.bps).removeSuffix("%"); is Discount.Flat -> Money.toInput(current.paise); null -> "" }) }
    var reason by remember { mutableStateOf(currentReason) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(T.discount)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ChoiceRow(listOf(true to tr(T.discountPercent), false to tr(T.discountFlat)), pct, { pct = it; value = "" })
                if (pct) {
                    ChoiceRow(listOf("5", "10", "15", "20").map { it to "$it%" }, value, { value = it })
                    TxField(value, { value = it }, tr(T.discountPercent), keyboard = androidx.compose.ui.text.input.KeyboardType.Decimal, maxLen = 6)
                } else MoneyField(value, { value = it }, tr(T.amount))
                ChoiceRow(listOf("Regular customer", "Staff", "Festival offer", "Complaint", "Owner's guest").map { it to it }, reason, { reason = it })
                TxField(reason, { reason = it }, tr(T.reason), maxLen = 120)
            }
        },
        confirmButton = {
            val d: Discount? = if (value.isBlank()) null else if (pct) Bps.parse(value)?.let { Discount.Percent(it) } else Money.parse(value)?.let { Discount.Flat(it) }
            BigButton(tr(T.save), { onApply(d, reason.trim()) }, enabled = value.isBlank() || (d != null && reason.isNotBlank()), height = 52.dp)
        },
        dismissButton = {
            Row {
                if (current != null) BigButton(tr(L("Remove", "हटाएँ")), { onApply(null, "") }, kind = BtnKind.DANGER, height = 52.dp)
                Spacer(Modifier.width(8.dp))
                BigButton(tr(T.close), onDismiss, kind = BtnKind.NEUTRAL, height = 52.dp)
            }
        },
    )
}
