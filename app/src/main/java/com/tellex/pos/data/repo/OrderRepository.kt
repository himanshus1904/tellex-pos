package com.tellex.pos.data.repo

import androidx.room.withTransaction
import com.tellex.pos.core.L
import com.tellex.pos.core.PosError
import com.tellex.pos.core.Validators
import com.tellex.pos.data.db.AddonPick
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.User
import com.tellex.pos.data.db.KitchenStatus
import com.tellex.pos.data.db.ItemStatus
import com.tellex.pos.data.db.Kot
import com.tellex.pos.data.db.KotStatus
import com.tellex.pos.data.db.MenuItem
import com.tellex.pos.data.db.OrderItem
import com.tellex.pos.data.db.OrderStatus
import com.tellex.pos.data.db.OrderTotalRow
import com.tellex.pos.data.db.OrderType
import com.tellex.pos.data.db.PosOrder
import com.tellex.pos.data.db.WorkPeriod
import com.tellex.pos.domain.AuditLogger
import com.tellex.pos.core.Perm
import com.tellex.pos.domain.Sequences
import com.tellex.pos.domain.Session
import com.tellex.pos.print.PrintManager
import kotlinx.coroutines.flow.Flow
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class OrderRepository @Inject constructor(
    private val db: AppDatabase,
    private val auth: AuthRepository,
    private val audit: AuditLogger,
    private val seq: Sequences,
    private val session: Session,
    private val printer: PrintManager,
    private val license: com.tellex.pos.domain.LicenseGuard,
    private val messaging: MessagingRepository,
) {
    private val o get() = db.orders()

    val activeOrders: Flow<List<PosOrder>> = o.activeOrders()
    val runningTotals: Flow<List<OrderTotalRow>> = o.runningTotals()
    fun orderFlow(id: Long) = o.flow(id)
    fun itemsFlow(orderId: Long): Flow<List<OrderItem>> = o.itemsFlow(orderId)
    fun kotsFlow(orderId: Long): Flow<List<Kot>> = o.kotsFlow(orderId)
    suspend fun order(id: Long) = o.get(id)
    suspend fun activeOrderForTable(tableId: Long) = o.activeForTable(tableId)

    suspend fun requireOpenDay(): WorkPeriod =
        db.workPeriods().current() ?: throw PosError(L("Day is not started. Please tap 'Start Day' first.", "दिन शुरू नहीं हुआ। पहले 'दिन शुरू करें' दबाएँ।"))

    private suspend fun requireOpen(orderId: Long): PosOrder {
        val ord = o.get(orderId) ?: throw PosError(L("Order not found.", "ऑर्डर नहीं मिला।"))
        if (ord.status == OrderStatus.BILLED) throw PosError(L("Bill is already printed for this order. To change items, cancel the bill first.", "इस ऑर्डर का बिल बन चुका है। आइटम बदलने के लिए पहले बिल रद्द करें।"))
        if (ord.status != OrderStatus.OPEN) throw PosError(L("This order is already closed.", "यह ऑर्डर बंद हो चुका है।"))
        return ord
    }

    /** Creates an order (or returns the table's running order). Called lazily on first item. */
    suspend fun createOrder(type: OrderType, tableId: Long?): Long {
        val user = auth.authorize(Perm.TAKE_ORDER, null).first
        license.requireCanSell()
        return db.withTransaction {
            val wp = requireOpenDay()
            if (type == OrderType.DINE_IN) {
                requireNotNull(tableId) { "Dine-in needs a table" }
                db.masters().table(tableId)?.takeIf { it.active } ?: throw PosError(L("Table not found.", "टेबल नहीं मिली।"))
                o.activeForTable(tableId)?.let { return@withTransaction it.id }
            }
            val now = System.currentTimeMillis()
            val id = o.insert(
                PosOrder(
                    uuid = UUID.randomUUID().toString(), orderNo = seq.next("ORD:${wp.id}"), type = type,
                    tableId = if (type == OrderType.DINE_IN) tableId else null,
                    waiterId = user.id, createdBy = user.id, workPeriodId = wp.id, createdAt = now, updatedAt = now,
                )
            )
            audit.log(user, "ORDER_CREATE", "order", id, type.name)
            id
        }
    }

    /** What the customer chose for one item: its size and add-ons. */
    data class Choice(val variantId: Long? = null, val addonIds: List<Long> = emptyList())

    private class Priced(val unitPrice: Long, val variantId: Long?, val variantName: String, val addonsJson: String)

    private val optJson = kotlinx.serialization.json.Json { encodeDefaults = false }

    /**
     * Prices one item for [type] with its [choice], from the database only (never from the client).
     * Checks the size belongs to the item and every add-on group's min / max.
     */
    private suspend fun price(item: MenuItem, type: OrderType, choice: Choice): Priced {
        val opts = db.options()
        val variants = opts.variants(item.id).filter { it.active }
        val variant = when {
            variants.isEmpty() -> { if (choice.variantId != null) throw PosError(L("${item.name} has no sizes. Refresh the menu.", "${item.name} के साइज़ नहीं हैं। मेनू रीफ़्रेश करें।")); null }
            choice.variantId == null -> throw PosError(L("Choose a size for ${item.name}.", "${item.name} का साइज़ चुनें।"))
            else -> variants.firstOrNull { it.id == choice.variantId } ?: throw PosError(L("That size of ${item.name} is no longer available.", "${item.name} का यह साइज़ अब उपलब्ध नहीं।"))
        }
        if (choice.addonIds.size != choice.addonIds.toSet().size || choice.addonIds.size > 30) throw PosError(L("Check the add-ons.", "ऐड-ऑन जाँचें।"))
        val links = opts.links(item.id)
        val groups = links.mapNotNull { opts.group(it.groupId)?.takeIf { g -> g.active } }
        val chosen = if (choice.addonIds.isEmpty()) emptyList() else opts.addonsByIds(choice.addonIds)
        if (chosen.size != choice.addonIds.size || chosen.any { a -> !a.active || groups.none { it.id == a.groupId } })
            throw PosError(L("An add-on is not available for ${item.name}. Refresh the menu.", "${item.name} के लिए एक ऐड-ऑन उपलब्ध नहीं। मेनू रीफ़्रेश करें।"))
        groups.forEach { g ->
            val n = chosen.count { it.groupId == g.id }
            if (n < g.minSelect) throw PosError(L("${item.name}: choose at least ${g.minSelect} from ${g.name}.", "${item.name}: ${g.name} में से कम से कम ${g.minSelect} चुनें।"))
            if (g.maxSelect > 0 && n > g.maxSelect) throw PosError(L("${item.name}: choose at most ${g.maxSelect} from ${g.name}.", "${item.name}: ${g.name} में से ज़्यादा से ज़्यादा ${g.maxSelect} चुनें।"))
        }
        val ordered = groups.flatMap { g -> chosen.filter { it.groupId == g.id }.sortedWith(compareBy({ it.sortOrder }, { it.id })) }
        val picks = ordered.map { AddonPick(it.id, it.name, it.price, it.nameHi) }
        return Priced(
            (variant?.priceFor(type) ?: item.priceFor(type)) + picks.sumOf { it.price },
            variant?.id, variant?.name.orEmpty(), if (picks.isEmpty()) "[]" else optJson.encodeToString(kotlinx.serialization.builtins.ListSerializer(AddonPick.serializer()), picks),
        )
    }

    suspend fun addItem(orderId: Long, item: MenuItem, qty: Int = 1, choice: Choice = Choice()) {
        if (qty !in 1..999) throw PosError(L("Quantity must be 1–999.", "मात्रा 1–999 हो।"))
        db.withTransaction {
            val ord = requireOpen(orderId)
            val fresh = db.masters().item(item.id)?.takeIf { it.active } ?: throw PosError(L("This item is no longer available.", "यह आइटम अब उपलब्ध नहीं है।"))
            val pos = db.settings().pos()
            if (fresh.trackStock && pos?.blockOutOfStock == true) {
                val pending = o.items(orderId).filter { it.menuItemId == fresh.id && it.status == ItemStatus.ACTIVE }.sumOf { it.qty }
                if (fresh.stockQty - pending - qty < 0) throw PosError(L("${fresh.name} is out of stock.", "${fresh.name} स्टॉक में नहीं है।"))
            }
            val priced = price(fresh, ord.type, choice)
            val existing = o.items(orderId).firstOrNull {
                it.menuItemId == fresh.id && it.kotId == null && it.status == ItemStatus.ACTIVE && it.note.isEmpty() &&
                    it.variantId == priced.variantId && it.addonsJson == priced.addonsJson && it.unitPrice == priced.unitPrice
            }
            if (existing != null) {
                val newQty = existing.qty + qty
                if (newQty > 999) throw PosError(L("Quantity must be 1–999.", "मात्रा 1–999 हो।"))
                o.updateItem(existing.copy(qty = newQty))
            } else {
                val profile = db.settings().profile()
                val kitchen = fresh.kitchenId ?: db.masters().category(fresh.categoryId)?.kitchenId
                o.insertItem(
                    OrderItem(
                        uuid = UUID.randomUUID().toString(), orderId = orderId, menuItemId = fresh.id, name = fresh.name, nameHi = fresh.nameHi,
                        isVeg = fresh.isVeg, unitPrice = priced.unitPrice, taxBps = fresh.taxBps ?: (profile?.defaultTaxBps ?: 500),
                        qty = qty, kitchenId = kitchen, createdAt = System.currentTimeMillis(),
                        variantId = priced.variantId, variantName = priced.variantName, addonsJson = priced.addonsJson,
                    )
                )
            }
            o.update(ord.copy(updatedAt = System.currentTimeMillis()))
        }
    }

    /** Change qty of a not-yet-sent line. qty 0 removes it. */
    suspend fun setUnsentQty(orderItemId: Long, qty: Int) {
        if (qty !in 0..999) throw PosError(L("Quantity must be 1–999.", "मात्रा 1–999 हो।"))
        db.withTransaction {
            val it = o.item(orderItemId) ?: return@withTransaction
            requireOpen(it.orderId)
            if (it.kotId != null) throw PosError(L("This item is already sent to the kitchen. Use Cancel instead.", "यह आइटम किचन जा चुका है। रद्द करें का उपयोग करें।"))
            if (qty == 0) o.deleteUnsentItem(it.id) else o.updateItem(it.copy(qty = qty))
        }
    }

    suspend fun setUnsentNote(orderItemId: Long, note: String) {
        db.withTransaction {
            val it = o.item(orderItemId) ?: return@withTransaction
            requireOpen(it.orderId)
            if (it.kotId != null) throw PosError(L("Already sent to kitchen.", "पहले ही किचन जा चुका है।"))
            o.updateItem(it.copy(note = Validators.cleanName(note, 80)))
        }
    }

    /**
     * Sends all unsent items to the kitchen, one KOT per kitchen section.
     * [requestId] makes this idempotent: retrying with the same id never creates duplicate KOTs.
     */
    suspend fun sendKot(orderId: Long, requestId: String, nc: Boolean = false, ncReason: String = "", approval: String? = null): List<Long> {
        val (actor, approver) = auth.authorize(if (nc) Perm.NC_KOT else Perm.TAKE_ORDER, approval)
        if (nc && ncReason.isBlank()) throw PosError(L("Enter a reason for free (NC) items.", "फ्री (NC) आइटम का कारण लिखें।"))
        val ids = db.withTransaction {
            o.kotByUuid("$requestId:0")?.let { first -> return@withTransaction o.kotsFor(listOf(orderId)).filter { it.uuid.startsWith("$requestId:") }.map { it.id }.ifEmpty { listOf(first.id) } }
            val ord = requireOpen(orderId)
            val wp = requireOpenDay()
            val pending = o.items(orderId).filter { it.kotId == null && it.status == ItemStatus.ACTIVE }
            if (pending.isEmpty()) throw PosError(L("No new items to send.", "भेजने के लिए कोई नया आइटम नहीं।"))
            createKots(ord, wp, pending, requestId, nc, ncReason, actor, approver)
        }
        printer.kick()
        return ids
    }

    /** One KOT per kitchen section for [pending] lines. Call inside a transaction. */
    private suspend fun createKots(ord: PosOrder, wp: WorkPeriod, pending: List<OrderItem>, requestId: String, nc: Boolean, ncReason: String, actor: User, approver: User?): List<Long> {
        val now = System.currentTimeMillis()
        return pending.groupBy { it.kitchenId }.entries.mapIndexed { idx, (kitchenId, items) ->
            val kotId = o.insertKot(
                Kot(
                    uuid = "$requestId:$idx", orderId = ord.id, kotNo = seq.next("KOT:${wp.id}"), kitchenId = kitchenId, workPeriodId = wp.id,
                    isNc = nc, ncReason = ncReason.take(120), actorId = approver?.id, createdBy = actor.id, createdAt = now,
                )
            )
            items.forEach { o.updateItem(it.copy(kotId = kotId, isNc = nc)) }
            audit.log(actor, if (nc) "KOT_NC" else "KOT_SEND", "kot", kotId, "order=${ord.id} items=${items.sumOf { it.qty }} ${if (nc) "reason=$ncReason" else ""}", approver)
            printer.enqueueKot(kotId)
            kotId
        }.also { o.update(ord.copy(updatedAt = now)) }
    }

    data class SubmitLine(val menuItemId: Long, val qty: Int, val note: String = "", val choice: Choice = Choice())
    data class SubmitResult(val orderId: Long, val kotIds: List<Long>, val repeated: Boolean)

    /**
     * Waiter phone / counter PC: start (or continue) the order, add [lines] and send them to the kitchen in ONE
     * transaction. Idempotent on [requestId]: a retry after a WiFi drop returns the first result and never makes a
     * second KOT. Only these lines are sent, never someone else's unsent items on the same table.
     */
    suspend fun submitOrderItems(type: OrderType, tableId: Long?, orderId: Long?, lines: List<SubmitLine>, requestId: String): SubmitResult {
        if (requestId.length !in 8..80) throw PosError(L("Invalid request.", "गलत अनुरोध।"))
        if (lines.isEmpty() || lines.size > 200) throw PosError(L("Add at least one item.", "कम से कम एक आइटम जोड़ें।"))
        if (lines.any { it.qty !in 1..999 }) throw PosError(L("Quantity must be 1–999.", "मात्रा 1–999 हो।"))
        val (actor, _) = auth.authorize(Perm.TAKE_ORDER, null)
        val result = db.withTransaction {
            o.kotByUuid("$requestId:0")?.let { first ->
                val ids = o.kotsFor(listOf(first.orderId)).filter { it.uuid.startsWith("$requestId:") }.map { it.id }
                return@withTransaction SubmitResult(first.orderId, ids, repeated = true)
            }
            license.requireCanSell()
            val id = orderId ?: createOrder(type, tableId)
            val ord = requireOpen(id)
            val wp = requireOpenDay()
            val profile = db.settings().profile()
            val pos = db.settings().pos()
            val now = System.currentTimeMillis()
            val newIds = HashSet<Long>()
            lines.forEach { l ->
                val fresh = db.masters().item(l.menuItemId)?.takeIf { it.active } ?: throw PosError(L("An item is no longer available. Refresh the menu.", "एक आइटम अब उपलब्ध नहीं है। मेनू रीफ़्रेश करें।"))
                if (fresh.trackStock && pos?.blockOutOfStock == true) {
                    val pending = o.items(id).filter { it.menuItemId == fresh.id && it.status == ItemStatus.ACTIVE && (it.kotId == null || it.id in newIds) }.sumOf { it.qty }
                    if (fresh.stockQty - pending - l.qty < 0) throw PosError(L("${fresh.name} is out of stock.", "${fresh.name} स्टॉक में नहीं है।"))
                }
                val priced = price(fresh, ord.type, l.choice)
                newIds += o.insertItem(
                    OrderItem(
                        uuid = UUID.randomUUID().toString(), orderId = id, menuItemId = fresh.id, name = fresh.name, nameHi = fresh.nameHi,
                        isVeg = fresh.isVeg, unitPrice = priced.unitPrice, taxBps = fresh.taxBps ?: (profile?.defaultTaxBps ?: 500),
                        qty = l.qty, note = Validators.cleanName(l.note, 80), kitchenId = fresh.kitchenId ?: db.masters().category(fresh.categoryId)?.kitchenId,
                        createdAt = now, variantId = priced.variantId, variantName = priced.variantName, addonsJson = priced.addonsJson,
                    )
                )
            }
            val pending = o.items(id).filter { it.id in newIds }
            SubmitResult(id, createKots(ord, wp, pending, requestId, false, "", actor, null), repeated = false)
        }
        printer.kick()
        return result
    }

    /** Waiter asks the counter for the bill (shows on the counter screen and the main device). */
    suspend fun requestBill(orderId: Long) {
        val (actor, _) = auth.authorize(Perm.TAKE_ORDER, null)
        db.withTransaction {
            val ord = requireOpen(orderId)
            o.update(ord.copy(billRequestedAt = System.currentTimeMillis()))
            audit.log(actor, "BILL_REQUEST", "order", orderId)
        }
    }

    /** Kitchen screen progress. Allowed for paired kitchen screens (no staff login needed). */
    suspend fun setKitchenStatus(kotId: Long, status: KitchenStatus) {
        db.withTransaction {
            val k = o.kot(kotId) ?: throw PosError(L("KOT not found.", "KOT नहीं मिला।"))
            if (k.status != KotStatus.ACTIVE) throw PosError(L("This KOT was cancelled.", "यह KOT रद्द हो चुका है।"))
            if (k.kitchenStatus == status) return@withTransaction
            val now = System.currentTimeMillis()
            o.updateKot(k.copy(
                kitchenStatus = status,
                startedAt = if (status == KitchenStatus.NEW) null else k.startedAt ?: now,
                readyAt = if (status == KitchenStatus.READY || status == KitchenStatus.SERVED) k.readyAt ?: now else null,
            ))
            val actor = kotlinx.coroutines.currentCoroutineContext()[com.tellex.pos.domain.ActorElement]?.user ?: session.user.value
            audit.log(actor, "KOT_${status.name}", "kot", kotId, "kot=${k.kotNo}")
            if (status == KitchenStatus.READY) queueReadyMessage(k.orderId)
        }
    }

    /** Takeaway: tell the customer once every active KOT of the order is ready. */
    private suspend fun queueReadyMessage(orderId: Long) {
        val ord = o.get(orderId) ?: return
        if (ord.type != OrderType.TAKEAWAY || ord.customerPhone.isBlank()) return
        val active = o.kotsFor(listOf(orderId)).filter { it.status == KotStatus.ACTIVE }
        if (active.isEmpty() || active.any { it.kitchenStatus != KitchenStatus.READY && it.kitchenStatus != KitchenStatus.SERVED }) return
        messaging.enqueue(
            com.tellex.pos.integrations.MsgEvent.ORDER_READY, ord.customerPhone,
            mapOf("customer" to ord.customerName.ifBlank { "Customer" }, "restaurant" to messaging.restaurantName(), "order" to "#${ord.orderNo}"),
            "ORDER_READY:${ord.uuid}:${active.size}", "ORDER", ord.id,
        )
    }

    class KitchenTicket(val kot: Kot, val order: PosOrder, val tableName: String, val kitchenName: String, val items: List<OrderItem>)

    /** Today's open KOTs for the kitchen screen, oldest first. Sections with "show on screen" off are left out. */
    suspend fun kitchenQueue(): List<KitchenTicket> {
        val wp = db.workPeriods().current() ?: return emptyList()
        val kots = o.kitchenQueue(wp.id)
        if (kots.isEmpty()) return emptyList()
        val kitchens = db.masters().kitchensNow().associateBy { it.id }
        val shown = kots.filter { k -> k.kitchenId == null || kitchens[k.kitchenId]?.showOnScreen != false }
        val items = o.itemsOfKots(shown.map { it.id }).groupBy { it.kotId }
        val orders = o.getMany(shown.map { it.orderId }.distinct()).associateBy { it.id }
        val tables = db.masters().tablesNow().associateBy { it.id }
        return shown.mapNotNull { k ->
            val ord = orders[k.orderId] ?: return@mapNotNull null
            KitchenTicket(k, ord, ord.tableId?.let { tables[it]?.name }.orEmpty(), k.kitchenId?.let { kitchens[it]?.name }.orEmpty(), items[k.id].orEmpty())
        }
    }

    suspend fun reprintKot(kotId: Long) {
        val actor = session.requireUser()
        db.withTransaction {
            printer.enqueueKot(kotId, reprint = true)
            audit.log(actor, "KOT_REPRINT", "kot", kotId)
        }
        printer.kick()
    }

    /** Cancel [qty] of a line that was already sent to the kitchen. Prints a cancellation slip. */
    suspend fun cancelSentItem(orderItemId: Long, qty: Int, reason: String, approval: String?) {
        val (actor, approver) = auth.authorize(Perm.CANCEL_ITEM, approval)
        if (reason.isBlank()) throw PosError(L("Please enter a reason.", "कृपया कारण लिखें।"))
        db.withTransaction {
            val item = o.item(orderItemId) ?: throw PosError(L("Item not found.", "आइटम नहीं मिला।"))
            requireOpen(item.orderId)
            if (item.status != ItemStatus.ACTIVE) throw PosError(L("Already cancelled.", "पहले ही रद्द है।"))
            if (qty !in 1..item.qty) throw PosError(L("Choose a quantity between 1 and ${item.qty}.", "1 से ${item.qty} के बीच मात्रा चुनें।"))
            val now = System.currentTimeMillis()
            val cancelled = if (qty < item.qty) {
                o.updateItem(item.copy(qty = item.qty - qty))
                val c = item.copy(id = 0, uuid = UUID.randomUUID().toString(), qty = qty, status = ItemStatus.CANCELLED, cancelReason = reason.take(120), cancelledBy = actor.id, cancelledAt = now)
                c.copy(id = o.insertItem(c))
            } else {
                item.copy(status = ItemStatus.CANCELLED, cancelReason = reason.take(120), cancelledBy = actor.id, cancelledAt = now).also { o.updateItem(it) }
            }
            item.kotId?.let { kid ->
                if (o.itemsOfKot(kid).none { it.status == ItemStatus.ACTIVE }) o.kot(kid)?.let { o.updateKot(it.copy(status = KotStatus.CANCELLED, reason = reason.take(120), actorId = approver?.id ?: actor.id)) }
                printer.enqueueCancelSlip(kid, listOf(cancelled), reason)
            }
            audit.log(actor, "ITEM_CANCEL", "order_item", item.id, "${item.name} x$qty reason=$reason", approver)
        }
        printer.kick()
    }

    suspend fun cancelKot(kotId: Long, reason: String, approval: String?, delete: Boolean = false) {
        val (actor, approver) = auth.authorize(if (delete) Perm.DELETE_KOT else Perm.CANCEL_ITEM, approval)
        if (reason.isBlank()) throw PosError(L("Please enter a reason.", "कृपया कारण लिखें।"))
        db.withTransaction {
            val kot = o.kot(kotId) ?: throw PosError(L("KOT not found.", "KOT नहीं मिला।"))
            requireOpen(kot.orderId)
            if (kot.status != KotStatus.ACTIVE) throw PosError(L("This KOT is already cancelled.", "यह KOT पहले ही रद्द है।"))
            val now = System.currentTimeMillis()
            val items = o.itemsOfKot(kotId).filter { it.status == ItemStatus.ACTIVE && it.orderId == kot.orderId }
            if (items.isEmpty()) throw PosError(L("No items left on this KOT in this order.", "इस ऑर्डर में इस KOT का कोई आइटम नहीं बचा।"))
            val updated = items.map { it.copy(status = ItemStatus.CANCELLED, cancelReason = (if (delete) "KOT deleted: " else "") + reason.take(100), cancelledBy = actor.id, cancelledAt = now) }
            updated.forEach { o.updateItem(it) }
            // KOT is only marked cancelled if no live items remain on it anywhere (items may have been moved to another table)
            if (o.itemsOfKot(kotId).none { it.status == ItemStatus.ACTIVE })
                o.updateKot(kot.copy(status = if (delete) KotStatus.DELETED else KotStatus.CANCELLED, reason = reason.take(120), actorId = approver?.id ?: actor.id))
            printer.enqueueCancelSlip(kotId, updated, reason)
            audit.log(actor, if (delete) "KOT_DELETE" else "KOT_CANCEL", "kot", kotId, "kot#${kot.kotNo} reason=$reason", approver)
        }
        printer.kick()
    }

    /** Cancel a whole order (before billing). Free if nothing was sent to kitchen yet. */
    suspend fun cancelOrder(orderId: Long, reason: String, approval: String?) {
        val items = o.items(orderId)
        val anySent = items.any { it.kotId != null && it.status == ItemStatus.ACTIVE }
        val (actor, approver) = auth.authorize(if (anySent) Perm.CANCEL_ITEM else Perm.TAKE_ORDER, approval)
        if (anySent && reason.isBlank()) throw PosError(L("Please enter a reason.", "कृपया कारण लिखें।"))
        db.withTransaction {
            val ord = requireOpen(orderId)
            val now = System.currentTimeMillis()
            o.items(orderId).forEach { if (it.kotId == null) o.deleteUnsentItem(it.id) }
            val kotIds = o.items(orderId).filter { it.status == ItemStatus.ACTIVE }.mapNotNull { it.kotId }.toSet()
            kotIds.mapNotNull { o.kot(it) }.filter { it.status == KotStatus.ACTIVE }.forEach { kot ->
                val its = o.itemsOfKot(kot.id).filter { it.status == ItemStatus.ACTIVE && it.orderId == orderId }
                if (its.isEmpty()) return@forEach
                val upd = its.map { it.copy(status = ItemStatus.CANCELLED, cancelReason = reason.take(120), cancelledBy = actor.id, cancelledAt = now) }
                upd.forEach { o.updateItem(it) }
                if (o.itemsOfKot(kot.id).none { it.status == ItemStatus.ACTIVE })
                    o.updateKot(kot.copy(status = KotStatus.CANCELLED, reason = reason.take(120), actorId = approver?.id ?: actor.id))
                printer.enqueueCancelSlip(kot.id, upd, reason)
            }
            o.update(ord.copy(status = OrderStatus.CANCELLED, note = (ord.note + " Cancelled: $reason").trim().take(200), updatedAt = now))
            audit.log(actor, "ORDER_CANCEL", "order", orderId, "sent=$anySent reason=$reason", approver)
        }
        printer.kick()
    }

    // ---------------- Zomato / Swiggy orders received through the cloud ----------------

    /** One line of an online order, priced as the platform charged the customer (paise per unit incl. add-ons). */
    data class OnlineLine(val ref: String, val name: String, val qty: Int, val unitPrice: Long, val addons: List<AddonPick>, val note: String)

    /**
     * Creates the order and its KOTs for an accepted online order in ONE transaction. Idempotent on [requestId]
     * (a repeat returns the same order), so a double tap or a retry can never make a second KOT.
     * Items are matched to the menu by item code; unknown items are still cooked and billed under the platform's name.
     */
    suspend fun createOnlineOrder(type: OrderType, platformRef: String, customerName: String, customerPhone: String, address: String, note: String,
                                  onlineId: Long, lines: List<OnlineLine>, requestId: String): Long {
        if (type != OrderType.SWIGGY && type != OrderType.ZOMATO && type != OrderType.DELIVERY) throw PosError(L("Not an online order.", "यह ऑनलाइन ऑर्डर नहीं है।"))
        if (lines.isEmpty() || lines.any { it.qty !in 1..999 || it.unitPrice < 0 }) throw PosError(L("The online order has no valid items.", "ऑनलाइन ऑर्डर में सही आइटम नहीं हैं।"))
        val (actor, _) = auth.authorize(Perm.ACCEPT_ONLINE_ORDER, null)
        val result = db.withTransaction {
            o.kotByUuid("$requestId:0")?.let { return@withTransaction it.orderId }
            license.requireCanSell()
            val wp = requireOpenDay()
            val profile = db.settings().profile()
            val now = System.currentTimeMillis()
            val id = o.insert(
                PosOrder(
                    uuid = UUID.randomUUID().toString(), orderNo = seq.next("ORD:${wp.id}"), type = type, createdBy = actor.id, waiterId = actor.id,
                    customerName = Validators.cleanName(customerName, 60), customerPhone = customerPhone.filter { it.isDigit() }.takeLast(10).takeIf { Validators.isValidIndianMobile(it) }.orEmpty(),
                    deliveryAddress = address.take(200), platformRef = platformRef.take(40), note = note.take(200), workPeriodId = wp.id, createdAt = now, updatedAt = now,
                    onlineOrderId = onlineId,
                )
            )
            val ord = o.get(id)!!
            val inserted = lines.map { l ->
                val mi = l.ref.takeIf { it.isNotBlank() }?.let { db.masters().itemByCode(it) }
                o.insertItem(
                    OrderItem(
                        uuid = UUID.randomUUID().toString(), orderId = id, menuItemId = mi?.id ?: 0, name = (mi?.name ?: l.name).take(80), nameHi = mi?.nameHi.orEmpty(),
                        isVeg = mi?.isVeg ?: true, unitPrice = l.unitPrice + l.addons.sumOf { it.price }, taxBps = mi?.taxBps ?: (profile?.defaultTaxBps ?: 500), qty = l.qty,
                        note = Validators.cleanName(l.note, 80), kitchenId = mi?.let { it.kitchenId ?: db.masters().category(it.categoryId)?.kitchenId }, createdAt = now,
                        addonsJson = if (l.addons.isEmpty()) "[]" else optJson.encodeToString(kotlinx.serialization.builtins.ListSerializer(AddonPick.serializer()), l.addons),
                    )
                )
            }
            audit.log(actor, "ONLINE_ORDER_CREATE", "order", id, "${type.name} $platformRef items=${lines.size}")
            createKots(ord, wp, o.items(id).filter { it.id in inserted }, requestId, false, "", actor, null)
            id
        }
        printer.kick()
        return result
    }

    /** The platform or the customer cancelled an accepted online order: cancel the KOTs and print "do not cook" slips. */
    suspend fun cancelOnlineOrder(orderId: Long, reason: String) {
        val (actor, _) = auth.authorize(Perm.ACCEPT_ONLINE_ORDER, null)
        db.withTransaction {
            val ord = o.get(orderId) ?: return@withTransaction
            if (ord.status != OrderStatus.OPEN) return@withTransaction
            val now = System.currentTimeMillis()
            o.items(orderId).filter { it.kotId == null }.forEach { o.deleteUnsentItem(it.id) }
            o.items(orderId).filter { it.status == ItemStatus.ACTIVE }.mapNotNull { it.kotId }.toSet().mapNotNull { o.kot(it) }.filter { it.status == KotStatus.ACTIVE }.forEach { kot ->
                val upd = o.itemsOfKot(kot.id).filter { it.status == ItemStatus.ACTIVE }.map { it.copy(status = ItemStatus.CANCELLED, cancelReason = reason.take(120), cancelledBy = actor.id, cancelledAt = now) }
                upd.forEach { o.updateItem(it) }
                o.updateKot(kot.copy(status = KotStatus.CANCELLED, reason = reason.take(120), actorId = actor.id))
                printer.enqueueCancelSlip(kot.id, upd, reason)
            }
            o.update(ord.copy(status = OrderStatus.CANCELLED, note = (ord.note + " Cancelled: $reason").trim().take(200), updatedAt = now))
            audit.log(actor, "ONLINE_ORDER_CANCEL", "order", orderId, reason.take(200))
        }
        printer.kick()
    }

    /** Move a running order to another table. If the target is occupied, the orders are merged. */
    suspend fun moveToTable(orderId: Long, targetTableId: Long, approval: String?) {
        val (actor, approver) = auth.authorize(Perm.MOVE_TABLE, approval)
        db.withTransaction {
            val src = requireOpen(orderId)
            if (src.type != OrderType.DINE_IN) throw PosError(L("Only dine-in orders can change table.", "सिर्फ़ डाइन-इन ऑर्डर की टेबल बदल सकते हैं।"))
            if (src.tableId == targetTableId) return@withTransaction
            val target = db.masters().table(targetTableId)?.takeIf { it.active } ?: throw PosError(L("Table not found.", "टेबल नहीं मिली।"))
            val existing = o.activeForTable(targetTableId)
            val now = System.currentTimeMillis()
            if (existing == null) {
                o.update(src.copy(tableId = targetTableId, updatedAt = now))
                audit.log(actor, "TABLE_MOVE", "order", orderId, "to=${target.name}", approver)
            } else {
                if (existing.status != OrderStatus.OPEN) throw PosError(L("Bill is already printed on ${target.name}. Cancel that bill first.", "${target.name} का बिल बन चुका है। पहले वह बिल रद्द करें।"))
                o.moveAllItems(src.id, existing.id)
                o.moveAllKots(src.id, existing.id)
                o.update(src.copy(status = OrderStatus.MERGED, note = "Merged into order ${existing.id}", updatedAt = now))
                o.update(existing.copy(updatedAt = now, guests = existing.guests + src.guests))
                audit.log(actor, "TABLE_MERGE", "order", orderId, "into=${existing.id} table=${target.name}", approver)
            }
        }
    }

    /** Split: move selected lines to another table (creates an order there if needed). */
    suspend fun moveItems(orderId: Long, itemIds: List<Long>, targetTableId: Long, approval: String?) {
        if (itemIds.isEmpty()) throw PosError(L("Select items to move.", "बदलने के लिए आइटम चुनें।"))
        val (actor, approver) = auth.authorize(Perm.MOVE_TABLE, approval)
        db.withTransaction {
            val src = requireOpen(orderId)
            if (src.tableId == targetTableId) throw PosError(L("Choose a different table.", "दूसरी टेबल चुनें।"))
            val targetId = o.activeForTable(targetTableId)?.let { requireOpen(it.id).id } ?: createOrder(OrderType.DINE_IN, targetTableId)
            val valid = o.items(orderId).filter { it.id in itemIds && it.status == ItemStatus.ACTIVE }.map { it.id }
            o.moveItems(valid, targetId)
            val now = System.currentTimeMillis()
            if (o.items(orderId).none { it.status == ItemStatus.ACTIVE }) o.update(src.copy(status = OrderStatus.MERGED, note = "All items moved to order $targetId", updatedAt = now))
            audit.log(actor, "ITEMS_MOVE", "order", orderId, "items=${valid.size} toOrder=$targetId", approver)
        }
    }

    suspend fun updateInfo(
        orderId: Long, customerName: String, customerPhone: String, address: String,
        deliveryPersonId: Long?, platformRef: String, guests: Int, customerId: Long? = null,
    ) {
        if (customerPhone.isNotBlank() && !Validators.isValidIndianMobile(customerPhone)) throw PosError(L("Enter a valid 10-digit mobile number.", "सही 10 अंकों का मोबाइल नंबर लिखें।"))
        db.withTransaction {
            val ord = o.get(orderId) ?: throw PosError(L("Order not found.", "ऑर्डर नहीं मिला।"))
            if (ord.status !in listOf(OrderStatus.OPEN, OrderStatus.BILLED)) throw PosError(L("This order is already closed.", "यह ऑर्डर बंद हो चुका है।"))
            o.update(
                ord.copy(
                    customerName = Validators.cleanName(customerName, 60), customerPhone = customerPhone.trim(), deliveryAddress = address.trim().take(200),
                    deliveryPersonId = deliveryPersonId, platformRef = platformRef.trim().take(40), guests = guests.coerceIn(0, 99),
                    customerId = customerId ?: ord.customerId, updatedAt = System.currentTimeMillis(),
                )
            )
            if (ord.type == OrderType.DELIVERY && deliveryPersonId != null && deliveryPersonId != ord.deliveryPersonId && customerPhone.isNotBlank()) {
                val rider = db.masters().deliveryPerson(deliveryPersonId)
                if (rider != null) messaging.enqueue(
                    com.tellex.pos.integrations.MsgEvent.OUT_FOR_DELIVERY, customerPhone.trim(),
                    mapOf("customer" to customerName.ifBlank { "Customer" }, "restaurant" to messaging.restaurantName(), "order" to "#${ord.orderNo}",
                        "rider" to rider.name, "rider_phone" to rider.phone),
                    "OUT_FOR_DELIVERY:${ord.uuid}:$deliveryPersonId", "ORDER", ord.id,
                )
            }
        }
    }
}
