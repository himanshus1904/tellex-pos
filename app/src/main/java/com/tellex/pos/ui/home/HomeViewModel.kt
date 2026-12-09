package com.tellex.pos.ui.home

import androidx.lifecycle.viewModelScope
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.data.db.DiningTable
import com.tellex.pos.data.db.OrderStatus
import com.tellex.pos.data.db.OrderType
import com.tellex.pos.data.db.PosOrder
import com.tellex.pos.data.db.TableArea
import com.tellex.pos.data.repo.AuthRepository
import com.tellex.pos.data.repo.DayRepository
import com.tellex.pos.data.repo.MasterRepository
import com.tellex.pos.data.repo.OrderRepository
import com.tellex.pos.data.repo.SettingsRepository
import com.tellex.pos.core.Perm
import com.tellex.pos.domain.Session
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.BaseViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

enum class TableState { FREE, RUNNING, BILLED }

data class TableView(val table: DiningTable, val state: TableState, val order: PosOrder?, val amount: Long, val minutes: Long, val unsent: Int)
data class AreaView(val area: TableArea, val tables: List<TableView>)
data class OpenOrderView(val order: PosOrder, val amount: Long, val items: Int)

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val orders: OrderRepository,
    private val masters: MasterRepository,
    private val day: DayRepository,
    private val auth: AuthRepository,
    settings: SettingsRepository,
    license: com.tellex.pos.data.repo.LicenseRepository,
    val session: Session,
    events: AppEvents,
) : BaseViewModel(events) {
    val currentDay = day.current.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val profile = settings.profile.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val license = license.status.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val ticker = flow { while (true) { emit(System.currentTimeMillis()); delay(30_000) } }

    val areas: StateFlow<List<AreaView>?> = combine(masters.areas, masters.tables, orders.activeOrders, orders.runningTotals, ticker) { areas, tables, active, totals, now ->
        val byTable = active.filter { it.type == OrderType.DINE_IN && it.tableId != null }.associateBy { it.tableId!! }
        val totalBy = totals.associateBy { it.orderId }
        val activeAreas = areas.filter { it.active }
        val ids = activeAreas.map { it.id }.toSet()
        activeAreas.map { a ->
            AreaView(a, tables.filter { it.areaId == a.id && it.active }.map { t ->
                val o = byTable[t.id]
                val tot = o?.let { totalBy[it.id] }
                val st = when { o == null -> TableState.FREE; o.status == OrderStatus.BILLED -> TableState.BILLED; else -> TableState.RUNNING }
                TableView(t, st, o, tot?.amount ?: 0, o?.let { (now - it.createdAt) / 60000 } ?: 0, tot?.unsentCount ?: 0)
            })
        }.filter { it.tables.isNotEmpty() || ids.size == 1 }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val openOrders: StateFlow<List<OpenOrderView>> = combine(orders.activeOrders, orders.runningTotals) { active, totals ->
        val t = totals.associateBy { it.orderId }
        active.filter { it.type != OrderType.DINE_IN }.map { OpenOrderView(it, t[it.id]?.amount ?: 0, t[it.id]?.itemCount ?: 0) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun can(p: Perm) = session.can(p)

    fun startDay(cashText: String) = launchSafe {
        val paise = if (cashText.isBlank()) 0 else Money.parse(cashText) ?: throw com.tellex.pos.core.PosError(L("Enter a valid amount.", "सही राशि लिखें।"))
        day.openDay(paise)
        events.info(L("Day started. Ready for orders!", "दिन शुरू हो गया। ऑर्डर लीजिए!"))
    }

    fun lock() = auth.logout()
}
