package com.tellex.pos.ui.waiter

import androidx.compose.runtime.Composable
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.tellex.pos.core.Lang
import com.tellex.pos.ui.Routes
import com.tellex.pos.ui.counter.CounterHome
import com.tellex.pos.ui.counter.OrderScreen

/**
 * Waiter phone: the floor and the order screen, talking to the cloud over Wi-Fi or mobile data. Orders being taken are
 * kept on the phone until sent, and a resend after a dropped connection never makes a second KOT.
 */
@Composable
fun WaiterApp(@Suppress("UNUSED_PARAMETER") onLang: (Lang) -> Unit) {
    val nav = rememberNavController()
    NavHost(nav, startDestination = Routes.HOME) {
        composable(Routes.HOME) { CounterHome(nav, waiter = true) }
        composable(
            "order?type={type}&tableId={tableId}&orderId={orderId}",
            arguments = listOf(
                navArgument("type") { type = NavType.StringType; defaultValue = "DINE_IN" },
                navArgument("tableId") { type = NavType.StringType; defaultValue = "" },
                navArgument("orderId") { type = NavType.StringType; defaultValue = "" },
            ),
        ) { OrderScreen(nav, waiter = true) }
    }
}
