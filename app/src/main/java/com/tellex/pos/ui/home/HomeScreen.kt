package com.tellex.pos.ui.home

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Assessment
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.ShoppingBag
import androidx.compose.material.icons.filled.TableRestaurant
import androidx.compose.material.icons.filled.WbSunny
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavHostController
import com.tellex.pos.core.L
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.core.Perm
import com.tellex.pos.core.label
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BarAction
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.MoneyField
import com.tellex.pos.ui.components.SectionCard
import com.tellex.pos.ui.components.TxTopBar
import com.tellex.pos.ui.more.MorePane
import com.tellex.pos.ui.reports.ReportsPane
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr

enum class HomeTab(val label: L, val icon: ImageVector) {
    TABLES(T.tables, Icons.Default.TableRestaurant),
    ORDERS(T.orders, Icons.Default.ShoppingBag),
    BILLS(T.bills, Icons.Default.ReceiptLong),
    DASHBOARD(L("Dashboard", "डैशबोर्ड"), Icons.Default.Insights),
    REPORTS(T.reports, Icons.Default.Assessment),
    MORE(T.more, Icons.Default.MoreHoriz),
}

@Composable
fun HomeScreen(nav: NavHostController, vm: HomeViewModel = hiltViewModel()) {
    var tab by rememberSaveable { mutableStateOf(HomeTab.TABLES) }
    val day by vm.currentDay.collectAsState()
    val user by vm.session.user.collectAsState()
    val profile by vm.profile.collectAsState()
    val tabs = HomeTab.entries.filter { it != HomeTab.REPORTS || vm.can(Perm.VIEW_REPORTS) || vm.can(Perm.BILL_AND_PAY) }
        .filter { it != HomeTab.BILLS || vm.can(Perm.BILL_AND_PAY) }
        .filter { it != HomeTab.DASHBOARD || vm.can(Perm.VIEW_REPORTS) }

    // Back never closes the POS by accident: other tabs go to Tables; on Tables it is ignored.
    androidx.activity.compose.BackHandler { if (tab != HomeTab.TABLES) tab = HomeTab.TABLES }

    Column(Modifier.fillMaxSize()) {
        TxTopBar(
            title = profile?.name ?: tr(T.appName),
            subtitle = listOfNotNull(
                day?.let { tr(T.dayOpenSince, TimeUtil.time(it.openedAt)) } ?: tr(T.dayClosed),
                user?.let { "${it.name} (${tr(it.role.label())})" },
            ).joinToString("  •  "),
        ) { BarAction(tr(T.lock), Icons.Default.Lock) { vm.lock() } }
        val license by vm.license.collectAsState()
        com.tellex.pos.ui.license.LicenseBanner(license) { nav.navigate(com.tellex.pos.ui.license.LICENSE_ROUTE) }

        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 720.dp
            val content: @Composable (Modifier) -> Unit = { m ->
                Box(m) {
                    if (day == null && tab in setOf(HomeTab.TABLES, HomeTab.ORDERS)) StartDayCard(vm, nav)
                    else when (tab) {
                        HomeTab.TABLES -> TablesPane(nav, vm)
                        HomeTab.ORDERS -> OrdersPane(nav, vm)
                        HomeTab.BILLS -> BillsPane(nav)
                        HomeTab.DASHBOARD -> com.tellex.pos.ui.dashboard.DashboardPane()
                        HomeTab.REPORTS -> ReportsPane(nav)
                        HomeTab.MORE -> MorePane(nav)
                    }
                }
            }
            if (wide) {
                Row(Modifier.fillMaxSize()) {
                    NavigationRail(containerColor = TxColors.Surface, modifier = Modifier.fillMaxHeight()) {
                        Spacer(Modifier.height(8.dp))
                        tabs.forEach { t ->
                            NavigationRailItem(
                                selected = tab == t, onClick = { tab = t },
                                icon = { Icon(t.icon, null, Modifier.size(30.dp)) },
                                label = { Text(tr(t.label), style = MaterialTheme.typography.labelMedium) },
                                alwaysShowLabel = true,
                                modifier = Modifier.padding(vertical = 6.dp),
                                colors = NavigationRailItemDefaults.colors(selectedIconColor = TxColors.BrandDark, selectedTextColor = TxColors.BrandDark, indicatorColor = TxColors.BrandSoft),
                            )
                        }
                    }
                    VerticalDivider(color = TxColors.Line)
                    content(Modifier.weight(1f).fillMaxHeight())
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    content(Modifier.weight(1f).fillMaxWidth())
                    NavigationBar(containerColor = TxColors.Surface, windowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0)) {
                        tabs.forEach { t ->
                            NavigationBarItem(
                                selected = tab == t, onClick = { tab = t },
                                icon = { Icon(t.icon, null, Modifier.size(28.dp)) },
                                label = { Text(tr(t.label), style = MaterialTheme.typography.labelSmall) },
                                alwaysShowLabel = true,
                                colors = NavigationBarItemDefaults.colors(selectedIconColor = TxColors.BrandDark, selectedTextColor = TxColors.BrandDark, indicatorColor = TxColors.BrandSoft),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StartDayCard(vm: HomeViewModel, nav: NavHostController) {
    var cash by rememberSaveable { mutableStateOf("") }
    val busy by vm.busy.collectAsState()
    val license by vm.license.collectAsState()
    Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
        SectionCard(Modifier.widthIn(max = 520.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.WbSunny, null, Modifier.size(40.dp), tint = TxColors.Running)
                Spacer(Modifier.size(12.dp))
                Text(tr(T.dayClosed), style = MaterialTheme.typography.headlineSmall)
            }
            Text(tr(T.startDayHint), style = MaterialTheme.typography.bodyLarge, color = TxColors.Muted)
            if (license?.canSell == false) {
                Text(tr(com.tellex.pos.ui.license.licenseHeadline(license!!)), style = MaterialTheme.typography.titleMedium, color = TxColors.Danger)
                Text(tr(L("Reports, old bills and backup still work.", "रिपोर्ट, पुराने बिल और बैकअप चलते रहेंगे।")), style = MaterialTheme.typography.bodyLarge)
                BigButton(tr(L("Activate / Renew", "चालू करें / रिन्यू")), { nav.navigate(com.tellex.pos.ui.license.LICENSE_ROUTE) }, Modifier.fillMaxWidth(), height = 64.dp)
            } else if (vm.can(Perm.MANAGE_DAY)) {
                MoneyField(cash, { cash = it }, tr(T.openingCash))
                BigButton(tr(T.startDay), { vm.startDay(cash) }, Modifier.fillMaxWidth(), loading = busy, height = 64.dp)
            } else {
                Text(tr(L("Ask the cashier or manager to start the day.", "कैशियर या मैनेजर से दिन शुरू करवाएँ।")), style = MaterialTheme.typography.titleMedium, color = TxColors.Danger)
            }
        }
    }
}

@Suppress("unused") private val arr = Arrangement.Center
