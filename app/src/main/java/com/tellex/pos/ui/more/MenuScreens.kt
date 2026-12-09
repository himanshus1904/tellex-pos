package com.tellex.pos.ui.more

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavHostController
import coil.compose.AsyncImage
import com.tellex.pos.core.Bps
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.data.db.MenuItem
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BarAction
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ChoiceRow
import com.tellex.pos.ui.components.Dropdown
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.FormColumn
import com.tellex.pos.ui.components.ListRow
import com.tellex.pos.ui.components.MoneyField
import com.tellex.pos.ui.components.SectionCard
import com.tellex.pos.ui.components.StatusPill
import com.tellex.pos.ui.components.SwitchRow
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.components.VegMark
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr

@Composable
fun MenuItemsScreen(nav: NavHostController, vm: MastersViewModel = hiltViewModel()) {
    val items by vm.items.collectAsState()
    val cats by vm.categories.collectAsState()
    var q by rememberSaveable { mutableStateOf("") }
    var cat by rememberSaveable { mutableStateOf<Long?>(null) }
    val catName = cats.associate { it.id to it.name }
    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Menu items", "मेनू आइटम")), onBack = { nav.popBackStack() }) { BarAction(tr(T.add), Icons.Default.Add) { nav.navigate("menuEdit/0") } }
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TxField(q, { q = it }, tr(T.searchItems), maxLen = 30)
            ChoiceRow(listOf<Pair<Long?, String>>(null to tr(T.all)) + cats.map { it.id to it.name }, cat, { cat = it })
        }
        val list = items.filter { (cat == null || it.categoryId == cat) && (q.isBlank() || it.name.contains(q, true) || it.code.equals(q, true)) }
        if (list.isEmpty()) EmptyState(tr(T.noItemsFound), icon = Icons.Default.MenuBook, action = { BigButton(tr(T.add), { nav.navigate("menuEdit/0") }, icon = Icons.Default.Add) })
        else LazyColumn(contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(list, key = { it.id }) { i ->
                ListRow(
                    title = "${i.code} • ${i.name}", sub = listOfNotNull(catName[i.categoryId], i.nameHi.takeIf { it.isNotBlank() }, if (i.trackStock) "Stock: ${i.stockQty}" else null).joinToString(" • "),
                    leading = { VegMark(i.isVeg, 20.dp) },
                    trailing = { Column(horizontalAlignment = Alignment.End) { Text(Money.short(i.priceDineIn), style = MaterialTheme.typography.titleMedium); if (!i.active) StatusPill(tr(T.inactive), TxColors.Danger, TxColors.BrandSoft) } },
                    onClick = { nav.navigate("menuEdit/${i.id}") },
                )
            }
        }
    }
}

@Composable
fun MenuItemEditScreen(nav: NavHostController, id: Long, vm: MastersViewModel = hiltViewModel()) {
    val cats by vm.categories.collectAsState()
    val kitchens by vm.kitchens.collectAsState()
    val busy by vm.busy.collectAsState()
    var loaded by remember { mutableStateOf(false) }
    var orig by remember { mutableStateOf<MenuItem?>(null) }
    var code by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var nameHi by remember { mutableStateOf("") }
    var catId by remember { mutableStateOf<Long?>(null) }
    var kitchenId by remember { mutableStateOf<Long?>(null) }
    var veg by remember { mutableStateOf(true) }
    var tax by remember { mutableStateOf("") }
    var p1 by remember { mutableStateOf("") }; var p2 by remember { mutableStateOf("") }; var p3 by remember { mutableStateOf("") }
    var p4 by remember { mutableStateOf("") }; var p5 by remember { mutableStateOf("") }
    var track by remember { mutableStateOf(false) }
    var low by remember { mutableStateOf("") }
    var active by remember { mutableStateOf(true) }
    var image by remember { mutableStateOf<String?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri -> if (uri != null) vm.copyImage(uri)?.let { image = it } }

    LaunchedEffect(id) {
        if (id > 0) vm.item(id)?.let { i ->
            orig = i; code = i.code; name = i.name; nameHi = i.nameHi; catId = i.categoryId; kitchenId = i.kitchenId; veg = i.isVeg
            tax = i.taxBps?.let { Bps.format(it).removeSuffix("%") } ?: ""; p1 = Money.toInput(i.priceDineIn); p2 = Money.toInput(i.priceTakeaway); p3 = Money.toInput(i.priceDelivery)
            p4 = Money.toInput(i.priceSwiggy); p5 = Money.toInput(i.priceZomato); track = i.trackStock; low = i.lowStockAlert.takeIf { it > 0 }?.toString() ?: ""; active = i.active; image = i.imagePath
        } else code = vm.nextCode()
        loaded = true
    }
    LaunchedEffect(cats) { if (catId == null && id == 0L) catId = cats.firstOrNull()?.id }

    Column(Modifier.fillMaxSize()) {
        TxTopBar(if (id > 0) tr(L("Edit item", "आइटम बदलें")) else tr(L("New item", "नया आइटम")), onBack = { nav.popBackStack() })
        if (!loaded) return@Column
        FormColumn {
            SectionCard {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TxField(code, { code = it.uppercase() }, tr(L("Short code *", "शॉर्ट कोड *")), Modifier.weight(1f), maxLen = 10)
                    ChoiceRow(listOf(true to tr(L("Veg", "वेज")), false to tr(L("Non-veg", "नॉन-वेज"))), veg, { veg = it }, Modifier.weight(1.4f))
                }
                TxField(name, { name = it }, tr(L("Item name *", "आइटम का नाम *")), maxLen = 60)
                TxField(nameHi, { nameHi = it }, tr(T.nameHindi), maxLen = 60)
                Dropdown(tr(L("Category *", "कैटेगरी *")), cats.filter { it.active }.map { it.id to it.name }, catId, { catId = it })
                Dropdown(tr(L("Kitchen (blank = category's kitchen)", "किचन (खाली = कैटेगरी का किचन)")), listOf<Pair<Long?, String>>(null to tr(L("Same as category", "कैटेगरी जैसा"))) + kitchens.map { it.id to it.name }, kitchenId, { kitchenId = it })
            }
            SectionCard(title = tr(L("Prices", "कीमतें"))) {
                MoneyField(p1, { p1 = it }, tr(L("Dine-in price *", "डाइन-इन कीमत *")))
                Text(tr(L("Leave blank to use the dine-in price", "खाली छोड़ें तो डाइन-इन कीमत लगेगी")), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { MoneyField(p2, { p2 = it }, tr(L("Parcel", "पार्सल")), Modifier.weight(1f)); MoneyField(p3, { p3 = it }, tr(L("Delivery", "डिलीवरी")), Modifier.weight(1f)) }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { MoneyField(p4, { p4 = it }, "Swiggy", Modifier.weight(1f)); MoneyField(p5, { p5 = it }, "Zomato", Modifier.weight(1f)) }
                TxField(tax, { tax = it }, tr(L("GST % (blank = restaurant default)", "GST % (खाली = डिफ़ॉल्ट)")), keyboard = KeyboardType.Decimal, maxLen = 5)
            }
            if (id > 0) ItemOptionsSection(id, nav)
            else Text(tr(L("Save the item first, then open it again to add sizes and add-ons.", "पहले आइटम सेव करें, फिर साइज़ और ऐड-ऑन जोड़ने के लिए दोबारा खोलें।")),
                style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
            SectionCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (image != null) AsyncImage(image, null, Modifier.size(72.dp).clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Crop)
                    Spacer(Modifier.width(12.dp))
                    BigButton(tr(L("Choose photo", "फ़ोटो चुनें")), { pick.launch("image/*") }, kind = BtnKind.NEUTRAL, icon = Icons.Default.Image, height = 52.dp)
                    if (image != null) { Spacer(Modifier.width(8.dp)); BigButton(tr(T.delete), { image = null }, kind = BtnKind.DANGER, height = 52.dp) }
                }
                SwitchRow(tr(L("Track stock for this item", "इस आइटम का स्टॉक रखें")), track, { track = it }, sub = orig?.takeIf { it.trackStock }?.let { "Current: ${it.stockQty}" })
                if (track) TxField(low, { low = it.filter(Char::isDigit).take(6) }, tr(L("Low stock alert at", "कम स्टॉक चेतावनी")), keyboard = KeyboardType.Number)
                SwitchRow(tr(L("Available (show on menu)", "उपलब्ध (मेनू में दिखाएँ)")), active, { active = it })
            }
            BigButton(tr(T.save), {
                fun opt(s: String) = if (s.isBlank()) null else Money.parse(s) ?: -1L
                vm.saveItem(
                    MenuItem(
                        id = orig?.id ?: 0, code = code, name = name, nameHi = nameHi, categoryId = catId ?: 0, kitchenId = kitchenId, isVeg = veg,
                        taxBps = if (tax.isBlank()) null else Bps.parse(tax) ?: -1, priceDineIn = Money.parse(p1) ?: 0,
                        priceTakeaway = opt(p2), priceDelivery = opt(p3), priceSwiggy = opt(p4), priceZomato = opt(p5),
                        imagePath = image, trackStock = track, stockQty = orig?.stockQty ?: 0, lowStockAlert = low.toLongOrNull() ?: 0,
                        sortOrder = orig?.sortOrder ?: 0, active = active,
                    )
                ) { nav.popBackStack() }
            }, Modifier.fillMaxWidth(), loading = busy, height = 64.dp)
        }
    }
}

@Composable
fun BulkImportScreen(nav: NavHostController, vm: MastersViewModel = hiltViewModel()) {
    val rows by vm.importRows.collectAsState()
    val busy by vm.busy.collectAsState()
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) vm.parseCsv(uri) }
    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Bulk import menu", "मेनू एक साथ जोड़ें")), onBack = { nav.popBackStack() })
        FormColumn {
            SectionCard(title = tr(L("How it works", "कैसे करें"))) {
                Text(tr(L("1. Download the template and fill it in Excel / Google Sheets.\n2. Save as CSV.\n3. Choose the file here. We check every row before saving anything.",
                    "1. टेम्पलेट डाउनलोड करें और Excel / Google Sheets में भरें।\n2. CSV में सेव करें।\n3. यहाँ फ़ाइल चुनें। सेव करने से पहले हर पंक्ति जाँची जाएगी।")), style = MaterialTheme.typography.bodyLarge)
                Text(com.tellex.pos.data.repo.MasterRepository.CSV_HEADER, style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    BigButton(tr(L("Get template", "टेम्पलेट लें")), { vm.shareTemplate() }, Modifier.weight(1f), kind = BtnKind.NEUTRAL)
                    BigButton(tr(L("Choose CSV file", "CSV फ़ाइल चुनें")), { pick.launch(arrayOf("text/*", "application/csv", "application/vnd.ms-excel", "*/*")) }, Modifier.weight(1f), kind = BtnKind.BRAND, loading = busy)
                }
            }
            rows?.let { list ->
                val bad = list.filter { it.error != null }
                SectionCard(title = "${list.size} rows • ${bad.size} errors") {
                    if (bad.isEmpty()) {
                        Text(tr(L("All rows are valid.", "सभी पंक्तियाँ सही हैं।")), color = TxColors.Pay, style = MaterialTheme.typography.titleMedium)
                        list.take(8).forEach { r -> Text("${r.item?.code} • ${r.item?.name} • ${r.categoryName} • ${Money.short(r.item?.priceDineIn ?: 0)}") }
                        BigButton(tr(L("Import %d items", "%d आइटम जोड़ें"), list.size), { vm.importNow { nav.popBackStack() } }, Modifier.fillMaxWidth(), loading = busy)
                    } else {
                        Text(tr(L("Fix these rows in the file and choose it again:", "फ़ाइल में ये पंक्तियाँ ठीक करें और फिर चुनें:")), color = TxColors.Danger)
                        bad.take(50).forEach { r -> Text("Row ${r.line}: ${r.error}", color = TxColors.Danger) }
                    }
                }
            }
        }
    }
}
