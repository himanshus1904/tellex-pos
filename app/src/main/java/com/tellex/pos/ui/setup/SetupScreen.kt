package com.tellex.pos.ui.setup

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewModelScope
import com.tellex.pos.R
import com.tellex.pos.core.Bps
import com.tellex.pos.core.L
import com.tellex.pos.core.Lang
import com.tellex.pos.core.PinHasher
import com.tellex.pos.core.PosError
import com.tellex.pos.core.TaxMode
import com.tellex.pos.data.db.RestaurantProfile
import com.tellex.pos.data.repo.AuthRepository
import com.tellex.pos.data.repo.MasterRepository
import com.tellex.pos.data.repo.SettingsRepository
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.LocalLang
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ChoiceRow
import com.tellex.pos.ui.components.FormColumn
import com.tellex.pos.ui.components.PinPad
import com.tellex.pos.ui.components.SectionCard
import com.tellex.pos.ui.components.SwitchRow
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import javax.inject.Inject

@HiltViewModel
class SetupViewModel @Inject constructor(
    private val auth: AuthRepository,
    private val settings: SettingsRepository,
    private val masters: MasterRepository,
    events: AppEvents,
) : BaseViewModel(events) {
    val recovery = MutableStateFlow<String?>(null)

    fun finish(profile: RestaurantProfile, owner: String, phone: String, pin: String, sampleMenu: Boolean, tables: Int) = launchSafe {
        settings.validateProfile(profile)
        val code = auth.completeSetup(profile, owner, phone, pin)
        masters.seedSample(sampleMenu, tables)
        recovery.value = code
    }
}

@Composable
fun SetupScreen(onDone: () -> Unit, onLang: (Lang) -> Unit, onRestore: () -> Unit = {}, vm: SetupViewModel = hiltViewModel()) {
    val lang = LocalLang.current
    var step by rememberSaveable { mutableIntStateOf(0) }
    var name by rememberSaveable { mutableStateOf("") }
    var address by rememberSaveable { mutableStateOf("") }
    var phone by rememberSaveable { mutableStateOf("") }
    var gstin by rememberSaveable { mutableStateOf("") }
    var fssai by rememberSaveable { mutableStateOf("") }
    var upi by rememberSaveable { mutableStateOf("") }
    var taxMode by rememberSaveable { mutableStateOf(TaxMode.GST_REGULAR) }
    var inclusive by rememberSaveable { mutableStateOf(false) }
    var rate by rememberSaveable { mutableStateOf("5") }
    var owner by rememberSaveable { mutableStateOf("") }
    var ownerPhone by rememberSaveable { mutableStateOf("") }
    var pin1 by rememberSaveable { mutableStateOf<String?>(null) }
    var pinError by remember { mutableStateOf<String?>(null) }
    var pinReset by remember { mutableIntStateOf(0) }
    var finalPin by rememberSaveable { mutableStateOf<String?>(null) }
    var sample by rememberSaveable { mutableStateOf(true) }
    var tables by rememberSaveable { mutableStateOf("10") }
    val recovery by vm.recovery.collectAsState()
    val busy by vm.busy.collectAsState()

    Column(Modifier.statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.drawable.tellex_logo), "Tellex", Modifier.height(52.dp).weight(1f).padding(end = 12.dp), contentScale = ContentScale.Fit, alignment = Alignment.CenterStart)
            ChoiceRow(listOf(Lang.EN to "English", Lang.HI to "हिंदी"), lang, onLang)
        }
        LinearProgressIndicator(progress = { (step + 1) / 5f }, Modifier.fillMaxWidth(), color = TxColors.Brand, trackColor = TxColors.Line)

        FormColumn {
            when {
                recovery != null -> {
                    SectionCard(title = tr(L("Setup complete!", "सेटअप पूरा हुआ!"))) {
                        Icon(Icons.Default.CheckCircle, null, Modifier.size(56.dp), tint = TxColors.Pay)
                        Text(tr(L("Write down this RECOVERY CODE and keep it safe. You need it if you forget the owner PIN. It will not be shown again.",
                            "यह रिकवरी कोड लिखकर सुरक्षित रखें। मालिक का PIN भूलने पर इसकी ज़रूरत होगी। यह दोबारा नहीं दिखेगा।")), style = MaterialTheme.typography.bodyLarge)
                        Text(recovery!!, style = MaterialTheme.typography.headlineMedium.copy(fontFamily = FontFamily.Monospace), color = TxColors.BrandDark)
                        Text(tr(L("Your ${com.tellex.pos.core.BrandConfig.TRIAL_DAYS}-day free trial starts now. All features are open.", "आपका ${com.tellex.pos.core.BrandConfig.TRIAL_DAYS} दिन का फ़्री ट्रायल अभी शुरू हो रहा है। सभी फ़ीचर चालू हैं।")), style = MaterialTheme.typography.titleSmall, color = TxColors.Pay)
                        BigButton(tr(L("I have written it down — Start", "मैंने लिख लिया — शुरू करें")), onDone, Modifier.fillMaxWidth())
                    }
                }
                step == 0 -> SectionCard(title = tr(L("Step 1 of 5: Your restaurant", "चरण 1/5: आपका रेस्टोरेंट"))) {
                    TxField(name, { name = it }, tr(L("Restaurant / shop name *", "रेस्टोरेंट / दुकान का नाम *")), maxLen = 80)
                    TxField(address, { address = it }, tr(T.address), singleLine = false, maxLen = 200)
                    TxField(phone, { phone = it.filter(Char::isDigit) }, tr(L("Phone", "फ़ोन")), keyboard = KeyboardType.Phone, maxLen = 12)
                    TxField(fssai, { fssai = it.filter(Char::isDigit) }, tr(L("FSSAI licence no. (optional)", "FSSAI लाइसेंस नंबर (वैकल्पिक)")), keyboard = KeyboardType.Number, maxLen = 14)
                    TxField(upi, { upi = it.trim() }, tr(L("UPI ID for QR payments (optional)", "QR भुगतान के लिए UPI ID (वैकल्पिक)")), placeholder = "shopname@okaxis", maxLen = 80)
                    BigButton(tr(T.next), { step = 1 }, Modifier.fillMaxWidth(), enabled = name.isNotBlank())
                    BigButton(tr(L("Already using Tellex Cloud? Restore from cloud", "पहले से Tellex क्लाउड पर हैं? क्लाउड से रिस्टोर करें")), onRestore, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, height = 52.dp)
                }
                step == 1 -> SectionCard(title = tr(L("Step 2 of 5: GST", "चरण 2/5: GST"))) {
                    ChoiceRow(
                        listOf(TaxMode.GST_REGULAR to tr(L("GST registered", "GST रजिस्टर्ड")), TaxMode.COMPOSITION to tr(L("Composition scheme", "कंपोज़िशन स्कीम")), TaxMode.NO_TAX to tr(L("No GST", "GST नहीं"))),
                        taxMode, { taxMode = it },
                    )
                    if (taxMode == TaxMode.GST_REGULAR) {
                        TxField(gstin, { gstin = it.uppercase() }, "GSTIN", maxLen = 15)
                        TxField(rate, { rate = it }, tr(L("Default GST % on food (usually 5)", "खाने पर डिफ़ॉल्ट GST % (आमतौर पर 5)")), keyboard = KeyboardType.Decimal, maxLen = 5)
                        SwitchRow(tr(L("Menu prices already include GST", "मेनू की कीमत में GST शामिल है")), inclusive, { inclusive = it })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        BigButton(tr(T.back), { step = 0 }, Modifier.weight(1f), kind = BtnKind.NEUTRAL)
                        BigButton(tr(T.next), { step = 2 }, Modifier.weight(1f))
                    }
                }
                step == 2 -> SectionCard(title = tr(L("Step 3 of 5: Owner", "चरण 3/5: मालिक"))) {
                    TxField(owner, { owner = it }, tr(L("Owner name *", "मालिक का नाम *")), maxLen = 60)
                    TxField(ownerPhone, { ownerPhone = it.filter(Char::isDigit) }, tr(T.mobile), keyboard = KeyboardType.Phone, maxLen = 10)
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        BigButton(tr(T.back), { step = 1 }, Modifier.weight(1f), kind = BtnKind.NEUTRAL)
                        BigButton(tr(T.next), { step = 3 }, Modifier.weight(1f), enabled = owner.isNotBlank())
                    }
                }
                step == 3 -> SectionCard(title = tr(L("Step 4 of 5: Owner PIN (6 digits)", "चरण 4/5: मालिक का PIN (6 अंक)"))) {
                    Text(
                        if (pin1 == null) tr(L("Choose a 6-digit PIN. Do not use 123456 or 111111.", "6 अंकों का PIN चुनें। 123456 या 111111 न रखें।"))
                        else tr(L("Enter the same PIN again", "वही PIN दोबारा डालें")),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        PinPad(6, error = pinError, resetKey = pinReset, onComplete = { p ->
                            if (pin1 == null) {
                                if (!PinHasher.isValidPin(p, 6)) { pinError = L("Too easy to guess. Choose another.", "बहुत आसान है। दूसरा चुनें।").get(lang); pinReset++ }
                                else { pin1 = p; pinError = null; pinReset++ }
                            } else if (p != pin1) { pin1 = null; pinError = L("PINs did not match. Start again.", "PIN मेल नहीं खाए। फिर से शुरू करें।").get(lang); pinReset++ }
                            else { finalPin = p; pinError = null; step = 4 }
                        })
                    }
                    BigButton(tr(T.back), { step = 2; pin1 = null }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL)
                }
                else -> SectionCard(title = tr(L("Step 5 of 5: Quick start", "चरण 5/5: जल्दी शुरुआत"))) {
                    TxField(tables, { tables = it.filter(Char::isDigit).take(3) }, tr(L("How many tables? (0 if none)", "कितनी टेबल हैं? (नहीं हैं तो 0)")), keyboard = KeyboardType.Number)
                    SwitchRow(tr(L("Add a sample Indian menu (you can edit or delete later)", "नमूना मेनू जोड़ें (बाद में बदल या हटा सकते हैं)")), sample, { sample = it })
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        BigButton(tr(T.back), { step = 3; pin1 = null }, Modifier.weight(1f), kind = BtnKind.NEUTRAL)
                        BigButton(tr(L("Finish setup", "सेटअप पूरा करें")), {
                            val bps = Bps.parse(rate) ?: 500
                            vm.finish(
                                RestaurantProfile(
                                    name = name.trim(), address = address.trim(), phone = phone, gstin = if (taxMode == TaxMode.GST_REGULAR) gstin.trim() else "",
                                    fssai = fssai, upiId = upi, upiName = name.trim(), taxMode = taxMode, priceInclusive = inclusive, defaultTaxBps = if (taxMode == TaxMode.GST_REGULAR) bps else 0,
                                ),
                                owner, ownerPhone, finalPin ?: "", sample, tables.toIntOrNull() ?: 0,
                            )
                        }, Modifier.weight(1f), loading = busy)
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}
