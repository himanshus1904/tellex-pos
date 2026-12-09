package com.tellex.pos.ui

import androidx.compose.runtime.setValue

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.statusBarsPadding
import com.tellex.pos.core.L
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PointOfSale
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.tellex.pos.core.Lang
import com.tellex.pos.data.db.OrderType
import com.tellex.pos.ui.billing.BillingScreen
import com.tellex.pos.ui.components.ApprovalDialog
import com.tellex.pos.ui.home.HomeScreen
import com.tellex.pos.ui.login.LoginScreen
import com.tellex.pos.ui.order.OrderScreen
import com.tellex.pos.ui.setup.SetupScreen
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.more.registerMoreRoutes

object Routes {
    const val LOGIN = "login"
    const val HOME = "home"
    fun order(type: OrderType, tableId: Long? = null, orderId: Long? = null) = "order?type=${type.name}&tableId=${tableId ?: -1}&orderId=${orderId ?: -1}"
    fun billing(orderIds: List<Long> = emptyList(), billId: Long? = null, quick: Boolean = false) = "billing?orders=${orderIds.joinToString(",")}&billId=${billId ?: -1}&quick=$quick"
}

@Composable
fun TellexApp(vm: RootViewModel = hiltViewModel()) {
    val start by vm.start.collectAsState()
    val lang by vm.session.lang.collectAsState()
    val user by vm.session.user.collectAsState()
    val snack = remember { SnackbarHostState() }
    val errorState = remember { mutableErrorFlag() }

    LaunchedEffect(Unit) {
        vm.messages.collect { m ->
            errorState[0] = m.isError
            snack.showSnackbar(m.text.get(vm.session.lang.value), withDismissAction = true, duration = if (m.isError) SnackbarDuration.Long else SnackbarDuration.Short)
        }
    }
    LaunchedEffect(Unit) {
        vm.printerEvents.collect { m ->
            errorState[0] = true
            snack.showSnackbar(m.get(vm.session.lang.value), withDismissAction = true, duration = SnackbarDuration.Long)
        }
    }

    // dark status-bar icons on light screens (setup/login), light icons over the red top bar
    val view = androidx.compose.ui.platform.LocalView.current
    val lightScreen = (start != StartState.Ready && start != StartState.Waiter) || (start == StartState.Ready && user == null)
    androidx.compose.runtime.SideEffect {
        val window = (view.context as? android.app.Activity)?.window ?: return@SideEffect
        androidx.core.view.WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = lightScreen
    }

    CompositionLocalProvider(LocalLang provides lang) {
        Scaffold(
            snackbarHost = {
                SnackbarHost(snack) { data ->
                    Snackbar(
                        data, containerColor = if (errorState[0]) TxColors.Danger else TxColors.Ink, contentColor = Color.White,
                        actionColor = Color.White, dismissActionContentColor = Color.White, modifier = Modifier.padding(12.dp),
                    )
                }
            },
            containerColor = MaterialTheme.colorScheme.background,
        ) { pad ->
            Box(Modifier.fillMaxSize().padding(bottom = pad.calculateBottomPadding())) {
                when (val s = start) {
                    StartState.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = TxColors.Brand) }
                    is StartState.Failed -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                        Text("Could not open the secure database.\n${s.msg}\n\nPlease restart the app. If this keeps happening, contact Tellex support.", style = MaterialTheme.typography.titleMedium, color = TxColors.Danger)
                    }
                    StartState.ChooseMode -> ModeChooser(onLang = vm::setLang, onPick = vm::chooseMode)
                    StartState.Waiter -> com.tellex.pos.ui.waiter.WaiterApp(onLang = vm::setLang, onMainDevice = { vm.chooseMode(com.tellex.pos.sync.DeviceMode.UNSET) })
                    StartState.NeedsSetup -> {
                        var restore by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
                        if (restore) com.tellex.pos.ui.cloud.CloudRestoreSetup(onCancel = { restore = false })
                        else SetupScreen(onDone = { vm.setupDone() }, onLang = vm::setLang, onRestore = { restore = true })
                    }
                    StartState.Ready -> {
                        if (user == null) LoginScreen(onLang = vm::setLang)
                        else MainNav(rememberNavController())
                    }
                }
                ApprovalDialog(vm.approvals)
            }
        }
    }
}

private fun mutableErrorFlag() = BooleanArray(1)

@Composable
private fun MainNav(nav: NavHostController) {
    androidx.compose.foundation.layout.Column(Modifier.fillMaxSize()) {
    // Zomato / Swiggy alarm above every screen until each new order is answered
    com.tellex.pos.ui.online.OnlineAlarm(nav)
    NavHost(nav, startDestination = Routes.HOME, modifier = Modifier.weight(1f)) {
        composable(Routes.HOME) { HomeScreen(nav) }
        composable(
            "order?type={type}&tableId={tableId}&orderId={orderId}",
            arguments = listOf(
                navArgument("type") { type = NavType.StringType; defaultValue = OrderType.DINE_IN.name },
                navArgument("tableId") { type = NavType.LongType; defaultValue = -1L },
                navArgument("orderId") { type = NavType.LongType; defaultValue = -1L },
            ),
        ) { OrderScreen(nav) }
        composable(
            "billing?orders={orders}&billId={billId}&quick={quick}",
            arguments = listOf(
                navArgument("orders") { type = NavType.StringType; defaultValue = "" },
                navArgument("billId") { type = NavType.LongType; defaultValue = -1L },
                navArgument("quick") { type = NavType.BoolType; defaultValue = false },
            ),
        ) { BillingScreen(nav) }
        registerMoreRoutes(nav)
    }
    }
}

@Suppress("unused") private val keepLang = Lang.EN

/** First launch: is this the main billing device or a waiter phone? */
@Composable
private fun ModeChooser(onLang: (Lang) -> Unit, onPick: (com.tellex.pos.sync.DeviceMode) -> Unit) {
    val lang = LocalLang.current
    androidx.compose.foundation.layout.Column(Modifier.fillMaxSize().androidx_statusBars()) {
        androidx.compose.foundation.layout.Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.foundation.Image(androidx.compose.ui.res.painterResource(com.tellex.pos.R.drawable.tellex_logo), "Tellex", Modifier.height(52.dp).weight(1f),
                contentScale = androidx.compose.ui.layout.ContentScale.Fit, alignment = Alignment.CenterStart)
            com.tellex.pos.ui.components.ChoiceRow(listOf(Lang.EN to "English", Lang.HI to "हिंदी"), lang, onLang)
        }
        com.tellex.pos.ui.components.FormColumn {
            Text(tr(L("How will this device be used?", "यह डिवाइस किस काम आएगा?")), style = MaterialTheme.typography.headlineSmall)
            ModeCard(tr(L("Main billing device", "मुख्य बिलिंग डिवाइस")), tr(L("The counter tablet or POS machine. Keeps all data, prints bills and KOTs. Choose this if you have only one device.", "काउंटर टैबलेट या POS मशीन। सारा डेटा रखती है, बिल और KOT प्रिंट करती है। एक ही डिवाइस हो तो यही चुनें।")),
                androidx.compose.material.icons.Icons.Filled.PointOfSale) { onPick(com.tellex.pos.sync.DeviceMode.MAIN) }
            ModeCard(tr(L("Waiter phone", "वेटर फ़ोन")), tr(L("Takes orders at the table and sends KOTs to the main device over the restaurant WiFi.", "टेबल पर ऑर्डर लेता है और रेस्टोरेंट WiFi से मुख्य डिवाइस को KOT भेजता है।")),
                androidx.compose.material.icons.Icons.Filled.PhoneAndroid) { onPick(com.tellex.pos.sync.DeviceMode.WAITER) }
        }
    }
}

@Composable
private fun ModeCard(title: String, sub: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    androidx.compose.material3.Surface(onClick = onClick, shape = MaterialTheme.shapes.large, color = TxColors.Surface,
        border = androidx.compose.foundation.BorderStroke(1.5.dp, TxColors.Line), modifier = Modifier.fillMaxWidth()) {
        androidx.compose.foundation.layout.Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.material3.Icon(icon, null, tint = TxColors.Brand, modifier = Modifier.size(44.dp))
            androidx.compose.foundation.layout.Spacer(Modifier.size(16.dp))
            androidx.compose.foundation.layout.Column {
                Text(title, style = MaterialTheme.typography.titleLarge)
                Text(sub, style = MaterialTheme.typography.bodyLarge, color = TxColors.Muted)
            }
        }
    }
}

private fun Modifier.androidx_statusBars() = this.then(Modifier.statusBarsPadding())
