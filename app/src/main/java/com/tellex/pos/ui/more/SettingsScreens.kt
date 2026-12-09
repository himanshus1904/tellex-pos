package com.tellex.pos.ui.more

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavHostController
import coil.compose.AsyncImage
import com.tellex.pos.core.Bps
import com.tellex.pos.core.L
import com.tellex.pos.core.Lang
import com.tellex.pos.core.Money
import com.tellex.pos.core.PosError
import com.tellex.pos.core.TaxMode
import com.tellex.pos.data.DevicePrefs
import com.tellex.pos.data.SecretBox
import com.tellex.pos.data.db.ChargeType
import com.tellex.pos.data.db.PosSettings
import com.tellex.pos.data.db.RestaurantProfile
import com.tellex.pos.data.repo.AuthRepository
import com.tellex.pos.data.repo.SettingsRepository
import com.tellex.pos.domain.Session
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.LocalLang
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ChoiceRow
import com.tellex.pos.ui.components.FormColumn
import com.tellex.pos.ui.components.MoneyField
import com.tellex.pos.ui.components.SectionCard
import com.tellex.pos.ui.components.SwitchRow
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @ApplicationContext private val ctx: android.content.Context,
    private val repo: SettingsRepository,
    private val auth: AuthRepository,
    private val prefs: DevicePrefs,
    val session: Session,
    events: AppEvents,
) : BaseViewModel(events) {
    val profile = repo.profile.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val pos = repo.pos.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    private val saved = L("Saved", "सेव हो गया")

    fun saveProfile(p: RestaurantProfile, done: () -> Unit) = launchSafe { repo.saveProfile(p); events.info(saved); done() }
    fun savePos(p: PosSettings, done: () -> Unit) = launchSafe { repo.savePos(p); events.info(saved); done() }
    fun setLang(l: Lang) { session.setLang(l); viewModelScope.launch { prefs.setLang(l) } }
    fun changePin(old: String, new: String, done: () -> Unit) = launchSafe { auth.changeOwnPin(old, new); events.info(L("PIN changed", "PIN बदल गया")); done() }

    fun saveLogo(uri: android.net.Uri): String? = try {
        val f = File(ctx.filesDir, "logo.png")
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            val bmp = android.graphics.BitmapFactory.decodeStream(input) ?: return null
            val scale = 500f / maxOf(bmp.width, bmp.height)
            val out = if (scale < 1) android.graphics.Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
            f.outputStream().use { out.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
        f.absolutePath
    } catch (e: Exception) { null }

}

@Composable
fun CompanyScreen(nav: NavHostController, vm: SettingsViewModel = hiltViewModel()) {
    val p0 by vm.profile.collectAsState()
    val busy by vm.busy.collectAsState()
    val p = p0 ?: return
    var name by remember(p) { mutableStateOf(p.name) }; var address by remember(p) { mutableStateOf(p.address) }
    var phone by remember(p) { mutableStateOf(p.phone) }; var email by remember(p) { mutableStateOf(p.email) }
    var gstin by remember(p) { mutableStateOf(p.gstin) }; var fssai by remember(p) { mutableStateOf(p.fssai) }
    var state by remember(p) { mutableStateOf(p.stateName) }; var currency by remember(p) { mutableStateOf(p.currencySymbol) }
    var footer by remember(p) { mutableStateOf(p.billFooter) }; var prefix by remember(p) { mutableStateOf(p.billPrefix) }
    var start by remember(p) { mutableStateOf(p.billStartNo.toString()) }; var mode by remember(p) { mutableStateOf(p.taxMode) }
    var incl by remember(p) { mutableStateOf(p.priceInclusive) }; var inter by remember(p) { mutableStateOf(p.interState) }
    var rate by remember(p) { mutableStateOf(Bps.format(p.defaultTaxBps).removeSuffix("%")) }; var round by remember(p) { mutableStateOf(p.roundOff) }
    var upi by remember(p) { mutableStateOf(p.upiId) }; var upiName by remember(p) { mutableStateOf(p.upiName) }; var upiQr by remember(p) { mutableStateOf(p.printUpiQrOnBill) }
    var logo by remember(p) { mutableStateOf(p.logoPath) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri -> if (uri != null) vm.saveLogo(uri)?.let { logo = it } }

    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Company, GST & bill", "कंपनी, GST और बिल")), onBack = { nav.popBackStack() })
        FormColumn {
            SectionCard(title = tr(L("Company profile", "कंपनी की जानकारी"))) {
                TxField(name, { name = it }, tr(L("Restaurant name", "रेस्टोरेंट का नाम")), maxLen = 80)
                TxField(address, { address = it }, tr(T.address), singleLine = false, maxLen = 200)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TxField(phone, { phone = it.filter(Char::isDigit).take(12) }, tr(L("Phone", "फ़ोन")), Modifier.weight(1f), keyboard = KeyboardType.Phone)
                    TxField(email, { email = it.trim() }, "Email", Modifier.weight(1f), keyboard = KeyboardType.Email, maxLen = 80)
                }
                TxField(state, { state = it }, tr(L("State", "राज्य")), maxLen = 30)
                TxField(fssai, { fssai = it.filter(Char::isDigit).take(14) }, "FSSAI", keyboard = KeyboardType.Number)
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (logo != null) AsyncImage(File(logo!!), null, Modifier.size(64.dp))
                    BigButton(tr(L("Choose logo for bill", "बिल के लिए लोगो चुनें")), { pick.launch("image/*") }, kind = BtnKind.NEUTRAL, height = 52.dp)
                    if (logo != null) BigButton(tr(T.delete), { logo = null }, kind = BtnKind.DANGER, height = 52.dp)
                }
            }
            SectionCard(title = "GST") {
                ChoiceRow(listOf(TaxMode.GST_REGULAR to tr(L("GST registered", "GST रजिस्टर्ड")), TaxMode.COMPOSITION to tr(L("Composition", "कंपोज़िशन")), TaxMode.NO_TAX to tr(L("No GST", "GST नहीं"))), mode, { mode = it })
                if (mode == TaxMode.GST_REGULAR) {
                    TxField(gstin, { gstin = it.uppercase().take(15) }, "GSTIN")
                    TxField(rate, { rate = it }, tr(L("Default GST %", "डिफ़ॉल्ट GST %")), keyboard = KeyboardType.Decimal, maxLen = 5)
                    SwitchRow(tr(L("Menu prices include GST", "मेनू कीमत में GST शामिल")), incl, { incl = it })
                    SwitchRow(tr(L("Inter-state supply (IGST instead of CGST+SGST)", "दूसरे राज्य में सप्लाई (CGST+SGST की जगह IGST)")), inter, { inter = it })
                }
                SwitchRow(tr(L("Round off bill total to nearest ₹1", "बिल राशि को नज़दीकी ₹1 तक राउंड करें")), round, { round = it })
            }
            SectionCard(title = tr(L("Bill settings", "बिल सेटिंग"))) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TxField(prefix, { prefix = it.take(10) }, tr(L("Bill no. prefix (e.g. A-)", "बिल नंबर प्रीफ़िक्स (जैसे A-)")), Modifier.weight(1f))
                    TxField(start, { start = it.filter(Char::isDigit).take(9) }, tr(L("Starting number", "शुरुआती नंबर")), Modifier.weight(1f), keyboard = KeyboardType.Number)
                }
                Text(tr(L("Starting number is used only before your very first bill (e.g. continuing from an old POS). Numbers then run without gaps and restart at 1 every April.", "शुरुआती नंबर सिर्फ़ पहले बिल से पहले लागू होता है (जैसे पुराने POS से आगे)। फिर नंबर बिना गैप चलते हैं और हर अप्रैल 1 से शुरू होते हैं।")), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                TxField(currency, { currency = it.take(3) }, tr(L("Currency symbol", "मुद्रा चिह्न")))
                TxField(footer, { footer = it }, tr(L("Bill footer message", "बिल के नीचे संदेश")), singleLine = false, maxLen = 150)
            }
            SectionCard(title = "UPI") {
                TxField(upi, { upi = it.trim() }, tr(L("UPI ID", "UPI ID")), placeholder = "shopname@okaxis", maxLen = 80)
                TxField(upiName, { upiName = it }, tr(L("Name shown in UPI app", "UPI ऐप में दिखने वाला नाम")), maxLen = 40)
                SwitchRow(tr(L("Print UPI QR on unpaid bills", "बकाया बिल पर UPI QR प्रिंट करें")), upiQr, { upiQr = it })
            }
            BigButton(tr(T.save), {
                vm.saveProfile(p.copy(
                    name = name, address = address, phone = phone, email = email, gstin = if (mode == TaxMode.GST_REGULAR) gstin else "", fssai = fssai, stateName = state,
                    logoPath = logo, currencySymbol = currency.ifBlank { "₹" }, billFooter = footer, billPrefix = prefix, billStartNo = start.toLongOrNull() ?: 1,
                    taxMode = mode, priceInclusive = incl, interState = inter, defaultTaxBps = if (mode == TaxMode.GST_REGULAR) Bps.parse(rate) ?: -1 else 0,
                    roundOff = round, upiId = upi, upiName = upiName, printUpiQrOnBill = upiQr,
                )) { nav.popBackStack() }
            }, Modifier.fillMaxWidth(), loading = busy, height = 64.dp)
        }
    }
}

@Composable
fun PosSettingsScreen(nav: NavHostController, vm: SettingsViewModel = hiltViewModel()) {
    val p0 by vm.pos.collectAsState()
    val busy by vm.busy.collectAsState()
    val p = p0 ?: return
    var pType by remember(p) { mutableStateOf(p.parcelChargeType) }
    var pVal by remember(p) { mutableStateOf(if (p.parcelChargeType == ChargeType.PERCENT) Bps.format(p.parcelChargeValue.toInt()).removeSuffix("%") else Money.toInput(p.parcelChargeValue)) }
    var dType by remember(p) { mutableStateOf(p.deliveryChargeType) }
    var dVal by remember(p) { mutableStateOf(if (p.deliveryChargeType == ChargeType.PERCENT) Bps.format(p.deliveryChargeValue.toInt()).removeSuffix("%") else Money.toInput(p.deliveryChargeValue)) }
    var disc by remember(p) { mutableStateOf(Bps.format(p.cashierMaxDiscountBps).removeSuffix("%")) }
    var idle by remember(p) { mutableStateOf(p.idleLockMinutes.toString()) }
    var autoKot by remember(p) { mutableStateOf(p.autoPrintKot) }; var autoBill by remember(p) { mutableStateOf(p.autoPrintBill) }
    var billCopies by remember(p) { mutableStateOf(p.billCopies) }; var kotCopies by remember(p) { mutableStateOf(p.kotCopies) }
    var block by remember(p) { mutableStateOf(p.blockOutOfStock) }; var ownerVoid by remember(p) { mutableStateOf(p.requireOwnerForAdminVoid) }
    var bonus by remember(p) { mutableStateOf(Bps.format(p.walletBonusBps).removeSuffix("%")) }
    var avgTarget by remember(p) { mutableStateOf(if (p.avgBillTarget > 0) Money.toInput(p.avgBillTarget) else "") }
    var discCap by remember(p) { mutableStateOf(Bps.format(p.discountCapBps).removeSuffix("%")) }

    fun chargeVal(t: ChargeType, v: String): Long = when (t) { ChargeType.NONE -> 0; ChargeType.FIXED -> Money.parse(v) ?: -1; ChargeType.PERCENT -> (Bps.parse(v) ?: -1).toLong() }

    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Billing rules & charges", "बिलिंग नियम और चार्ज")), onBack = { nav.popBackStack() })
        FormColumn {
            SectionCard(title = tr(L("Parcel / packing charge (takeaway, delivery, online)", "पार्सल / पैकिंग चार्ज (पार्सल, डिलीवरी, ऑनलाइन)"))) {
                ChoiceRow(listOf(ChargeType.NONE to tr(T.none), ChargeType.FIXED to "₹", ChargeType.PERCENT to "%"), pType, { pType = it; pVal = "" })
                if (pType != ChargeType.NONE) TxField(pVal, { pVal = it }, if (pType == ChargeType.FIXED) tr(T.amount) + " ₹" else "%", keyboard = KeyboardType.Decimal, maxLen = 8)
            }
            SectionCard(title = tr(L("Delivery charge (home delivery)", "डिलीवरी चार्ज (होम डिलीवरी)"))) {
                ChoiceRow(listOf(ChargeType.NONE to tr(T.none), ChargeType.FIXED to "₹", ChargeType.PERCENT to "%"), dType, { dType = it; dVal = "" })
                if (dType != ChargeType.NONE) TxField(dVal, { dVal = it }, if (dType == ChargeType.FIXED) tr(T.amount) + " ₹" else "%", keyboard = KeyboardType.Decimal, maxLen = 8)
            }
            SectionCard(title = tr(L("Controls", "नियंत्रण"))) {
                TxField(disc, { disc = it }, tr(L("Max discount % cashier can give without manager", "बिना मैनेजर के कैशियर अधिकतम छूट %")), keyboard = KeyboardType.Decimal, maxLen = 5)
                SwitchRow(tr(L("Only OWNER can cancel bills / delete KOTs", "बिल रद्द / KOT हटाना सिर्फ़ मालिक")), ownerVoid, { ownerVoid = it })
                SwitchRow(tr(L("Block ordering when stock is zero", "स्टॉक खत्म होने पर ऑर्डर रोकें")), block, { block = it })
                TxField(idle, { idle = it.filter(Char::isDigit).take(3) }, tr(L("Auto-lock after minutes of no use", "इतने मिनट बिना इस्तेमाल पर ऑटो-लॉक")), keyboard = KeyboardType.Number)
                TxField(bonus, { bonus = it }, tr(L("Wallet top-up bonus %", "वॉलेट टॉप-अप बोनस %")), keyboard = KeyboardType.Decimal, maxLen = 5)
            }
            SectionCard(title = tr(L("Dashboard goals", "डैशबोर्ड लक्ष्य"))) {
                TxField(avgTarget, { avgTarget = it }, tr(L("Average bill target ₹ (blank = none)", "औसत बिल लक्ष्य ₹ (खाली = नहीं)")), keyboard = KeyboardType.Decimal, maxLen = 9)
                TxField(discCap, { discCap = it }, tr(L("Warn when discounts go above % of sales", "छूट बिक्री के इतने % से ऊपर जाए तो चेतावनी")), keyboard = KeyboardType.Decimal, maxLen = 5)
            }
            SectionCard(title = tr(L("Printing", "प्रिंटिंग"))) {
                SwitchRow(tr(L("Print KOT automatically", "KOT अपने आप प्रिंट करें")), autoKot, { autoKot = it })
                SwitchRow(tr(L("Print bill automatically", "बिल अपने आप प्रिंट करें")), autoBill, { autoBill = it })
                Text(tr(L("Bill copies", "बिल कॉपी")), style = MaterialTheme.typography.titleSmall); ChoiceRow(listOf(1 to "1", 2 to "2", 3 to "3"), billCopies, { billCopies = it })
                Text(tr(L("KOT copies", "KOT कॉपी")), style = MaterialTheme.typography.titleSmall); ChoiceRow(listOf(1 to "1", 2 to "2", 3 to "3"), kotCopies, { kotCopies = it })
            }
            BigButton(tr(T.save), {
                val pv = chargeVal(pType, pVal); val dv = chargeVal(dType, dVal)
                vm.savePos(p.copy(
                    parcelChargeType = pType, parcelChargeValue = pv, deliveryChargeType = dType, deliveryChargeValue = dv,
                    cashierMaxDiscountBps = Bps.parse(disc) ?: -1, idleLockMinutes = idle.toIntOrNull() ?: 0, autoPrintKot = autoKot, autoPrintBill = autoBill,
                    billCopies = billCopies, kotCopies = kotCopies, blockOutOfStock = block, requireOwnerForAdminVoid = ownerVoid, walletBonusBps = Bps.parse(bonus) ?: 0,
                    avgBillTarget = if (avgTarget.isBlank()) 0 else Money.parse(avgTarget) ?: -1, discountCapBps = if (discCap.isBlank()) 0 else Bps.parse(discCap) ?: -1,
                )) { nav.popBackStack() }
            }, Modifier.fillMaxWidth(), loading = busy, height = 64.dp)
        }
    }
}

@Composable
fun LanguageScreen(nav: NavHostController, vm: SettingsViewModel = hiltViewModel()) {
    val lang = LocalLang.current
    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Language", "भाषा")), onBack = { nav.popBackStack() })
        FormColumn {
            SectionCard {
                BigButton("English", { vm.setLang(Lang.EN) }, Modifier.fillMaxWidth(), kind = if (lang == Lang.EN) BtnKind.BRAND else BtnKind.NEUTRAL, height = 72.dp)
                BigButton("हिंदी", { vm.setLang(Lang.HI) }, Modifier.fillMaxWidth(), kind = if (lang == Lang.HI) BtnKind.BRAND else BtnKind.NEUTRAL, height = 72.dp)
                Text(tr(L("Bills and KOTs print in English; Hindi item names also print on KOT.", "बिल और KOT अंग्रेज़ी में प्रिंट होते हैं; KOT पर हिंदी नाम भी छपते हैं।")), color = TxColors.Muted)
            }
        }
    }
}

@Composable
fun ChangePinScreen(nav: NavHostController, vm: SettingsViewModel = hiltViewModel()) {
    val user by vm.session.user.collectAsState()
    val busy by vm.busy.collectAsState()
    val len = user?.let { AuthRepository.pinLength(it.role) } ?: 4
    var old by remember { mutableStateOf("") }; var new1 by remember { mutableStateOf("") }; var new2 by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Change my PIN", "मेरा PIN बदलें")), onBack = { nav.popBackStack() })
        FormColumn {
            SectionCard {
                TxField(old, { old = it.filter(Char::isDigit).take(len) }, tr(L("Current PIN", "मौजूदा PIN")), keyboard = KeyboardType.NumberPassword)
                TxField(new1, { new1 = it.filter(Char::isDigit).take(len) }, tr(L("New PIN (%d digits)", "नया PIN (%d अंक)"), len), keyboard = KeyboardType.NumberPassword)
                TxField(new2, { new2 = it.filter(Char::isDigit).take(len) }, tr(L("New PIN again", "नया PIN दोबारा")), keyboard = KeyboardType.NumberPassword, error = if (new2.length == len && new1 != new2) tr(L("PINs do not match", "PIN मेल नहीं खाते")) else null)
                BigButton(tr(T.save), { vm.changePin(old, new1) { nav.popBackStack() } }, Modifier.fillMaxWidth(), enabled = old.length == len && new1.length == len && new1 == new2, loading = busy)
            }
        }
    }
}

@Suppress("unused") private val h = Modifier.height(0.dp)
