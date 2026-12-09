package com.tellex.pos.ui.order

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.tellex.pos.core.L
import com.tellex.pos.core.Lang
import com.tellex.pos.core.Money
import com.tellex.pos.data.db.MenuItem
import com.tellex.pos.data.repo.OrderRepository
import com.tellex.pos.ui.LocalLang
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr

/** Size and add-on chooser for one item. The main device re-checks every rule and price when it is added. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ItemChooserDialog(vm: OrderViewModel, item: MenuItem) {
    val variants by vm.variants.collectAsState()
    val groups by vm.addonGroups.collectAsState()
    val addons by vm.addons.collectAsState()
    val links by vm.groupLinks.collectAsState()
    val hi = LocalLang.current == Lang.HI
    val sizes = variants.filter { it.menuItemId == item.id && it.active }
    val itemGroups = links.filter { it.menuItemId == item.id }.sortedBy { it.sortOrder }.mapNotNull { l -> groups.firstOrNull { it.id == l.groupId && it.active } }
    var size by remember(item.id) { mutableStateOf(sizes.singleOrNull()?.id) }
    var picked by remember(item.id) { mutableStateOf(emptySet<Long>()) }
    val base = sizes.firstOrNull { it.id == size }?.priceFor(vm.type) ?: if (sizes.isEmpty()) item.priceFor(vm.type) else 0
    val total = base + addons.filter { it.id in picked }.sumOf { it.price }
    val problems = buildList {
        if (sizes.isNotEmpty() && size == null) add(tr(L("Choose a size", "साइज़ चुनें")))
        itemGroups.forEach { g ->
            val n = addons.count { it.groupId == g.id && it.id in picked }
            if (n < g.minSelect) add(tr(L("Choose at least %d: %s", "कम से कम %d चुनें: %s"), g.minSelect, g.name))
        }
    }
    @Composable fun chip(label: String, sub: String, on: Boolean, onClick: () -> Unit) = Surface(
        onClick = onClick, shape = MaterialTheme.shapes.medium, color = if (on) TxColors.BrandSoft else TxColors.Surface,
        border = BorderStroke(if (on) 2.dp else 1.dp, if (on) TxColors.Brand else TxColors.Line), modifier = Modifier.heightIn(min = 56.dp),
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
                        sizes.forEach { v -> chip(if (hi && v.nameHi.isNotBlank()) v.nameHi else v.name, Money.short(v.priceFor(vm.type)), size == v.id) { size = v.id } }
                    }
                }
                itemGroups.forEach { g ->
                    val inGroup = addons.filter { it.groupId == g.id && it.active }
                    val n = inGroup.count { it.id in picked }
                    Text((if (hi && g.nameHi.isNotBlank()) g.nameHi else g.name) + "  " + tr(L("(choose %d–%s)", "(%d–%s चुनें)"), g.minSelect, if (g.maxSelect == 0) "∞" else g.maxSelect.toString()),
                        style = MaterialTheme.typography.titleMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        inGroup.forEach { a ->
                            val on = a.id in picked
                            chip(if (hi && a.nameHi.isNotBlank()) a.nameHi else a.name, if (a.price == 0L) "" else "+ " + Money.short(a.price), on) {
                                picked = when {
                                    on -> picked - a.id
                                    g.maxSelect == 1 -> picked - inGroup.map { it.id }.toSet() + a.id   // single choice: swap
                                    g.maxSelect > 0 && n >= g.maxSelect -> picked                       // full: ignore
                                    else -> picked + a.id
                                }
                            }
                        }
                    }
                }
                problems.firstOrNull()?.let { Text(it, color = TxColors.Danger) }
            }
        },
        confirmButton = {
            BigButton(tr(L("Add  %s", "जोड़ें  %s"), Money.short(total)), { vm.addChosen(item, OrderRepository.Choice(size, picked.toList())) }, enabled = problems.isEmpty(), height = 56.dp)
        },
        dismissButton = { BigButton(tr(T.close), { vm.choosing.value = null }, kind = BtnKind.NEUTRAL, height = 56.dp) },
    )
}
