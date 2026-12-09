package com.tellex.pos.ui.more

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.Badge
import androidx.compose.material.icons.filled.Business
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.DeliveryDining
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Inventory
import androidx.compose.material.icons.filled.Kitchen
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material.icons.filled.NightsStay
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Receipt
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.TableRestaurant
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.filled.Wallet
import androidx.compose.material.icons.filled.WorkspacePremium
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.tellex.pos.BuildConfig
import com.tellex.pos.core.L
import com.tellex.pos.core.Perm
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.ListRow
import com.tellex.pos.ui.reports.ReportScreen
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr

private data class Entry(val label: L, val icon: ImageVector, val route: String, val perm: Perm?)
private data class Section(val title: L, val entries: List<Entry>)

private val sections = listOf(
    Section(L("Daily", "रोज़ का काम"), listOf(
        Entry(L("End Day (Z report)", "दिन बंद (Z रिपोर्ट)"), Icons.Default.NightsStay, "dayend", Perm.MANAGE_DAY),
        Entry(L("Customers & credit", "ग्राहक और उधार"), Icons.Default.People, "customers", Perm.CUSTOMERS),
        Entry(L("Expenses", "खर्च"), Icons.Default.Wallet, "expenses", Perm.EXPENSES),
        Entry(L("Stock", "स्टॉक"), Icons.Default.Inventory, "stock", Perm.STOCK),
        Entry(L("Online orders (Zomato / Swiggy)", "ऑनलाइन ऑर्डर (Zomato / Swiggy)"), Icons.Default.DeliveryDining, "online", Perm.ACCEPT_ONLINE_ORDER),
        Entry(L("Swiggy / Zomato payouts", "Swiggy / Zomato भुगतान"), Icons.Default.Receipt, "payouts", Perm.VIEW_REPORTS),
    )),
    Section(L("Menu & tables", "मेनू और टेबल"), listOf(
        Entry(L("Menu items", "मेनू आइटम"), Icons.Default.MenuBook, "menu", Perm.MANAGE_MASTERS),
        Entry(L("Bulk import menu (CSV)", "मेनू एक साथ जोड़ें (CSV)"), Icons.Default.UploadFile, "import", Perm.MANAGE_MASTERS),
        Entry(L("Categories", "कैटेगरी"), Icons.Default.Category, "categories", Perm.MANAGE_MASTERS),
        Entry(L("Add-on groups (toppings, extras)", "ऐड-ऑन ग्रुप (टॉपिंग, एक्स्ट्रा)"), Icons.Default.MenuBook, "addons", Perm.MANAGE_MASTERS),
        Entry(L("Kitchens / sections", "किचन / सेक्शन"), Icons.Default.Kitchen, "kitchens", Perm.MANAGE_MASTERS),
        Entry(L("Tables & areas", "टेबल और एरिया"), Icons.Default.TableRestaurant, "tables", Perm.MANAGE_MASTERS),
    )),
    Section(L("People", "लोग"), listOf(
        Entry(L("Staff & PINs", "स्टाफ और PIN"), Icons.Default.Badge, "staff", Perm.MANAGE_MASTERS),
        Entry(L("Delivery persons", "डिलीवरी बॉय"), Icons.Default.DeliveryDining, "delivery", Perm.MANAGE_MASTERS),
    )),
    Section(L("Settings", "सेटिंग"), listOf(
        Entry(L("Company, GST & bill", "कंपनी, GST और बिल"), Icons.Default.Business, "company", Perm.COMPANY_SETTINGS),
        Entry(L("Billing rules & charges", "बिलिंग नियम और चार्ज"), Icons.Default.Receipt, "possettings", Perm.MANAGE_MASTERS),
        Entry(L("Printers", "प्रिंटर"), Icons.Default.Print, "printers", Perm.MANAGE_MASTERS),
        Entry(L("Messages (SMS, WhatsApp, RCS)", "मैसेज (SMS, WhatsApp, RCS)"), Icons.Default.Settings, "messaging", Perm.MANAGE_MESSAGING),
        Entry(L("Devices & screens (WiFi)", "डिवाइस और स्क्रीन (WiFi)"), Icons.Default.Devices, "devices", Perm.MANAGE_MASTERS),
        Entry(L("Backup & restore", "बैकअप और रिस्टोर"), Icons.Default.Backup, "backup", Perm.MANAGE_MASTERS),
        Entry(L("Cloud & owner app", "क्लाउड और मालिक ऐप"), Icons.Default.Backup, "cloud", Perm.MANAGE_CLOUD),
        Entry(L("License & plan", "लाइसेंस और प्लान"), Icons.Default.WorkspacePremium, "license", null),
        Entry(L("Language / भाषा", "भाषा / Language"), Icons.Default.Language, "language", null),
        Entry(L("Change my PIN", "मेरा PIN बदलें"), Icons.Default.Lock, "mypin", null),
    )),
)

@Composable
fun MorePane(nav: NavHostController, vm: com.tellex.pos.ui.reports.ReportsListViewModel = hiltViewModel()) {
    LazyVerticalGrid(
        GridCells.Adaptive(300.dp), Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        sections.forEach { s ->
            val visible = s.entries.filter { it.perm == null || vm.session.can(it.perm) }
            if (visible.isEmpty()) return@forEach
            item(span = { GridItemSpan(maxLineSpan) }, key = s.title.en) { Text(tr(s.title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 8.dp)) }
            items(visible, key = { it.route }) { e -> ListRow(tr(e.label), leading = { Icon(e.icon, null, tint = TxColors.Brand) }, onClick = { nav.navigate(e.route) }) }
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Text("Tellex POS v${BuildConfig.VERSION_NAME} • ${tr(L("Data is stored encrypted on this device.", "डेटा इस डिवाइस पर एन्क्रिप्टेड रखा है।"))}", color = TxColors.Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 16.dp))
        }
    }
}

fun NavGraphBuilder.registerMoreRoutes(nav: NavHostController) {
    composable("report/{type}") { ReportScreen(nav) }
    composable("menu") { MenuItemsScreen(nav) }
    composable("menuEdit/{id}") { MenuItemEditScreen(nav, it.arguments?.getString("id")?.toLongOrNull() ?: 0L) }
    composable("import") { BulkImportScreen(nav) }
    composable("categories") { CategoriesScreen(nav) }
    composable("addons") { AddonGroupsScreen(nav) }
    composable("kitchens") { KitchensScreen(nav) }
    composable("tables") { TablesSetupScreen(nav) }
    composable("staff") { StaffScreen(nav) }
    composable("delivery") { DeliveryPersonsScreen(nav) }
    composable("printers") { PrintersScreen(nav) }
    composable("company") { CompanyScreen(nav) }
    composable("possettings") { PosSettingsScreen(nav) }
    with(com.tellex.pos.ui.messaging.MessagingRoutes) { register(nav) }
    composable("language") { LanguageScreen(nav) }
    composable("mypin") { ChangePinScreen(nav) }
    composable("dayend") { com.tellex.pos.ui.day.DayEndScreen(nav) }
    composable("customers") { com.tellex.pos.ui.customers.CustomersScreen(nav) }
    composable("customer/{id}") { com.tellex.pos.ui.customers.CustomerDetailScreen(nav, it.arguments?.getString("id")?.toLongOrNull() ?: 0L) }
    composable("expenses") { com.tellex.pos.ui.expenses.ExpensesScreen(nav) }
    composable("stock") { com.tellex.pos.ui.stock.StockScreen(nav) }
    composable("backup") { com.tellex.pos.ui.backup.BackupScreen(nav) }
    composable("online") { com.tellex.pos.ui.online.OnlineOrdersScreen(nav) }
    composable("cloud") { com.tellex.pos.ui.cloud.CloudScreen(nav) }
    composable("payouts") { com.tellex.pos.ui.payouts.PayoutsScreen(nav) }
    composable("devices") { com.tellex.pos.ui.devices.DevicesScreen(nav) }
    composable(com.tellex.pos.ui.license.LICENSE_ROUTE) { com.tellex.pos.ui.license.LicenseScreen(nav) }
}
