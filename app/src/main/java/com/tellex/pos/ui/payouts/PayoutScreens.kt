package com.tellex.pos.ui.payouts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavHostController
import com.tellex.pos.core.Bps
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.db.BillStatus
import com.tellex.pos.data.db.CommissionBase
import com.tellex.pos.data.db.CycleType
import com.tellex.pos.data.db.RateCard
import com.tellex.pos.data.db.SettlementCycle
import com.tellex.pos.data.repo.PayoutRepository
import com.tellex.pos.data.repo.PayoutRepository.CycleSummary
import com.tellex.pos.core.Perm
import com.tellex.pos.domain.Session
import com.tellex.pos.recon.CycleStatus
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ChoiceRow
import com.tellex.pos.ui.components.Dropdown
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.FormColumn
import com.tellex.pos.ui.components.InfoRow
import com.tellex.pos.ui.components.ListRow
import com.tellex.pos.ui.components.MoneyField
import com.tellex.pos.ui.components.ReasonDialog
import com.tellex.pos.ui.components.SectionCard
import com.tellex.pos.ui.components.StatusPill
import com.tellex.pos.ui.components.SwitchRow
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import javax.inject.Inject

private val dayFmt = DateTimeFormatter.ofPattern("dd MMM")
private val fullFmt = DateTimeFormatter.ofPattern("dd MMM yyyy")
private val weekdays = listOf(1 to "Monday", 2 to "Tuesday", 3 to "Wednesday", 4 to "Thursday", 5 to "Friday", 6 to "Saturday", 7 to "Sunday")

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class PayoutViewModel @Inject constructor(
    private val repo: PayoutRepository,
    val session: Session,
    events: AppEvents,
) : BaseViewModel(events) {
    val platform = MutableStateFlow(PayoutRepository.PLATFORMS.first())
    val cycles: StateFlow<List<SettlementCycle>> = repo.cycles.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val cards: StateFlow<List<RateCard>> = platform.flatMapLatest { repo.rateCards(it) }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val summaries = MutableStateFlow<List<CycleSummary>>(emptyList())
    val open = MutableStateFlow<CycleSummary?>(null)
    val lines = MutableStateFlow<List<PayoutRepository.OrderLine>>(emptyList())

    fun refresh() = launchSafe(single = false) {
        summaries.value = repo.recent(platform.value)
        open.value?.let { o -> summaries.value.firstOrNull { it.window.start == o.window.start }?.let { openCycle(it) } }
    }
    fun select(p: String) { platform.value = p; open.value = null; refresh() }
    fun openCycle(s: CycleSummary?) {
        open.value = s
        if (s != null) launchSafe(single = false) { lines.value = repo.lines(s.platform, s.window) }
    }
    fun saveCycle(c: SettlementCycle, done: () -> Unit) = launchSafe { repo.saveCycle(c); events.info(L("Saved", "सेव हो गया")); done(); refresh() }
    fun saveCard(r: RateCard, done: () -> Unit) = launchSafe { repo.saveRateCard(r); events.info(L("Saved", "सेव हो गया")); done(); refresh() }
    fun record(i: PayoutRepository.PayoutInput, done: () -> Unit) = launchSafe { repo.recordPayout(i); events.info(L("Payout recorded", "भुगतान दर्ज हुआ")); done(); refresh() }
    fun void(id: Long, reason: String) = launchSafe { repo.voidPayout(id, reason); events.info(L("Payout cancelled", "भुगतान रद्द")); refresh() }
}

@Composable
private fun statusPill(s: CycleStatus) = when (s) {
    CycleStatus.COLLECTING -> StatusPill(tr(L("Orders coming", "ऑर्डर आ रहे")), TxColors.Info, TxColors.InfoSoft)
    CycleStatus.DUE -> StatusPill(tr(L("Due", "बाकी")), TxColors.Running, TxColors.RunningSoft)
    CycleStatus.OVERDUE -> StatusPill(tr(L("Overdue", "देर हुई")), TxColors.Danger, TxColors.BrandSoft)
    CycleStatus.RECEIVED -> StatusPill(tr(L("Received", "मिल गया")), TxColors.Pay, TxColors.PaySoft)
    CycleStatus.SHORT -> StatusPill(tr(L("Paid less", "कम मिला")), TxColors.Danger, TxColors.BrandSoft)
    CycleStatus.EXCESS -> StatusPill(tr(L("Paid more", "ज़्यादा मिला")), TxColors.Running, TxColors.RunningSoft)
}

private fun cycleText(c: SettlementCycle?): String = when {
    c == null -> "Weekly, Monday–Sunday, paid Thursday (default — please confirm)"
    c.type == CycleType.WEEKLY -> "Weekly from ${weekdays[c.windowStartDay - 1].second}, paid ${weekdays[c.payoutDay - 1].second}"
    c.type == CycleType.DAILY -> "Daily, paid ${c.payoutDay} day(s) later"
    else -> "Every ${c.everyNDays} days, paid ${c.payoutDay} day(s) after"
}

private fun cardText(r: RateCard?): String = r?.let {
    "Commission ${Bps.format(it.commissionBps)} • payment fee ${Bps.format(it.paymentFeeBps)}" +
        (if (it.fixedFeePerOrder > 0) " • ${Money.format(it.fixedFeePerOrder)}/order" else "") +
        " • GST on fees ${Bps.format(it.gstOnFeesBps)} • TDS ${Bps.format(it.tdsBps)} • TCS ${Bps.format(it.tcsBps)}" +
        (if (it.platformPaysGst) " • platform pays food GST" else "") + " • from ${LocalDate.ofEpochDay(it.effectiveFrom).format(fullFmt)}"
} ?: "Not set. Enter the rates from your agreement to see the expected payout."

@Composable
fun PayoutsScreen(nav: NavHostController, vm: PayoutViewModel = hiltViewModel()) {
    val platform by vm.platform.collectAsState()
    val cycles by vm.cycles.collectAsState()
    val cards by vm.cards.collectAsState()
    val summaries by vm.summaries.collectAsState()
    val open by vm.open.collectAsState()
    var editCycle by remember { mutableStateOf(false) }
    var editCard by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { vm.refresh() }
    val cycle = cycles.firstOrNull { it.platform == platform }
    val canSetUp = vm.session.can(Perm.MANAGE_MASTERS)

    open?.let { CycleDetail(vm, it) { vm.openCycle(null) }; return }

    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Swiggy / Zomato payouts", "Swiggy / Zomato भुगतान")), onBack = { nav.popBackStack() })
        FormColumn {
            ChoiceRow(PayoutRepository.PLATFORMS.map { it to PayoutRepository.label(it) }, platform, { vm.select(it) })
            SectionCard(title = tr(L("Settlement cycle", "भुगतान साइकिल"))) {
                Text(cycleText(cycle))
                if (canSetUp) BigButton(tr(L("Set payout cycle", "भुगतान साइकिल सेट करें")), { editCycle = true }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, height = 52.dp)
            }
            SectionCard(title = tr(L("Your rates", "आपकी दरें"))) {
                Text(cardText(cards.firstOrNull()), color = if (cards.isEmpty()) TxColors.Danger else TxColors.Ink)
                if (canSetUp) BigButton(tr(L("Set rates", "दरें सेट करें")), { editCard = true }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, height = 52.dp)
            }
            SectionCard(title = tr(L("Cycles", "साइकिल"))) {
                if (summaries.isEmpty()) EmptyState(tr(L("No orders yet", "अभी कोई ऑर्डर नहीं")))
                summaries.filter { it.delivered + it.cancelled > 0 || it.receipts.isNotEmpty() || it.status == CycleStatus.COLLECTING }.forEach { s ->
                    ListRow(
                        "${s.window.start.format(dayFmt)} – ${s.window.end.format(dayFmt)}  •  ${tr(L("payout", "भुगतान"))} ${s.window.due.format(dayFmt)}",
                        sub = tr(L("%d orders, %d cancelled • sales %s • expected %s%s", "%d ऑर्डर, %d रद्द • बिक्री %s • अपेक्षित %s%s"),
                            s.delivered, s.cancelled, Money.format(s.gross), Money.format(s.expected.net),
                            if (s.receipts.isNotEmpty()) " • " + tr(L("received %s", "मिला %s"), Money.format(s.received)) else ""),
                        trailing = { statusPill(s.status) }, onClick = { vm.openCycle(s) },
                    )
                }
            }
            Text(tr(L("Expected amounts use your rates and are an estimate. Check them against the platform's payout statement.",
                "अपेक्षित राशि आपकी दरों से अनुमान है। प्लेटफ़ॉर्म के भुगतान स्टेटमेंट से मिलाएँ।")), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
        }
    }
    if (editCycle) CycleDialog(platform, cycle, { vm.saveCycle(it) { editCycle = false } }) { editCycle = false }
    if (editCard) RateCardDialog(platform, cards.firstOrNull(), { vm.saveCard(it) { editCard = false } }) { editCard = false }
}

@Composable
private fun CycleDialog(platform: String, c: SettlementCycle?, onSave: (SettlementCycle) -> Unit, onDismiss: () -> Unit) {
    var type by remember { mutableStateOf(c?.type ?: CycleType.WEEKLY) }
    var start by remember { mutableStateOf(c?.windowStartDay ?: 1) }
    var payout by remember { mutableStateOf(c?.payoutDay ?: 4) }
    var lag by remember { mutableStateOf((if (c?.type != CycleType.WEEKLY) c?.payoutDay else null)?.toString() ?: "1") }
    var n by remember { mutableStateOf((c?.everyNDays ?: 7).toString()) }
    var skipSunday by remember { mutableStateOf(c?.skipSunday ?: true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(L("%s payout cycle", "%s भुगतान साइकिल"), PayoutRepository.label(platform))) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(tr(L("Quick choices (check your agreement):", "जल्दी चुनें (अपना एग्रीमेंट देखें):")), style = MaterialTheme.typography.bodySmall)
                ChoiceRow<Int?>(listOf(1 to "Mon–Sun, paid Thu", 2 to "Mon–Sun, paid Wed", 3 to "Daily, next day"), null, { p ->
                    when (p) { 1 -> { type = CycleType.WEEKLY; start = 1; payout = 4 }; 2 -> { type = CycleType.WEEKLY; start = 1; payout = 3 }; 3 -> { type = CycleType.DAILY; lag = "1" } }
                })
                ChoiceRow(listOf(CycleType.WEEKLY to tr(L("Weekly", "साप्ताहिक")), CycleType.DAILY to tr(L("Daily", "रोज़")), CycleType.EVERY_N_DAYS to tr(L("Every N days", "हर N दिन"))), type, { type = it })
                when (type) {
                    CycleType.WEEKLY -> {
                        Dropdown(tr(L("Order week starts on", "ऑर्डर-हफ़्ता शुरू")), weekdays, start, { start = it })
                        Dropdown(tr(L("Paid on", "भुगतान का दिन")), weekdays, payout, { payout = it })
                    }
                    CycleType.DAILY -> TxField(lag, { lag = it.filter(Char::isDigit).take(2) }, tr(L("Paid how many days later", "कितने दिन बाद भुगतान")), keyboard = KeyboardType.Number)
                    CycleType.EVERY_N_DAYS -> {
                        TxField(n, { n = it.filter(Char::isDigit).take(2) }, tr(L("Cycle length (days)", "साइकिल (दिन)")), keyboard = KeyboardType.Number)
                        TxField(lag, { lag = it.filter(Char::isDigit).take(2) }, tr(L("Paid how many days after the cycle", "साइकिल के कितने दिन बाद भुगतान")), keyboard = KeyboardType.Number)
                    }
                }
                SwitchRow(tr(L("Sunday payout moves to Monday", "रविवार का भुगतान सोमवार को")), skipSunday, { skipSunday = it })
            }
        },
        confirmButton = { BigButton(tr(L("Save", "सेव करें")), {
            onSave(SettlementCycle(platform, type, start, if (type == CycleType.WEEKLY) payout else lag.toIntOrNull() ?: 1, n.toIntOrNull() ?: 7, c?.anchorEpochDay ?: 0, skipSunday))
        }, height = 52.dp) },
        dismissButton = { BigButton(tr(L("Close", "बंद करें")), onDismiss, kind = BtnKind.NEUTRAL, height = 52.dp) },
    )
}

@Composable
private fun RateCardDialog(platform: String, r: RateCard?, onSave: (RateCard) -> Unit, onDismiss: () -> Unit) {
    fun pct(v: Int?) = v?.let { Bps.format(it).removeSuffix("%") } ?: ""
    var commission by remember { mutableStateOf(pct(r?.commissionBps)) }
    var base by remember { mutableStateOf(r?.commissionBase ?: CommissionBase.AFTER_DISCOUNT_BEFORE_TAX) }
    var onPack by remember { mutableStateOf(r?.commissionOnPackaging ?: true) }
    var pg by remember { mutableStateOf(pct(r?.paymentFeeBps)) }
    var fixed by remember { mutableStateOf(Money.toInput(r?.fixedFeePerOrder?.takeIf { it > 0 })) }
    var gstFees by remember { mutableStateOf(pct(r?.gstOnFeesBps ?: 1800)) }
    var tds by remember { mutableStateOf(pct(r?.tdsBps ?: 10)) }
    var tcs by remember { mutableStateOf(pct(r?.tcsBps ?: 0)) }
    var gst95 by remember { mutableStateOf(r?.platformPaysGst ?: true) }
    var tolOrder by remember { mutableStateOf(Money.toInput(r?.tolerancePerOrder ?: 100)) }
    var tolPayout by remember { mutableStateOf(Money.toInput(r?.tolerancePerPayout ?: 1000)) }
    var from by remember { mutableStateOf(if (r == null) "" else LocalDate.ofEpochDay(r.effectiveFrom).toString()) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(L("%s rates", "%s दरें"), PayoutRepository.label(platform))) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr(L("Take these from your signed agreement with the platform. New rates from a date keep old cycles correct.",
                    "ये दरें प्लेटफ़ॉर्म के साथ आपके एग्रीमेंट से लें। नई तारीख़ से दरें डालने पर पुराने साइकिल सही रहते हैं।")), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                TxField(commission, { commission = it }, tr(L("Commission / service fee %", "कमीशन / सर्विस फ़ीस %")), keyboard = KeyboardType.Decimal, maxLen = 6)
                ChoiceRow(listOf(CommissionBase.AFTER_DISCOUNT_BEFORE_TAX to tr(L("On food after discount, before tax", "छूट के बाद, टैक्स से पहले")),
                    CommissionBase.GROSS_WITH_TAX to tr(L("On full order value with tax", "टैक्स सहित पूरे ऑर्डर पर"))), base, { base = it })
                if (base == CommissionBase.AFTER_DISCOUNT_BEFORE_TAX) SwitchRow(tr(L("Commission also on packaging charge", "पैकिंग चार्ज पर भी कमीशन")), onPack, { onPack = it })
                TxField(pg, { pg = it }, tr(L("Payment / collection fee %", "पेमेंट / कलेक्शन फ़ीस %")), keyboard = KeyboardType.Decimal, maxLen = 6)
                MoneyField(fixed, { fixed = it }, tr(L("Fixed fee per order", "हर ऑर्डर की फ़िक्स्ड फ़ीस")))
                TxField(gstFees, { gstFees = it }, tr(L("GST on fees %", "फ़ीस पर GST %")), keyboard = KeyboardType.Decimal, maxLen = 6)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TxField(tds, { tds = it }, "TDS %", Modifier.weight(1f), keyboard = KeyboardType.Decimal, maxLen = 6)
                    TxField(tcs, { tcs = it }, "TCS %", Modifier.weight(1f), keyboard = KeyboardType.Decimal, maxLen = 6)
                }
                SwitchRow(tr(L("Platform pays the 5% food GST (s.9(5))", "5% खाने का GST प्लेटफ़ॉर्म भरता है (9(5))")), gst95, { gst95 = it },
                    sub = tr(L("Usual for restaurant food. Confirm with your accountant.", "रेस्टोरेंट खाने पर आम है। अपने CA से पुष्टि करें।")))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MoneyField(tolOrder, { tolOrder = it }, tr(L("Allowed gap / order", "हर ऑर्डर पर अंतर")), Modifier.weight(1f))
                    MoneyField(tolPayout, { tolPayout = it }, tr(L("Allowed gap / payout", "हर भुगतान पर अंतर")), Modifier.weight(1f))
                }
                TxField(from, { from = it.take(10) }, tr(L("Rates valid from (YYYY-MM-DD, blank = all orders)", "दरें कब से (YYYY-MM-DD, खाली = सभी ऑर्डर)")), maxLen = 10)
                error?.let { Text(it, color = TxColors.Danger) }
            }
        },
        confirmButton = { BigButton(tr(L("Save", "सेव करें")), {
            val fromDay = if (from.isBlank()) 0L else runCatching { LocalDate.parse(from.trim()).toEpochDay() }.getOrNull()
            val v = listOf(commission, pg, gstFees, tds, tcs).map { if (it.isBlank()) 0 else Bps.parse(it) }
            if (fromDay == null || v.any { it == null }) { error = "Check the numbers and the date (YYYY-MM-DD)."; return@BigButton }
            onSave(RateCard(r?.takeIf { it.effectiveFrom == fromDay }?.id ?: 0, platform, fromDay, v[0]!!, base, onPack, v[1]!!, Money.parse(fixed) ?: 0,
                v[2]!!, v[3]!!, v[4]!!, gst95, Money.parse(tolOrder) ?: 0, Money.parse(tolPayout) ?: 0))
        }, height = 52.dp) },
        dismissButton = { BigButton(tr(L("Close", "बंद करें")), onDismiss, kind = BtnKind.NEUTRAL, height = 52.dp) },
    )
}

@Composable
private fun CycleDetail(vm: PayoutViewModel, s: CycleSummary, onBack: () -> Unit) {
    val lines by vm.lines.collectAsState()
    var record by remember { mutableStateOf(false) }
    var voidId by remember { mutableStateOf<Long?>(null) }
    val e = s.expected
    Column(Modifier.fillMaxSize()) {
        TxTopBar("${PayoutRepository.label(s.platform)} ${s.window.start.format(dayFmt)} – ${s.window.end.format(fullFmt)}", onBack = onBack,
            subtitle = tr(L("Payout due %s", "भुगतान %s तक"), s.window.due.format(fullFmt)))
        FormColumn {
            SectionCard {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) { statusPill(s.status) }
                InfoRow(tr(L("Orders delivered", "डिलीवर ऑर्डर")), s.delivered.toString())
                InfoRow(tr(L("Orders cancelled", "रद्द ऑर्डर")), s.cancelled.toString())
                InfoRow(tr(L("Sales (bill totals)", "बिक्री (बिल कुल)")), Money.format(s.gross), bold = true)
                InfoRow(tr(L("Commission", "कमीशन")), "− " + Money.format(e.commission))
                InfoRow(tr(L("Payment fee + fixed fee", "पेमेंट फ़ीस + फ़िक्स्ड फ़ीस")), "− " + Money.format(e.paymentFee + e.fixedFee))
                InfoRow(tr(L("GST on fees", "फ़ीस पर GST")), "− " + Money.format(e.gstOnFees))
                InfoRow("TDS / TCS", "− " + Money.format(e.tds + e.tcs))
                InfoRow(tr(L("Food GST paid by platform", "प्लेटफ़ॉर्म ने भरा खाने का GST")), "− " + Money.format(e.gstByPlatform))
                InfoRow(tr(L("Expected payout", "अपेक्षित भुगतान")), Money.format(e.net), bold = true)
                if (s.ratesMissing) Text(tr(L("Some orders have no rates for their date; their deductions are not counted.", "कुछ ऑर्डर की तारीख़ की दरें नहीं हैं; उनकी कटौती नहीं गिनी गई।")), color = TxColors.Danger)
                if (s.receipts.isNotEmpty()) {
                    InfoRow(tr(L("Received", "मिला")), Money.format(s.received), bold = true)
                    InfoRow(tr(L("Difference (received − expected)", "अंतर (मिला − अपेक्षित)")), Money.format(s.difference),
                        color = if (kotlin.math.abs(s.difference) > s.tolerance) TxColors.Danger else TxColors.Pay)
                }
                if (vm.session.can(Perm.RECORD_PAYOUT)) BigButton(tr(L("Record payout received", "मिला भुगतान दर्ज करें")), { record = true }, Modifier.fillMaxWidth(), height = 56.dp)
            }
            if (s.receipts.isNotEmpty()) SectionCard(title = tr(L("Recorded payouts", "दर्ज भुगतान"))) {
                s.receipts.forEach { r ->
                    ListRow(Money.format(r.received) + " • " + LocalDate.ofEpochDay(r.receivedOn).format(fullFmt), sub = listOfNotNull(r.utr.takeIf { it.isNotEmpty() }?.let { "UTR $it" }, r.note.takeIf { it.isNotEmpty() }).joinToString(" • "),
                        trailing = { if (vm.session.can(Perm.RECORD_PAYOUT)) TextButton({ voidId = r.id }) { Text(tr(L("Cancel", "रद्द"))) } })
                }
            }
            SectionCard(title = tr(L("Orders", "ऑर्डर"))) {
                if (lines.isEmpty()) Text(tr(L("No orders in this cycle.", "इस साइकिल में कोई ऑर्डर नहीं।")), color = TxColors.Muted)
                lines.forEach { l ->
                    val b = l.bill
                    ListRow("${b.billLabel} • ${b.platformRef.ifBlank { "—" }}", sub = TimeUtil.dateTime(b.createdAt) + (l.expected?.let { " • " + tr(L("expected %s", "अपेक्षित %s"), Money.format(it.net)) } ?: ""),
                        trailing = { if (b.status == BillStatus.VOID) StatusPill(tr(L("Cancelled", "रद्द")), TxColors.Danger, TxColors.BrandSoft) else Text(Money.format(b.total), fontWeight = FontWeight.Bold) })
                }
            }
        }
    }
    if (record) RecordDialog(s, { vm.record(it) { record = false } }) { record = false }
    voidId?.let { id -> ReasonDialog(tr(L("Cancel this payout?", "यह भुगतान रद्द करें?")), listOf("Entered twice", "Wrong amount", "Wrong cycle"), tr(L("Cancel payout", "भुगतान रद्द करें")),
        { vm.void(id, it); voidId = null }, { voidId = null }) }
}

@Composable
private fun RecordDialog(s: CycleSummary, onSave: (PayoutRepository.PayoutInput) -> Unit, onDismiss: () -> Unit) {
    val e = s.expected
    var received by remember { mutableStateOf(Money.toInput(e.net.coerceAtLeast(0))) }
    var commission by remember { mutableStateOf(Money.toInput(e.commission)) }
    var fees by remember { mutableStateOf(Money.toInput(e.paymentFee + e.fixedFee)) }
    var gstFees by remember { mutableStateOf(Money.toInput(e.gstOnFees)) }
    var tds by remember { mutableStateOf(Money.toInput(e.tds)) }
    var tcs by remember { mutableStateOf(Money.toInput(e.tcs)) }
    var gst by remember { mutableStateOf(Money.toInput(e.gstByPlatform)) }
    var other by remember { mutableStateOf("") }
    var on by remember { mutableStateOf(TimeUtil.today().let { if (it.isAfter(s.window.due)) s.window.due else it }) }
    var utr by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(L("Record payout", "भुगतान दर्ज करें"))) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr(L("Copy the figures from the platform's payout statement. Amounts left out stay as money still owed.",
                    "प्लेटफ़ॉर्म के भुगतान स्टेटमेंट से आँकड़े भरें। जो राशि नहीं भरी, वह बकाया रहेगी।")), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                MoneyField(received, { received = it }, tr(L("Amount received in bank", "बैंक में मिली राशि")))
                ChoiceRow(listOf(s.window.due to tr(L("Due date", "तय तारीख़")), TimeUtil.today() to tr(L("Today", "आज")), TimeUtil.today().minusDays(1) to tr(L("Yesterday", "कल"))), on, { on = it })
                Text(tr(L("Received on %s", "मिलने की तारीख़ %s"), on.format(fullFmt)), style = MaterialTheme.typography.bodySmall)
                MoneyField(commission, { commission = it }, tr(L("Commission", "कमीशन")))
                MoneyField(fees, { fees = it }, tr(L("Payment + other fees", "पेमेंट + अन्य फ़ीस")))
                MoneyField(gstFees, { gstFees = it }, tr(L("GST on fees", "फ़ीस पर GST")))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { MoneyField(tds, { tds = it }, "TDS", Modifier.weight(1f)); MoneyField(tcs, { tcs = it }, "TCS", Modifier.weight(1f)) }
                MoneyField(gst, { gst = it }, tr(L("Food GST paid by platform", "प्लेटफ़ॉर्म ने भरा खाने का GST")))
                MoneyField(other, { other = it }, tr(L("Other deductions (ads, adjustments)", "अन्य कटौती (विज्ञापन, समायोजन)")))
                TxField(utr, { utr = it.trim() }, tr(L("Bank UTR (optional)", "बैंक UTR (वैकल्पिक)")), maxLen = 40)
                TxField(note, { note = it }, tr(L("Note (optional)", "नोट (वैकल्पिक)")), maxLen = 200)
            }
        },
        confirmButton = { BigButton(tr(L("Save", "सेव करें")), {
            fun m(x: String) = Money.parse(x) ?: 0
            onSave(PayoutRepository.PayoutInput(s.platform, s.window.start, s.window.end, on, m(received), m(commission), m(fees), m(gstFees), m(tds), m(tcs), m(gst), m(other), utr, note, s.expected.net))
        }, height = 52.dp) },
        dismissButton = { BigButton(tr(L("Close", "बंद करें")), onDismiss, kind = BtnKind.NEUTRAL, height = 52.dp) },
    )
}
