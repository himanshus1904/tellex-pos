package com.tellex.pos.ui.counter

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavHostController
import com.tellex.pos.cloudproto.OrderItemDto
import com.tellex.pos.cloudproto.SellItemDto
import com.tellex.pos.core.L
import com.tellex.pos.core.Lang
import com.tellex.pos.core.Money
import com.tellex.pos.core.Perm
import com.tellex.pos.core.PrintDocs
import com.tellex.pos.pos.CartLine
import com.tellex.pos.ui.LocalLang
import com.tellex.pos.ui.Routes
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.ReasonDialog
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.components.VegMark
import com.tellex.pos.ui.theme.LocalBrand
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import java.util.UUID

/** Items on the left, the order on the right (one above the other on a phone). [waiter] hides billing. */
@Composable
fun OrderScreen(nav: NavHostController, waiter: Boolean = false, vm: OrderViewModel = hiltViewModel()) {
    val menu by vm.menu.collectAsState()
    val order by vm.order.collectAsState()
    val cart by vm.cart.collectAsState()
    val busy by vm.busy.collectAsState()
    val loadError by vm.loadError.collectAsState()
    val choosing by vm.choosing.collectAsState()
    val done by vm.done.collectAsState()
    LaunchedEffect(done) { if (done) nav.popBackStack() }

    val o = order?.order
    val title = when {
        order?.tableName != null -> tr(L("Table ${order!!.tableName}", "टेबल ${order!!.tableName}"))
        o != null -> "${PrintDocs.typeLabel(o.type)} #${o.no}"
        else -> PrintDocs.typeLabel(vm.type)
    }
    Column(Modifier.fillMaxSize()) {
        var moving by remember { mutableStateOf(false) }
        TxTopBar(title, onBack = { nav.popBackStack() }, subtitle = o?.let { tr(L("Running: ${Money.format(it.amount)}", "चालू: ${Money.format(it.amount)}")) }) {
            if (o != null && o.type == "DINE_IN" && o.billId == null) TextButton({ vm.loadTables(); moving = true }) {
                Text(tr(L("Move table", "टेबल बदलें")), color = LocalBrand.current.onPrimaryDark)
            }
        }
        if (moving) MoveDialog(vm, onDismiss = { moving = false })
        val m = menu
        when {
            m == null && loadError != null -> EmptyState(tr(loadError!!), action = { BigButton(tr(T.retry), { vm.load() }, kind = BtnKind.NEUTRAL) })
            m == null -> EmptyState("…")
            else -> BoxWithConstraints(Modifier.fillMaxSize()) {
                val wide = maxWidth > 760.dp
                var showCart by rememberSaveable { mutableStateOf(false) }
                val canBill = !waiter && vm.session.can(Perm.BILL_AND_PAY)
                val actions: @Composable () -> Unit = {
                    OrderActions(waiter, canBill, cart.isNotEmpty(), o != null, busy,
                        onSend = vm::send,
                        onBill = { if (vm.prepareBill()) nav.navigate(Routes.bill(emptyList())) },
                        onRequestBill = vm::requestBill)
                }
                if (wide) Row(Modifier.fillMaxSize()) {
                    MenuPane(vm, Modifier.weight(1.5f).fillMaxHeight())
                    Column(Modifier.weight(1f).fillMaxHeight().padding(12.dp)) {
                        KotProblems(order?.kots.orEmpty())
                        OrderPane(vm, order?.items.orEmpty(), cart, waiter, Modifier.weight(1f))
                        actions()
                    }
                } else if (!showCart) Column(Modifier.fillMaxSize()) {
                    MenuPane(vm, Modifier.weight(1f))
                    Surface(color = TxColors.Surface, border = BorderStroke(1.dp, TxColors.Line)) {
                        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(tr(L("${cart.sumOf { it.qty }} new · ${Money.format(cart.sumOf { it.lineTotal })}", "${cart.sumOf { it.qty }} नए · ${Money.format(cart.sumOf { it.lineTotal })}")),
                                style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                            BigButton(tr(L("View order", "ऑर्डर देखें")), { showCart = true }, kind = BtnKind.BRAND, height = 52.dp)
                        }
                    }
                } else Column(Modifier.fillMaxSize().padding(12.dp)) {
                    TextButton({ showCart = false }) { Text(tr(L("← Add more items", "← और आइटम जोड़ें"))) }
                    KotProblems(order?.kots.orEmpty())
                    OrderPane(vm, order?.items.orEmpty(), cart, waiter, Modifier.weight(1f))
                    actions()
                }
            }
        }
    }
    choosing?.let { ItemChooserDialog(vm, it) }
}

@Composable
private fun MoveDialog(vm: OrderViewModel, onDismiss: () -> Unit) {
    val tables by vm.tables.collectAsState()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(L("Move to table", "टेबल पर ले जाएँ"))) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(tr(L("A busy table's order is joined with this one.", "भरी टेबल का ऑर्डर इसके साथ जुड़ जाएगा।")), color = TxColors.Muted)
                tables.forEach { t ->
                    com.tellex.pos.ui.components.ListRow(t.name, t.order?.let { tr(L("Busy · ${Money.format(it.amount)}", "भरी · ${Money.format(it.amount)}")) } ?: tr(L("Free", "खाली")),
                        onClick = { vm.moveTo(t.id); onDismiss() })
                }
            }
        },
        confirmButton = {},
        dismissButton = { BigButton(tr(T.close), onDismiss, kind = BtnKind.NEUTRAL, height = 48.dp) },
    )
}

/** KOTs the kitchen printer has not printed: the waiter tells the kitchen (the kitchen screen shows them anyway). */
@Composable
private fun KotProblems(kots: List<com.tellex.pos.cloudproto.KotDto>) {
    val bad = kots.filter { it.status == "ACTIVE" && (it.print == "FAILED" || it.print == "NO_PRINTER" || it.printLate) }
    if (bad.isEmpty()) return
    Text(tr(L("Not printed in the kitchen yet: KOT ${bad.joinToString { "#" + it.no }}. Tell the kitchen.",
        "किचन में अभी नहीं छपा: KOT ${bad.joinToString { "#" + it.no }}। किचन को बताएँ।")),
        color = TxColors.Danger, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(vertical = 4.dp))
}

@Composable
private fun OrderActions(waiter: Boolean, canBill: Boolean, hasNew: Boolean, hasOrder: Boolean, busy: Boolean, onSend: () -> Unit, onBill: () -> Unit, onRequestBill: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        BigButton(tr(L("Send KOT", "KOT भेजें")), onSend, Modifier.weight(1f), kind = BtnKind.BRAND, icon = Icons.Filled.Send, enabled = hasNew, loading = busy)
        if (canBill) BigButton(tr(L("Bill", "बिल")), onBill, Modifier.weight(1f), icon = Icons.AutoMirrored.Filled.ReceiptLong, enabled = (hasNew || hasOrder) && !busy)
        if (waiter && hasOrder) BigButton(tr(L("Ask for bill", "बिल माँगें")), onRequestBill, Modifier.weight(1f), kind = BtnKind.NEUTRAL, enabled = !busy)
    }
}

@Composable
private fun MenuPane(vm: OrderViewModel, modifier: Modifier) {
    val menu = vm.menu.collectAsState().value ?: return
    val hi = LocalLang.current == Lang.HI
    var cat by rememberSaveable { mutableStateOf<String?>(null) }
    var q by rememberSaveable { mutableStateOf("") }
    val type = vm.orderType()
    val cats = menu.categories.sortedBy { it.sortOrder }
    val shown = remember(menu, cat, q) {
        val query = q.trim().lowercase()
        menu.items.filter { i ->
            (query.isEmpty() && (cat == null || i.categoryId.toString() == cat)) ||
                (query.isNotEmpty() && (i.name.lowercase().contains(query) || i.nameHi.contains(query) || i.code.lowercase() == query))
        }.sortedWith(compareBy({ cats.indexOfFirst { c -> c.id == it.categoryId } }, { it.sortOrder }, { it.name }))
    }
    Column(modifier.padding(horizontal = 12.dp)) {
        TxField(q, { q = it }, tr(T.search), Modifier.padding(top = 8.dp), maxLen = 40)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 8.dp)) {
            item { FilterChip(cat == null, { cat = null }, label = { Text(tr(L("All", "सभी"))) }) }
            items(cats, key = { it.id }) { c -> FilterChip(cat == c.id.toString(), { cat = c.id.toString() }, label = { Text(if (hi && c.nameHi.isNotBlank()) c.nameHi else c.name) }) }
        }
        LazyVerticalGrid(GridCells.Adaptive(150.dp), Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(bottom = 12.dp)) {
            items(shown, key = { it.id }) { i -> ItemTile(i, hi, i.prices.toPriceSet().forType(type), vm.pricer?.needsChoice(i) == true) { vm.tap(i) } }
        }
    }
}

@Composable
private fun ItemTile(i: SellItemDto, hi: Boolean, price: Long, hasChoices: Boolean, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = MaterialTheme.shapes.medium, color = TxColors.Surface, border = BorderStroke(1.dp, TxColors.Line),
        modifier = Modifier.heightIn(min = 84.dp).alpha(if (i.available) 1f else 0.4f)) {
        Column(Modifier.padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                VegMark(i.isVeg); Spacer(Modifier.width(6.dp))
                Text(if (hi && i.nameHi.isNotBlank()) i.nameHi else i.name, style = MaterialTheme.typography.titleSmall, maxLines = 2)
            }
            Spacer(Modifier.weight(1f, fill = false))
            Text((if (hasChoices) "+ " else "") + Money.short(price) + if (!i.available) "  · " + tr(L("Out of stock", "स्टॉक में नहीं")) else "",
                style = MaterialTheme.typography.bodyMedium, color = if (i.available) TxColors.Muted else TxColors.Danger)
        }
    }
}

@Composable
private fun OrderPane(vm: OrderViewModel, sent: List<OrderItemDto>, cart: List<CartLine>, waiter: Boolean, modifier: Modifier) {
    var noteFor by remember { mutableStateOf<CartLine?>(null) }
    var cancelFor by remember { mutableStateOf<OrderItemDto?>(null) }
    val active = sent.filter { it.status == "ACTIVE" }
    LazyColumn(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (active.isNotEmpty()) {
            item { Text(tr(L("Sent to kitchen", "किचन भेजे गए")), style = MaterialTheme.typography.titleSmall, color = TxColors.Muted) }
            items(active, key = { it.id }) { it ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${it.qty} × ${it.name}" + if (it.variant.isNotBlank()) " (${it.variant})" else "", style = MaterialTheme.typography.bodyLarge)
                        val extra = listOfNotNull(it.addons.joinToString(", ") { a -> "+ ${a.name}" }.takeIf { s -> s.isNotBlank() }, it.note.takeIf { n -> n.isNotBlank() },
                            if (it.isNc) "NC" else null, it.kotNo?.let { n -> "KOT $n" })
                        if (extra.isNotEmpty()) Text(extra.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                    }
                    Text(Money.short(it.unitPrice * it.qty), style = MaterialTheme.typography.bodyLarge)
                    if (!waiter) TextButton({ cancelFor = it }) { Text(tr(T.cancel), color = TxColors.Danger) }
                }
            }
        }
        if (cart.isNotEmpty()) {
            item { Text(tr(L("New (not sent)", "नए (भेजे नहीं)")), style = MaterialTheme.typography.titleSmall, color = TxColors.Running, modifier = Modifier.padding(top = 8.dp)) }
            items(cart, key = { it.key }) { l ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(l.title, style = MaterialTheme.typography.bodyLarge)
                        val extra = listOf(l.addonsText, l.note).filter { it.isNotBlank() }.joinToString(" · ")
                        if (extra.isNotBlank()) Text(extra, style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                    }
                    IconButton({ vm.setQty(l.key, l.qty - 1) }) { Icon(Icons.Filled.Remove, "less") }
                    Text("${l.qty}", style = MaterialTheme.typography.titleMedium)
                    IconButton({ vm.setQty(l.key, l.qty + 1) }) { Icon(Icons.Filled.Add, "more") }
                    Text(Money.short(l.lineTotal), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.width(72.dp))
                    TextButton({ noteFor = l }) { Text(tr(L("Note", "नोट"))) }
                }
            }
        }
        if (active.isEmpty() && cart.isEmpty()) item { Text(tr(L("Tap items to add them.", "आइटम जोड़ने के लिए उन्हें दबाएँ।")), color = TxColors.Muted, modifier = Modifier.padding(16.dp)) }
    }
    noteFor?.let { l ->
        var text by remember(l.key) { mutableStateOf(l.note) }
        AlertDialog(onDismissRequest = { noteFor = null }, title = { Text(l.title) },
            text = { TxField(text, { text = it }, tr(L("Note for the kitchen (e.g. less spicy)", "किचन के लिए नोट (जैसे कम तीखा)")), maxLen = 80) },
            confirmButton = { BigButton(tr(T.save), { vm.setNote(l.key, text); noteFor = null }, height = 48.dp) },
            dismissButton = { BigButton(tr(T.close), { noteFor = null }, kind = BtnKind.NEUTRAL, height = 48.dp) })
    }
    cancelFor?.let { it ->
        var qty by remember(it.id) { mutableStateOf(it.qty) }
        ReasonDialog(tr(L("Cancel ${it.name}", "${it.name} रद्द करें")),
            listOf(tr(L("Customer changed mind", "ग्राहक ने मना किया")), tr(L("Wrong item", "गलत आइटम")), tr(L("Out of stock", "स्टॉक खत्म"))),
            tr(L("Cancel item", "आइटम रद्द करें")), onConfirm = { r -> vm.cancelItem(it.id, qty, r); cancelFor = null }, onDismiss = { cancelFor = null },
            extra = if (it.qty > 1) ({
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tr(L("How many", "कितने")), Modifier.weight(1f))
                    IconButton({ qty = (qty - 1).coerceAtLeast(1) }) { Icon(Icons.Filled.Remove, "less") }
                    Text("$qty", style = MaterialTheme.typography.titleMedium)
                    IconButton({ qty = (qty + 1).coerceAtMost(it.qty) }) { Icon(Icons.Filled.Add, "more") }
                }
            }) else null)
    }
}

/** Size and add-on choice for one item, with the same rules the cloud checks. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ItemChooserDialog(vm: OrderViewModel, item: SellItemDto) {
    val p = vm.pricer ?: return
    val hi = LocalLang.current == Lang.HI
    val type = vm.orderType()
    val sizes = p.sizesOf(item.id).filter { it.available }
    val groups = p.groupsOf(item)
    var size by remember(item.id) { mutableStateOf(sizes.singleOrNull()?.id) }
    var picked by remember(item.id) { mutableStateOf(emptyList<UUID>()) }
    val base = sizes.firstOrNull { it.id == size }?.prices?.toPriceSet()?.forType(type) ?: if (sizes.isEmpty()) item.prices.toPriceSet().forType(type) else 0
    val total = base + groups.flatMap { p.addonsOf(it.id) }.filter { it.id in picked }.sumOf { it.price }
    val problems = buildList {
        if (sizes.isNotEmpty() && size == null) add(tr(L("Choose a size", "साइज़ चुनें")))
        groups.forEach { g -> if (p.addonsOf(g.id).count { it.id in picked } < g.minSelect) add(tr(L("Choose at least ${g.minSelect}: ${g.name}", "कम से कम ${g.minSelect} चुनें: ${g.name}"))) }
    }
    @Composable fun chip(label: String, sub: String, on: Boolean, onClick: () -> Unit) = Surface(
        onClick = onClick, shape = MaterialTheme.shapes.medium, color = if (on) LocalBrand.current.primarySoft else TxColors.Surface,
        border = BorderStroke(if (on) 2.dp else 1.dp, if (on) LocalBrand.current.primaryText else TxColors.Line), modifier = Modifier.heightIn(min = 56.dp),
    ) {
        Box(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), contentAlignment = Alignment.CenterStart) {
            Column { Text(label, style = MaterialTheme.typography.titleSmall); if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall, color = TxColors.Muted) }
        }
    }
    AlertDialog(
        onDismissRequest = { vm.choosing.value = null },
        title = { Text(if (hi && item.nameHi.isNotBlank()) item.nameHi else item.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (sizes.isNotEmpty()) {
                    Text(tr(L("Size", "साइज़")), style = MaterialTheme.typography.titleMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        sizes.forEach { v -> chip(if (hi && v.nameHi.isNotBlank()) v.nameHi else v.name, Money.short(v.prices.toPriceSet().forType(type)), size == v.id) { size = v.id } }
                    }
                }
                groups.forEach { g ->
                    val inGroup = p.addonsOf(g.id)
                    val n = inGroup.count { it.id in picked }
                    Text((if (hi && g.nameHi.isNotBlank()) g.nameHi else g.name) + "  " + tr(L("(choose ${g.minSelect}–${if (g.maxSelect == 0) "any" else g.maxSelect})",
                        "(${g.minSelect}–${if (g.maxSelect == 0) "कितने भी" else g.maxSelect} चुनें)")), style = MaterialTheme.typography.titleMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        inGroup.forEach { a ->
                            val on = a.id in picked
                            chip(if (hi && a.nameHi.isNotBlank()) a.nameHi else a.name, if (a.price == 0L) "" else "+ " + Money.short(a.price), on) {
                                picked = when {
                                    on -> picked - a.id
                                    g.maxSelect == 1 -> picked - inGroup.map { it.id }.toSet() + a.id
                                    g.maxSelect > 0 && n >= g.maxSelect -> picked
                                    else -> picked + a.id
                                }
                            }
                        }
                    }
                }
                problems.firstOrNull()?.let { Text(it, color = TxColors.Danger) }
            }
        },
        confirmButton = { BigButton(tr(L("Add  ${Money.short(total)}", "जोड़ें  ${Money.short(total)}")), { vm.addChosen(item, size, picked) }, enabled = problems.isEmpty(), height = 56.dp) },
        dismissButton = { BigButton(tr(T.close), { vm.choosing.value = null }, kind = BtnKind.NEUTRAL, height = 56.dp) },
    )
}
