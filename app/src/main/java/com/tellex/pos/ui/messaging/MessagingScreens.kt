package com.tellex.pos.ui.messaging

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.tellex.pos.core.L
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.db.IntegrationConfig
import com.tellex.pos.data.db.IntegrationStatus
import com.tellex.pos.data.db.MessageEventConfig
import com.tellex.pos.data.db.MessageTemplate
import com.tellex.pos.data.db.MsgStatus
import com.tellex.pos.data.db.OutboxMessage
import com.tellex.pos.data.db.PosSettings
import com.tellex.pos.data.repo.MessagingRepository
import com.tellex.pos.data.repo.SettingsRepository
import com.tellex.pos.integrations.BodyType
import com.tellex.pos.integrations.HeaderKV
import com.tellex.pos.integrations.HttpMethod
import com.tellex.pos.integrations.HttpProfile
import com.tellex.pos.integrations.MessageText
import com.tellex.pos.integrations.MsgChannel
import com.tellex.pos.integrations.MsgEvent
import com.tellex.pos.integrations.OutboxPolicy
import com.tellex.pos.integrations.PhoneFormat
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ChoiceRow
import com.tellex.pos.ui.components.Dropdown
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.FormColumn
import com.tellex.pos.ui.components.ListRow
import com.tellex.pos.ui.components.SectionCard
import com.tellex.pos.ui.components.StatusPill
import com.tellex.pos.ui.components.SwitchRow
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@HiltViewModel
class MessagingViewModel @Inject constructor(
    val repo: MessagingRepository,
    private val settings: SettingsRepository,
    events: AppEvents,
) : BaseViewModel(events) {
    val integrations: StateFlow<List<IntegrationConfig>> = repo.integrations.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val eventConfigs: StateFlow<List<MessageEventConfig>> = repo.events.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val templates: StateFlow<List<MessageTemplate>> = repo.templates.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val pos: StateFlow<PosSettings?> = settings.pos.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val counts = repo.counts(TimeUtil.startOfDay(TimeUtil.today())).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val logFilter = MutableStateFlow<MsgStatus?>(null)
    val log: StateFlow<List<OutboxMessage>> = logFilter.flatMapLatest { repo.log(it) }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val checkResult = MutableStateFlow<MessagingRepository.CheckResult?>(null)

    private val saved = L("Saved", "सेव हो गया")

    fun saveConnection(i: MessagingRepository.ConnectionInput, done: () -> Unit) = launchSafe { repo.saveConnection(i); events.info(saved); done() }

    fun saveAndCheck(i: MessagingRepository.ConnectionInput, testTo: String, testEvent: MsgEvent) = launchSafe {
        checkResult.value = null
        repo.saveConnection(i)
        checkResult.value = repo.checkConnection(i.channel, testTo, testEvent)
    }

    fun saveEvent(cfg: MessageEventConfig, templates: List<MessageTemplate>, done: () -> Unit) = launchSafe {
        templates.forEach { repo.saveTemplate(it) }
        repo.saveEvent(cfg)
        events.info(saved); done()
    }

    fun resend(id: Long) = launchSafe { repo.resend(id); events.info(L("Will be sent again", "दोबारा भेजा जाएगा")) }

    fun saveEmail(email: String) = launchSafe {
        val p = settings.posNow()
        settings.savePos(p.copy(reportEmail = email.trim()))
        events.info(saved)
    }
}

object MessagingRoutes {
    fun NavGraphBuilder.register(nav: NavHostController) {
        composable("messaging") { MessagingHubScreen(nav) }
        composable("msgConn/{channel}") { ConnectionScreen(nav, MsgChannel.entries.firstOrNull { c -> c.name == it.arguments?.getString("channel") } ?: MsgChannel.SMS) }
        composable("msgEvent/{event}") { EventScreen(nav, MsgEvent.of(it.arguments?.getString("event").orEmpty()) ?: MsgEvent.BILL_PAID) }
        composable("msgLog") { MessageLogScreen(nav) }
    }
}

@Composable
private fun statusPill(c: IntegrationConfig?, keyLost: Boolean) = when {
    c == null -> StatusPill(tr(L("Not set up", "सेट नहीं")), TxColors.Muted, TxColors.Paper)
    keyLost -> StatusPill(tr(L("Enter key again", "key दोबारा डालें")), TxColors.Danger, TxColors.BrandSoft)
    !c.enabled -> StatusPill(tr(L("Off", "बंद")), TxColors.Muted, TxColors.Paper)
    c.status == IntegrationStatus.OK -> StatusPill(tr(L("Connected", "जुड़ा है")), TxColors.Pay, TxColors.PaySoft)
    c.status == IntegrationStatus.FAILED -> StatusPill(tr(L("Not working", "काम नहीं कर रहा")), TxColors.Danger, TxColors.BrandSoft)
    else -> StatusPill(tr(L("Not checked", "जाँचा नहीं")), TxColors.Running, TxColors.RunningSoft)
}

@Composable
fun MessagingHubScreen(nav: NavHostController, vm: MessagingViewModel = hiltViewModel()) {
    val integrations by vm.integrations.collectAsState()
    val events by vm.eventConfigs.collectAsState()
    val counts by vm.counts.collectAsState()
    val pos by vm.pos.collectAsState()
    val byChannel = integrations.associateBy { it.channel }
    val byEvent = events.associateBy { it.event }
    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Messages (SMS, WhatsApp, RCS)", "मैसेज (SMS, WhatsApp, RCS)")), onBack = { nav.popBackStack() })
        FormColumn {
            SectionCard(title = tr(L("1. Connect your messaging account", "1. अपना मैसेजिंग अकाउंट जोड़ें"))) {
                Text(tr(L("Enter the API details from your messaging provider. Messages start only after the connection check passes.",
                    "अपने मैसेजिंग प्रोवाइडर की API जानकारी डालें। कनेक्शन जाँच पास होने के बाद ही मैसेज जाएँगे।")), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                MsgChannel.entries.forEach { ch ->
                    val c = byChannel[ch.name]
                    ListRow(ch.label, sub = c?.let { if (it.status == IntegrationStatus.FAILED || it.statusMsg.isNotBlank()) it.statusMsg.take(90) else null } ?: tr(L("Tap to set up", "सेट करने के लिए दबाएँ")),
                        trailing = { statusPill(c, c != null && vm.repo.keyLost(c)) }, onClick = { nav.navigate("msgConn/${ch.name}") })
                }
            }
            SectionCard(title = tr(L("2. Choose which messages to send", "2. कौन से मैसेज भेजने हैं चुनें"))) {
                MsgEvent.entries.forEach { e ->
                    val cfg = byEvent[e.name]
                    val sub = if (cfg?.enabled == true) tr(L("On", "चालू")) + " • " + OutboxPolicy.parseChannels(cfg.channels).joinToString(" → ") { it.label } else tr(L("Off", "बंद"))
                    ListRow(tr(e.label), sub = sub, onClick = { nav.navigate("msgEvent/${e.name}") })
                }
            }
            SectionCard(title = tr(L("Message log (today)", "मैसेज लॉग (आज)"))) {
                val m = counts.associate { it.status to it.n }
                Text(tr(L("Sent %d • Waiting %d • Failed %d • Expired %d", "भेजे %d • इंतज़ार %d • फ़ेल %d • समय पार %d"),
                    m[MsgStatus.SENT] ?: 0, (m[MsgStatus.PENDING] ?: 0) + (m[MsgStatus.SENDING] ?: 0), m[MsgStatus.FAILED] ?: 0, m[MsgStatus.EXPIRED] ?: 0))
                BigButton(tr(L("Open message log", "मैसेज लॉग खोलें")), { nav.navigate("msgLog") }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, height = 52.dp)
            }
            val p = pos
            if (p != null) {
                var email by remember(p.reportEmail) { mutableStateOf(p.reportEmail) }
                SectionCard(title = "Email") {
                    TxField(email, { email = it }, tr(L("Owner email for day-end reports", "दिन-बंद रिपोर्ट के लिए मालिक का ईमेल")), keyboard = KeyboardType.Email, maxLen = 80)
                    BigButton(tr(L("Save email", "ईमेल सेव करें")), { vm.saveEmail(email) }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, height = 52.dp, enabled = email.trim() != p.reportEmail)
                }
            }
        }
    }
}

private enum class Preset(val label: String) { LINK("Simple link (GET)"), JSON("JSON (POST)"), FORM("Form (POST)"), WA_TEMPLATE("WhatsApp template (JSON)") }

private fun preset(p: Preset): HttpProfile = when (p) {
    Preset.LINK -> HttpProfile(HttpMethod.GET, "https://", bodyType = BodyType.NONE)
    Preset.JSON -> HttpProfile(HttpMethod.POST, "https://", listOf(HeaderKV("Authorization", "Bearer {key}")), BodyType.JSON,
        """{"to":"{to}","sender":"{sender}","message":"{msg}","template_id":"{template}","entity_id":"{entity}"}""")
    Preset.FORM -> HttpProfile(HttpMethod.POST, "https://", emptyList(), BodyType.FORM,
        "apikey={key}&sender={sender}&numbers={to}&message={msg}&template_id={template}&entity_id={entity}")
    Preset.WA_TEMPLATE -> HttpProfile(HttpMethod.POST, "https://", listOf(HeaderKV("Authorization", "Bearer {key}")), BodyType.JSON,
        """{"to":"{to}","type":"template","template":{"name":"{template}","language":{"code":"{lang}"},"components":[{"type":"body","parameters":[{"type":"text","text":"{var1}"},{"type":"text","text":"{var2}"},{"type":"text","text":"{var3}"}]}]}}""",
        phoneFormat = PhoneFormat.WITH_91)
}

private fun headersText(h: List<HeaderKV>) = h.joinToString("\n") { "${it.name}: ${it.value}" }
private fun parseHeaders(t: String) = t.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { HeaderKV(it.substringBefore(':').trim(), it.substringAfter(':', "").trim()) }

@Composable
fun ConnectionScreen(nav: NavHostController, channel: MsgChannel, vm: MessagingViewModel = hiltViewModel()) {
    val integrations by vm.integrations.collectAsState()
    val busy by vm.busy.collectAsState()
    val check by vm.checkResult.collectAsState()
    val existing = integrations.firstOrNull { it.channel == channel.name }
    // every field below is keyed on [existing], so the form refills when the saved connection loads
    val p0 = remember(existing?.profileJson) { vm.repo.profileOf(existing) }
    var enabled by remember(existing) { mutableStateOf(existing?.enabled ?: false) }
    var method by remember(existing) { mutableStateOf(p0.method) }
    var url by remember(existing) { mutableStateOf(p0.url) }
    var headers by remember(existing) { mutableStateOf(headersText(p0.headers)) }
    var bodyType by remember(existing) { mutableStateOf(p0.bodyType) }
    var body by remember(existing) { mutableStateOf(p0.body) }
    var phoneFormat by remember(existing) { mutableStateOf(p0.phoneFormat) }
    var success by remember(existing) { mutableStateOf(p0.successContains) }
    var failure by remember(existing) { mutableStateOf(p0.failureContains) }
    var idField by remember(existing) { mutableStateOf(p0.messageIdField) }
    var balanceUrl by remember(existing) { mutableStateOf(p0.balanceUrl) }
    var balanceField by remember(existing) { mutableStateOf(p0.balanceField) }
    var key by remember(existing) { mutableStateOf("") }
    var user by remember(existing) { mutableStateOf(existing?.userName.orEmpty()) }
    var sender by remember(existing) { mutableStateOf(existing?.senderId.orEmpty()) }
    var entity by remember(existing) { mutableStateOf(existing?.entityId.orEmpty()) }
    var optIn by remember(existing) { mutableStateOf(existing?.requireOptIn ?: (channel == MsgChannel.WHATSAPP)) }
    var testTo by remember { mutableStateOf("") }
    var testEvent by remember { mutableStateOf(MsgEvent.BILL_PAID) }
    var advanced by remember { mutableStateOf(false) }
    val keyLost = existing != null && vm.repo.keyLost(existing)

    fun input() = MessagingRepository.ConnectionInput(
        channel, enabled,
        HttpProfile(method, url, parseHeaders(headers), if (method == HttpMethod.GET) BodyType.NONE else bodyType, if (method == HttpMethod.GET) "" else body,
            phoneFormat, success, failure, idField, balanceUrl, balanceField),
        key.ifBlank { null }, user, sender, entity, optIn,
    )
    fun apply(p: HttpProfile) { method = p.method; url = p.url; headers = headersText(p.headers); bodyType = p.bodyType; body = p.body; phoneFormat = p.phoneFormat }

    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("%s connection", "%s कनेक्शन"), channel.label), onBack = { nav.popBackStack() })
        FormColumn {
            if (keyLost) SectionCard {
                Text(tr(L("This connection came from a backup made on another device. For safety the API key is not copied. Enter the key again and save.",
                    "यह कनेक्शन दूसरे डिवाइस के बैकअप से आया है। सुरक्षा के लिए API key कॉपी नहीं होती। key दोबारा डालें और सेव करें।")), color = TxColors.Danger)
            }
            SectionCard {
                SwitchRow(tr(L("Send %s messages", "%s मैसेज भेजें"), channel.label), enabled, { enabled = it },
                    sub = tr(L("Messages go out only while this is on and the check has passed.", "यह चालू हो और जाँच पास हो, तभी मैसेज जाएँगे।")))
                existing?.let { c ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        statusPill(c, keyLost)
                        if (c.checkedAt > 0) Text(TimeUtil.dateTime(c.checkedAt), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                    }
                    if (c.statusMsg.isNotBlank()) Text(c.statusMsg, style = MaterialTheme.typography.bodySmall)
                    if (c.balanceText.isNotBlank()) Text(tr(L("Balance: %s", "बैलेंस: %s"), c.balanceText), style = MaterialTheme.typography.bodyMedium)
                }
            }
            SectionCard(title = tr(L("Your provider's API", "आपके प्रोवाइडर की API"))) {
                Text(tr(L("Start from a pattern, then fill in your provider's address. Ask your provider for their API document.",
                    "किसी पैटर्न से शुरू करें, फिर प्रोवाइडर का पता भरें। API दस्तावेज़ अपने प्रोवाइडर से लें।")), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                ChoiceRow<Preset?>(Preset.entries.map { it to it.label }, null, { p -> p?.let { apply(preset(it)) } })
                ChoiceRow(listOf(HttpMethod.GET to "GET", HttpMethod.POST to "POST"), method, { method = it })
                TxField(url, { url = it.trim() }, tr(L("Send URL (https://…)", "भेजने का URL (https://…)")), singleLine = false, maxLen = 2000, keyboard = KeyboardType.Uri)
                TxField(headers, { headers = it }, tr(L("Headers (one per line, Name: value)", "हेडर (हर लाइन में एक, Name: value)")), singleLine = false, maxLen = 2000,
                    placeholder = "Authorization: Bearer {key}")
                if (method == HttpMethod.POST) {
                    ChoiceRow(listOf(BodyType.JSON to "JSON", BodyType.FORM to "Form", BodyType.TEXT to "Text"), bodyType, { bodyType = it })
                    TxField(body, { body = it }, tr(L("Body", "बॉडी")), singleLine = false, maxLen = 8000)
                }
                Text(tr(L("Customer number is written as:", "ग्राहक नंबर ऐसे लिखा जाएगा:")), style = MaterialTheme.typography.bodySmall)
                ChoiceRow(listOf(PhoneFormat.TEN_DIGIT to "98XXXXXXXX", PhoneFormat.WITH_91 to "9198XXXXXXXX", PhoneFormat.PLUS_91 to "+9198XXXXXXXX"), phoneFormat, { phoneFormat = it })
                Text("{key} {user} {to} {msg} {sender} {entity} {template} {lang} {var1}…{var10}", style = MaterialTheme.typography.bodySmall, color = TxColors.Info, fontFamily = FontFamily.Monospace)
            }
            SectionCard(title = tr(L("Account", "अकाउंट"))) {
                TxField(key, { key = it.trim() }, if (existing?.secretEnc?.isNotEmpty() == true && !keyLost) tr(L("API key (saved — type to replace)", "API key (सेव है — बदलने के लिए लिखें)")) else "API key {key}",
                    keyboard = KeyboardType.Password, maxLen = 500)
                TxField(user, { user = it }, tr(L("Username {user} (if your provider needs it)", "यूज़रनेम {user} (अगर ज़रूरी हो)")), maxLen = 60)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TxField(sender, { sender = it.trim().take(20) }, if (channel == MsgChannel.SMS) "Sender ID (DLT header) {sender}" else "Sender / number ID {sender}", Modifier.weight(1f))
                    if (channel == MsgChannel.SMS) TxField(entity, { entity = it.filter(Char::isDigit).take(30) }, "DLT Entity ID {entity}", Modifier.weight(1f), keyboard = KeyboardType.Number)
                }
                SwitchRow(tr(L("Only customers who agreed to messages", "सिर्फ़ उन ग्राहकों को जिन्होंने सहमति दी")), optIn, { optIn = it },
                    sub = tr(L("Required for WhatsApp. Tick \"Agreed to messages\" on the customer or order.", "WhatsApp के लिए ज़रूरी। ग्राहक या ऑर्डर पर \"मैसेज के लिए सहमति\" चुनें।")))
            }
            SectionCard {
                SwitchRow(tr(L("Advanced: reading the reply", "एडवांस: जवाब पढ़ना")), advanced, { advanced = it })
                if (advanced) {
                    TxField(success, { success = it }, tr(L("Reply must contain (optional), e.g. success", "जवाब में यह हो (वैकल्पिक), जैसे success")), maxLen = 60)
                    TxField(failure, { failure = it }, tr(L("Reply means failure if it contains (optional), e.g. error", "जवाब में यह हो तो फ़ेल (वैकल्पिक), जैसे error")), maxLen = 60)
                    TxField(idField, { idField = it.trim() }, tr(L("Message id field in reply (optional), e.g. data.id", "जवाब में मैसेज id (वैकल्पिक), जैसे data.id")), maxLen = 60)
                    TxField(balanceUrl, { balanceUrl = it.trim() }, tr(L("Balance URL (optional; check without sending)", "बैलेंस URL (वैकल्पिक; बिना भेजे जाँच)")), singleLine = false, maxLen = 2000, keyboard = KeyboardType.Uri)
                    TxField(balanceField, { balanceField = it.trim() }, tr(L("Balance field in reply (optional)", "जवाब में बैलेंस (वैकल्पिक)")), maxLen = 60)
                }
            }
            SectionCard(title = tr(L("Check connection", "कनेक्शन जाँचें"))) {
                Text(tr(L("With a balance URL the check sends nothing. Otherwise it sends the selected message, with sample values, to this number.",
                    "बैलेंस URL हो तो जाँच में कुछ नहीं भेजा जाता। वरना चुना हुआ मैसेज, नमूना जानकारी के साथ, इस नंबर पर जाएगा।")), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TxField(testTo, { testTo = it.filter(Char::isDigit).take(10) }, tr(L("Test mobile", "टेस्ट मोबाइल")), Modifier.weight(1f), keyboard = KeyboardType.Phone)
                    Dropdown(tr(L("Test with", "इससे जाँचें")), MsgEvent.entries.map { it to tr(it.label) }, testEvent, { testEvent = it }, Modifier.weight(1f))
                }
                check?.let { r -> Text(r.text, color = if (r.ok) TxColors.Pay else TxColors.Danger) }
                BigButton(tr(L("Save and check", "सेव करें और जाँचें")), { vm.saveAndCheck(input(), testTo, testEvent) }, Modifier.fillMaxWidth(), kind = BtnKind.INFO, loading = busy, height = 56.dp)
            }
            BigButton(tr(L("Save", "सेव करें")), { vm.saveConnection(input()) { nav.popBackStack() } }, Modifier.fillMaxWidth(), loading = busy, height = 64.dp)
        }
    }
}

private val SAMPLE = mapOf(
    "customer" to "Rahul", "restaurant" to "Your Restaurant", "bill" to "1024", "amount" to "450.00", "amount_inr" to "₹450.00",
    "date" to "03/12/2026", "time" to "08:15 PM", "order" to "#12", "rider" to "Amit", "rider_phone" to "98XXXXXX10",
    "due" to "1200.00", "receipt" to "#7", "balance" to "800.00", "sales" to "25400.00", "bills" to "86", "cash" to "9100.00",
)

@Composable
fun EventScreen(nav: NavHostController, event: MsgEvent, vm: MessagingViewModel = hiltViewModel()) {
    val configs by vm.eventConfigs.collectAsState()
    val allTemplates by vm.templates.collectAsState()
    val busy by vm.busy.collectAsState()
    val cfg = configs.firstOrNull { it.event == event.name }
    val tpl = allTemplates.filter { it.event == event.name }.associateBy { it.channel }
    var enabled by remember(cfg) { mutableStateOf(cfg?.enabled ?: false) }
    val order = remember(cfg) { mutableStateListOf<MsgChannel>().apply { addAll(OutboxPolicy.parseChannels(cfg?.channels ?: "SMS")) } }
    var delay by remember(cfg) { mutableStateOf((cfg?.delayMinutes ?: if (event == MsgEvent.FEEDBACK) 60 else 0).toString()) }
    var owner by remember(cfg) { mutableStateOf(cfg?.toPhone.orEmpty()) }
    val texts = remember(allTemplates) { MsgChannel.entries.associateWith { mutableStateOf(tpl[it.name]?.text ?: if (it == MsgChannel.SMS) "" else event.defaultText) } }
    val ids = remember(allTemplates) { MsgChannel.entries.associateWith { mutableStateOf(tpl[it.name]?.templateId.orEmpty()) } }
    val params = remember(allTemplates) { MsgChannel.entries.associateWith { mutableStateOf(tpl[it.name]?.params.orEmpty()) } }
    val langs = remember(allTemplates) { MsgChannel.entries.associateWith { mutableStateOf(tpl[it.name]?.language ?: "en") } }

    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(event.label), onBack = { nav.popBackStack() })
        FormColumn {
            SectionCard {
                SwitchRow(tr(L("Send this message", "यह मैसेज भेजें")), enabled, { enabled = it })
                if (event == MsgEvent.FEEDBACK) TxField(delay, { delay = it.filter(Char::isDigit).take(4) }, tr(L("Minutes after the bill (never sent 9 PM–9 AM)", "बिल के कितने मिनट बाद (रात 9 से सुबह 9 तक नहीं)")), keyboard = KeyboardType.Number)
                if (event.toOwner) TxField(owner, { owner = it.filter(Char::isDigit).take(10) }, tr(L("Owner mobile", "मालिक का मोबाइल")), keyboard = KeyboardType.Phone)
            }
            SectionCard(title = tr(L("Channels, in the order to try", "चैनल, आज़माने के क्रम में"))) {
                Text(tr(L("If the first channel can't deliver, the next one is tried.", "पहला चैनल न पहुँचा सके तो अगला आज़माया जाएगा।")), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                val shown = order + MsgChannel.entries.filter { it !in order }
                shown.forEach { ch ->
                    val on = ch in order
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) { SwitchRow(if (on) "${order.indexOf(ch) + 1}. ${ch.label}" else ch.label, on, { v -> if (v) order.add(ch) else order.remove(ch) }) }
                        if (on && order.indexOf(ch) > 0) TextButton({ val i = order.indexOf(ch); order.removeAt(i); order.add(i - 1, ch) }) { Text("▲ " + tr(L("Up", "ऊपर"))) }
                    }
                }
            }
            MsgChannel.entries.filter { it in order }.forEach { ch ->
                SectionCard(title = ch.label) {
                    if (ch == MsgChannel.SMS) Text(tr(L("Write the text exactly as your DLT template, with {names} where the template has {#var#}. Each value is cut to 30 characters.",
                        "टेक्स्ट बिल्कुल DLT टेम्पलेट जैसा लिखें; जहाँ {#var#} है वहाँ {नाम} लिखें। हर वैल्यू 30 अक्षर तक कटेगी।")), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                    TxField(ids.getValue(ch).value, { ids.getValue(ch).value = it.trim() }, if (ch == MsgChannel.SMS) "DLT template ID {template}" else tr(L("Template name / ID {template}", "टेम्पलेट नाम / ID {template}")), maxLen = 80)
                    TxField(texts.getValue(ch).value, { texts.getValue(ch).value = it }, tr(L("Message text {msg}", "मैसेज टेक्स्ट {msg}")), singleLine = false, maxLen = MessageText.MAX_LEN,
                        placeholder = event.defaultText)
                    if (ch != MsgChannel.SMS) {
                        TxField(params.getValue(ch).value, { params.getValue(ch).value = it }, tr(L("Template parameters in order, e.g. customer,amount,bill", "टेम्पलेट पैरामीटर क्रम से, जैसे customer,amount,bill")), maxLen = 200)
                        TxField(langs.getValue(ch).value, { langs.getValue(ch).value = it.trim() }, tr(L("Language code {lang}, e.g. en", "भाषा कोड {lang}, जैसे en")), maxLen = 10)
                    }
                    Text(event.vars.joinToString(" ") { "{$it}" }, style = MaterialTheme.typography.bodySmall, color = TxColors.Info, fontFamily = FontFamily.Monospace)
                    val preview = MessageText.render(texts.getValue(ch).value, SAMPLE, ch)
                    if (preview.isNotBlank()) {
                        Text(tr(L("Preview", "झलक")) + if (ch == MsgChannel.SMS) " • ${preview.length} " + tr(L("characters", "अक्षर")) else "", style = MaterialTheme.typography.labelMedium, color = TxColors.Muted)
                        Text(preview, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            BigButton(tr(L("Save", "सेव करें")), {
                val templates = MsgChannel.entries.filter { it in order || tpl.containsKey(it.name) }.map { ch ->
                    MessageTemplate(event.name, ch.name, ids.getValue(ch).value, texts.getValue(ch).value, params.getValue(ch).value, langs.getValue(ch).value)
                }
                vm.saveEvent(MessageEventConfig(event.name, enabled, order.joinToString(",") { it.name }, delay.toIntOrNull() ?: 0, owner), templates) { nav.popBackStack() }
            }, Modifier.fillMaxWidth(), loading = busy, height = 64.dp)
        }
    }
}

@Composable
fun MessageLogScreen(nav: NavHostController, vm: MessagingViewModel = hiltViewModel()) {
    val rows by vm.log.collectAsState()
    val filter by vm.logFilter.collectAsState()
    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Message log", "मैसेज लॉग")), onBack = { nav.popBackStack() })
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            ChoiceRow(listOf(null to tr(L("All", "सभी")), MsgStatus.PENDING to tr(L("Waiting", "इंतज़ार")), MsgStatus.SENT to tr(L("Sent", "भेजे")),
                MsgStatus.FAILED to tr(L("Failed", "फ़ेल")), MsgStatus.EXPIRED to tr(L("Expired", "समय पार")), MsgStatus.SKIPPED to tr(L("Skipped", "छोड़े"))), filter, { vm.logFilter.value = it })
        }
        if (rows.isEmpty()) EmptyState(tr(L("No messages yet", "अभी कोई मैसेज नहीं")))
        else LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(rows, key = { it.id }) { m ->
                val ev = MsgEvent.of(m.event)
                ListRow(
                    title = (ev?.let { tr(it.label) } ?: m.event) + " • " + MessagingRepository.mask(m.toPhone),
                    sub = listOfNotNull(TimeUtil.dateTime(m.createdAt), m.channel.takeIf { it.isNotBlank() }, m.lastError.takeIf { it.isNotBlank() }).joinToString(" • "),
                    trailing = {
                        Column(horizontalAlignment = Alignment.End) {
                            when (m.status) {
                                MsgStatus.SENT -> StatusPill(tr(L("Sent", "भेजा")), TxColors.Pay, TxColors.PaySoft)
                                MsgStatus.PENDING, MsgStatus.SENDING -> StatusPill(tr(L("Waiting", "इंतज़ार")), TxColors.Running, TxColors.RunningSoft)
                                MsgStatus.FAILED -> StatusPill(tr(L("Failed", "फ़ेल")), TxColors.Danger, TxColors.BrandSoft)
                                MsgStatus.EXPIRED -> StatusPill(tr(L("Expired", "समय पार")), TxColors.Muted, TxColors.Paper)
                                MsgStatus.SKIPPED -> StatusPill(tr(L("Skipped", "छोड़ा")), TxColors.Muted, TxColors.Paper)
                            }
                            if (m.status in setOf(MsgStatus.FAILED, MsgStatus.EXPIRED, MsgStatus.SKIPPED)) TextButton({ vm.resend(m.id) }) { Text(tr(L("Send again", "दोबारा भेजें"))) }
                        }
                    },
                )
            }
        }
    }
}
