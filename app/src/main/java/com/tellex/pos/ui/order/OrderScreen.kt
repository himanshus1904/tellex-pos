package com.tellex.pos.ui.order

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Restaurant
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavHostController
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.db.ItemStatus
import com.tellex.pos.data.db.Kot
import com.tellex.pos.data.db.KotStatus
import com.tellex.pos.data.db.MenuItem
import com.tellex.pos.data.db.OrderItem
import com.tellex.pos.data.db.OrderType
import com.tellex.pos.core.Perm
import com.tellex.pos.ui.LocalLang
import com.tellex.pos.ui.Routes
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BarAction
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.Divider
import com.tellex.pos.ui.components.Dropdown
import com.tellex.pos.ui.components.ReasonDialog
import com.tellex.pos.ui.components.StatusPill
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.components.VegMark
import com.tellex.pos.ui.home.label
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.data.db.addonsText
import com.tellex.pos.data.db.fullName
import com.tellex.pos.ui.components.SwitchRow
import com.tellex.pos.ui.tr
import kotlinx.coroutines.launch

private val cancelReasons = listOf("Customer changed mind", "Wrong entry", "Item not available", "Too late", "Quality issue")

@Composable
fun OrderScreen(nav: NavHostController, vm: OrderViewModel = hiltViewModel()) {
    val order by vm.order.collectAsState()
    val items by vm.items.collectAsState()
    val tableName by vm.tableName.collectAsState()
    val busy by vm.busy.collectAsState()
    val choosing by vm.choosing.collectAsState()
    choosing?.let { ItemChooserDialog(vm, it) }
    var showCart by remember { mutableStateOf(false) }
    var confirmLeave by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        vm.nav.collect {
            when (it) {
                is OrderNav.ToBilling -> nav.navigate(Routes.billing(it.orderIds, quick = it.quick)) { popUpTo(Routes.HOME) }
                OrderNav.Back -> nav.popBackStack(Routes.HOME, false)
            }
        }
    }
    val unsent = items.count { it.kotId == null && it.status == ItemStatus.ACTIVE }
    val goBack = { if (unsent > 0) confirmLeave = true else nav.popBackStack() }
    BackHandler { if (showCart) showCart = false else goBack() }

    val title = when (vm.type) {
        OrderType.DINE_IN -> "${tr(T.table)} $tableName"
        else -> tr(vm.type.label()) + (order?.let { " #${it.orderNo}" } ?: "")
    }

    Column(Modifier.fillMaxSize()) {
        TxTopBar(title, onBack = { goBack() }, subtitle = order?.customerName?.takeIf { it.isNotBlank() }) {
            BarAction(tr(T.customerDetails), Icons.Default.Person) { dialog = "info" }
            Box {
                BarAction(tr(T.more), Icons.Default.MoreVert) { menuOpen = true }
                DropdownMenu(menuOpen, { menuOpen = false }) {
                    @Composable fun mi(l: L, enabled: Boolean = true, onClick: () -> Unit) =
                        DropdownMenuItem(text = { Text(tr(l), style = MaterialTheme.typography.bodyLarge) }, onClick = { menuOpen = false; onClick() }, enabled = enabled, modifier = Modifier.heightIn(min = 52.dp))
                    if (vm.type == OrderType.DINE_IN) {
                        mi(T.moveTable, order != null) { dialog = "move" }
                        mi(T.moveItems, order != null) { dialog = "moveItems" }
                    }
                    mi(T.sendNcKot, unsent > 0) { dialog = "nc" }
                    mi(T.cancelOrder) { dialog = "cancelOrder" }
                }
            }
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 900.dp
            if (wide) {
                Row(Modifier.fillMaxSize()) {
                    CategoryColumn(vm, Modifier.width(190.dp).fillMaxHeight())
                    VerticalDivider(color = TxColors.Line)
                    MenuGrid(vm, items, Modifier.weight(1f).fillMaxHeight())
                    VerticalDivider(color = TxColors.Line)
                    CartPane(vm, busy, Modifier.width(380.dp).fillMaxHeight())
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    CategoryChips(vm)
                    MenuGrid(vm, items, Modifier.weight(1f))
                    val activeQty = items.filter { it.status == ItemStatus.ACTIVE }.sumOf { it.qty }
                    val total = items.filter { it.status == ItemStatus.ACTIVE && !it.isNc }.sumOf { it.lineTotal }
                    Surface(color = TxColors.Ink, modifier = Modifier.fillMaxWidth().clickable { showCart = true }) {
                        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.ShoppingCart, null, tint = Color.White, modifier = Modifier.size(28.dp))
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text("$activeQty items • ${Money.format(total)}", color = Color.White, style = MaterialTheme.typography.titleMedium)
                                if (unsent > 0) Text(tr(L("%d not sent to kitchen", "%d किचन नहीं भेजे"), unsent), color = TxColors.RunningSoft, style = MaterialTheme.typography.bodySmall)
                            }
                            BigButton(tr(L("View Order", "ऑर्डर देखें")), { showCart = true }, kind = BtnKind.PAY, height = 52.dp)
                        }
                    }
                }
                if (showCart) Surface(Modifier.fillMaxSize(), color = TxColors.Paper) {
                    Column {
                        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            BigButton(tr(L("Add more items", "और आइटम जोड़ें")), { showCart = false }, kind = BtnKind.NEUTRAL, icon = Icons.Default.Add, height = 52.dp, modifier = Modifier.fillMaxWidth())
                        }
                        CartPane(vm, busy, Modifier.fillMaxSize())
                    }
                }
            }
        }
    }

    if (confirmLeave) AlertDialog(
        onDismissRequest = { confirmLeave = false },
        title = { Text(tr(L("Items not sent to kitchen", "आइटम किचन नहीं भेजे गए"))) },
        text = { Text(tr(L("%d new items are not sent yet. Send KOT now?", "%d नए आइटम अभी नहीं भेजे। अभी KOT भेजें?"), unsent), style = MaterialTheme.typography.bodyLarge) },
        confirmButton = { BigButton(tr(T.sendKot), { confirmLeave = false; vm.sendKot { nav.popBackStack() } }, height = 52.dp) },
        dismissButton = { BigButton(tr(L("Keep & go back", "रखें और वापस जाएँ")), { confirmLeave = false; nav.popBackStack() }, kind = BtnKind.NEUTRAL, height = 52.dp) },
    )

    when (dialog) {
        "info" -> InfoDialog(vm) { dialog = null }
        "move" -> TablePickDialog(vm, tr(T.moveTable), allowOccupied = true, onDismiss = { dialog = null }) { vm.moveTo(it); dialog = null }
        "moveItems" -> MoveItemsDialog(vm, items) { dialog = null }
        "nc" -> ReasonDialog(tr(T.sendNcKot), listOf("Staff food", "Complimentary", "Owner guest", "Tasting"), tr(T.sendKot), { vm.sendNcKot(it); dialog = null }, { dialog = null })
        "cancelOrder" -> ReasonDialog(tr(T.cancelOrder), cancelReasons, tr(T.cancelOrder), { vm.cancelOrder(it); dialog = null }, { dialog = null })
    }
}

@Composable
private fun CategoryColumn(vm: OrderViewModel, modifier: Modifier) {
    val cats by vm.categories.collectAsState()
    val sel by vm.selectedCategory.collectAsState()
    LazyColumn(modifier.background(TxColors.Surface), contentPadding = androidx.compose.foundation.layout.PaddingValues(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item { CatButton(tr(T.allItems), sel == null) { vm.selectedCategory.value = null; vm.query.value = "" } }
        items(cats, key = { it.id }) { c -> CatButton(if (LocalLang.current == com.tellex.pos.core.Lang.HI && c.nameHi.isNotBlank()) c.nameHi else c.name, sel == c.id) { vm.selectedCategory.value = c.id; vm.query.value = "" } }
    }
}

@Composable
private fun CatButton(text: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick, shape = MaterialTheme.shapes.medium,
        color = if (selected) TxColors.Brand else TxColors.Paper,
        border = BorderStroke(1.dp, if (selected) TxColors.Brand else TxColors.Line),
        modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
    ) {
        Box(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), contentAlignment = Alignment.CenterStart) {
            Text(text, style = MaterialTheme.typography.titleSmall, color = if (selected) Color.White else TxColors.Ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun CategoryChips(vm: OrderViewModel) {
    val cats by vm.categories.collectAsState()
    val sel by vm.selectedCategory.collectAsState()
    LazyRow(Modifier.fillMaxWidth().background(TxColors.Surface), contentPadding = androidx.compose.foundation.layout.PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Box(Modifier.width(110.dp)) { CatButton(tr(T.allItems), sel == null) { vm.selectedCategory.value = null } } }
        items(cats, key = { it.id }) { c -> Box(Modifier.width(140.dp)) { CatButton(if (LocalLang.current == com.tellex.pos.core.Lang.HI && c.nameHi.isNotBlank()) c.nameHi else c.name, sel == c.id) { vm.selectedCategory.value = c.id } } }
    }
}

@Composable
private fun MenuGrid(vm: OrderViewModel, cart: List<OrderItem>, modifier: Modifier) {
    val list by vm.visibleItems.collectAsState()
    val q by vm.query.collectAsState()
    val pending = remember(cart) { cart.filter { it.kotId == null && it.status == ItemStatus.ACTIVE }.groupBy { it.menuItemId }.mapValues { e -> e.value.sumOf { it.qty } } }
    Column(modifier) {
        OutlinedTextField(
            value = q, onValueChange = { if (it.length <= 30) vm.query.value = it },
            modifier = Modifier.fillMaxWidth().padding(8.dp), singleLine = true,
            leadingIcon = { Icon(Icons.Default.Search, null) },
            trailingIcon = { if (q.isNotEmpty()) Icon(Icons.Default.Close, tr(T.cancel), Modifier.clickable { vm.query.value = "" }.padding(8.dp)) },
            placeholder = { Text(tr(T.searchItems)) },
            textStyle = MaterialTheme.typography.bodyLarge, shape = MaterialTheme.shapes.medium,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (q.isNotBlank()) vm.addByCode(q) }),
        )
        if (list.isEmpty()) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text(tr(T.noItemsFound), color = TxColors.Muted, style = MaterialTheme.typography.titleMedium) }
        else LazyVerticalGrid(
            GridCells.Adaptive(150.dp), Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(list, key = { it.id }) { mi -> ItemTile(mi, vm.type, pending[mi.id] ?: 0) { vm.add(mi) } }
        }
    }
}

@Composable
private fun ItemTile(mi: MenuItem, type: OrderType, inCart: Int, onClick: () -> Unit) {
    val out = mi.trackStock && mi.stockQty <= 0
    Surface(
        onClick = onClick, shape = MaterialTheme.shapes.large,
        color = if (inCart > 0) TxColors.PaySoft else TxColors.Surface,
        border = BorderStroke(if (inCart > 0) 2.dp else 1.dp, if (inCart > 0) TxColors.Pay else TxColors.Line),
        modifier = Modifier.heightIn(min = 104.dp),
    ) {
        Box {
            Column(Modifier.padding(10.dp).fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    VegMark(mi.isVeg)
                    Spacer(Modifier.width(6.dp))
                    Text(mi.code, style = MaterialTheme.typography.labelSmall, color = TxColors.Muted)
                }
                Spacer(Modifier.height(4.dp))
                Text(mi.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (mi.nameHi.isNotBlank() && LocalLang.current == com.tellex.pos.core.Lang.HI) Text(mi.nameHi, style = MaterialTheme.typography.bodySmall, color = TxColors.Muted, maxLines = 1)
                Spacer(Modifier.weight(1f, fill = false))
                Text(Money.short(mi.priceFor(type)), style = MaterialTheme.typography.titleMedium, color = TxColors.Ink)
                if (out) Text(tr(T.outOfStock), style = MaterialTheme.typography.labelSmall, color = TxColors.Danger)
            }
            if (inCart > 0) Box(Modifier.align(Alignment.TopEnd).padding(6.dp).size(32.dp).clip(CircleShape).background(TxColors.Pay), contentAlignment = Alignment.Center) {
                Text("$inCart", color = Color.White, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun CartPane(vm: OrderViewModel, busy: Boolean, modifier: Modifier) {
    val items by vm.items.collectAsState()
    val kots by vm.kots.collectAsState()
    val order by vm.order.collectAsState()
    var editNote by remember { mutableStateOf<OrderItem?>(null) }
    var cancelItem by remember { mutableStateOf<OrderItem?>(null) }
    var kotAction by remember { mutableStateOf<Pair<Kot, String>?>(null) }
    val unsent = items.filter { it.kotId == null && it.status == ItemStatus.ACTIVE }
    val sentByKot = items.filter { it.kotId != null }.groupBy { it.kotId!! }
    val active = items.filter { it.status == ItemStatus.ACTIVE }
    val total = active.filter { !it.isNc }.sumOf { it.lineTotal }
    val isBilled = order?.status == com.tellex.pos.data.db.OrderStatus.BILLED

    Column(modifier.background(TxColors.Surface)) {
        LazyColumn(Modifier.weight(1f), contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (items.isEmpty()) item {
                Column(Modifier.fillMaxWidth().padding(top = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Default.Restaurant, null, Modifier.size(56.dp), tint = TxColors.Line)
                    Text(tr(T.emptyCart), color = TxColors.Muted, style = MaterialTheme.typography.titleMedium)
                }
            }
            if (isBilled) item { StatusPill(tr(L("Bill printed — order locked", "बिल बन गया — ऑर्डर लॉक")), TxColors.Info, TxColors.InfoSoft) }
            if (unsent.isNotEmpty()) {
                item { Text(tr(T.newItems), style = MaterialTheme.typography.titleSmall, color = TxColors.Running) }
                items(unsent, key = { "u${it.id}" }) { i -> UnsentRow(i, onQty = { q -> vm.setQty(i, q) }, onNote = { editNote = i }) }
            }
            kots.sortedByDescending { it.createdAt }.forEach { k ->
                val its = sentByKot[k.id].orEmpty()
                if (its.isEmpty()) return@forEach
                item(key = "k${k.id}") {
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("KOT #${k.kotNo} • ${TimeUtil.time(k.createdAt)}", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = TxColors.Muted)
                        if (k.isNc) StatusPill(tr(T.ncTag), TxColors.Info, TxColors.InfoSoft)
                        if (k.status != KotStatus.ACTIVE) StatusPill(tr(T.cancelledTag), TxColors.Danger, TxColors.BrandSoft)
                        else if (!isBilled) KotMenu(onReprint = { vm.reprintKot(k) }, onCancel = { kotAction = k to "cancel" }, onDelete = { kotAction = k to "delete" })
                    }
                }
                items(its, key = { "s${it.id}" }) { i -> SentRow(i, canCancel = !isBilled && i.status == ItemStatus.ACTIVE) { cancelItem = i } }
            }
        }
        Divider()
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${tr(T.total)} (${active.sumOf { it.qty }})", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                Text(Money.format(total), style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"))
            }
            Text(tr(L("Tax & charges added on the bill", "टैक्स और चार्ज बिल में जुड़ेंगे")), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                BigButton(tr(T.sendKot), { vm.sendKot() }, Modifier.weight(1f), kind = BtnKind.BRAND, icon = Icons.Default.Print, enabled = unsent.isNotEmpty() && !busy, height = 64.dp)
                if (vm.can(Perm.BILL_AND_PAY)) {
                    BigButton(
                        if (vm.type == OrderType.DINE_IN) tr(T.bill) else tr(T.pay), { vm.proceedToBill() }, Modifier.weight(1f),
                        kind = BtnKind.PAY, icon = Icons.Default.ReceiptLong, enabled = active.isNotEmpty() && !busy && !isBilled, height = 64.dp,
                    )
                }
            }
        }
    }

    editNote?.let { i ->
        var t by remember(i.id) { mutableStateOf(i.note) }
        AlertDialog(
            onDismissRequest = { editNote = null },
            title = { Text(i.fullName) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    com.tellex.pos.ui.components.ChoiceRow(listOf("Less spicy", "Extra spicy", "No onion", "Jain", "Pack separately").map { it to it }, t, { t = it })
                    TxField(t, { t = it }, tr(T.itemNote), maxLen = 80)
                }
            },
            confirmButton = { BigButton(tr(T.save), { vm.setNote(i, t); editNote = null }, height = 52.dp) },
            dismissButton = { BigButton(tr(T.close), { editNote = null }, kind = BtnKind.NEUTRAL, height = 52.dp) },
        )
    }
    cancelItem?.let { i ->
        var qty by remember(i.id) { mutableStateOf(i.qty) }
        ReasonDialog(
            title = "${tr(T.cancelItem)}: ${i.fullName}", quick = cancelReasons, confirmText = tr(T.cancelItem),
            onConfirm = { vm.cancelSent(i, qty, it); cancelItem = null }, onDismiss = { cancelItem = null },
            extra = if (i.qty > 1) { {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tr(T.qty), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    QtyStepper(qty, { qty = it.coerceIn(1, i.qty) })
                }
            } } else null,
        )
    }
    kotAction?.let { (k, kind) ->
        ReasonDialog(
            title = if (kind == "delete") tr(L("Delete KOT #%d", "KOT #%d हटाएँ"), k.kotNo) else tr(L("Cancel KOT #%d", "KOT #%d रद्द करें"), k.kotNo),
            quick = cancelReasons, confirmText = if (kind == "delete") tr(T.delete) else tr(T.cancel),
            onConfirm = { if (kind == "delete") vm.deleteKot(k, it) else vm.cancelKot(k, it); kotAction = null }, onDismiss = { kotAction = null },
        )
    }
}

@Composable
private fun KotMenu(onReprint: () -> Unit, onCancel: () -> Unit, onDelete: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Surface(onClick = { open = true }, shape = MaterialTheme.shapes.small, color = TxColors.Paper, border = BorderStroke(1.dp, TxColors.Line), modifier = Modifier.heightIn(min = 40.dp)) {
            Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(tr(L("Options", "विकल्प")), style = MaterialTheme.typography.labelMedium); Icon(Icons.Default.MoreVert, null, Modifier.size(18.dp))
            }
        }
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem({ Text(tr(T.reprintKot)) }, { open = false; onReprint() }, Modifier.heightIn(min = 52.dp))
            DropdownMenuItem({ Text(tr(L("Cancel whole KOT", "पूरा KOT रद्द करें")), color = TxColors.Danger) }, { open = false; onCancel() }, Modifier.heightIn(min = 52.dp))
            DropdownMenuItem({ Text(tr(L("Delete KOT (wrong entry)", "KOT हटाएँ (गलत एंट्री)")), color = TxColors.Danger) }, { open = false; onDelete() }, Modifier.heightIn(min = 52.dp))
        }
    }
}

@Composable
fun QtyStepper(qty: Int, onChange: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Surface(onClick = { onChange(qty - 1) }, shape = CircleShape, color = TxColors.Paper, border = BorderStroke(1.5.dp, TxColors.Line), modifier = Modifier.size(48.dp)) {
            Box(contentAlignment = Alignment.Center) { Icon(Icons.Default.Remove, "minus", Modifier.size(26.dp)) }
        }
        Text("$qty", Modifier.width(44.dp), style = MaterialTheme.typography.titleLarge, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        Surface(onClick = { onChange(qty + 1) }, shape = CircleShape, color = TxColors.PaySoft, border = BorderStroke(1.5.dp, TxColors.Pay), modifier = Modifier.size(48.dp)) {
            Box(contentAlignment = Alignment.Center) { Icon(Icons.Default.Add, "plus", Modifier.size(26.dp), tint = TxColors.Pay) }
        }
    }
}

@Composable
private fun UnsentRow(i: OrderItem, onQty: (Int) -> Unit, onNote: () -> Unit) {
    Surface(shape = MaterialTheme.shapes.medium, color = TxColors.RunningSoft.copy(alpha = 0.5f), border = BorderStroke(1.dp, TxColors.Line)) {
        Column(Modifier.padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                VegMark(i.isVeg, 14.dp); Spacer(Modifier.width(6.dp))
                Column(Modifier.weight(1f)) {
                    Text(i.fullName, style = MaterialTheme.typography.titleSmall, maxLines = 2)
                    if (i.addonsJson != "[]") Text(i.addonsText, style = MaterialTheme.typography.bodySmall, color = TxColors.Muted, maxLines = 2)
                }
                Text(Money.short(i.lineTotal), style = MaterialTheme.typography.titleSmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(onClick = onNote, shape = MaterialTheme.shapes.small, color = Color.Transparent, modifier = Modifier.weight(1f).heightIn(min = 44.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Edit, null, Modifier.size(18.dp), tint = TxColors.Muted); Spacer(Modifier.width(4.dp))
                        Text(i.note.ifBlank { tr(T.note) }, style = MaterialTheme.typography.bodyMedium, color = if (i.note.isBlank()) TxColors.Muted else TxColors.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                QtyStepper(i.qty, onQty)
            }
        }
    }
}

@Composable
private fun SentRow(i: OrderItem, canCancel: Boolean, onCancel: () -> Unit) {
    val cancelled = i.status == ItemStatus.CANCELLED
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        VegMark(i.isVeg, 14.dp); Spacer(Modifier.width(6.dp))
        Column(Modifier.weight(1f)) {
            Text("${i.qty} × ${i.fullName}", style = MaterialTheme.typography.bodyLarge.copy(textDecoration = if (cancelled) TextDecoration.LineThrough else null, fontWeight = FontWeight.Medium), color = if (cancelled) TxColors.Muted else TxColors.Ink, maxLines = 2)
            if (i.addonsJson != "[]") Text(i.addonsText, style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
            if (i.note.isNotBlank()) Text("» ${i.note}", style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
            if (cancelled && i.cancelReason.isNotBlank()) Text(i.cancelReason, style = MaterialTheme.typography.bodySmall, color = TxColors.Danger)
        }
        Text(if (i.isNc) tr(T.ncTag) else Money.short(i.lineTotal), style = MaterialTheme.typography.bodyLarge, color = if (cancelled) TxColors.Muted else TxColors.Ink)
        if (canCancel) {
            Spacer(Modifier.width(6.dp))
            Surface(onClick = onCancel, shape = MaterialTheme.shapes.small, color = Color.Transparent, border = BorderStroke(1.5.dp, TxColors.Danger), modifier = Modifier.heightIn(min = 40.dp)) {
                Text(tr(T.cancel), Modifier.padding(horizontal = 10.dp, vertical = 8.dp), color = TxColors.Danger, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun InfoDialog(vm: OrderViewModel, onDismiss: () -> Unit) {
    val o by vm.order.collectAsState()
    val dps by vm.deliveryPersons.collectAsState()
    var name by remember { mutableStateOf(o?.customerName ?: "") }
    var phone by remember { mutableStateOf(o?.customerPhone ?: "") }
    var address by remember { mutableStateOf(o?.deliveryAddress ?: "") }
    var ref by remember { mutableStateOf(o?.platformRef ?: "") }
    var guests by remember { mutableStateOf((o?.guests ?: 0).takeIf { it > 0 }?.toString() ?: "") }
    var dp by remember { mutableStateOf(o?.deliveryPersonId) }
    var consent by remember { mutableStateOf(false) }
    var optedOut by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val aggregator = vm.type == OrderType.SWIGGY || vm.type == OrderType.ZOMATO
    LaunchedEffect(Unit) { if (phone.length == 10) vm.lookupCustomer(phone)?.let { c -> consent = c.msgConsentAt != null; optedOut = c.msgOptOut } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(T.customerDetails)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (vm.type == OrderType.SWIGGY || vm.type == OrderType.ZOMATO) TxField(ref, { ref = it }, tr(T.platformOrderId), maxLen = 40)
                TxField(phone, { v ->
                    phone = v.filter(Char::isDigit).take(10)
                    if (phone.length == 10) scope.launch { vm.lookupCustomer(phone).let { c -> if (c != null) { if (name.isBlank()) name = c.name; if (address.isBlank()) address = c.address }; consent = c?.msgConsentAt != null; optedOut = c?.msgOptOut == true } }
                }, tr(T.mobile), keyboard = KeyboardType.Phone)
                TxField(name, { name = it }, tr(T.name), maxLen = 60)
                if (vm.type == OrderType.DELIVERY) {
                    TxField(address, { address = it }, tr(T.address), singleLine = false, maxLen = 200)
                    Dropdown(tr(T.deliveryPerson), listOf<Pair<Long?, String>>(null to tr(T.none)) + dps.map { it.id to it.name }, dp, { dp = it })
                }
                if (vm.type == OrderType.DINE_IN) TxField(guests, { guests = it.filter(Char::isDigit).take(2) }, tr(T.guests), keyboard = KeyboardType.Number)
                if (!aggregator && phone.length == 10) {
                    if (optedOut) Text(tr(L("This customer asked not to get messages.", "इस ग्राहक ने मैसेज के लिए मना किया है।")), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                    else SwitchRow(tr(L("Customer agreed to get messages (WhatsApp / SMS)", "ग्राहक मैसेज पाने के लिए सहमत है (WhatsApp / SMS)")), consent, { consent = it })
                }
            }
        },
        confirmButton = { BigButton(tr(T.save), { vm.saveInfo(name, phone, address, dp, ref, guests.toIntOrNull() ?: 0, consent && !optedOut); onDismiss() }, height = 52.dp) },
        dismissButton = { BigButton(tr(T.close), onDismiss, kind = BtnKind.NEUTRAL, height = 52.dp) },
    )
}

@Composable
fun TablePickDialog(vm: OrderViewModel, title: String, allowOccupied: Boolean, onDismiss: () -> Unit, onPick: (Long) -> Unit) {
    val choices by vm.tableChoices.collectAsState()
    val current = vm.order.collectAsState().value?.tableId
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyVerticalGrid(GridCells.Adaptive(96.dp), Modifier.heightIn(max = 420.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(choices.filter { it.table.id != current && (allowOccupied || !it.occupied) }, key = { it.table.id }) { c ->
                    Surface(
                        onClick = { onPick(c.table.id) }, shape = MaterialTheme.shapes.medium,
                        color = if (c.occupied) TxColors.RunningSoft else TxColors.Surface, border = BorderStroke(1.5.dp, if (c.occupied) TxColors.Running else TxColors.Line),
                        modifier = Modifier.heightIn(min = 72.dp),
                    ) {
                        Column(Modifier.padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                            Text(c.table.name, style = MaterialTheme.typography.titleMedium)
                            Text(if (c.occupied) tr(L("Merge", "जोड़ें")) else tr(T.free), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { BigButton(tr(T.close), onDismiss, kind = BtnKind.NEUTRAL, height = 52.dp) },
    )
}

@Composable
private fun MoveItemsDialog(vm: OrderViewModel, items: List<OrderItem>, onDismiss: () -> Unit) {
    var picked by remember { mutableStateOf(setOf<Long>()) }
    var pickTable by remember { mutableStateOf(false) }
    val active = items.filter { it.status == ItemStatus.ACTIVE }
    if (pickTable) {
        TablePickDialog(vm, tr(T.moveItems), allowOccupied = true, onDismiss = { pickTable = false }) { vm.moveItems(picked.toList(), it); onDismiss() }
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(T.moveItems)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(active, key = { it.id }) { i ->
                    val sel = i.id in picked
                    Surface(
                        onClick = { picked = if (sel) picked - i.id else picked + i.id }, shape = MaterialTheme.shapes.medium,
                        color = if (sel) TxColors.PaySoft else TxColors.Surface, border = BorderStroke(if (sel) 2.dp else 1.dp, if (sel) TxColors.Pay else TxColors.Line),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    ) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("${i.qty} × ${i.fullName}", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                            Text(Money.short(i.lineTotal))
                        }
                    }
                }
            }
        },
        confirmButton = { BigButton(tr(L("Choose table", "टेबल चुनें")), { pickTable = true }, enabled = picked.isNotEmpty(), height = 52.dp) },
        dismissButton = { BigButton(tr(T.close), onDismiss, kind = BtnKind.NEUTRAL, height = 52.dp) },
    )
}
