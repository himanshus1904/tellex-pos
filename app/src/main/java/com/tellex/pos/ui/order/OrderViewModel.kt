package com.tellex.pos.ui.order

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.tellex.pos.core.L
import com.tellex.pos.core.PosError
import com.tellex.pos.data.db.Category
import com.tellex.pos.data.db.DeliveryPerson
import com.tellex.pos.data.db.DiningTable
import com.tellex.pos.data.db.ItemStatus
import com.tellex.pos.data.db.Kot
import com.tellex.pos.data.db.MenuItem
import com.tellex.pos.data.db.OrderItem
import com.tellex.pos.data.db.OrderStatus
import com.tellex.pos.data.db.OrderType
import com.tellex.pos.data.db.PosOrder
import com.tellex.pos.data.repo.CustomerRepository
import com.tellex.pos.data.repo.MasterRepository
import com.tellex.pos.data.repo.OrderRepository
import com.tellex.pos.core.Perm
import com.tellex.pos.domain.Session
import com.tellex.pos.ui.AppEvents
import com.tellex.pos.ui.ApprovalController
import com.tellex.pos.ui.BaseViewModel
import com.tellex.pos.ui.T
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

sealed interface OrderNav { data class ToBilling(val orderIds: List<Long>, val quick: Boolean) : OrderNav; data object Back : OrderNav }

data class TableChoice(val table: DiningTable, val occupied: Boolean)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class OrderViewModel @Inject constructor(
    saved: SavedStateHandle,
    private val orders: OrderRepository,
    private val masters: MasterRepository,
    private val customers: CustomerRepository,
    private val approvals: ApprovalController,
    val session: Session,
    events: AppEvents,
) : BaseViewModel(events) {
    val type: OrderType = OrderType.valueOf(saved.get<String>("type") ?: OrderType.DINE_IN.name)
    val tableId: Long? = saved.get<Long>("tableId")?.takeIf { it > 0 }
    private val orderId = MutableStateFlow(saved.get<Long>("orderId")?.takeIf { it > 0 })
    val nav = MutableSharedFlow<OrderNav>(extraBufferCapacity = 2)

    val categories: StateFlow<List<Category>> = masters.activeCategories.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    private val allItems = masters.activeItems.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val selectedCategory = MutableStateFlow<Long?>(null)
    val query = MutableStateFlow("")
    val deliveryPersons: StateFlow<List<DeliveryPerson>> = masters.deliveryPersons.map { l -> l.filter { it.active } }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val visibleItems: StateFlow<List<MenuItem>> = combine(allItems, selectedCategory, query, categories) { items, cat, q, cats ->
        val catOrder = cats.withIndex().associate { (i, c) -> c.id to i }
        val t = q.trim()
        when {
            t.isNotEmpty() -> items.filter { it.code.equals(t, true) || it.name.contains(t, true) || it.nameHi.contains(t) || it.code.startsWith(t, true) }
                .sortedBy { if (it.code.equals(t, true)) 0 else 1 }
            cat != null -> items.filter { it.categoryId == cat }
            else -> items.sortedWith(compareBy({ catOrder[it.categoryId] ?: Int.MAX_VALUE }, { it.sortOrder }, { it.name }))
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val order: StateFlow<PosOrder?> = orderId.flatMapLatest { id -> if (id == null) flowOf(null) else orders.orderFlow(id) }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val items: StateFlow<List<OrderItem>> = orderId.flatMapLatest { id -> if (id == null) flowOf(emptyList()) else orders.itemsFlow(id) }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val kots: StateFlow<List<Kot>> = orderId.flatMapLatest { id -> if (id == null) flowOf(emptyList()) else orders.kotsFlow(id) }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val tableChoices: StateFlow<List<TableChoice>> = combine(masters.tables, orders.activeOrders) { tables, act ->
        val occ = act.mapNotNull { it.tableId }.toSet()
        tables.filter { it.active }.map { TableChoice(it, it.id in occ) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val tableName = MutableStateFlow("")

    init {
        viewModelScope.launch {
            tableId?.let { tid ->
                tableName.value = masters.tables.first().firstOrNull { it.id == tid }?.name ?: ""
                if (orderId.value == null) orderId.value = orders.activeOrderForTable(tid)?.id
            }
        }
        viewModelScope.launch {
            order.collect { o ->
                if (o != null && o.type == OrderType.DINE_IN && o.tableId != null) {
                    tableName.value = masters.tables.first().firstOrNull { it.id == o.tableId }?.name ?: ""
                    // order merged/moved away elsewhere: follow it or leave
                    if (o.status == OrderStatus.MERGED || o.status == OrderStatus.CANCELLED || o.status == OrderStatus.SETTLED) nav.tryEmit(OrderNav.Back)
                }
            }
        }
    }

    private suspend fun ensureOrder(): Long = orderId.value ?: orders.createOrder(type, tableId).also { orderId.value = it }

    // sizes and add-ons: items that have them open a chooser first
    val variants = masters.variants.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val addonGroups = masters.addonGroups.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val addons = masters.addons.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val groupLinks = masters.itemGroupLinks.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val choosing = MutableStateFlow<MenuItem?>(null)

    fun hasOptions(item: MenuItem): Boolean =
        variants.value.any { it.menuItemId == item.id && it.active } ||
            groupLinks.value.any { l -> l.menuItemId == item.id && addonGroups.value.any { it.id == l.groupId && it.active } }

    fun add(item: MenuItem) {
        if (hasOptions(item)) { choosing.value = item; return }
        launchSafe(single = false) { orders.addItem(ensureOrder(), item) }
    }

    fun addChosen(item: MenuItem, choice: OrderRepository.Choice) = launchSafe(single = false) {
        orders.addItem(ensureOrder(), item, 1, choice)
        choosing.value = null
    }

    fun addByCode(code: String) {
        val exact = allItems.value.firstOrNull { it.code.equals(code.trim(), true) } ?: visibleItems.value.singleOrNull()
        if (exact == null) { events.error(L("No item with code $code", "कोड $code का कोई आइटम नहीं")); return }
        query.value = ""
        add(exact)
    }

    fun setQty(i: OrderItem, qty: Int) = launchSafe(single = false) { orders.setUnsentQty(i.id, qty) }
    fun setNote(i: OrderItem, note: String) = launchSafe { orders.setUnsentNote(i.id, note) }

    fun sendKot(then: (() -> Unit)? = null) = launchSafe {
        val id = orderId.value ?: throw PosError(L("Add items first.", "पहले आइटम जोड़ें।"))
        orders.sendKot(id, UUID.randomUUID().toString())
        events.info(T.kotSent)
        then?.invoke()
    }

    fun sendNcKot(reason: String) = approvals.require(Perm.NC_KOT) { token ->
        launchSafe {
            val id = orderId.value ?: return@launchSafe
            orders.sendKot(id, UUID.randomUUID().toString(), nc = true, ncReason = reason, approval = token)
            events.info(T.kotSent)
        }
    }

    fun cancelSent(i: OrderItem, qty: Int, reason: String) = approvals.require(Perm.CANCEL_ITEM) { token ->
        launchSafe { orders.cancelSentItem(i.id, qty, reason, token) }
    }

    fun cancelKot(k: Kot, reason: String) = approvals.require(Perm.CANCEL_ITEM) { token -> launchSafe { orders.cancelKot(k.id, reason, token) } }
    fun deleteKot(k: Kot, reason: String) = approvals.require(Perm.DELETE_KOT) { token -> launchSafe { orders.cancelKot(k.id, reason, token, delete = true) } }
    fun reprintKot(k: Kot) = launchSafe { orders.reprintKot(k.id) }

    fun cancelOrder(reason: String) {
        val id = orderId.value ?: run { nav.tryEmit(OrderNav.Back); return }
        val anySent = items.value.any { it.kotId != null && it.status == ItemStatus.ACTIVE }
        approvals.require(if (anySent) Perm.CANCEL_ITEM else Perm.TAKE_ORDER) { token ->
            launchSafe { orders.cancelOrder(id, reason, token); nav.emit(OrderNav.Back) }
        }
    }

    fun moveTo(tableId: Long) = approvals.require(Perm.MOVE_TABLE) { token ->
        launchSafe {
            val id = orderId.value ?: return@launchSafe
            orders.moveToTable(id, tableId, token)
            events.info(L("Table changed", "टेबल बदल दी गई"))
        }
    }

    fun moveItems(ids: List<Long>, tableId: Long) = approvals.require(Perm.MOVE_TABLE) { token ->
        launchSafe {
            val id = orderId.value ?: return@launchSafe
            orders.moveItems(id, ids, tableId, token)
            events.info(L("Items moved", "आइटम बदल दिए गए"))
        }
    }

    fun saveInfo(name: String, phone: String, address: String, dp: Long?, ref: String, guests: Int, consent: Boolean = false) = launchSafe {
        val id = ensureOrder()
        var cid: Long? = null
        val aggregator = type == OrderType.SWIGGY || type == OrderType.ZOMATO
        // a customer record is kept for delivery/takeaway, and whenever the customer agreed to messages (consent must be stored somewhere)
        if (phone.isNotBlank() && !aggregator && (consent || (name.isNotBlank() && (type == OrderType.DELIVERY || type == OrderType.TAKEAWAY))))
            cid = customers.findOrCreate(name.ifBlank { "Customer" }, phone, address, consent)
        orders.updateInfo(id, name, phone, address, dp, ref, guests, cid)
        events.info(L("Saved", "सेव हो गया"))
    }

    suspend fun lookupCustomer(phone: String) = customers.byPhone(phone)

    /** Bill (dine-in) or Pay (others): sends pending items to kitchen first, then opens billing. */
    fun proceedToBill() = launchSafe {
        val id = orderId.value ?: throw PosError(L("Add items first.", "पहले आइटम जोड़ें।"))
        val its = items.value
        if (its.none { it.status == ItemStatus.ACTIVE }) throw PosError(L("No items in this order.", "इस ऑर्डर में कोई आइटम नहीं।"))
        if ((type == OrderType.SWIGGY || type == OrderType.ZOMATO) && order.value?.platformRef.isNullOrBlank())
            throw PosError(L("Enter the ${type.name.lowercase().replaceFirstChar { it.uppercase() }} order ID first (Customer button).", "पहले ${type.name} ऑर्डर ID डालें (ग्राहक बटन)।"))
        if (its.any { it.kotId == null && it.status == ItemStatus.ACTIVE }) orders.sendKot(id, UUID.randomUUID().toString())
        nav.emit(OrderNav.ToBilling(listOf(id), quick = type != OrderType.DINE_IN))
    }

    fun can(p: Perm) = session.can(p)
}
