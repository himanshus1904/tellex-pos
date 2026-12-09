package com.tellex.pos.ui.more

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.data.db.Addon
import com.tellex.pos.data.db.AddonGroup
import com.tellex.pos.data.db.ItemVariant
import com.tellex.pos.data.repo.MasterRepository
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.EmptyState
import com.tellex.pos.ui.components.FormColumn
import com.tellex.pos.ui.components.ListRow
import com.tellex.pos.ui.components.MoneyField
import com.tellex.pos.ui.components.SectionCard
import com.tellex.pos.ui.components.StatusPill
import com.tellex.pos.ui.components.SwitchRow
import com.tellex.pos.ui.components.TxField
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class OptionsViewModel @Inject constructor(private val repo: MasterRepository, events: AppEvents) : BaseViewModel(events) {
    val variants = repo.variants.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val groups = repo.addonGroups.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val addons = repo.addons.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val links = repo.itemGroupLinks.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    private val saved = L("Saved", "सेव हो गया")
    fun saveVariant(v: ItemVariant, done: () -> Unit) = launchSafe { repo.saveVariant(v); events.info(saved); done() }
    fun saveGroup(g: AddonGroup, done: () -> Unit) = launchSafe { repo.saveAddonGroup(g); events.info(saved); done() }
    fun saveAddon(a: Addon, done: () -> Unit) = launchSafe { repo.saveAddon(a); events.info(saved); done() }
    fun setGroups(itemId: Long, ids: List<Long>) = launchSafe { repo.setItemGroups(itemId, ids) }
}

/** Sizes and add-on groups of one saved menu item (shown inside the item editor). */
@Composable
fun ItemOptionsSection(itemId: Long, nav: NavHostController, vm: OptionsViewModel = hiltViewModel()) {
    val variants by vm.variants.collectAsState()
    val groups by vm.groups.collectAsState()
    val links by vm.links.collectAsState()
    var edit by remember { mutableStateOf<ItemVariant?>(null) }
    val mine = variants.filter { it.menuItemId == itemId }
    SectionCard(title = tr(L("Sizes (Half / Full, Regular / Large)", "साइज़ (हाफ़ / फ़ुल, रेगुलर / लार्ज)"))) {
        Text(tr(L("With sizes, staff must pick one; its price replaces the item price.", "साइज़ होने पर स्टाफ़ को एक चुनना होगा; उसकी कीमत आइटम की कीमत की जगह लगेगी।")),
            style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
        mine.forEach { v ->
            ListRow(v.name, sub = Money.format(v.priceDineIn), onClick = { edit = v },
                trailing = { if (!v.active) StatusPill(tr(L("Off", "बंद")), TxColors.Muted, TxColors.Paper) })
        }
        BigButton(tr(L("Add size", "साइज़ जोड़ें")), { edit = ItemVariant(menuItemId = itemId, name = "", priceDineIn = 0, sortOrder = mine.size) }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, height = 52.dp)
    }
    SectionCard(title = tr(L("Add-ons offered with this item", "इस आइटम के साथ ऐड-ऑन"))) {
        val linked = links.filter { it.menuItemId == itemId }.sortedBy { it.sortOrder }.map { it.groupId }
        if (groups.isEmpty()) Text(tr(L("No add-on groups yet.", "अभी कोई ऐड-ऑन ग्रुप नहीं।")), color = TxColors.Muted)
        groups.filter { it.active || it.id in linked }.forEach { g ->
            SwitchRow(g.name, g.id in linked, { on -> vm.setGroups(itemId, if (on) linked + g.id else linked - g.id) },
                sub = tr(L("choose %d–%s", "चुनें %d–%s"), g.minSelect, if (g.maxSelect == 0) "any" else g.maxSelect.toString()))
        }
        BigButton(tr(L("Manage add-on groups", "ऐड-ऑन ग्रुप संभालें")), { nav.navigate("addons") }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, height = 52.dp)
    }
    edit?.let { v -> VariantDialog(v, { vm.saveVariant(it) { edit = null } }) { edit = null } }
}

@Composable
private fun VariantDialog(v: ItemVariant, onSave: (ItemVariant) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(v.name) }; var nameHi by remember { mutableStateOf(v.nameHi) }
    var p1 by remember { mutableStateOf(Money.toInput(v.priceDineIn.takeIf { it > 0 })) }; var p2 by remember { mutableStateOf(Money.toInput(v.priceTakeaway)) }
    var p3 by remember { mutableStateOf(Money.toInput(v.priceDelivery)) }; var p4 by remember { mutableStateOf(Money.toInput(v.priceSwiggy)) }
    var p5 by remember { mutableStateOf(Money.toInput(v.priceZomato)) }; var active by remember { mutableStateOf(v.active) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(L("Size", "साइज़"))) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TxField(name, { name = it }, tr(L("Name (e.g. Half)", "नाम (जैसे हाफ़)")), maxLen = 30)
                TxField(nameHi, { nameHi = it }, tr(T.nameHindi), maxLen = 30)
                MoneyField(p1, { p1 = it }, tr(L("Dine-in price *", "डाइन-इन कीमत *")))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { MoneyField(p2, { p2 = it }, tr(L("Parcel", "पार्सल")), Modifier.weight(1f)); MoneyField(p3, { p3 = it }, tr(L("Delivery", "डिलीवरी")), Modifier.weight(1f)) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { MoneyField(p4, { p4 = it }, "Swiggy", Modifier.weight(1f)); MoneyField(p5, { p5 = it }, "Zomato", Modifier.weight(1f)) }
                SwitchRow(tr(L("Available", "उपलब्ध")), active, { active = it })
            }
        },
        confirmButton = { BigButton(tr(T.save), {
            fun opt(s: String) = if (s.isBlank()) null else Money.parse(s) ?: -1L
            onSave(v.copy(name = name, nameHi = nameHi, priceDineIn = Money.parse(p1) ?: 0, priceTakeaway = opt(p2), priceDelivery = opt(p3), priceSwiggy = opt(p4), priceZomato = opt(p5), active = active))
        }, height = 52.dp) },
        dismissButton = { BigButton(tr(T.close), onDismiss, kind = BtnKind.NEUTRAL, height = 52.dp) },
    )
}

/** More → Add-on groups: groups (Extra toppings, choose 0–3) and their add-ons. */
@Composable
fun AddonGroupsScreen(nav: NavHostController, vm: OptionsViewModel = hiltViewModel()) {
    val groups by vm.groups.collectAsState()
    val addons by vm.addons.collectAsState()
    var editGroup by remember { mutableStateOf<AddonGroup?>(null) }
    var editAddon by remember { mutableStateOf<Addon?>(null) }
    Column(Modifier.fillMaxSize()) {
        TxTopBar(tr(L("Add-on groups", "ऐड-ऑन ग्रुप")), onBack = { nav.popBackStack() })
        FormColumn {
            Text(tr(L("Make a group (e.g. Extra toppings), add its choices, then turn the group on for items in the item editor.",
                "एक ग्रुप बनाएँ (जैसे एक्स्ट्रा टॉपिंग), उसके विकल्प जोड़ें, फिर आइटम एडिटर में ग्रुप चालू करें।")), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
            if (groups.isEmpty()) EmptyState(tr(L("No add-on groups yet", "अभी कोई ऐड-ऑन ग्रुप नहीं")))
            groups.forEach { g ->
                SectionCard(title = g.name + if (!g.active) " (" + tr(L("off", "बंद")) + ")" else "") {
                    Text(tr(L("Customer chooses %d to %s", "ग्राहक %d से %s तक चुनता है"), g.minSelect, if (g.maxSelect == 0) tr(L("any number", "कितने भी")) else g.maxSelect.toString()),
                        style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                    addons.filter { it.groupId == g.id }.forEach { a ->
                        ListRow(a.name, sub = if (a.price == 0L) tr(L("Free", "मुफ़्त")) else "+ " + Money.format(a.price), onClick = { editAddon = a },
                            trailing = { if (!a.active) StatusPill(tr(L("Off", "बंद")), TxColors.Muted, TxColors.Paper) })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        BigButton(tr(L("Add choice", "विकल्प जोड़ें")), { editAddon = Addon(groupId = g.id, name = "", sortOrder = addons.count { it.groupId == g.id }) }, Modifier.weight(1f), kind = BtnKind.NEUTRAL, height = 48.dp)
                        BigButton(tr(L("Edit group", "ग्रुप बदलें")), { editGroup = g }, Modifier.weight(1f), kind = BtnKind.NEUTRAL, height = 48.dp)
                    }
                }
            }
            BigButton(tr(L("New add-on group", "नया ऐड-ऑन ग्रुप")), { editGroup = AddonGroup(name = "", sortOrder = groups.size) }, Modifier.fillMaxWidth(), height = 56.dp)
        }
    }
    editGroup?.let { g ->
        var name by remember(g) { mutableStateOf(g.name) }; var nameHi by remember(g) { mutableStateOf(g.nameHi) }
        var min by remember(g) { mutableStateOf(g.minSelect.toString()) }; var max by remember(g) { mutableStateOf(g.maxSelect.toString()) }
        var active by remember(g) { mutableStateOf(g.active) }
        AlertDialog(
            onDismissRequest = { editGroup = null },
            title = { Text(tr(L("Add-on group", "ऐड-ऑन ग्रुप"))) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TxField(name, { name = it }, tr(L("Name (e.g. Extra toppings)", "नाम (जैसे एक्स्ट्रा टॉपिंग)")), maxLen = 40)
                    TxField(nameHi, { nameHi = it }, tr(T.nameHindi), maxLen = 40)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TxField(min, { min = it.filter(Char::isDigit).take(2) }, tr(L("Must choose at least", "कम से कम चुनें")), Modifier.weight(1f), keyboard = KeyboardType.Number)
                        TxField(max, { max = it.filter(Char::isDigit).take(2) }, tr(L("At most (0 = any)", "ज़्यादा से ज़्यादा (0 = कितने भी)")), Modifier.weight(1f), keyboard = KeyboardType.Number)
                    }
                    SwitchRow(tr(L("Group in use", "ग्रुप चालू")), active, { active = it })
                }
            },
            confirmButton = { BigButton(tr(T.save), { vm.saveGroup(g.copy(name = name, nameHi = nameHi, minSelect = min.toIntOrNull() ?: 0, maxSelect = max.toIntOrNull() ?: 0, active = active)) { editGroup = null } }, height = 52.dp) },
            dismissButton = { BigButton(tr(T.close), { editGroup = null }, kind = BtnKind.NEUTRAL, height = 52.dp) },
        )
    }
    editAddon?.let { a ->
        var name by remember(a) { mutableStateOf(a.name) }; var nameHi by remember(a) { mutableStateOf(a.nameHi) }
        var price by remember(a) { mutableStateOf(Money.toInput(a.price.takeIf { it > 0 })) }; var veg by remember(a) { mutableStateOf(a.isVeg) }
        var active by remember(a) { mutableStateOf(a.active) }
        AlertDialog(
            onDismissRequest = { editAddon = null },
            title = { Text(tr(L("Add-on", "ऐड-ऑन"))) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TxField(name, { name = it }, tr(L("Name (e.g. Extra cheese)", "नाम (जैसे एक्स्ट्रा चीज़)")), maxLen = 40)
                    TxField(nameHi, { nameHi = it }, tr(T.nameHindi), maxLen = 40)
                    MoneyField(price, { price = it }, tr(L("Extra price (blank = free)", "अतिरिक्त कीमत (खाली = मुफ़्त)")))
                    SwitchRow(tr(L("Veg", "वेज")), veg, { veg = it })
                    SwitchRow(tr(L("Available", "उपलब्ध")), active, { active = it })
                }
            },
            confirmButton = { BigButton(tr(T.save), { vm.saveAddon(a.copy(name = name, nameHi = nameHi, price = if (price.isBlank()) 0 else Money.parse(price) ?: -1, isVeg = veg, active = active)) { editAddon = null } }, height = 52.dp) },
            dismissButton = { BigButton(tr(T.close), { editAddon = null }, kind = BtnKind.NEUTRAL, height = 52.dp) },
        )
    }
}
