package com.tellex.pos.ui.register

import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.tellex.pos.R
import com.tellex.pos.cloudproto.DeviceKinds
import com.tellex.pos.core.L
import com.tellex.pos.core.Lang
import com.tellex.pos.core.PosError
import com.tellex.pos.device.DeviceStore
import com.tellex.pos.device.RegisterCode
import com.tellex.pos.net.Cloud
import com.tellex.pos.pos.CounterStore
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.LocalLang
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ChoiceRow
import com.tellex.pos.ui.components.CopyrightLine
import com.tellex.pos.ui.components.FormColumn
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
class RegisterViewModel @Inject constructor(private val cloud: Cloud, store: CounterStore, events: AppEvents) : BaseViewModel(events) {
    /** Offline bills still on this device from an earlier registration (they are sent once it is registered to the same outlet). */
    val unsent = store.queue

    fun register(c: RegisterCode, name: String) = launchSafe {
        if (c.code.length < 6) throw PosError(L("Enter the code shown in the website.", "वेबसाइट में दिखा कोड डालें।"))
        cloud.register(c, name.ifBlank { Build.MODEL ?: "Android" })
        events.info(L("Device added.", "डिवाइस जुड़ गया।"))
    }

    fun fromQr(text: String, name: String) {
        try { register(DeviceStore.parseQr(text), name) } catch (e: PosError) { events.error(e.msg) }
    }

    fun typed(server: String, code: String, name: String) {
        try { register(RegisterCode(DeviceStore.normalizeServer(server), DeviceStore.cleanCode(code)), name) } catch (e: PosError) { events.error(e.msg) }
    }
}

/**
 * First screen on a new device: scan the QR from the website (Devices → Add device), or type the server and code. The
 * code decides what this device is (counter or waiter phone) and which outlet it belongs to.
 */
@Composable
fun RegisterScreen(onLang: (Lang) -> Unit, vm: RegisterViewModel = hiltViewModel()) {
    val lang = LocalLang.current
    val busy by vm.busy.collectAsState()
    val unsent by vm.unsent.collectAsState()
    var name by rememberSaveable { mutableStateOf("") }
    var manual by rememberSaveable { mutableStateOf(false) }
    var server by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    val scan = androidx.activity.compose.rememberLauncherForActivityResult(ScanContract()) { r -> r.contents?.let { vm.fromQr(it, name) } }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.drawable.dinex_logo), "DineX", Modifier.height(52.dp).weight(1f), contentScale = ContentScale.Fit, alignment = Alignment.CenterStart)
            ChoiceRow(listOf(Lang.EN to "English", Lang.HI to "हिंदी"), lang, onLang)
        }
        FormColumn(Modifier.weight(1f)) {
            Text(tr(L("Add this device", "यह डिवाइस जोड़ें")), style = MaterialTheme.typography.headlineSmall)
            Text(
                tr(L("In the DineX website, open Devices → Add device, choose Counter or Waiter phone, and scan the QR code shown there.",
                    "डाइनएक्स वेबसाइट में डिवाइस → डिवाइस जोड़ें खोलें, काउंटर या वेटर फ़ोन चुनें, और वहाँ दिखा QR कोड स्कैन करें।")),
                style = MaterialTheme.typography.bodyLarge, color = TxColors.Muted,
            )
            if (unsent.isNotEmpty()) Text(
                tr(L("${unsent.size} bills made offline on this device were not sent yet. Add it again to the same outlet and they will be sent.",
                    "इस डिवाइस पर ऑफ़लाइन बने ${unsent.size} बिल अभी नहीं भेजे गए। इसे उसी आउटलेट में फिर से जोड़ें, वे भेज दिए जाएँगे।")),
                color = TxColors.Danger, style = MaterialTheme.typography.bodyLarge,
            )
            TxField(name, { name = it }, tr(L("Name for this device (e.g. Front counter)", "इस डिवाइस का नाम (जैसे फ़्रंट काउंटर)")), maxLen = 40)
            BigButton(tr(L("Scan QR code", "QR कोड स्कैन करें")), {
                scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setBeepEnabled(false).setOrientationLocked(false).setPrompt(""))
            }, Modifier.fillMaxWidth(), kind = BtnKind.BRAND, icon = Icons.Filled.QrCodeScanner, loading = busy)
            if (!manual) TextButton({ manual = true }) { Text(tr(L("Type the code instead", "इसके बजाय कोड टाइप करें"))) }
            else {
                Spacer(Modifier.height(4.dp))
                TxField(server, { server = it }, tr(L("Server address (shown under the QR)", "सर्वर पता (QR के नीचे लिखा)")), keyboard = KeyboardType.Uri, maxLen = 120)
                TxField(code, { code = it.uppercase() }, tr(L("Device code", "डिवाइस कोड")), maxLen = 12)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    BigButton(tr(L("Add device", "डिवाइस जोड़ें")), { vm.typed(server, code, name) }, Modifier.weight(1f), loading = busy,
                        enabled = server.isNotBlank() && code.isNotBlank())
                }
            }
        }
        CopyrightLine()
    }
}

/** Registered as something this app does not run (kitchen screen, display, print helper). */
@Composable
fun OtherKindScreen(kind: String, vm: OtherKindViewModel = hiltViewModel()) {
    val what = when (kind) {
        DeviceKinds.KITCHEN -> L("a kitchen screen", "किचन स्क्रीन")
        DeviceKinds.DISPLAY -> L("a customer display", "ग्राहक डिस्प्ले")
        DeviceKinds.PRINTER -> L("a Windows print helper", "Windows प्रिंट हेल्पर")
        else -> L("a browser counter", "ब्राउज़र काउंटर")
    }
    var confirm by rememberSaveable { mutableStateOf(false) }
    FormColumn(Modifier.statusBarsPadding()) {
        Text(tr(L("This code was for ${what.en}", "यह कोड ${what.hi} के लिए था")), style = MaterialTheme.typography.headlineSmall)
        Text(tr(L("Open it in a web browser instead. To use this device as a counter or waiter phone, make a new code in the website.",
            "इसे वेब ब्राउज़र में खोलें। इस डिवाइस को काउंटर या वेटर फ़ोन बनाने के लिए वेबसाइट में नया कोड बनाएँ।")),
            style = MaterialTheme.typography.bodyLarge, color = TxColors.Muted)
        BigButton(tr(L("Use another code", "दूसरा कोड इस्तेमाल करें")), { if (confirm) vm.forget() else confirm = true }, Modifier.fillMaxWidth(),
            kind = if (confirm) BtnKind.DANGER else BtnKind.NEUTRAL)
    }
}

@HiltViewModel
class OtherKindViewModel @Inject constructor(private val device: DeviceStore, events: AppEvents) : BaseViewModel(events) {
    fun forget() = device.clear()
}
