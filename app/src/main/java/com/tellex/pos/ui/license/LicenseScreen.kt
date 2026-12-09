package com.tellex.pos.ui.license

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material.icons.filled.WorkspacePremium
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavHostController
import com.tellex.pos.BuildConfig
import com.tellex.pos.core.BrandConfig
import com.tellex.pos.core.L
import com.tellex.pos.core.LicenseKey
import com.tellex.pos.core.LicenseKind
import com.tellex.pos.core.LicenseStatus
import com.tellex.pos.data.repo.LicenseRepository
import com.tellex.pos.data.repo.SettingsRepository
import com.tellex.pos.core.Perm
import com.tellex.pos.domain.Session
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ConfirmDialog
import com.tellex.pos.ui.components.FormColumn
import com.tellex.pos.ui.components.SectionCard
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject

const val LICENSE_ROUTE = "license"

private val dateFmt = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)
private fun LocalDate.nice() = format(dateFmt)

/** One line that says where the restaurant stands. Used by the banner, the screen and the WhatsApp message. */
fun licenseHeadline(s: LicenseStatus): L {
    val till = s.key?.expiryDate?.nice().orEmpty()
    return when {
        s.clockBack -> L("Date/time on this device is wrong — billing is paused", "इस डिवाइस की तारीख/समय गलत है — बिलिंग रुकी है")
        s.kind == LicenseKind.TRIAL && s.daysLeft <= 1 -> L("Free trial: last day today", "फ़्री ट्रायल: आज आखिरी दिन")
        s.kind == LicenseKind.TRIAL -> L("Free trial: ${s.daysLeft} days left", "फ़्री ट्रायल: ${s.daysLeft} दिन बाकी")
        s.kind == LicenseKind.ACTIVE && s.lifetime -> L("Activated — lifetime plan", "चालू — लाइफ़टाइम प्लान")
        s.kind == LicenseKind.ACTIVE && s.daysLeft == 0 -> L("Your plan ends today ($till)", "आपका प्लान आज खत्म हो रहा है ($till)")
        s.kind == LicenseKind.ACTIVE && s.daysLeft < BrandConfig.REMIND_DAYS -> L("Your plan ends in ${s.daysLeft} days ($till)", "आपका प्लान ${s.daysLeft} दिन में खत्म होगा ($till)")
        s.kind == LicenseKind.ACTIVE -> L("Activated — valid till $till", "चालू — $till तक मान्य")
        s.kind == LicenseKind.GRACE -> L("Plan ended on $till — renew within ${s.daysLeft + 1} days to keep billing", "प्लान $till को खत्म हुआ — बिलिंग जारी रखने के लिए ${s.daysLeft + 1} दिन में रिन्यू करें")
        s.onTrial -> L("Free trial has ended — activate to keep billing", "फ़्री ट्रायल खत्म — बिलिंग के लिए चालू करें")
        else -> L("Plan ended on $till — renew to keep billing", "प्लान $till को खत्म हुआ — बिलिंग के लिए रिन्यू करें")
    }
}

private fun actionLabel(s: LicenseStatus): L = when {
    s.clockBack -> L("Fix", "ठीक करें")
    s.kind == LicenseKind.TRIAL -> L("Upgrade", "अपग्रेड")
    s.kind == LicenseKind.EXPIRED && s.onTrial -> L("Activate", "चालू करें")
    else -> L("Renew", "रिन्यू")
}

/** Thin strip under the top bar. Amber while there is time, red when it is urgent. Hidden when all is well. */
@Composable
fun LicenseBanner(status: LicenseStatus?, onClick: () -> Unit) {
    val s = status ?: return
    if (!s.needsAttention) return
    val fg = if (s.urgent) Color.White else TxColors.Ink
    val bg = if (s.urgent) TxColors.Danger else TxColors.Warn
    Row(
        Modifier.fillMaxWidth().background(bg).clickable(onClick = onClick).heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(if (s.urgent) Icons.Default.ErrorOutline else Icons.Default.AccessTime, null, tint = fg, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(10.dp))
        Text(tr(licenseHeadline(s)), color = fg, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(10.dp))
        Text(
            tr(actionLabel(s)), color = if (s.urgent) TxColors.Danger else Color.White, style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.background(if (s.urgent) Color.White else TxColors.BrandDark, MaterialTheme.shapes.small).padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

@HiltViewModel
class LicenseViewModel @Inject constructor(
    private val repo: LicenseRepository,
    settings: SettingsRepository,
    val session: Session,
    events: AppEvents,
) : BaseViewModel(events) {
    val status: StateFlow<LicenseStatus?> = repo.status.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val profile = settings.profile.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val deviceCode: String get() = repo.deviceCode
    val activated = MutableStateFlow<LicenseKey?>(null)

    fun activate(text: String, onDone: () -> Unit) = launchSafe { activated.value = repo.activate(text); onDone() }
    fun acceptTime() = launchSafe { repo.acceptCurrentTime(); events.info(L("Time confirmed. Billing can continue.", "समय की पुष्टि हुई। बिलिंग जारी रख सकते हैं।")) }
    fun debugShift(days: Int) = launchSafe { repo.debugShift(days) }
    fun notify(l: L) = events.error(l)
}

@Composable
fun LicenseScreen(nav: NavHostController, vm: LicenseViewModel = hiltViewModel()) {
    val status by vm.status.collectAsState()
    val profile by vm.profile.collectAsState()
    val busy by vm.busy.collectAsState()
    val activated by vm.activated.collectAsState()
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var keyText by remember { mutableStateOf("") }
    var confirmTime by remember { mutableStateOf(false) }
    val code = vm.deviceCode

    fun message(): String = buildString {
        append("Hello, I want to activate Tellex POS.\n")
        profile?.let { p ->
            append("Restaurant: ${p.name}\n")
            if (p.phone.isNotBlank()) append("Phone: ${p.phone}\n")
        }
        append("Device code: $code\n")
        status?.let { append("Status: ${licenseHeadline(it).en}") }
    }

    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("License & plan", "लाइसेंस और प्लान")), onBack = { nav.popBackStack() })
        FormColumn {
            status?.let { s -> StatusCard(s) }

            if (status?.clockBack == true) {
                SectionCard(title = tr(L("Fix date & time", "तारीख और समय ठीक करें"))) {
                    Text(tr(L("The date on this device went back. Bills must have the correct date, so billing is paused. Turn on 'Automatic date & time'.", "इस डिवाइस की तारीख पीछे चली गई है। बिल पर सही तारीख ज़रूरी है, इसलिए बिलिंग रुकी है। 'Automatic date & time' चालू करें।")), style = MaterialTheme.typography.bodyLarge)
                    BigButton(tr(L("Open date & time settings", "तारीख और समय सेटिंग खोलें")), { open(ctx, Intent(Settings.ACTION_DATE_SETTINGS)) { vm.notify(it) } }, Modifier.fillMaxWidth(), kind = BtnKind.INFO, icon = Icons.Default.AccessTime)
                    if (vm.session.can(Perm.COMPANY_SETTINGS)) {
                        BigButton(tr(L("Time is correct now — continue", "समय अब सही है — जारी रखें")), { confirmTime = true }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL)
                    }
                }
            }

            SectionCard(title = tr(L("1. Contact your Account Manager", "1. अपने अकाउंट मैनेजर से संपर्क करें"))) {
                Text(tr(L("Send this device code to your Tellex Account Manager. You will get an activation key on WhatsApp.", "यह डिवाइस कोड अपने Tellex अकाउंट मैनेजर को भेजें। आपको WhatsApp पर एक्टिवेशन की मिलेगी।")), style = MaterialTheme.typography.bodyLarge)
                Text(tr(L("Device code", "डिवाइस कोड")), style = MaterialTheme.typography.labelMedium, color = TxColors.Muted)
                Text(
                    code, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 26.sp, letterSpacing = 1.sp, color = TxColors.Ink,
                    maxLines = 1, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().background(TxColors.Paper, MaterialTheme.shapes.medium).padding(vertical = 14.dp, horizontal = 12.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    BigButton(tr(L("Copy", "कॉपी")), { clipboard.setText(AnnotatedString(code)) }, Modifier.weight(1f), kind = BtnKind.NEUTRAL, icon = Icons.Default.ContentCopy, height = 52.dp)
                    BigButton(tr(L("Share", "शेयर")), {
                        open(ctx, Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, message()), null)) { vm.notify(it) }
                    }, Modifier.weight(1f), kind = BtnKind.NEUTRAL, icon = Icons.Default.Share, height = 52.dp)
                }
                BigButton(tr(L("WhatsApp Account Manager", "अकाउंट मैनेजर को WhatsApp")), {
                    open(ctx, Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/${BrandConfig.ACCOUNT_MANAGER_WHATSAPP}?text=" + Uri.encode(message())))) { vm.notify(it) }
                }, Modifier.fillMaxWidth(), kind = BtnKind.PAY, icon = Icons.Default.Chat)
                BigButton(tr(L("Call Account Manager", "अकाउंट मैनेजर को कॉल करें")), {
                    open(ctx, Intent(Intent.ACTION_DIAL, Uri.parse("tel:${BrandConfig.ACCOUNT_MANAGER_CALL}"))) { vm.notify(it) }
                }, Modifier.fillMaxWidth(), kind = BtnKind.INFO, icon = Icons.Default.Call)
                Text("WhatsApp: ${BrandConfig.ACCOUNT_MANAGER_WHATSAPP_DISPLAY}\n${tr(L("Call", "कॉल"))}: ${BrandConfig.ACCOUNT_MANAGER_CALL_DISPLAY}", style = MaterialTheme.typography.bodyMedium, color = TxColors.Muted)
            }

            SectionCard(title = tr(L("2. Enter activation key", "2. एक्टिवेशन की डालें"))) {
                Text(tr(L("Tap Paste after copying the key (or the whole WhatsApp message).", "की (या पूरा WhatsApp मैसेज) कॉपी करके Paste दबाएँ।")), style = MaterialTheme.typography.bodyLarge)
                TxField(keyText, { keyText = it }, tr(L("Activation key (starts with TLX1)", "एक्टिवेशन की (TLX1 से शुरू)")), singleLine = false, maxLen = 4000)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    BigButton(tr(L("Paste", "पेस्ट")), { clipboard.getText()?.text?.let { keyText = it } }, Modifier.weight(1f), kind = BtnKind.NEUTRAL, icon = Icons.Default.ContentPaste)
                    BigButton(tr(L("Activate", "चालू करें")), { vm.activate(keyText) { keyText = "" } }, Modifier.weight(1f), kind = BtnKind.PAY, icon = Icons.Default.Verified, enabled = keyText.isNotBlank(), loading = busy)
                }
            }

            if (BuildConfig.DEBUG) {
                SectionCard(title = "Test tools (debug build only)") {
                    Text("Moves license time forward to check reminders and expiry. Real bills keep the real time.", color = TxColors.Muted)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        BigButton("+1 day", { vm.debugShift(1) }, Modifier.weight(1f), kind = BtnKind.NEUTRAL, height = 52.dp)
                        BigButton("+7 days", { vm.debugShift(7) }, Modifier.weight(1f), kind = BtnKind.NEUTRAL, height = 52.dp)
                    }
                }
            }
            Text("Tellex POS v${BuildConfig.VERSION_NAME}  •  ${tr(L("Your data always stays on this device and keeps working for reports and backup.", "आपका डेटा हमेशा इसी डिवाइस पर रहता है, रिपोर्ट और बैकअप हमेशा चलते हैं।"))}", style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
        }
    }

    if (confirmTime) ConfirmDialog(
        title = tr(L("Is the time correct now?", "क्या समय अब सही है?")),
        message = tr(L("Check the date and time at the top of the phone. Continue only if they are correct — new bills will use this time.", "फ़ोन के ऊपर तारीख और समय देखें। सही हों तभी जारी रखें — नए बिल इसी समय से बनेंगे।")),
        confirmText = tr(L("Yes, continue", "हाँ, जारी रखें")),
        onConfirm = { confirmTime = false; vm.acceptTime() }, onDismiss = { confirmTime = false },
    )

    activated?.let { k ->
        AlertDialog(
            onDismissRequest = { vm.activated.value = null },
            icon = { Icon(Icons.Default.Verified, null, tint = TxColors.Pay, modifier = Modifier.size(48.dp)) },
            title = { Text(tr(L("Tellex POS is activated", "Tellex POS चालू हो गया"))) },
            text = {
                Text(
                    tr(k.plan.label) + " — " + (k.expiryDate?.let { tr(L("valid till %s", "%s तक मान्य"), it.nice()) } ?: tr(L("no end date", "कोई अंतिम तारीख नहीं"))),
                    style = MaterialTheme.typography.titleMedium,
                )
            },
            confirmButton = { BigButton(tr(T.ok), { vm.activated.value = null; nav.popBackStack() }, height = 52.dp) },
        )
    }
}

@Composable
private fun StatusCard(s: LicenseStatus) {
    val good = s.kind == LicenseKind.ACTIVE && !s.urgent
    val color = when {
        s.urgent -> TxColors.Danger
        good -> TxColors.Pay
        else -> TxColors.Running
    }
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(if (good) Icons.Default.WorkspacePremium else if (s.urgent) Icons.Default.ErrorOutline else Icons.Default.AccessTime, null, tint = color, modifier = Modifier.size(40.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(tr(licenseHeadline(s)), style = MaterialTheme.typography.titleLarge, color = color)
                s.key?.let { k -> if (!s.clockBack) Text(tr(k.plan.label), style = MaterialTheme.typography.bodyLarge, color = TxColors.Muted) }
            }
        }
        val note = when {
            s.clockBack -> null
            s.kind == LicenseKind.TRIAL -> L("All features are open during the trial. After it ends, billing needs an activation key. Your data stays safe.", "ट्रायल में सभी फ़ीचर चालू हैं। ट्रायल के बाद बिलिंग के लिए एक्टिवेशन की चाहिए। आपका डेटा सुरक्षित रहता है।")
            s.kind == LicenseKind.EXPIRED -> L("New orders and bills are paused (a day that is already open can finish its service). Reports, old bills, End Day and backup always work.", "नए ऑर्डर और बिल रुके हैं (पहले से खुला दिन अपनी सर्विस पूरी कर सकता है)। रिपोर्ट, पुराने बिल, दिन बंद और बैकअप हमेशा चलते हैं।")
            s.kind == LicenseKind.GRACE -> L("Billing still works for a few days. Renew now to avoid a pause.", "कुछ दिन बिलिंग चलती रहेगी। रुकावट से बचने के लिए अभी रिन्यू करें।")
            s.kind == LicenseKind.ACTIVE && !s.lifetime && s.daysLeft < BrandConfig.REMIND_DAYS -> L("Renew before the end date to keep billing without a break. The new period starts after the current one ends.", "बिना रुकावट बिलिंग के लिए अंतिम तारीख से पहले रिन्यू करें। नया समय मौजूदा प्लान खत्म होने के बाद शुरू होगा।")
            else -> null
        }
        note?.let { Text(tr(it), style = MaterialTheme.typography.bodyLarge) }
    }
}

private fun open(ctx: Context, intent: Intent, onFail: (L) -> Unit) {
    try { ctx.startActivity(intent) } catch (e: ActivityNotFoundException) {
        onFail(L("No app found for this on the device.", "इस डिवाइस पर इसके लिए कोई ऐप नहीं मिला।"))
    }
}

