package com.tellex.pos.data.repo

import androidx.room.withTransaction
import com.tellex.pos.cloudproto.AggOrderDto
import com.tellex.pos.core.L
import com.tellex.pos.core.PosError
import com.tellex.pos.data.db.AddonPick
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.BillStatus
import com.tellex.pos.data.db.OnlineAction
import com.tellex.pos.data.db.OnlineOrder
import com.tellex.pos.data.db.OrderStatus
import com.tellex.pos.data.db.OrderType
import com.tellex.pos.data.db.PayMode
import com.tellex.pos.core.Role
import com.tellex.pos.domain.ActorElement
import com.tellex.pos.domain.AuditLogger
import com.tellex.pos.core.Perm
import com.tellex.pos.domain.Session
import com.tellex.pos.domain.model.PayInput
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Zomato / Swiggy orders on the main device. Orders arrive from Tellex Cloud ([ingest]), ring on every screen while
 * NEW, and are accepted / rejected / marked ready by staff on any screen. Each action changes the local state at once
 * (so the kitchen can start) and is queued for the cloud, which tells the platform.
 */
@Singleton
class OnlineOrderRepository @Inject constructor(
    private val db: AppDatabase,
    private val auth: AuthRepository,
    private val audit: AuditLogger,
    private val orders: OrderRepository,
    private val billing: BillingRepository,
    private val session: Session,
) {
    private val dao get() = db.online()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun recent(): Flow<List<OnlineOrder>> = dao.recentFlow(System.currentTimeMillis() - 2 * 86_400_000L)
    val newCount: Flow<Int> = db.online().newCountFlow()
    suspend fun recentNow() = dao.recent(System.currentTimeMillis() - 2 * 86_400_000L)
    fun dto(o: OnlineOrder): AggOrderDto = json.decodeFromString(AggOrderDto.serializer(), o.json)

    companion object {
        val REJECT_REASONS = listOf("Item out of stock", "Kitchen is too busy", "Closing soon", "Cannot deliver to this address")
        private val PLACED = setOf("ACCEPTED", "READY", "DISPATCHED", "COMPLETED")
        private val GONE = setOf("CANCELLED", "TIMED_OUT", "REJECTED")
    }

    private fun typeOf(platform: String) = when (platform) { "ZOMATO" -> OrderType.ZOMATO; "SWIGGY" -> OrderType.SWIGGY; else -> OrderType.DELIVERY }

    /** Work started by the cloud (owner app, auto-accept, platform cancel) runs as the owner, labelled as coming from the cloud. */
    private suspend fun <T> asCloud(who: String, block: suspend () -> T): T {
        val owner = db.users().byRoles(listOf(Role.OWNER)).firstOrNull() ?: throw PosError(L("No owner.", "मालिक नहीं।"))
        return withContext(ActorElement(owner, "Tellex Cloud: ${who.ifBlank { "auto" }}".take(40))) { block() }
    }

    // ---------------- from the cloud ----------------

    /** Saves orders from the cloud feed; returns the cloud ids now safely stored (to acknowledge). Never throws for one bad order. */
    suspend fun ingest(list: List<AggOrderDto>): List<Long> {
        val saved = ArrayList<Long>()
        for (d in list) {
            runCatching {
                db.withTransaction {
                    val old = dao.byCloudId(d.id)
                    val js = json.encodeToString(AggOrderDto.serializer(), d)
                    if (old == null) {
                        dao.insert(OnlineOrder(cloudId = d.id, platform = d.platform, externalId = d.externalId, state = d.state, json = js, total = d.total,
                            receivedAt = d.receivedAt.takeIf { it > 0 } ?: System.currentTimeMillis(), acceptBy = d.acceptBy, actedBy = d.actedBy, updatedAt = d.updatedAt))
                        audit.log(null, "ONLINE_ORDER_RECEIVED", "online_order", d.id, "${d.platform} ${d.externalId} ${d.state}")
                    } else if (d.updatedAt >= old.updatedAt) {
                        // a local action not yet confirmed by the cloud keeps its local state until the cloud reports a final one
                        val pendingLocal = old.state != d.state && dao.pendingActions().any { it.cloudId == d.id }
                        val state = if (pendingLocal && d.state !in GONE) old.state else d.state
                        dao.update(old.copy(state = state, json = js, total = d.total, actedBy = if (pendingLocal) old.actedBy else d.actedBy, updatedAt = d.updatedAt))
                    }
                }
                saved += d.id
            }.onFailure { android.util.Log.e("TellexOnline", "ingest ${d.id}", it) }
        }
        reconcile()
        return saved
    }

    /** Brings local orders in line with cloud states: KOT for orders accepted elsewhere, cancel slips, billing. */
    suspend fun reconcile() {
        for (o in dao.recent(System.currentTimeMillis() - 2 * 86_400_000L)) {
            runCatching {
                when {
                    o.state in PLACED && o.orderId == null -> asCloud(o.actedBy) { place(o) }
                    o.state in GONE && o.orderId != null -> {
                        val ord = db.orders().get(o.orderId)
                        if (ord != null && ord.status == OrderStatus.OPEN) asCloud("platform") { orders.cancelOnlineOrder(ord.id, if (o.state == "TIMED_OUT") "Timed out on ${o.platform} - do not cook" else "Cancelled on ${o.platform} - do not cook") }
                        else if (ord != null && ord.status == OrderStatus.SETTLED && ord.billId != null) {
                            val b = db.bills().get(ord.billId)
                            if (b?.status == BillStatus.PAID) asCloud("platform") { billing.voidBill(b.id, "Cancelled on ${o.platform}", false, null) }
                        }
                    }
                    o.state in setOf("READY", "DISPATCHED", "COMPLETED") && o.orderId != null -> settle(o)
                }
            }.onFailure { e ->
                val msg = (e as? PosError)?.msg?.en ?: e.message.orEmpty()
                if (msg.isNotBlank() && o.issue != msg) dao.update(o.copy(issue = msg.take(200)))
            }
        }
    }

    private suspend fun place(o: OnlineOrder): Long {
        val d = dto(o)
        val id = orders.createOnlineOrder(typeOf(o.platform), d.externalId, d.customerName, d.customerPhone, d.address, d.note, o.id,
            d.items.map { OrderRepository.OnlineLine(it.ref, it.name, it.qty, it.unitPrice, it.options.map { op -> AddonPick(0, op.name, op.price) }, it.note) },
            "online:${o.cloudId}")
        dao.update(dao.get(o.id)!!.copy(orderId = id, issue = ""))
        return id
    }

    /** Food handed over: bill and settle as an online payment (the platform pays the restaurant later). */
    private suspend fun settle(o: OnlineOrder) {
        val ord = db.orders().get(o.orderId ?: return) ?: return
        if (ord.status != OrderStatus.OPEN) return
        asCloud("ready") {
            val pv = billing.preview(listOf(ord.id), null)
            billing.billAndSettle(listOf(ord.id), null, "", listOf(PayInput(PayMode.ONLINE, pv.tax.grandTotal)), "online-bill:${o.cloudId}", null, null)
        }
    }

    // ---------------- staff actions (any screen) ----------------

    private suspend fun actorName(): String = (currentCoroutineContext()[ActorElement]?.user ?: session.user.value)?.name ?: "Restaurant"

    suspend fun accept(id: Long, prepMinutes: Int) {
        auth.authorize(Perm.ACCEPT_ONLINE_ORDER, null)
        val o = dao.get(id) ?: throw PosError(L("Order not found.", "ऑर्डर नहीं मिला।"))
        if (o.state != "NEW") throw PosError(stateMsg(o))
        val who = actorName()
        // the KOT first: if the day is closed or the licence ended, nothing is promised to the platform
        place(o)
        db.withTransaction {
            dao.update(dao.get(id)!!.copy(state = "ACCEPTED", actedBy = who, updatedAt = System.currentTimeMillis()))
            dao.enqueue(OnlineAction(cloudId = o.cloudId, action = "ACCEPT", prepMinutes = prepMinutes.coerceIn(5, 120), actor = who, requestId = "accept:${o.cloudId}", createdAt = System.currentTimeMillis()))
        }
    }

    suspend fun reject(id: Long, reason: String, approval: String?) {
        auth.authorize(Perm.REJECT_ONLINE_ORDER, approval)
        if (reason.isBlank()) throw PosError(L("Choose a reason.", "कारण चुनें।"))
        db.withTransaction {
            val o = dao.get(id) ?: throw PosError(L("Order not found.", "ऑर्डर नहीं मिला।"))
            if (o.state != "NEW") throw PosError(stateMsg(o))
            val who = actorName()
            dao.update(o.copy(state = "REJECTED", actedBy = who, updatedAt = System.currentTimeMillis()))
            dao.enqueue(OnlineAction(cloudId = o.cloudId, action = "REJECT", reason = reason.take(120), actor = who, requestId = "reject:${o.cloudId}", createdAt = System.currentTimeMillis()))
            audit.log(currentCoroutineContext()[ActorElement]?.user ?: session.user.value, "ONLINE_ORDER_REJECT", "online_order", o.cloudId, reason.take(120))
        }
    }

    suspend fun ready(id: Long) {
        auth.authorize(Perm.ACCEPT_ONLINE_ORDER, null)
        val o = dao.get(id) ?: throw PosError(L("Order not found.", "ऑर्डर नहीं मिला।"))
        if (o.state != "ACCEPTED") throw PosError(stateMsg(o))
        db.withTransaction {
            dao.update(o.copy(state = "READY", updatedAt = System.currentTimeMillis()))
            dao.enqueue(OnlineAction(cloudId = o.cloudId, action = "READY", actor = actorName(), requestId = "ready:${o.cloudId}", createdAt = System.currentTimeMillis()))
        }
        runCatching { settle(dao.get(id)!!) }.onFailure { e -> dao.get(id)?.let { dao.update(it.copy(issue = ((e as? PosError)?.msg?.en ?: e.message.orEmpty()).take(200))) } }
    }

    private fun stateMsg(o: OnlineOrder) = when (o.state) {
        "ACCEPTED" -> L("Already accepted by ${o.actedBy}.", "${o.actedBy} पहले ही स्वीकार कर चुके हैं।")
        "REJECTED" -> L("Already rejected by ${o.actedBy}.", "${o.actedBy} पहले ही अस्वीकार कर चुके हैं।")
        "TIMED_OUT" -> L("${o.platform} timed this order out.", "${o.platform} ने इस ऑर्डर का समय खत्म कर दिया।")
        "CANCELLED" -> L("This order was cancelled.", "यह ऑर्डर रद्द हो गया।")
        else -> L("This order is ${o.state.lowercase()}.", "यह ऑर्डर ${o.state} है।")
    }

    // ---------------- for the cloud sync ----------------

    suspend fun pendingActions() = dao.pendingActions()
    suspend fun actionDone(a: OnlineAction, error: String = "") = dao.updateAction(a.copy(status = if (error.isEmpty()) "DONE" else "FAILED", attempts = a.attempts + 1, lastError = error.take(200)))
    suspend fun actionRetry(a: OnlineAction, error: String) = dao.updateAction(a.copy(attempts = a.attempts + 1, lastError = error.take(200)))
}
