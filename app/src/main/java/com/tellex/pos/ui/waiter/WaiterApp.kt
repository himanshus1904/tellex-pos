package com.tellex.pos.ui.waiter

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.ShoppingBag
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.tellex.pos.R
import com.tellex.pos.core.L
import com.tellex.pos.core.Lang
import com.tellex.pos.core.Money
import com.tellex.pos.sync.server.ItemDto
import com.tellex.pos.sync.server.TableDto
import com.tellex.pos.sync.server.UserDto
import com.tellex.pos.ui.LocalLang
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BarAction
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ChoiceRow
import com.tellex.pos.ui.components.ConfirmDialog
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.FormColumn
import com.tellex.pos.ui.components.PinPad
import com.tellex.pos.ui.components.SectionCard
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.components.VegMark
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr

/** The whole app when this phone is set up as a waiter phone. */
@Composable
fun WaiterApp(onLang: (Lang) -> Unit, onMainDevice: () -> Unit, vm: WaiterViewModel = hiltViewModel()) {
    val stage by vm.stage.collectAsState()
    Column(Modifier.fillMaxSize()) {
        when (stage) {
            WStage.PAIR -> PairScreen(vm, onLang, onMainDevice)
            WStage.STAFF -> StaffScreen(vm, onLang)
            WStage.TABLES -> TablesScreen(vm)
            WStage.ORDER -> OrderScreen(vm)
        }
    }
}

@Composable
private fun OfflineBar(vm: WaiterViewModel) {
    val online by vm.online.collectAsState()
    if (!online) Row(Modifier.fillMaxWidth().background(TxColors.Danger).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Default.WifiOff, null, tint = Color.White)
        Spacer(Modifier.width(8.dp))
        Text(tr(L("Not connected to the main device — reconnecting…", "मुख्य डिवाइस से नहीं जुड़ा — फिर से जोड़ रहे हैं…")), color = Color.White, style = MaterialTheme.typography.titleSmall)
    }
}

@Composable
private fun PairScreen(vm: WaiterViewModel, onLang: (Lang) -> Unit, onMainDevice: () -> Unit) {
    val busy by vm.busy.collectAsState()
    val lang = LocalLang.current
    var name by rememberSaveable { mutableStateOf(vm.phoneName) }
    var host by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    val scan = androidx.activity.compose.rememberLauncherForActivityResult(ScanContract()) { r -> r.contents?.let { vm.pairFromQr(it, name) } }
    Column(Modifier.statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.drawable.tellex_logo), "Tellex", Modifier.height(48.dp).weight(1f), contentScale = ContentScale.Fit, alignment = Alignment.CenterStart)
            ChoiceRow(listOf(Lang.EN to "English", Lang.HI to "हिंदी"), lang, onLang)
        }
        FormColumn {
            SectionCard(title = tr(L("Connect to the main device", "मुख्य डिवाइस से जोड़ें"))) {
                Text(tr(L("On the main billing device open More → Devices & screens → Add device → Waiter phone. Then scan the QR code shown there.", "मुख्य बिलिंग डिवाइस पर More → डिवाइस और स्क्रीन → डिवाइस जोड़ें → वेटर फ़ोन खोलें। फिर वहाँ दिखा QR कोड स्कैन करें।")), style = MaterialTheme.typography.bodyLarge)
                TxField(name, { name = it }, tr(L("Name of this phone", "इस फ़ोन का नाम")), maxLen = 30)
                BigButton(tr(L("Scan QR code", "QR कोड स्कैन करें")), {
                    scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setBeepEnabled(false).setOrientationLocked(false).setPrompt(""))
                }, Modifier.fillMaxWidth(), icon = Icons.Default.QrCodeScanner, loading = busy, height = 64.dp)
            }
            SectionCard(title = tr(L("Or type it in", "या खुद लिखें"))) {
                TxField(host, { host = it.filter { c -> c.isDigit() || c == '.' } }, tr(L("Address (e.g. 192.168.1.20)", "पता (जैसे 192.168.1.20)")), keyboard = androidx.compose.ui.text.input.KeyboardType.Decimal, maxLen = 15)
                TxField(code, { code = it.filter(Char::isDigit).take(6) }, tr(L("6-digit code", "6 अंकों का कोड")), keyboard = androidx.compose.ui.text.input.KeyboardType.NumberPassword, maxLen = 6)
                BigButton(tr(L("Connect", "जोड़ें")), { vm.pair(host, 8686, code, name) }, Modifier.fillMaxWidth(), kind = BtnKind.INFO, enabled = host.isNotBlank() && code.length == 6, loading = busy)
            }
            Text(tr(L("This is the main billing device instead", "यह तो मुख्य बिलिंग डिवाइस है")), color = TxColors.Info, style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.clickable(onClick = onMainDevice).padding(8.dp))
        }
    }
}

@Composable
private fun StaffScreen(vm: WaiterViewModel, onLang: (Lang) -> Unit) {
    val staff by vm.staff.collectAsState()
    val restaurant by vm.restaurant.collectAsState()
    val error by vm.loginError.collectAsState()
    val busy by vm.busy.collectAsState()
    val lang = LocalLang.current
    var picked by remember { mutableStateOf<UserDto?>(null) }
    var unpair by remember { mutableStateOf(false) }
    BackHandler(picked != null) { picked = null }
    Column(Modifier.statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(restaurant.ifBlank { "Tellex POS" }, style = MaterialTheme.typography.headlineSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(tr(L("Waiter phone", "वेटर फ़ोन")), color = TxColors.Muted)
            }
            ChoiceRow(listOf(Lang.EN to "EN", Lang.HI to "हिं"), lang, onLang)
        }
        OfflineBar(vm)
        val p = picked
        if (p == null) {
            Text(tr(L("Who are you?", "आप कौन हैं?")), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(16.dp))
            if (staff.isEmpty()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(error ?: tr(L("Connecting to the main device…", "मुख्य डिवाइस से जोड़ रहे हैं…")), color = if (error != null) TxColors.Danger else TxColors.Muted)
                    BigButton(tr(L("Try again", "फिर कोशिश करें")), { vm.loadStaff() }, kind = BtnKind.NEUTRAL)
                }
            }
            LazyVerticalGrid(GridCells.Adaptive(150.dp), Modifier.weight(1f), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(staff, key = { it.id }) { u ->
                    Surface(onClick = { picked = u }, shape = MaterialTheme.shapes.large, color = TxColors.Surface, border = BorderStroke(1.5.dp, TxColors.Line)) {
                        Column(Modifier.padding(16.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(Modifier.size(56.dp).background(TxColors.BrandSoft, CircleShape), contentAlignment = Alignment.Center) {
                                Text(u.name.take(1).uppercase(), style = MaterialTheme.typography.headlineSmall, color = TxColors.BrandDark)
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(u.name, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                            Text(if (lang == Lang.HI) u.roleLabel.hi else u.roleLabel.en, color = TxColors.Muted)
                        }
                    }
                }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(tr(L("Disconnect this phone", "इस फ़ोन को हटाएँ")), color = TxColors.Muted, modifier = Modifier.padding(top = 24.dp).clickable { unpair = true }.padding(8.dp))
                }
            }
        } else {
            Column(Modifier.fillMaxSize().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(p.name, style = MaterialTheme.typography.headlineSmall)
                Text(tr(L("Enter your PIN", "अपना PIN डालें")), color = TxColors.Muted)
                Spacer(Modifier.height(16.dp))
                PinPad(if (p.role == "OWNER") 6 else 4, { pin -> vm.login(p, pin) }, error = error, enabled = !busy, resetKey = error)
                Spacer(Modifier.height(12.dp))
                BigButton(tr(T.back), { picked = null }, kind = BtnKind.NEUTRAL)
            }
        }
    }
    if (unpair) ConfirmDialog(tr(L("Disconnect this phone?", "यह फ़ोन हटाएँ?")), tr(L("You will need the QR code from the main device to connect again.", "दोबारा जोड़ने के लिए मुख्य डिवाइस का QR कोड चाहिए होगा।")), tr(L("Disconnect", "हटाएँ")), { unpair = false; vm.unpair() }, { unpair = false }, danger = true)
}

@Composable
private fun TablesScreen(vm: WaiterViewModel) {
    val floor by vm.floor.collectAsState()
    val hello by vm.hello.collectAsState()
    val draft by vm.draft.collectAsState()
    val lang = LocalLang.current
    Column(Modifier.fillMaxSize()) {
        TxTopBar(hello?.restaurant ?: "Tellex POS", subtitle = hello?.user?.name) { BarAction(tr(T.lock), Icons.Default.Lock) { vm.lock() } }
        OfflineBar(vm)
        draft?.takeIf { it.lines.isNotEmpty() }?.let { d ->
            Row(Modifier.fillMaxWidth().background(TxColors.RunningSoft).clickable { vm.open(d.type, d.tableId, d.orderId, d.label) }.padding(16.dp)) {
                Text(tr(L("${d.label}: ${d.lines.sumOf { it.qty }} items not sent yet — tap to open", "${d.label}: ${d.lines.sumOf { it.qty }} आइटम अभी नहीं भेजे — खोलने के लिए दबाएँ")), color = TxColors.Running, style = MaterialTheme.typography.titleSmall)
            }
        }
        val f = floor
        if (f == null) { EmptyState(tr(L("Loading tables…", "टेबल लोड हो रहे हैं…"))); return@Column }
        if (!f.dayOpen) Text(tr(L("Day is not started on the main device.", "मुख्य डिवाइस पर दिन शुरू नहीं हुआ।")), color = TxColors.Danger, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(16.dp))
        LazyVerticalGrid(GridCells.Adaptive(104.dp), Modifier.weight(1f), contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            f.areas.forEach { a ->
                if (f.areas.size > 1) item(span = { GridItemSpan(maxLineSpan) }, key = "a${a.id}") { Text(a.name, style = MaterialTheme.typography.titleMedium, color = TxColors.Muted) }
                items(a.tables, key = { "t${it.id}" }) { t -> TableTile(t, f.now) { vm.open("DINE_IN", t.id, t.orderId, t.name) } }
            }
            item(span = { GridItemSpan(maxLineSpan) }, key = "take") {
                val takeaway = tr(L("Takeaway", "पार्सल"))
                BigButton(tr(L("New takeaway", "नया पार्सल")), { vm.open("TAKEAWAY", null, null, takeaway) }, Modifier.fillMaxWidth().padding(top = 8.dp), kind = BtnKind.INFO, icon = Icons.Default.ShoppingBag)
            }
        }
        @Suppress("UNUSED_EXPRESSION") lang
    }
}

@Composable
private fun TableTile(t: TableDto, now: Long, onClick: () -> Unit) {
    val (bg, fg, border) = when (t.state) {
        "RUNNING" -> Triple(TxColors.RunningSoft, TxColors.Running, TxColors.Running)
        "BILLED" -> Triple(TxColors.InfoSoft, TxColors.Info, TxColors.Info)
        else -> Triple(TxColors.Surface, TxColors.Ink, TxColors.Line)
    }
    Column(
        Modifier.heightIn(min = 96.dp).background(bg, MaterialTheme.shapes.large).border(2.dp, if (t.billRequested) TxColors.Danger else border, MaterialTheme.shapes.large).clickable(onClick = onClick).padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Text(t.name, style = MaterialTheme.typography.headlineSmall, color = fg)
        if (t.state == "FREE") Text(tr(L("Free", "खाली")), color = TxColors.Muted)
        else {
            Text(Money.format(t.amount).removeSuffix(".00"), fontWeight = FontWeight.Bold, color = fg)
            Text("${((now - (t.since ?: now)) / 60000).coerceAtLeast(0)} ${tr(L("min", "मि"))}", style = MaterialTheme.typography.bodySmall, color = fg)
            if (t.billRequested) Text(tr(L("BILL", "बिल")), color = TxColors.Danger, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun OrderScreen(vm: WaiterViewModel) {
    val menu by vm.menu.collectAsState()
    val order by vm.order.collectAsState()
    val draft by vm.draft.collectAsState()
    val send by vm.send.collectAsState()
    val label by vm.label.collectAsState()
    val busy by vm.busy.collectAsState()
    val choosing by vm.choosing.collectAsState()
    val m0 = menu; val c0 = choosing
    if (m0 != null && c0 != null) WaiterChooser(m0, c0, draft?.type ?: "DINE_IN", { v, a -> vm.addChosen(c0, v, a) }) { vm.choosing.value = null }
    val lang = LocalLang.current
    var tab by rememberSaveable { mutableStateOf(0) }
    var cat by rememberSaveable { mutableStateOf<Long?>(null) }
    var q by rememberSaveable { mutableStateOf("") }
    var noteFor by remember { mutableStateOf<Int?>(null) }
    var clear by remember { mutableStateOf(false) }
    BackHandler { vm.backToTables() }
    val d = draft
    val newCount = d?.lines?.sumOf { it.qty } ?: 0
    val type = d?.type ?: "DINE_IN"
    fun price(i: ItemDto) = i.prices[type] ?: i.prices["DINE_IN"] ?: 0L
    fun name(i: ItemDto) = if (lang == Lang.HI && i.nameHi.isNotBlank()) i.nameHi else i.name

    Column(Modifier.fillMaxSize()) {
        TxTopBar(label.ifBlank { d?.label.orEmpty() }, onBack = { vm.backToTables() }, subtitle = order?.let { "#${it.no} • ${Money.format(it.amount)}" })
        OfflineBar(vm)
        if (send == SendState.PENDING) Row(Modifier.fillMaxWidth().background(TxColors.RunningSoft).padding(16.dp)) {
            Text(tr(L("Not sent yet — will send automatically when connected. Do not send again.", "अभी नहीं भेजा — जुड़ते ही अपने आप भेजेगा। दोबारा न भेजें।")), color = TxColors.Running, style = MaterialTheme.typography.titleSmall)
        }
        TabRow(selectedTabIndex = tab, containerColor = TxColors.Surface, contentColor = TxColors.BrandDark) {
            Tab(tab == 0, { tab = 0 }, text = { Text(tr(L("Add items", "आइटम जोड़ें")), style = MaterialTheme.typography.titleSmall) })
            Tab(tab == 1, { tab = 1 }, text = { Text(tr(L("This order", "यह ऑर्डर")) + if (newCount > 0) " ($newCount)" else "", style = MaterialTheme.typography.titleSmall) })
        }
        Box(Modifier.weight(1f)) {
            if (tab == 0) {
                val m = menu
                if (m == null) EmptyState(tr(L("Loading menu…", "मेनू लोड हो रहा है…")))
                else Column {
                    TxField(q, { q = it }, tr(L("Search name or code", "नाम या कोड खोजें")), Modifier.padding(horizontal = 12.dp, vertical = 6.dp), maxLen = 30)
                    LazyRow(contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item { Chip(tr(L("All", "सभी")), cat == null) { cat = null } }
                        items(m.categories, key = { it.id }) { c -> Chip(if (lang == Lang.HI && c.nameHi.isNotBlank()) c.nameHi else c.name, cat == c.id) { cat = c.id } }
                    }
                    val qq = q.trim().lowercase()
                    val list = m.items.filter { i -> if (qq.isNotEmpty()) i.code.lowercase().startsWith(qq) || i.name.lowercase().contains(qq) || i.nameHi.contains(qq) else cat == null || i.categoryId == cat }
                    val counts = d?.lines?.groupBy { it.menuItemId }?.mapValues { e -> e.value.sumOf { it.qty } }.orEmpty()
                    LazyVerticalGrid(GridCells.Adaptive(150.dp), Modifier.weight(1f), contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(list, key = { it.id }) { i ->
                            val n = counts[i.id] ?: 0
                            Surface(onClick = { vm.add(i) }, enabled = send != SendState.PENDING, shape = MaterialTheme.shapes.medium,
                                color = if (n > 0) TxColors.PaySoft else TxColors.Surface, border = BorderStroke(if (n > 0) 2.dp else 1.dp, if (n > 0) TxColors.Pay else TxColors.Line)) {
                                Column(Modifier.padding(10.dp).heightIn(min = 70.dp).fillMaxWidth()) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        VegMark(i.veg); Spacer(Modifier.width(6.dp))
                                        Text(i.code, color = TxColors.Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                        if (n > 0) Text("×$n", color = TxColors.Pay, fontWeight = FontWeight.Bold)
                                    }
                                    Text(name(i), style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis, color = if (i.out) TxColors.Muted else TxColors.Ink)
                                    Text(if (i.out) tr(L("Out of stock", "स्टॉक में नहीं")) else Money.format(price(i)).removeSuffix(".00"), color = if (i.out) TxColors.Danger else TxColors.Ink, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
            } else {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (d != null && d.lines.isNotEmpty()) {
                        item { Text(tr(L("New — not sent yet", "नए — अभी नहीं भेजे")), style = MaterialTheme.typography.titleSmall, color = TxColors.Pay) }
                        itemsIndexed(d.lines) { idx, l ->
                            val i = menu?.items?.firstOrNull { it.id == l.menuItemId }
                            Row(Modifier.fillMaxWidth().background(TxColors.PaySoft, MaterialTheme.shapes.medium).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    val v = menu?.variants?.firstOrNull { it.id == l.variantId }
                                    Text((i?.let { name(it) } ?: "#${l.menuItemId}") + (v?.let { " (${it.name})" } ?: ""), style = MaterialTheme.typography.titleSmall)
                                    val ad = l.addonIds.mapNotNull { id -> menu?.groups?.flatMap { it.addons }?.firstOrNull { it.id == id }?.name }
                                    if (ad.isNotEmpty()) Text(ad.joinToString(", ") { "+ $it" }, style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                                    Text(if (l.note.isBlank()) tr(L("+ note for kitchen", "+ किचन के लिए नोट")) else "» ${l.note}", color = TxColors.Info,
                                        modifier = Modifier.clickable(enabled = send != SendState.PENDING) { noteFor = idx }.padding(vertical = 4.dp))
                                }
                                QtyButton("−", send != SendState.PENDING) { vm.setQty(idx, l.qty - 1) }
                                Text("${l.qty}", style = MaterialTheme.typography.titleLarge, modifier = Modifier.width(40.dp), textAlign = TextAlign.Center)
                                QtyButton("+", send != SendState.PENDING) { vm.setQty(idx, l.qty + 1) }
                            }
                        }
                    }
                    val o = order
                    if (o != null && o.lines.isNotEmpty()) {
                        item { Text(tr(L("Already ordered", "पहले से ऑर्डर")), style = MaterialTheme.typography.titleSmall, color = TxColors.Muted, modifier = Modifier.padding(top = 8.dp)) }
                        items(o.lines, key = { "s${it.id}" }) { l ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                Text("${l.qty} × ${l.name}" + (if (l.addons.isNotBlank()) "  ${l.addons}" else "") + if (l.note.isNotBlank()) "  » ${l.note}" else "",
                                    modifier = Modifier.weight(1f), color = if (l.cancelled) TxColors.Danger else TxColors.Ink, textDecoration = if (l.cancelled) TextDecoration.LineThrough else null)
                                Text(if (l.nc) "NC" else Money.format(l.price * l.qty), color = TxColors.Muted)
                            }
                        }
                        item { Text(tr(L("To cancel an item, ask the counter.", "आइटम रद्द करने के लिए काउंटर से कहें।")), color = TxColors.Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp)) }
                    }
                    if ((d == null || d.lines.isEmpty()) && (o == null || o.lines.isEmpty())) item { EmptyState(tr(L("No items yet. Add from the menu.", "अभी कोई आइटम नहीं। मेनू से जोड़ें।"))) }
                }
            }
        }
        // bottom actions
        Surface(shadowElevation = 8.dp, color = TxColors.Surface) {
            Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                if (newCount > 0 && send != SendState.PENDING) {
                    BigButton(tr(L("Clear", "हटाएँ")), { clear = true }, kind = BtnKind.NEUTRAL, height = 60.dp)
                    BigButton(tr(L("Send KOT ($newCount)", "KOT भेजें ($newCount)")), { vm.sendKot() }, Modifier.weight(1f), icon = Icons.Default.Send, loading = send == SendState.SENDING, height = 60.dp)
                } else if (send == SendState.PENDING) {
                    BigButton(tr(L("Waiting to send…", "भेजने का इंतज़ार…")), {}, Modifier.weight(1f), enabled = false, loading = true, height = 60.dp)
                } else {
                    val o = order
                    BigButton(if (o?.billRequested == true) tr(L("Bill requested ✓", "बिल माँगा ✓")) else tr(L("Request bill", "बिल माँगें")), { vm.requestBill() }, Modifier.weight(1f),
                        kind = BtnKind.INFO, icon = Icons.Default.ReceiptLong, enabled = o != null && o.status == "OPEN" && o.lines.any { !it.cancelled } && !o.billRequested, loading = busy, height = 60.dp)
                }
            }
        }
    }

    noteFor?.let { idx ->
        var text by remember(idx) { mutableStateOf(d?.lines?.getOrNull(idx)?.note.orEmpty()) }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { noteFor = null },
            title = { Text(tr(L("Note for kitchen", "किचन के लिए नोट"))) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TxField(text, { text = it }, tr(L("e.g. less spicy, no onion", "जैसे कम तीखा, प्याज़ नहीं")), maxLen = 80)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(L("Less spicy", "कम तीखा"), L("No onion", "प्याज़ नहीं"), L("Jain", "जैन")).forEach { s -> val w = tr(s); Chip(w, false) { text = if (text.isBlank()) w else "$text, $w" } }
                    }
                }
            },
            confirmButton = { BigButton(tr(T.ok), { vm.setNote(idx, text); noteFor = null }, height = 52.dp) },
            dismissButton = { BigButton(tr(T.cancel), { noteFor = null }, kind = BtnKind.NEUTRAL, height = 52.dp) },
        )
    }
    if (clear) ConfirmDialog(tr(L("Remove new items?", "नए आइटम हटाएँ?")), tr(L("Items not sent to the kitchen will be removed.", "जो आइटम किचन नहीं भेजे गए वे हट जाएँगे।")), tr(L("Remove", "हटाएँ")), { clear = false; vm.clearDraft() }, { clear = false }, danger = true)
}

@Composable
private fun Chip(text: String, on: Boolean, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = CircleShape, color = if (on) TxColors.BrandDark else TxColors.Surface, border = BorderStroke(1.5.dp, if (on) TxColors.BrandDark else TxColors.Line)) {
        Text(text, color = if (on) Color.White else TxColors.Ink, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
    }
}

@Composable
private fun QtyButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    Surface(onClick = onClick, enabled = enabled, shape = MaterialTheme.shapes.medium, color = TxColors.Surface, border = BorderStroke(1.5.dp, TxColors.Line), modifier = Modifier.size(48.dp)) {
        Box(contentAlignment = Alignment.Center) { Text(text, style = MaterialTheme.typography.headlineSmall) }
    }
}
