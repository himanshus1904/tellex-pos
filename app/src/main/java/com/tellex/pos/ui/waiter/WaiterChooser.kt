package com.tellex.pos.ui.waiter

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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.sync.server.ItemDto
import com.tellex.pos.sync.server.MenuDto
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr

/** Waiter phone: size / add-on chooser. The main device checks the choice and sets the price. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WaiterChooser(menu: MenuDto, item: ItemDto, type: String, onAdd: (Long?, List<Long>) -> Unit, onDismiss: () -> Unit) {
    val sizes = menu.variants.filter { it.itemId == item.id }
    val groups = menu.itemGroups[item.id.toString()].orEmpty().mapNotNull { g -> menu.groups.firstOrNull { it.id == g } }
    var size by remember(item.id) { mutableStateOf(sizes.singleOrNull()?.id) }
    var picked by remember(item.id) { mutableStateOf(emptyList<Long>()) }
    fun vp(p: Map<String, Long>) = p[type] ?: p["DINE_IN"] ?: 0
    val total = (sizes.firstOrNull { it.id == size }?.let { vp(it.prices) } ?: if (sizes.isEmpty()) vp(item.prices) else 0) +
        groups.flatMap { it.addons }.filter { it.id in picked }.sumOf { it.price }
    val problem = when {
        sizes.isNotEmpty() && size == null -> tr(L("Choose a size", "साइज़ चुनें"))
        else -> groups.firstOrNull { g -> g.addons.count { it.id in picked } < g.min }?.let { tr(L("Choose at least %d: %s", "कम से कम %d चुनें: %s"), it.min, it.name) }
    }
    @Composable fun chip(label: String, on: Boolean, onClick: () -> Unit) = Surface(
        onClick = onClick, shape = MaterialTheme.shapes.medium, color = if (on) TxColors.BrandSoft else TxColors.Surface,
        border = BorderStroke(if (on) 2.dp else 1.dp, if (on) TxColors.Brand else TxColors.Line), modifier = Modifier.heightIn(min = 52.dp),
    ) { Box(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), contentAlignment = Alignment.CenterStart) { Text(label, style = MaterialTheme.typography.titleSmall) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(item.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (sizes.isNotEmpty()) {
                    Text(tr(L("Size", "साइज़")), style = MaterialTheme.typography.titleMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        sizes.forEach { v -> chip("${v.name} · ${Money.short(vp(v.prices))}", size == v.id) { size = v.id } }
                    }
                }
                groups.forEach { g ->
                    Text("${g.name} (${g.min}–${if (g.max == 0) "∞" else g.max})", style = MaterialTheme.typography.titleMedium)
                    val mine = g.addons.map { it.id }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        g.addons.forEach { a ->
                            val on = a.id in picked
                            chip(a.name + if (a.price > 0) " +${Money.short(a.price)}" else "", on) {
                                val n = picked.count { it in mine }
                                picked = when {
                                    on -> picked - a.id
                                    g.max == 1 -> picked.filter { it !in mine } + a.id
                                    g.max > 0 && n >= g.max -> picked
                                    else -> picked + a.id
                                }
                            }
                        }
                    }
                }
                problem?.let { Text(it, color = TxColors.Danger) }
            }
        },
        confirmButton = { BigButton(tr(L("Add  %s", "जोड़ें  %s"), Money.short(total)), { onAdd(size, picked) }, enabled = problem == null, height = 52.dp) },
        dismissButton = { BigButton(tr(T.close), onDismiss, kind = BtnKind.NEUTRAL, height = 52.dp) },
    )
}
