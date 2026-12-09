package com.tellex.pos.ui.cloud

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.tellex.pos.core.BrandConfig
import com.tellex.pos.core.L
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.cloudproto.OutletDto
import com.tellex.pos.data.db.SyncState
import com.tellex.pos.data.repo.BackupRepository
import com.tellex.pos.data.repo.CloudRepository
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ConfirmDialog
import com.tellex.pos.ui.components.FormColumn
import com.tellex.pos.ui.components.InfoRow
import com.tellex.pos.ui.components.ListRow
import com.tellex.pos.ui.components.SectionCard
import com.tellex.pos.ui.components.StatusPill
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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

enum class CloudStep { SERVER, CODE, OUTLET, PIN, WORKING, DONE }

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class CloudViewModel @Inject constructor(
    private val repo: CloudRepository,
    private val backup: BackupRepository,
    events: AppEvents,
) : BaseViewModel(events) {
    val state: StateFlow<SyncState?> = repo.state.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val pending: StateFlow<Int> = state.flatMapLatest { s -> if (s?.enabled == true) repo.pending(s.confirmedSeq) else flowOf(0) }.stateIn(viewModelScope, SharingStarted.Eagerly, 0)
    val status = repo.status
    val step = MutableStateFlow(CloudStep.SERVER)
    val outlets = MutableStateFlow<List<OutletDto>>(emptyList())
    val takeoverFor = MutableStateFlow<Pair<OutletDto, String>?>(null)
    val restoreFor = MutableStateFlow<OutletDto?>(null)
    val progress = MutableStateFlow(0)
    var restoring = false

    fun sendCode(server: String, phone: String) = launchSafe {
        val r = repo.requestOtp(server, phone)
        step.value = CloudStep.CODE
        if (r.testCode != null) events.info(L("Test code: ${r.testCode}", "टेस्ट कोड: ${r.testCode}"))
    }

    fun verify(phone: String, code: String, name: String) = launchSafe {
        outlets.value = repo.verify(phone, code, name).outlets.filter { it.role == "OWNER" }
        step.value = CloudStep.OUTLET
    }

    fun newOutlet(name: String) = launchSafe { outlets.value = outlets.value + repo.createOutlet(name) }

    fun connect(o: OutletDto, takeover: Boolean = false) = launchSafe {
        try {
            repo.connect(o.id, takeover)
            step.value = CloudStep.DONE
            events.info(L("Cloud is on. Uploading in the background.", "क्लाउड चालू है। पीछे से अपलोड हो रहा है।"))
        } catch (e: CloudRepository.HasDevice) { takeoverFor.value = o to (e.message ?: "") }
    }

    fun restore(o: OutletDto, pin: String) = launchSafe {
        step.value = CloudStep.WORKING
        try {
            repo.restore(o.id, pin) { progress.value = it }
            step.value = CloudStep.DONE
            backup.restartApp()
        } catch (e: Exception) { step.value = CloudStep.PIN; throw e }
    }

    fun disconnect() = launchSafe { repo.disconnect(); step.value = CloudStep.SERVER; events.info(L("Cloud is off. Data already in the cloud stays there.", "क्लाउड बंद है। क्लाउड का डेटा वहीं रहेगा।")) }
    fun syncNow() = repo.syncNow()
}

/** More → Cloud & owner app. */
@Composable
fun CloudScreen(nav: NavHostController, vm: CloudViewModel = hiltViewModel()) {
    val s by vm.state.collectAsState()
    val pending by vm.pending.collectAsState()
    val status by vm.status.collectAsState()
    var confirmOff by remember { mutableStateOf(false) }
    var confirmRestore by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Cloud & owner app", "क्लाउड और मालिक ऐप")), onBack = { nav.popBackStack() })
        val st = s
        if (st?.enabled == true) FormColumn {
            SectionCard(title = st.outletName) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    when {
                        status.running -> StatusPill(tr(L("Uploading…", "अपलोड हो रहा है…")), TxColors.Info, TxColors.InfoSoft)
                        st.lastError.isNotBlank() -> StatusPill(tr(L("Waiting to retry", "दोबारा कोशिश बाकी")), TxColors.Running, TxColors.RunningSoft)
                        pending == 0 && st.backfillDone -> StatusPill(tr(L("All saved in cloud", "सब क्लाउड में सेव")), TxColors.Pay, TxColors.PaySoft)
                        else -> StatusPill(tr(L("Will upload", "अपलोड होगा")), TxColors.Running, TxColors.RunningSoft)
                    }
                }
                InfoRow(tr(L("Changes waiting", "बाकी बदलाव")), if (!st.backfillDone) tr(L("first full upload", "पहला पूरा अपलोड")) else pending.toString())
                InfoRow(tr(L("Last upload", "आख़िरी अपलोड")), if (st.lastPushAt > 0) TimeUtil.dateTime(st.lastPushAt) else "—")
                if (st.lastError.isNotBlank()) Text(st.lastError, color = TxColors.Danger)
                Text(tr(L("Billing never waits for the cloud. With no internet, bills are saved here and uploaded later.", "बिलिंग कभी क्लाउड का इंतज़ार नहीं करती। इंटरनेट न हो तो बिल यहीं सेव होकर बाद में अपलोड होंगे।")),
                    style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                BigButton(tr(L("Upload now", "अभी अपलोड करें")), { vm.syncNow() }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, height = 52.dp)
            }
            SectionCard(title = tr(L("Owner app", "मालिक ऐप"))) {
                Text(tr(L("Open %s on any phone or laptop and sign in with your mobile number to see sales and reports.", "किसी भी फ़ोन या लैपटॉप पर %s खोलें और मोबाइल नंबर से साइन इन करके बिक्री और रिपोर्ट देखें।"), st.cloudUrl))
            }
            BigButton(tr(L("Turn cloud off", "क्लाउड बंद करें")), { confirmOff = true }, Modifier.fillMaxWidth(), kind = BtnKind.DANGER, height = 56.dp)
        } else if (st?.lastError?.isNotBlank() == true && st.outletName.isNotBlank()) FormColumn {
            SectionCard { Text(st.lastError, color = TxColors.Danger) }
            CloudFlow(vm, restoreMode = false) { }
        } else FormColumn {
            SectionCard {
                Text(tr(L("Keep a copy of every bill in the cloud, see sales from your phone, and get everything back on a new device.",
                    "हर बिल की कॉपी क्लाउड में रखें, फ़ोन से बिक्री देखें, और नए डिवाइस पर सब वापस पाएँ।")))
            }
            CloudFlow(vm, restoreMode = confirmRestore) { }
            if (!confirmRestore) BigButton(tr(L("Restore this device from the cloud instead", "इसके बजाय इस डिवाइस को क्लाउड से रिस्टोर करें")), { confirmRestore = true }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, height = 52.dp)
            else Text(tr(L("Restore replaces ALL data on this device with the cloud copy.", "रिस्टोर इस डिवाइस का पूरा डेटा क्लाउड की कॉपी से बदल देगा।")), color = TxColors.Danger)
        }
    }
    if (confirmOff) ConfirmDialog(tr(L("Turn cloud off?", "क्लाउड बंद करें?")), tr(L("Uploads stop. Data already in the cloud stays. You can turn it on again later.", "अपलोड बंद होगा। क्लाउड का डेटा रहेगा। बाद में फिर चालू कर सकते हैं।")),
        tr(L("Turn off", "बंद करें")), { confirmOff = false; vm.disconnect() }, { confirmOff = false }, danger = true)
}

/** Sign in → choose outlet → connect (or restore). Used in More → Cloud and on the first-run setup screen. */
@Composable
fun CloudFlow(vm: CloudViewModel, restoreMode: Boolean, onCancel: (() -> Unit)?) {
    val step by vm.step.collectAsState()
    val outlets by vm.outlets.collectAsState()
    val busy by vm.busy.collectAsState()
    val takeover by vm.takeoverFor.collectAsState()
    val restoreFor by vm.restoreFor.collectAsState()
    val progress by vm.progress.collectAsState()
    val st by vm.state.collectAsState()
    var server by remember { mutableStateOf(st?.cloudUrl?.ifBlank { null } ?: BrandConfig.CLOUD_URL) }
    var phone by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var newName by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var pin2 by remember { mutableStateOf("") }
    when (step) {
        CloudStep.SERVER -> SectionCard(title = tr(L("Sign in with the owner's mobile", "मालिक के मोबाइल से साइन इन"))) {
            TxField(server, { server = it.trim() }, tr(L("Cloud address", "क्लाउड का पता")), keyboard = KeyboardType.Uri, maxLen = 120, placeholder = "https://")
            TxField(phone, { phone = it.filter(Char::isDigit).take(10) }, tr(L("Owner mobile number", "मालिक का मोबाइल नंबर")), keyboard = KeyboardType.Phone)
            BigButton(tr(L("Send code", "कोड भेजें")), { vm.sendCode(server, phone) }, Modifier.fillMaxWidth(), enabled = phone.length == 10 && server.isNotBlank(), loading = busy, height = 56.dp)
            onCancel?.let { BigButton(tr(L("Back", "वापस")), it, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, height = 52.dp) }
        }
        CloudStep.CODE -> SectionCard(title = tr(L("Enter the code sent to %s", "%s पर भेजा कोड लिखें"), phone)) {
            TxField(code, { code = it.filter(Char::isDigit).take(6) }, tr(L("6-digit code", "6 अंकों का कोड")), keyboard = KeyboardType.NumberPassword)
            TxField(name, { name = it }, tr(L("Your name (first time only)", "आपका नाम (सिर्फ़ पहली बार)")), maxLen = 60)
            BigButton(tr(L("Verify", "जाँचें")), { vm.verify(phone, code, name) }, Modifier.fillMaxWidth(), enabled = code.length == 6, loading = busy, height = 56.dp)
            BigButton(tr(L("Change number", "नंबर बदलें")), { vm.step.value = CloudStep.SERVER; code = "" }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, height = 52.dp)
        }
        CloudStep.OUTLET -> SectionCard(title = tr(L("Choose the outlet", "आउटलेट चुनें"))) {
            if (outlets.isEmpty()) Text(tr(L("No outlets yet on this number.", "इस नंबर पर अभी कोई आउटलेट नहीं।")), color = TxColors.Muted)
            outlets.forEach { o ->
                ListRow(o.name, sub = o.mainDevice?.let { tr(L("Main device: %s", "मुख्य डिवाइस: %s"), it) }, onClick = { if (restoreMode) { vm.restoreFor.value = o; vm.step.value = CloudStep.PIN } else vm.connect(o) })
            }
            if (!restoreMode) {
                TxField(newName, { newName = it }, tr(L("New outlet name", "नए आउटलेट का नाम")), maxLen = 80)
                BigButton(tr(L("Add outlet", "आउटलेट जोड़ें")), { vm.newOutlet(newName); newName = "" }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, enabled = newName.trim().length >= 2, loading = busy, height = 52.dp)
            }
        }
        CloudStep.PIN -> SectionCard(title = tr(L("Restore %s", "%s रिस्टोर करें"), restoreFor?.name ?: "")) {
            Text(tr(L("PINs are never stored in the cloud. Choose a new 6-digit owner PIN. Set staff PINs again later in Staff & PINs.",
                "PIN कभी क्लाउड में नहीं रखे जाते। नया 6 अंकों का मालिक PIN चुनें। स्टाफ़ के PIN बाद में स्टाफ़ और PIN में दोबारा सेट करें।")), style = MaterialTheme.typography.bodySmall)
            TxField(pin, { pin = it.filter(Char::isDigit).take(6) }, tr(L("New owner PIN", "नया मालिक PIN")), keyboard = KeyboardType.NumberPassword)
            TxField(pin2, { pin2 = it.filter(Char::isDigit).take(6) }, tr(L("PIN again", "PIN दोबारा")), keyboard = KeyboardType.NumberPassword,
                error = if (pin2.length == 6 && pin != pin2) tr(L("PINs do not match", "PIN मेल नहीं खाते")) else null)
            BigButton(tr(L("Restore now", "अभी रिस्टोर करें")), { restoreFor?.let { vm.restore(it, pin) } }, Modifier.fillMaxWidth(), kind = BtnKind.DANGER, enabled = pin.length == 6 && pin == pin2, loading = busy, height = 56.dp)
        }
        CloudStep.WORKING -> SectionCard { Text(tr(L("Downloading… %d rows", "डाउनलोड हो रहा है… %d पंक्तियाँ"), progress)) }
        CloudStep.DONE -> SectionCard { Text(tr(L("Done.", "हो गया।"))) }
    }
    takeover?.let { (o, msg) ->
        ConfirmDialog(tr(L("Make this the main device?", "इसे मुख्य डिवाइस बनाएँ?")), msg + "\n\n" + tr(L("The other device will stop uploading. Only one device can be the main device of an outlet.",
            "दूसरा डिवाइस अपलोड बंद कर देगा। एक आउटलेट का एक ही मुख्य डिवाइस हो सकता है।")), tr(L("Yes, use this device", "हाँ, यह डिवाइस")),
            { vm.takeoverFor.value = null; vm.connect(o, takeover = true) }, { vm.takeoverFor.value = null }, danger = true)
    }
}

/** First-run: restore a whole restaurant from the cloud instead of setting up from scratch. */
@Composable
fun CloudRestoreSetup(onCancel: () -> Unit, vm: CloudViewModel = hiltViewModel()) {
    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Restore from cloud", "क्लाउड से रिस्टोर")), onBack = onCancel)
        FormColumn { CloudFlow(vm, restoreMode = true, onCancel = onCancel) }
    }
}
