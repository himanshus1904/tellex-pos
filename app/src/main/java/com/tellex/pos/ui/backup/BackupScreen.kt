package com.tellex.pos.ui.backup

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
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
import androidx.navigation.NavHostController
import com.tellex.pos.core.L
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.repo.BackupRepository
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
import com.tellex.pos.ui.reports.DateRange
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import javax.inject.Inject

@HiltViewModel
class BackupViewModel @Inject constructor(private val repo: BackupRepository, val session: Session, events: AppEvents) : BaseViewModel(events) {
    val last = MutableStateFlow(repo.lastBackupAt())
    val hasAuto = MutableStateFlow(repo.hasAutoPassword())
    fun name() = repo.suggestedName()
    fun backup(uri: Uri, pw: String) = launchSafe { repo.backupTo(uri, pw); last.value = repo.lastBackupAt(); events.info(L("Backup saved", "बैकअप सेव हुआ")) }
    val restored = MutableStateFlow<BackupRepository.BackupInfo?>(null)
    fun restore(uri: Uri, pw: String) = launchSafe { restored.value = repo.restoreFrom(uri, pw) }
    fun restart() = repo.restartApp()
    fun setAuto(pw: String) = launchSafe { repo.setAutoPassword(pw); hasAuto.value = true; events.info(L("Daily backup is ON", "रोज़ का बैकअप चालू")) }
    fun purge(before: Long, uri: Uri, pw: String) = launchSafe { val n = repo.purgeBefore(before, uri, pw); events.info(L("$n old bills removed (backup saved first)", "$n पुराने बिल हटाए (पहले बैकअप सेव हुआ)")) }
}

@Composable
fun BackupScreen(nav: NavHostController, vm: BackupViewModel = hiltViewModel()) {
    val last by vm.last.collectAsState()
    val hasAuto by vm.hasAuto.collectAsState()
    val busy by vm.busy.collectAsState()
    var pw by remember { mutableStateOf("") }
    var autoPw by remember { mutableStateOf("") }
    var pendingRestore by remember { mutableStateOf<Uri?>(null) }
    var confirmText by remember { mutableStateOf("") }
    var purgeMonths by remember { mutableStateOf("12") }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri -> if (uri != null) vm.backup(uri, pw) }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> pendingRestore = uri }
    val purgeCreate = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) vm.purge(TimeUtil.startOfDay(TimeUtil.today().minusMonths(purgeMonths.toLongOrNull() ?: 12)), uri, pw)
    }
    val isOwner = vm.session.can(Perm.COMPANY_SETTINGS)
    val restored by vm.restored.collectAsState()
    if (!isOwner) {
        Column(Modifier.fillMaxSize()) {
            TxTopBar(tr(L("Backup & restore", "बैकअप और रिस्टोर")), onBack = { nav.popBackStack() })
            FormColumn { SectionCard { Text(tr(L("Backups contain all your business data, so only the owner can take or restore them.", "बैकअप में पूरा बिज़नेस डेटा होता है, इसलिए सिर्फ़ मालिक ही बैकअप ले या रिस्टोर कर सकते हैं।")), style = MaterialTheme.typography.titleMedium) } }
        }
        return
    }
    restored?.let { info ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = {},
            title = { Text(tr(L("Restore complete", "रिस्टोर पूरा"))) },
            text = { Text(tr(L("%s — %d bills restored. The app will now restart.", "%s — %d बिल रिस्टोर हुए। ऐप अब फिर से शुरू होगा।"), info.restaurant, info.bills.toInt())) },
            confirmButton = { BigButton(tr(T.ok), { vm.restart() }, height = 52.dp) },
        )
    }

    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Backup & restore", "बैकअप और रिस्टोर")), onBack = { nav.popBackStack() })
        FormColumn {
            SectionCard(title = tr(L("Backup now", "अभी बैकअप लें"))) {
                Text(if (last > 0) tr(L("Last backup: %s", "पिछला बैकअप: %s"), TimeUtil.dateTime(last)) else tr(L("No backup taken yet!", "अभी तक कोई बैकअप नहीं!")), color = if (last > 0) TxColors.Muted else TxColors.Danger, style = MaterialTheme.typography.titleSmall)
                Text(tr(L("Save the backup to Google Drive or a pen drive. Keep the password safe — without it the backup cannot be opened.", "बैकअप Google Drive या पेन ड्राइव में सेव करें। पासवर्ड सुरक्षित रखें — इसके बिना बैकअप नहीं खुलेगा।")), style = MaterialTheme.typography.bodyMedium)
                TxField(pw, { pw = it }, tr(L("Backup password (min 6)", "बैकअप पासवर्ड (कम से कम 6)")), keyboard = KeyboardType.Password, maxLen = 64)
                BigButton(tr(L("Save backup file", "बैकअप फ़ाइल सेव करें")), { create.launch(vm.name()) }, Modifier.fillMaxWidth(), enabled = pw.length >= BackupRepository.MIN_PASSWORD, loading = busy, height = 64.dp)
            }
            SectionCard(title = tr(L("Automatic daily backup", "अपने आप रोज़ का बैकअप"))) {
                Text(if (hasAuto) tr(L("ON — a backup is saved on this device every time you End Day (last 7 kept).", "चालू — हर बार दिन बंद करने पर इस डिवाइस पर बैकअप (आखिरी 7 रखे जाते हैं)।")) else tr(L("OFF — set a password to turn on.", "बंद — चालू करने के लिए पासवर्ड सेट करें।")), color = if (hasAuto) TxColors.Pay else TxColors.Running)
                TxField(autoPw, { autoPw = it }, tr(L("Auto-backup password", "ऑटो-बैकअप पासवर्ड")), keyboard = KeyboardType.Password, maxLen = 64)
                BigButton(tr(L("Turn on / change", "चालू करें / बदलें")), { vm.setAuto(autoPw); autoPw = "" }, Modifier.fillMaxWidth(), kind = BtnKind.INFO, enabled = autoPw.length >= BackupRepository.MIN_PASSWORD)
            }
            if (isOwner) {
                SectionCard(title = tr(L("Restore from backup (owner)", "बैकअप से रिस्टोर (मालिक)"))) {
                    Text(tr(L("This REPLACES all current data with the backup. A safety copy of current data is saved first.", "यह मौजूदा सारा डेटा बैकअप से बदल देगा। पहले मौजूदा डेटा की सुरक्षा कॉपी सेव होगी।")), color = TxColors.Danger)
                    TxField(pw, { pw = it }, tr(L("Password of that backup", "उस बैकअप का पासवर्ड")), keyboard = KeyboardType.Password, maxLen = 64)
                    BigButton(tr(L("Choose backup file", "बैकअप फ़ाइल चुनें")), { open.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth(), kind = BtnKind.DANGER, enabled = pw.length >= BackupRepository.MIN_PASSWORD, loading = busy)
                }
                SectionCard(title = tr(L("Purge old data (owner)", "पुराना डेटा हटाएँ (मालिक)"))) {
                    Text(tr(L("Removes closed bills and orders older than the chosen months to keep the app fast. A backup is taken first. Accounts ledger is kept.", "ऐप तेज़ रखने के लिए चुने महीनों से पुराने बंद बिल और ऑर्डर हटाता है। पहले बैकअप लिया जाता है। खाता बही रखी जाती है।")), style = MaterialTheme.typography.bodyMedium)
                    TxField(purgeMonths, { purgeMonths = it.filter(Char::isDigit).take(2) }, tr(L("Older than (months, min 3)", "इससे पुराना (महीने, कम से कम 3)")), keyboard = KeyboardType.Number)
                    BigButton(tr(L("Backup & purge", "बैकअप और हटाएँ")), { purgeCreate.launch(vm.name()) }, Modifier.fillMaxWidth(), kind = BtnKind.DANGER, enabled = pw.length >= BackupRepository.MIN_PASSWORD && (purgeMonths.toIntOrNull() ?: 0) >= 3, loading = busy)
                }
            }
        }
    }
    pendingRestore?.let { uri ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingRestore = null },
            title = { Text(tr(L("Replace all data?", "सारा डेटा बदलें?"))) },
            text = { Column { Text(tr(L("Type RESTORE to confirm.", "पुष्टि के लिए RESTORE लिखें।"))); TxField(confirmText, { confirmText = it.uppercase() }, "RESTORE", maxLen = 10) } },
            confirmButton = { BigButton(tr(L("Restore", "रिस्टोर")), { vm.restore(uri, pw); pendingRestore = null; confirmText = "" }, kind = BtnKind.DANGER, enabled = confirmText == "RESTORE", height = 52.dp) },
            dismissButton = { BigButton(tr(T.close), { pendingRestore = null }, kind = BtnKind.NEUTRAL, height = 52.dp) },
        )
    }
}

@Suppress("unused") private val keep = DateRange::class
