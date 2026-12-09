package com.tellex.pos.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.DeliveryDining
import androidx.compose.material.icons.filled.Fastfood
import androidx.compose.material.icons.filled.ShoppingBag
import androidx.compose.material.icons.filled.Storefront
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.db.OrderStatus
import com.tellex.pos.data.db.OrderType
import com.tellex.pos.core.Perm
import com.tellex.pos.ui.Routes
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.components.ListRow
import com.tellex.pos.ui.components.StatusPill
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr

fun OrderType.label(): L = when (this) {
    OrderType.DINE_IN -> T.dineIn; OrderType.TAKEAWAY -> T.takeaway; OrderType.DELIVERY -> T.delivery
    OrderType.SWIGGY -> T.swiggy; OrderType.ZOMATO -> T.zomato; OrderType.EXPRESS -> T.quickBill
}

@Composable
fun OrdersPane(nav: NavHostController, vm: HomeViewModel) {
    val open by vm.openOrders.collectAsState()
    val canBill = vm.can(Perm.BILL_AND_PAY)
    LazyVerticalGrid(
        GridCells.Adaptive(220.dp), Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) { Text(tr(L("Start a new order", "नया ऑर्डर शुरू करें")), style = MaterialTheme.typography.titleLarge) }
        if (canBill) item { BigButton(tr(T.quickBill), { nav.navigate(Routes.order(OrderType.EXPRESS)) }, Modifier.fillMaxWidth(), kind = BtnKind.PAY, icon = Icons.Default.Bolt, height = 80.dp) }
        item { BigButton(tr(T.takeaway), { nav.navigate(Routes.order(OrderType.TAKEAWAY)) }, Modifier.fillMaxWidth(), kind = BtnKind.BRAND, icon = Icons.Default.ShoppingBag, height = 80.dp) }
        item { BigButton(tr(T.delivery), { nav.navigate(Routes.order(OrderType.DELIVERY)) }, Modifier.fillMaxWidth(), kind = BtnKind.BRAND, icon = Icons.Default.DeliveryDining, height = 80.dp) }
        item { BigButton(tr(T.swiggy), { nav.navigate(Routes.order(OrderType.SWIGGY)) }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, icon = Icons.Default.Fastfood, height = 80.dp) }
        item { BigButton(tr(T.zomato), { nav.navigate(Routes.order(OrderType.ZOMATO)) }, Modifier.fillMaxWidth(), kind = BtnKind.NEUTRAL, icon = Icons.Default.Storefront, height = 80.dp) }

        item(span = { GridItemSpan(maxLineSpan) }) {
            Text(tr(L("Running orders (%d)", "चल रहे ऑर्डर (%d)"), open.size), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 12.dp))
        }
        if (open.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            Text(tr(L("No running takeaway / delivery orders.", "कोई पार्सल / डिलीवरी ऑर्डर नहीं चल रहा।")), color = TxColors.Muted, style = MaterialTheme.typography.bodyLarge)
        }
        items(open, key = { it.order.id }) { ov ->
            val o = ov.order
            ListRow(
                title = "${tr(o.type.label())} #${o.orderNo}" + if (o.platformRef.isNotBlank()) " • ${o.platformRef}" else "",
                sub = listOf(o.customerName, TimeUtil.time(o.createdAt), "${ov.items} items").filter { it.isNotBlank() }.joinToString(" • "),
                trailing = {
                    Column {
                        Text(Money.short(ov.amount), style = MaterialTheme.typography.titleMedium)
                        if (o.status == OrderStatus.BILLED) StatusPill(tr(T.billPrinted), TxColors.Info, TxColors.InfoSoft)
                    }
                },
                onClick = {
                    if (o.status == OrderStatus.BILLED && o.billId != null && canBill) nav.navigate(Routes.billing(billId = o.billId))
                    else nav.navigate(Routes.order(o.type, orderId = o.id))
                },
            )
        }
    }
}
