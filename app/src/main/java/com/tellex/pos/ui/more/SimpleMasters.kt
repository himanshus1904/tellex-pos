package com.tellex.pos.ui.more

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavHostController
import com.tellex.pos.core.L
import com.tellex.pos.data.db.Category
import com.tellex.pos.data.db.DeliveryPerson
import com.tellex.pos.data.db.DiningTable
import com.tellex.pos.data.db.Kitchen
import com.tellex.pos.data.db.Printer
import com.tellex.pos.data.db.PrinterType
import com.tellex.pos.core.Role
import com.tellex.pos.data.db.TableArea
import com.tellex.pos.data.db.User
import com.tellex.pos.core.label
import com.tellex.pos.print.Transports
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BarAction
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ChoiceRow
import com.tellex.pos.ui.components.Dropdown
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.ListRow
import com.tellex.pos.ui.components.SectionCard
import com.tellex.pos.ui.components.StatusPill
import com.tellex.pos.ui.components.SwitchRow
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr

@Composable
private fun EditDialog(title: String, onDismiss: () -> Unit, onSave: () -> Unit, saveEnabled: Boolean = true, busy: Boolean = false, content: @Composable () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() } },
        confirmButton = { BigButton(tr(T.save), onSave, enabled = saveEnabled, loading = busy, height = 52.dp) },
        dismissButton = { BigButton(tr(T.close), onDismiss, kind = BtnKind.NEUTRAL, height = 52.dp) },
    )
}

@Composable
private fun ActivePill(active: Boolean) { if (!active) StatusPill(tr(T.inactive), TxColors.Danger, TxColors.BrandSoft) }

@Composable
private fun MasterList(title: String, nav: NavHostController, onAdd: () -> Unit, empty: Boolean, content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit) {
    Column(Modifier.fillMaxSize()) {
        TxTopBar(title, onBack = { nav.popBackStack() }) { BarAction(tr(T.add), Icons.Default.Add, onAdd) }
        if (empty) EmptyState(tr(L("Nothing added yet", "अभी कुछ नहीं जोड़ा")), action = { BigButton(tr(T.add), onAdd, icon = Icons.Default.Add) })
        else LazyColumn(contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
fun CategoriesScreen(nav: NavHostController, vm: MastersViewModel = hiltViewModel()) {
    val list by vm.categories.collectAsState()
    val kitchens by vm.kitchens.collectAsState()
    val busy by vm.busy.collectAsState()
    var edit by remember { mutableStateOf<Category?>(null) }
    MasterList(tr(L("Categories", "कैटेगरी")), nav, { edit = Category(name = "", sortOrder = list.size + 1) }, list.isEmpty()) {
        items(list, key = { it.id }) { c -> ListRow(c.name, listOfNotNull(c.nameHi.takeIf { it.isNotBlank() }, kitchens.firstOrNull { it.id == c.kitchenId }?.name).joinToString(" • "), trailing = { ActivePill(c.active) }, onClick = { edit = c }) }
    }
    edit?.let { c ->
        var name by remember(c) { mutableStateOf(c.name) }; var hi by remember(c) { mutableStateOf(c.nameHi) }
        var k by remember(c) { mutableStateOf(c.kitchenId) }; var sort by remember(c) { mutableStateOf(c.sortOrder.toString()) }; var active by remember(c) { mutableStateOf(c.active) }
        EditDialog(tr(L("Category", "कैटेगरी")), { edit = null }, { vm.saveCategory(c.copy(name = name, nameHi = hi, kitchenId = k, sortOrder = sort.toIntOrNull() ?: 0, active = active)) { edit = null } }, name.isNotBlank(), busy) {
            TxField(name, { name = it }, tr(T.name), maxLen = 40)
            TxField(hi, { hi = it }, tr(T.nameHindi), maxLen = 40)
            Dropdown(tr(L("Kitchen for KOT", "KOT के लिए किचन")), listOf<Pair<Long?, String>>(null to tr(T.none)) + kitchens.map { it.id to it.name }, k, { k = it })
            TxField(sort, { sort = it.filter(Char::isDigit).take(3) }, tr(L("Display order", "दिखाने का क्रम")), keyboard = KeyboardType.Number)
            SwitchRow(tr(T.active), active, { active = it })
        }
    }
}

@Composable
fun KitchensScreen(nav: NavHostController, vm: MastersViewModel = hiltViewModel()) {
    val list by vm.kitchens.collectAsState()
    val printers by vm.printers.collectAsState()
    val busy by vm.busy.collectAsState()
    var edit by remember { mutableStateOf<Kitchen?>(null) }
    MasterList(tr(L("Kitchens / sections", "किचन / सेक्शन")), nav, { edit = Kitchen(name = "", sortOrder = list.size + 1) }, list.isEmpty()) {
        item { Text(tr(L("Each kitchen can have its own KOT printer. Items go to the kitchen of their category.", "हर किचन का अपना KOT प्रिंटर हो सकता है। आइटम अपनी कैटेगरी के किचन में जाते हैं।")), color = TxColors.Muted) }
        items(list, key = { it.id }) { k -> ListRow(k.name, printers.firstOrNull { it.id == k.printerId }?.name ?: tr(L("Bill printer", "बिल प्रिंटर")), trailing = { ActivePill(k.active) }, onClick = { edit = k }) }
    }
    edit?.let { k ->
        var name by remember(k) { mutableStateOf(k.name) }; var p by remember(k) { mutableStateOf(k.printerId) }; var active by remember(k) { mutableStateOf(k.active) }
        var printKot by remember(k) { mutableStateOf(k.printKot) }; var onScreen by remember(k) { mutableStateOf(k.showOnScreen) }
        EditDialog(tr(L("Kitchen", "किचन")), { edit = null }, { vm.saveKitchen(k.copy(name = name, printerId = p, active = active, printKot = printKot, showOnScreen = onScreen)) { edit = null } }, name.isNotBlank() && (printKot || onScreen), busy) {
            TxField(name, { name = it }, tr(T.name), maxLen = 30)
            Dropdown(tr(L("KOT printer", "KOT प्रिंटर")), listOf<Pair<Long?, String>>(null to tr(L("Use bill printer", "बिल प्रिंटर इस्तेमाल करें"))) + printers.map { it.id to it.name }, p, { p = it })
            SwitchRow(tr(L("Print KOT", "KOT प्रिंट करें")), printKot, { printKot = it })
            SwitchRow(tr(L("Show on kitchen screen", "किचन स्क्रीन पर दिखाएँ")), onScreen, { onScreen = it }, sub = tr(L("Any TV or computer browser can be the kitchen screen. Keep at least one of the two on.", "कोई भी TV या कंप्यूटर ब्राउज़र किचन स्क्रीन बन सकता है। दोनों में से कम से कम एक चालू रखें।")))
            SwitchRow(tr(T.active), active, { active = it })
        }
    }
}

@Composable
fun TablesSetupScreen(nav: NavHostController, vm: MastersViewModel = hiltViewModel()) {
    val areas by vm.areas.collectAsState()
    val tables by vm.tables.collectAsState()
    val busy by vm.busy.collectAsState()
    var editArea by remember { mutableStateOf<TableArea?>(null) }
    var editTable by remember { mutableStateOf<DiningTable?>(null) }
    var bulkArea by remember { mutableStateOf<TableArea?>(null) }
    MasterList(tr(L("Tables & areas", "टेबल और एरिया")), nav, { editArea = TableArea(name = "", sortOrder = areas.size + 1) }, areas.isEmpty()) {
        areas.forEach { a ->
            item(key = "a${a.id}") {
                SectionCard(title = a.name + if (!a.active) " (${tr(T.inactive)})" else "") {
                    val ts = tables.filter { it.areaId == a.id }
                    Text(ts.joinToString("  ") { it.name + if (!it.active) "✕" else "" }.ifBlank { "—" }, style = MaterialTheme.typography.bodyLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        BigButton(tr(L("Add tables", "टेबल जोड़ें")), { bulkArea = a }, Modifier.weight(1f), kind = BtnKind.BRAND, height = 48.dp)
                        BigButton(tr(L("Rename area", "एरिया नाम बदलें")), { editArea = a }, Modifier.weight(1f), kind = BtnKind.NEUTRAL, height = 48.dp)
                    }
                    ts.forEach { t -> ListRow("${t.name} • ${t.capacity} ${tr(T.guests)}", trailing = { ActivePill(t.active) }, onClick = { editTable = t }) }
                }
            }
        }
    }
    editArea?.let { a ->
        var name by remember(a) { mutableStateOf(a.name) }; var active by remember(a) { mutableStateOf(a.active) }
        EditDialog(tr(L("Area (e.g. AC Hall, Garden)", "एरिया (जैसे AC हॉल, गार्डन)")), { editArea = null }, { vm.saveArea(a.copy(name = name, active = active)) { editArea = null } }, name.isNotBlank(), busy) {
            TxField(name, { name = it }, tr(T.name), maxLen = 30); SwitchRow(tr(T.active), active, { active = it })
        }
    }
    editTable?.let { t ->
        var name by remember(t) { mutableStateOf(t.name) }; var cap by remember(t) { mutableStateOf(t.capacity.toString()) }; var active by remember(t) { mutableStateOf(t.active) }
        var area by remember(t) { mutableStateOf(t.areaId) }
        EditDialog(tr(L("Table", "टेबल")), { editTable = null }, { vm.saveTable(t.copy(name = name, capacity = cap.toIntOrNull() ?: 4, active = active, areaId = area)) { editTable = null } }, name.isNotBlank(), busy) {
            TxField(name, { name = it }, tr(T.name), maxLen = 12)
            TxField(cap, { cap = it.filter(Char::isDigit).take(2) }, tr(L("Seats", "सीटें")), keyboard = KeyboardType.Number)
            Dropdown(tr(L("Area", "एरिया")), areas.map { it.id to it.name }, area, { area = it })
            SwitchRow(tr(T.active), active, { active = it })
        }
    }
    bulkArea?.let { a ->
        var prefix by remember { mutableStateOf(a.name.take(1).uppercase()) }; var from by remember { mutableStateOf((tables.count { it.areaId == a.id } + 1).toString()) }; var count by remember { mutableStateOf("5") }
        EditDialog(tr(L("Add tables to %s", "%s में टेबल जोड़ें"), a.name), { bulkArea = null }, { vm.addTables(a.id, prefix, from.toIntOrNull() ?: 1, count.toIntOrNull() ?: 0) { bulkArea = null } }, true, busy) {
            TxField(prefix, { prefix = it.take(4) }, tr(L("Name prefix (e.g. T, G, AC)", "नाम की शुरुआत (जैसे T, G, AC)")))
            TxField(from, { from = it.filter(Char::isDigit).take(3) }, tr(L("Start number", "शुरुआती नंबर")), keyboard = KeyboardType.Number)
            TxField(count, { count = it.filter(Char::isDigit).take(3) }, tr(L("How many", "कितनी")), keyboard = KeyboardType.Number)
            Text("→ $prefix${from}, $prefix${(from.toIntOrNull() ?: 1) + 1}, …", color = TxColors.Muted)
        }
    }
}

@Composable
fun StaffScreen(nav: NavHostController, vm: MastersViewModel = hiltViewModel()) {
    val list by vm.users.collectAsState()
    val busy by vm.busy.collectAsState()
    var edit by remember { mutableStateOf<User?>(null) }
    var isNew by remember { mutableStateOf(false) }
    MasterList(tr(L("Staff & PINs", "स्टाफ और PIN")), nav, { isNew = true; edit = User(name = "", role = Role.CASHIER, pinHash = "", pinSalt = "", createdAt = 0) }, list.isEmpty()) {
        items(list, key = { it.id }) { u -> ListRow(u.name, "${tr(u.role.label())}${if (u.phone.isNotBlank()) " • " + u.phone else ""}", trailing = { ActivePill(u.active) }, onClick = { isNew = false; edit = u }) }
    }
    edit?.let { u ->
        var name by remember(u) { mutableStateOf(u.name) }; var phone by remember(u) { mutableStateOf(u.phone) }
        var role by remember(u) { mutableStateOf(u.role) }; var pin by remember(u) { mutableStateOf("") }; var active by remember(u) { mutableStateOf(u.active) }
        val len = com.tellex.pos.data.repo.AuthRepository.pinLength(role)
        EditDialog(if (isNew) tr(L("New staff", "नया स्टाफ")) else u.name, { edit = null }, {
            vm.saveUser(if (isNew) null else u.id, name, phone, role, pin.ifBlank { null }, active) { edit = null }
        }, name.isNotBlank() && (pin.isEmpty() || pin.length == len) && (!isNew || pin.length == len), busy) {
            TxField(name, { name = it }, tr(T.name), maxLen = 40)
            TxField(phone, { phone = it.filter(Char::isDigit).take(10) }, tr(T.mobile), keyboard = KeyboardType.Phone)
            if (u.role != Role.OWNER) ChoiceRow(listOf(Role.ADMIN, Role.CASHIER, Role.WAITER).map { it to tr(it.label()) }, role, { role = it; pin = "" })
            TxField(pin, { pin = it.filter(Char::isDigit).take(len) }, if (isNew) tr(L("PIN (%d digits)", "PIN (%d अंक)"), len) else tr(L("New PIN (leave blank to keep)", "नया PIN (खाली = पुराना रहेगा)")), keyboard = KeyboardType.NumberPassword)
            if (u.role != Role.OWNER) SwitchRow(tr(L("Can log in (active)", "लॉग इन कर सकते हैं (चालू)")), active, { active = it })
            Text(tr(L("Manager: everything except company/GST and restore.\nCashier: orders, billing, day start/end, customers, expenses.\nWaiter: take orders and send KOT only.",
                "मैनेजर: कंपनी/GST और रिस्टोर छोड़कर सब।\nकैशियर: ऑर्डर, बिल, दिन शुरू/बंद, ग्राहक, खर्च।\nवेटर: सिर्फ़ ऑर्डर और KOT।")), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
        }
    }
}

@Composable
fun DeliveryPersonsScreen(nav: NavHostController, vm: MastersViewModel = hiltViewModel()) {
    val list by vm.deliveryPersons.collectAsState()
    val busy by vm.busy.collectAsState()
    var edit by remember { mutableStateOf<DeliveryPerson?>(null) }
    MasterList(tr(L("Delivery persons", "डिलीवरी बॉय")), nav, { edit = DeliveryPerson(name = "") }, list.isEmpty()) {
        items(list, key = { it.id }) { d -> ListRow(d.name, d.phone, trailing = { ActivePill(d.active) }, onClick = { edit = d }) }
    }
    edit?.let { d ->
        var name by remember(d) { mutableStateOf(d.name) }; var phone by remember(d) { mutableStateOf(d.phone) }; var active by remember(d) { mutableStateOf(d.active) }
        EditDialog(tr(L("Delivery person", "डिलीवरी बॉय")), { edit = null }, { vm.saveDelivery(d.copy(name = name, phone = phone, active = active)) { edit = null } }, name.isNotBlank(), busy) {
            TxField(name, { name = it }, tr(T.name), maxLen = 40)
            TxField(phone, { phone = it.filter(Char::isDigit).take(10) }, tr(T.mobile), keyboard = KeyboardType.Phone)
            SwitchRow(tr(T.active), active, { active = it })
        }
    }
}

@Composable
fun PrintersScreen(nav: NavHostController, vm: MastersViewModel = hiltViewModel()) {
    val list by vm.printers.collectAsState()
    val failed by vm.failedPrints.collectAsState()
    val busy by vm.busy.collectAsState()
    val ctx = LocalContext.current
    var edit by remember { mutableStateOf<Printer?>(null) }
    var btTick by remember { mutableStateOf(0) }
    val perm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { btTick++ }
    MasterList(tr(L("Printers", "प्रिंटर")), nav, { edit = Printer(name = "", type = PrinterType.BLUETOOTH, address = "", isBillPrinter = list.none { it.isBillPrinter }) }, list.isEmpty() && failed.isEmpty()) {
        if (failed.isNotEmpty()) item {
            SectionCard(title = tr(L("%d prints failed", "%d प्रिंट नहीं हुए"), failed.size)) {
                failed.take(5).forEach { j -> Text("${j.title}: ${j.lastError}", color = TxColors.Danger) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BigButton(tr(T.retry), { vm.retryFailed() }, Modifier.weight(1f), height = 48.dp)
                    BigButton(tr(L("Clear", "हटाएँ")), { failed.forEach { vm.discardFailed(it.id) } }, Modifier.weight(1f), kind = BtnKind.DANGER, height = 48.dp)
                }
            }
        }
        items(list, key = { it.id }) { p ->
            ListRow(p.name, "${p.type.name} • ${p.address} • ${p.paperWidthMm}mm", trailing = {
                Column { if (p.isBillPrinter) StatusPill(tr(L("Bill", "बिल")), TxColors.Pay, TxColors.PaySoft); ActivePill(p.active) }
            }, onClick = { edit = p })
        }
    }
    edit?.let { p ->
        var name by remember(p) { mutableStateOf(p.name) }; var type by remember(p) { mutableStateOf(p.type) }
        var address by remember(p) { mutableStateOf(p.address) }; var port by remember(p) { mutableStateOf(p.port.toString()) }
        var width by remember(p) { mutableStateOf(p.paperWidthMm) }; var bill by remember(p) { mutableStateOf(p.isBillPrinter) }; var active by remember(p) { mutableStateOf(p.active) }
        val draft = p.copy(name = name.ifBlank { "Printer" }, type = type, address = address, port = port.toIntOrNull() ?: 9100, paperWidthMm = width, isBillPrinter = bill, active = active)
        EditDialog(tr(L("Printer", "प्रिंटर")), { edit = null }, { vm.savePrinter(draft) { edit = null } }, name.isNotBlank() && address.isNotBlank(), busy) {
            TxField(name, { name = it }, tr(T.name), maxLen = 30, placeholder = "Counter / Kitchen")
            ChoiceRow(listOf(PrinterType.BLUETOOTH to "Bluetooth", PrinterType.NETWORK to "WiFi / LAN"), type, { type = it; address = "" })
            if (type == PrinterType.BLUETOOTH) {
                if (!Transports.hasBtPermission(ctx)) {
                    BigButton(tr(L("Allow Bluetooth", "ब्लूटूथ की अनुमति दें")), { if (Build.VERSION.SDK_INT >= 31) perm.launch(Manifest.permission.BLUETOOTH_CONNECT) }, Modifier.fillMaxWidth(), kind = BtnKind.INFO, height = 52.dp)
                } else {
                    val paired = remember(btTick) { Transports.pairedDevices(ctx) }
                    if (paired.isEmpty()) Text(tr(L("No paired printers. Pair the printer in phone Settings → Bluetooth first (PIN is usually 0000 or 1234).", "कोई पेयर प्रिंटर नहीं। पहले फ़ोन सेटिंग → ब्लूटूथ में प्रिंटर पेयर करें (PIN आमतौर पर 0000 या 1234)।")), color = TxColors.Danger)
                    Dropdown(tr(L("Paired printer", "पेयर प्रिंटर")), paired.map { it.second to "${it.first} (${it.second})" }, address.takeIf { it.isNotBlank() }, { address = it; if (name.isBlank()) name = paired.firstOrNull { p2 -> p2.second == it }?.first ?: "" })
                }
            } else {
                TxField(address, { address = it.filter { c -> c.isDigit() || c == '.' }.take(15) }, tr(L("Printer IP address", "प्रिंटर का IP पता")), keyboard = KeyboardType.Decimal, placeholder = "192.168.1.100")
                TxField(port, { port = it.filter(Char::isDigit).take(5) }, "Port", keyboard = KeyboardType.Number)
            }
            ChoiceRow(listOf(58 to "58 mm (2 inch)", 80 to "80 mm (3 inch)"), width, { width = it })
            SwitchRow(tr(L("Use for bills", "बिल के लिए इस्तेमाल करें")), bill, { bill = it })
            SwitchRow(tr(T.active), active, { active = it })
            BigButton(tr(L("Print test page", "टेस्ट पेज प्रिंट करें")), { vm.testPrint(draft) }, Modifier.fillMaxWidth(), kind = BtnKind.INFO, enabled = address.isNotBlank(), loading = busy, height = 52.dp)
        }
    }
}

@Suppress("unused") private val pd = Modifier.padding(0.dp)
