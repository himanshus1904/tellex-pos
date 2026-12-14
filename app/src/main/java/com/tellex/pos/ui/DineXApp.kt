package com.tellex.pos.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.tellex.pos.cloudproto.Entitlement
import com.tellex.pos.core.L
import com.tellex.pos.ui.components.ApprovalDialog
import com.tellex.pos.ui.counter.BillScreen
import com.tellex.pos.ui.counter.BillsScreen
import com.tellex.pos.ui.counter.CounterHome
import com.tellex.pos.ui.counter.DayScreen
import com.tellex.pos.ui.counter.OrderScreen
import com.tellex.pos.ui.login.LoginScreen
import com.tellex.pos.ui.register.OtherKindScreen
import com.tellex.pos.ui.register.RegisterScreen
import com.tellex.pos.ui.theme.LocalBrand
import com.tellex.pos.ui.theme.DineXTheme
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.waiter.WaiterApp
import java.util.UUID

object Routes {
    const val HOME = "home"
    const val DAY = "day"
    const val BILLS = "bills"
    const val INSIGHTS = "insights"
    const val ONLINE = "online"
    fun order(type: String, tableId: UUID? = null, orderId: UUID? = null) = "order?type=$type&tableId=${tableId ?: ""}&orderId=${orderId ?: ""}"
    /** [orderIds] empty with [type] = a quick bill typed at the counter. */
    fun bill(orderIds: List<UUID>) = "bill?orders=${orderIds.joinToString(",")}"
}

@Composable
fun DineXApp(vm: RootViewModel = hiltViewModel()) {
    val start by vm.start.collectAsState()
    val lang by vm.session.lang.collectAsState()
    val user by vm.session.user.collectAsState()
    val online by vm.online.collectAsState()
    val ent by vm.entitlement.collectAsState()
    val waiting by vm.onlineWaiting.collectAsState()
    val theme by vm.theme.collectAsState()
    val snack = remember { SnackbarHostState() }
    val errorFlag = remember { BooleanArray(1) }

    LaunchedEffect(Unit) {
        vm.messages.collect { m ->
            errorFlag[0] = m.isError
            snack.showSnackbar(m.text.get(vm.session.lang.value), withDismissAction = true, duration = if (m.isError) SnackbarDuration.Long else SnackbarDuration.Short)
        }
    }
    LaunchedEffect(Unit) { vm.session.signedOut.collect { errorFlag[0] = false; snack.showSnackbar(it.get(vm.session.lang.value), withDismissAction = true) } }

    val view = androidx.compose.ui.platform.LocalView.current
    val lightScreen = user == null
    androidx.compose.runtime.SideEffect {
        val window = (view.context as? android.app.Activity)?.window ?: return@SideEffect
        androidx.core.view.WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = lightScreen
    }

    CompositionLocalProvider(LocalLang provides lang) {
      DineXTheme(theme) {
        Scaffold(
            snackbarHost = {
                SnackbarHost(snack) { data ->
                    Snackbar(data, containerColor = if (errorFlag[0]) TxColors.Danger else TxColors.Ink, contentColor = Color.White,
                        actionColor = Color.White, dismissActionContentColor = Color.White, modifier = Modifier.padding(12.dp))
                }
            },
            containerColor = MaterialTheme.colorScheme.background,
        ) { pad ->
            Box(Modifier.fillMaxSize().padding(bottom = pad.calculateBottomPadding())) {
                when (val s = start) {
                    StartState.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = LocalBrand.current.primaryText) }
                    StartState.Register -> RegisterScreen(onLang = vm::setLang)
                    is StartState.Other -> OtherKindScreen(s.kind)
                    StartState.Counter, StartState.Waiter -> Column(Modifier.fillMaxSize()) {
                        val notice = ent?.usable == false || (user?.offline == true && online)
                        val alert = user == null && s == StartState.Counter && waiting.waiting > 0
                        Notices(ent, user?.offline == true && online, onSignInAgain = vm::signInAgain)
                        // A banner draws under the status bar; what comes after it must not leave that gap again.
                        Column(Modifier.weight(1f).belowBanner(notice)) {
                            if (user == null && s == StartState.Counter) OnlineAlert(vm, onOpen = null)
                            Box(Modifier.weight(1f).belowBanner(alert)) {
                                when {
                                    user == null -> LoginScreen(onLang = vm::setLang)
                                    s == StartState.Counter -> CounterNav(rememberNavController(), vm)
                                    else -> WaiterApp(onLang = vm::setLang)
                                }
                            }
                        }
                    }
                }
                ApprovalDialog(vm.approvals)
            }
        }
      }
    }
}

/** Content under a banner that already drew behind the status bar: the bar's height is used up, so screens must not pad for it again. */
@Composable private fun Modifier.belowBanner(bannerShown: Boolean): Modifier = if (bannerShown) consumeWindowInsets(WindowInsets.statusBars) else this

/** Banners above every screen: billing paused by DineX, or signed in offline while the internet is back. */
@Composable
private fun Notices(ent: Entitlement?, offlineButOnline: Boolean, onSignInAgain: () -> Unit) {
    if (ent != null && !ent.usable) Banner(
        tr(L("Billing is paused for this outlet. ${ent.reason}".trim(), "इस आउटलेट पर बिलिंग रुकी है। ${ent.reason}".trim())), TxColors.Danger, null, null,
    )
    if (offlineButOnline) Banner(
        tr(L("Internet is back. Sign in again to work online.", "इंटरनेट वापस आ गया। ऑनलाइन काम के लिए फिर से साइन इन करें।")), TxColors.Info,
        tr(L("Sign in", "साइन इन")), onSignInAgain,
    )
}

@Composable
private fun Banner(text: String, color: Color, action: String?, onAction: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth().background(color).statusBarsPadding().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, color = Color.White, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        if (action != null && onAction != null) TextButton(onAction) { Text(action, color = Color.White) }
    }
}

/**
 * A red bar while Zomato / Swiggy orders wait for an answer, over every counter screen (the alarm rings with it).
 * [onOpen] null: nobody is signed in, so it asks to sign in.
 */
@Composable
private fun OnlineAlert(vm: RootViewModel, onOpen: (() -> Unit)?) {
    val w by vm.onlineWaiting.collectAsState()
    val ringing by vm.onlineRinging.collectAsState()
    if (w.waiting == 0) return
    val text = if (w.waiting == 1) L("New online order waiting!", "नया ऑनलाइन ऑर्डर आया है!") else L("${w.waiting} online orders waiting!", "${w.waiting} ऑनलाइन ऑर्डर इंतज़ार में!")
    Row(Modifier.fillMaxWidth().background(TxColors.Danger).statusBarsPadding().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(tr(text) + if (onOpen == null) " " + tr(L("Sign in to answer.", "जवाब देने के लिए साइन इन करें।")) else "",
            color = Color.White, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        if (ringing) TextButton(vm::muteOnline) { Text(tr(L("Mute", "आवाज़ बंद")), color = Color.White) }
        if (onOpen != null) TextButton(onOpen) { Text(tr(L("Open", "खोलें")), color = Color.White) }
    }
}

@Composable
private fun CounterNav(nav: NavHostController, vm: RootViewModel) {
    val route = nav.currentBackStackEntryAsState().value?.destination?.route
    val waiting by vm.onlineWaiting.collectAsState()
    val alert = route != Routes.ONLINE && waiting.waiting > 0
    Column(Modifier.fillMaxSize()) {
        if (route != Routes.ONLINE) OnlineAlert(vm) { nav.navigate(Routes.ONLINE) { launchSingleTop = true } }
        Box(Modifier.weight(1f).belowBanner(alert)) { CounterRoutes(nav) }
    }
}

@Composable
private fun CounterRoutes(nav: NavHostController) {
    NavHost(nav, startDestination = Routes.HOME) {
        composable(Routes.HOME) { CounterHome(nav) }
        composable(
            "order?type={type}&tableId={tableId}&orderId={orderId}",
            arguments = listOf(
                navArgument("type") { type = NavType.StringType; defaultValue = "DINE_IN" },
                navArgument("tableId") { type = NavType.StringType; defaultValue = "" },
                navArgument("orderId") { type = NavType.StringType; defaultValue = "" },
            ),
        ) { OrderScreen(nav) }
        composable("bill?orders={orders}", arguments = listOf(navArgument("orders") { type = NavType.StringType; defaultValue = "" })) { BillScreen(nav) }
        composable(Routes.DAY) { DayScreen(nav) }
        composable(Routes.BILLS) { BillsScreen(nav) }
        composable(Routes.INSIGHTS) { com.tellex.pos.ui.counter.InsightsScreen(nav) }
        composable(Routes.ONLINE) { com.tellex.pos.ui.counter.OnlineScreen(nav) }
    }
}
