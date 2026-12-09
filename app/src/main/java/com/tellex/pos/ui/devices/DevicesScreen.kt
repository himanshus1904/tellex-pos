package com.tellex.pos.ui.devices

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavHostController
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.tellex.pos.core.L
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.DeviceKind
import com.tellex.pos.data.db.PairedDevice
import com.tellex.pos.data.repo.SettingsRepository
import com.tellex.pos.sync.LanPrefs
import com.tellex.pos.sync.PosServerService
import com.tellex.pos.sync.server.DeviceAuth
import com.tellex.pos.sync.server.LanServer
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ConfirmDialog
import com.tellex.pos.ui.components.FormColumn
import com.tellex.pos.ui.components.ListRow
import com.tellex.pos.ui.components.SectionCard
import com.tellex.pos.ui.components.StatusPill
import com.tellex.pos.ui.components.SwitchRow
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import java.net.Inet4Address
import java.net.NetworkInterface
import javax.inject.Inject

/** This device's addresses on the restaurant network (WiFi first). */
fun lanAddresses(): List<String> = runCatching {
    NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .sortedBy { if (it.name.startsWith("wlan")) 0 else if (it.name.startsWith("eth")) 1 else 2 }
        .flatMap { i -> i.inetAddresses.toList().filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }.map { it.hostAddress!! } }
        .distinct()
}.getOrDefault(emptyList())

fun qrBitmap(data: String, size: Int = 512): Bitmap {
    val m = QRCodeWriter().encode(data, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.CHARACTER_SET to "UTF-8"))
    val px = IntArray(size * size) { i -> if (m.get(i % size, i / size)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
    return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
}

@HiltViewModel
class DevicesViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val prefs: LanPrefs,
    private val server: LanServer,
    private val deviceAuth: DeviceAuth,
    settings: SettingsRepository,
    db: AppDatabase,
    events: AppEvents,
) : BaseViewModel(events) {
    val enabled = MutableStateFlow(prefs.serverEnabled)
    val running = server.running
    val connections = server.connections
    val devices = db.devices().activeFlow().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val pairing = deviceAuth.pairing
    val paired = deviceAuth.paired
    val profile = settings.profile.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val ips = MutableStateFlow(lanAddresses())
    val boxId get() = prefs.boxId

    fun setEnabled(on: Boolean) {
        prefs.serverEnabled = on; enabled.value = on
        if (on) PosServerService.start(ctx) else PosServerService.stop(ctx)
        ips.value = lanAddresses()
    }

    fun startPairing() = launchSafe { ips.value = lanAddresses(); deviceAuth.startPairing() }
    fun cancelPairing() = deviceAuth.cancelPairing()
    fun revoke(d: PairedDevice) = launchSafe { deviceAuth.revoke(d.id); events.info(L("${d.name} can no longer connect.", "${d.name} अब नहीं जुड़ सकता।")) }
}

private enum class AddKind { BROWSER, WAITER }

@Composable
fun DevicesScreen(nav: NavHostController, vm: DevicesViewModel = hiltViewModel()) {
    val ctx = LocalContext.current
    val enabled by vm.enabled.collectAsState()
    val running by vm.running.collectAsState()
    val connections by vm.connections.collectAsState()
    val devices by vm.devices.collectAsState()
    val ips by vm.ips.collectAsState()
    var adding by remember { mutableStateOf<AddKind?>(null) }
    var revoke by remember { mutableStateOf<PairedDevice?>(null) }
    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val url = ips.firstOrNull()?.let { "http://$it:${LanServer.PORT}" }

    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Devices & screens", "डिवाइस और स्क्रीन")), onBack = { nav.popBackStack() })
        FormColumn {
            SectionCard {
                SwitchRow(tr(L("Share with other devices on WiFi", "WiFi पर दूसरे डिवाइस से जोड़ें")), enabled, { on ->
                    if (on && Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                        notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
                    vm.setEnabled(on)
                }, sub = tr(L("Counter computer, kitchen TV and waiter phones connect to this device. Works without internet.", "काउंटर कंप्यूटर, किचन TV और वेटर फ़ोन इस डिवाइस से जुड़ते हैं। इंटरनेट के बिना चलता है।")))
                if (enabled) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        StatusPill(if (running) tr(L("ON", "चालू")) else tr(L("Starting…", "शुरू हो रहा है…")), if (running) TxColors.Pay else TxColors.Running, if (running) TxColors.PaySoft else TxColors.RunningSoft)
                        Text(tr(L("$connections connected now", "अभी $connections जुड़े हैं")), color = TxColors.Muted)
                    }
                    if (url == null) Text(tr(L("This device is not on WiFi. Connect it to the restaurant WiFi.", "यह डिवाइस WiFi पर नहीं है। रेस्टोरेंट के WiFi से जोड़ें।")), color = TxColors.Danger, style = MaterialTheme.typography.titleSmall)
                    else {
                        Text(tr(L("On the counter computer or TV, open this address in Chrome / Edge:", "काउंटर कंप्यूटर या TV पर Chrome / Edge में यह पता खोलें:")), style = MaterialTheme.typography.bodyLarge)
                        Text(url, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 19.sp, color = TxColors.BrandDark, maxLines = 1, softWrap = false,
                            modifier = Modifier.fillMaxWidth().background(TxColors.Paper, MaterialTheme.shapes.medium).padding(12.dp))
                    }
                }
            }
            if (enabled) {
                SectionCard(title = tr(L("Add a device", "डिवाइस जोड़ें"))) {
                    BigButton(tr(L("Computer / TV screen", "कंप्यूटर / TV स्क्रीन")), { adding = AddKind.BROWSER; vm.startPairing() }, Modifier.fillMaxWidth(), kind = BtnKind.INFO, icon = Icons.Default.Computer)
                    BigButton(tr(L("Waiter phone", "वेटर फ़ोन")), { adding = AddKind.WAITER; vm.startPairing() }, Modifier.fillMaxWidth(), kind = BtnKind.INFO, icon = Icons.Default.PhoneAndroid)
                }
                SectionCard(title = tr(L("Connected devices", "जुड़े हुए डिवाइस"))) {
                    if (devices.isEmpty()) Text(tr(L("No devices yet.", "अभी कोई डिवाइस नहीं।")), color = TxColors.Muted)
                    devices.forEach { d ->
                        ListRow(
                            d.name,
                            listOf(
                                tr(if (d.kind == DeviceKind.WAITER_APP) L("Waiter phone", "वेटर फ़ोन") else L("Browser", "ब्राउज़र")),
                                if (d.lastSeenAt > 0) tr(L("last seen %s", "आखिरी बार %s"), TimeUtil.dateTime(d.lastSeenAt)) else tr(L("not used yet", "अभी इस्तेमाल नहीं")),
                                d.lastIp,
                            ).filter { it.isNotBlank() }.joinToString(" • "),
                            leading = { Icon(if (d.kind == DeviceKind.WAITER_APP) Icons.Default.PhoneAndroid else Icons.Default.Computer, null, tint = TxColors.Brand) },
                            trailing = { BigButton(tr(L("Remove", "हटाएँ")), { revoke = d }, kind = BtnKind.DANGER, height = 44.dp) },
                        )
                    }
                }
                SectionCard(title = tr(L("Tips", "सुझाव"))) {
                    Text(tr(L("• Keep this device plugged in and on the same WiFi as the other devices.\n• Use a separate WiFi (guest network) for customers.\n• If screens disconnect when this device sleeps, set its battery to 'Unrestricted'.",
                        "• इस डिवाइस को चार्जिंग पर और बाकी डिवाइस वाले WiFi पर रखें।\n• ग्राहकों के लिए अलग WiFi (गेस्ट नेटवर्क) रखें।\n• अगर यह डिवाइस सोने पर स्क्रीन कट जाती हैं, तो इसकी बैटरी 'Unrestricted' करें।")), style = MaterialTheme.typography.bodyLarge)
                    BigButton(tr(L("Open battery settings", "बैटरी सेटिंग खोलें")), {
                        runCatching { ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                    }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, height = 52.dp)
                }
            }
        }
    }

    adding?.let { kind -> PairingDialog(vm, kind, ips.firstOrNull()) { vm.cancelPairing(); adding = null } }
    revoke?.let { d ->
        ConfirmDialog(tr(L("Remove ${d.name}?", "${d.name} हटाएँ?")), tr(L("It will be disconnected and must be added again to use it.", "यह कट जाएगा और इस्तेमाल के लिए दोबारा जोड़ना होगा।")), tr(L("Remove", "हटाएँ")),
            { vm.revoke(d); revoke = null }, { revoke = null }, danger = true)
    }
}

@Composable
private fun PairingDialog(vm: DevicesViewModel, kind: AddKind, ip: String?, onClose: () -> Unit) {
    val p by vm.pairing.collectAsState()
    val pairedCount by vm.paired.collectAsState()
    val start = remember { pairedCount }
    val profile by vm.profile.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(1000); now = System.currentTimeMillis() } }
    LaunchedEffect(pairedCount) { if (pairedCount != start) onClose() }
    val left = ((p?.expiresAt ?: 0) - now).coerceAtLeast(0) / 1000
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(tr(if (kind == AddKind.WAITER) L("Add a waiter phone", "वेटर फ़ोन जोड़ें") else L("Add a computer / TV", "कंप्यूटर / TV जोड़ें"))) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val pr = p
                if (pr == null || left == 0L || ip == null) {
                    Text(tr(L("The code has expired or was used.", "कोड खत्म हो गया या इस्तेमाल हो चुका।")), color = TxColors.Danger)
                    BigButton(tr(L("New code", "नया कोड")), { vm.startPairing() }, height = 52.dp)
                } else {
                    val base = "http://$ip:${LanServer.PORT}"
                    val qr = if (kind == AddKind.WAITER)
                        "tellexpos://pair?h=$ip&p=${LanServer.PORT}&s=${pr.qrSecret}&b=${vm.boxId}&n=${android.net.Uri.encode(profile?.name.orEmpty())}"
                    else "$base/?pair=${pr.qrSecret}"
                    val bmp = remember(qr) { qrBitmap(qr).asImageBitmap() }
                    Text(tr(if (kind == AddKind.WAITER) L("In the Tellex app on the waiter phone choose 'Waiter phone' and scan this:", "वेटर फ़ोन के Tellex ऐप में 'वेटर फ़ोन' चुनें और इसे स्कैन करें:")
                    else L("Scan with a phone/tablet camera, or on a computer open the address below and type the code.", "फ़ोन/टैबलेट कैमरे से स्कैन करें, या कंप्यूटर पर नीचे का पता खोलकर कोड डालें।")), textAlign = TextAlign.Center)
                    Image(bmp, null, Modifier.size(220.dp))
                    Text(base, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 17.sp, maxLines = 1, softWrap = false)
                    Text(tr(L("Code", "कोड")), color = TxColors.Muted)
                    Text(pr.code.chunked(3).joinToString(" "), fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 40.sp, letterSpacing = 4.sp, color = TxColors.BrandDark)
                    Text(tr(L("Valid for %d:%02d", "%d:%02d तक मान्य"), left / 60, left % 60), color = TxColors.Muted)
                }
            }
        },
        confirmButton = { BigButton(tr(T.close), onClose, kind = BtnKind.NEUTRAL, height = 52.dp) },
    )
}
