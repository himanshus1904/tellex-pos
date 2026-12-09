@file:UseSerializers(com.tellex.cloud.UuidSerializer::class, com.tellex.cloud.InstantMillisSerializer::class)

package com.tellex.cloud.pos

import com.tellex.pos.cloudproto.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

import com.tellex.cloud.Actor
import com.tellex.cloud.Db
import com.tellex.cloud.Dev
import com.tellex.cloud.Devices
import com.tellex.cloud.StaffCtx
import com.tellex.cloud.Tx
import com.tellex.cloud.uuid
import com.tellex.pos.core.AddonPickDto
import com.tellex.pos.core.Perm
import com.tellex.pos.core.Validators
import java.sql.ResultSet
import java.util.UUID

val ORDER_TYPES = setOf("DINE_IN", "TAKEAWAY", "DELIVERY", "SWIGGY", "ZOMATO", "EXPRESS")
val KITCHEN_STATUSES = setOf("NEW", "PREPARING", "READY", "SERVED")

/** The POS order type of an online order's platform. */
fun onlineType(platform: String) = when (platform) { "ZOMATO" -> "ZOMATO"; "SWIGGY" -> "SWIGGY"; else -> "DELIVERY" }

/** One line the waiter or cashier sends to the kitchen. */
@Serializable data class Line(val itemId: UUID, val qty: Int, val note: String = "", val choice: Choice = Choice())
@Serializable data class SubmitResult(val orderId: UUID, val kotIds: List<UUID>, val repeated: Boolean)

internal data class OrderRow(
    val id: UUID, val outletId: UUID, val orderNo: Long, val type: String, val tableId: UUID?, val status: String, val guests: Int, val note: String,
    val customerId: UUID?, val customerName: String, val customerPhone: String, val deliveryPersonId: UUID?, val platformRef: String,
    val workPeriodId: UUID, val version: Int,
)

internal const val ORDER_COLS = """id, outlet_id, order_no, type, table_id, status, guests, note, customer_id, customer_name, customer_phone,
    delivery_person_id, platform_ref, work_period_id, version"""

internal fun ResultSet.orderRow() = OrderRow(
    uuid("id")!!, uuid("outlet_id")!!, getLong("order_no"), getString("type"), uuid("table_id"), getString("status"), getInt("guests"), getString("note"),
    uuid("customer_id"), getString("customer_name"), getString("customer_phone"), uuid("delivery_person_id"), getString("platform_ref"),
    uuid("work_period_id")!!, getInt("version"),
)

internal fun Tx.orderOf(outlet: UUID, id: UUID, lock: Boolean = false): OrderRow? =
    one("SELECT $ORDER_COLS FROM orders WHERE id = ? AND outlet_id = ?${if (lock) " FOR UPDATE" else ""}", id, outlet) { it.orderRow() }

/** The order, locked, and still open for changes. */
internal fun Tx.lockOpenOrder(outlet: UUID, id: UUID): OrderRow {
    val o = orderOf(outlet, id, lock = true) ?: rule("Order not found.", "ऑर्डर नहीं मिला।")
    if (o.status == "BILLED") rule("Bill is already printed for this order. To change items, cancel the bill first.", "इस ऑर्डर का बिल बन चुका है। आइटम बदलने के लिए पहले बिल रद्द करें।")
    if (o.status != "OPEN") rule("This order is already closed.", "यह ऑर्डर बंद हो चुका है।")
    return o
}

internal fun requireVersion(o: OrderRow, expected: Int?) {
    if (expected != null && expected != o.version)
        rule("This order was just changed on another device. Check it and try again.", "यह ऑर्डर अभी दूसरे डिवाइस पर बदला गया है। जाँचकर फिर से करें।")
}

internal fun Tx.touchOrder(id: UUID) = update("UPDATE orders SET version = version + 1, updated_at = now() WHERE id = ?", id)

class Orders(private val db: Db, private val devices: Devices, private val events: PosEvents = PosEvents.None) {

    private fun Tx.authorize(c: StaffCtx, perm: Perm, approval: String?) = with(devices) { authorize(c, perm, approval) }

    private fun Tx.runningOrderOnTable(table: UUID): UUID? =
        one("SELECT id FROM orders WHERE table_id = ? AND status IN ('OPEN', 'BILLED')", table) { it.uuid("id")!! }

    /** Locks the tables (in id order) and returns the active ones of this outlet by id. */
    private fun Tx.lockTables(outlet: UUID, ids: Collection<UUID>): Map<UUID, String> =
        ids.toSortedSet().mapNotNull { t -> one("SELECT id, name FROM dining_tables WHERE id = ? AND outlet_id = ? AND active FOR UPDATE", t, outlet) { it.uuid("id")!! to it.getString("name") } }.toMap()

    private fun Tx.createOrder(c: StaffCtx, wp: UUID, type: String, table: UUID?): OrderRow {
        val out = c.dev.outletId
        val no = nextSeq(out, "ORD:$wp")
        val id = one("""INSERT INTO orders(outlet_id, order_no, type, table_id, waiter_id, created_by, device_id, work_period_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""", out, no, type, table, c.staffId, c.staffId, c.dev.id, wp) { it.uuid("id")!! }!!
        posAudit(c, "ORDER_CREATE", "order", id, "#$no $type")
        return orderOf(out, id, lock = true)!!
    }

    /** The table's running order (locked), or a new one. Two waiters on one empty table get the same order. */
    private fun Tx.orderForNew(c: StaffCtx, wp: UUID, type: String, table: UUID?): OrderRow {
        if (type != "DINE_IN") return createOrder(c, wp, type, null)
        val t = table ?: rule("Choose a table.", "टेबल चुनें।")
        if (lockTables(c.dev.outletId, listOf(t)).isEmpty()) rule("Table not found.", "टेबल नहीं मिली।")
        runningOrderOnTable(t)?.let { return lockOpenOrder(c.dev.outletId, it) }
        return createOrder(c, wp, type, t)
    }

    private fun Tx.repeated(outlet: UUID, requestId: String): SubmitResult? {
        val kots = query("SELECT id, order_id FROM kots WHERE outlet_id = ? AND request_id = ? ORDER BY request_idx", outlet, requestId) { it.uuid("id")!! to it.uuid("order_id")!! }
        return kots.firstOrNull()?.let { SubmitResult(it.second, kots.map { k -> k.first }, repeated = true) }
    }

    /**
     * Starts (or continues) the order, adds [lines] and sends them to the kitchen in ONE transaction, one KOT per
     * kitchen section. Idempotent on [requestId]: a retry after a network drop returns the first result and never makes
     * a second KOT. [nc] sends the lines free of charge (needs the NC permission or a manager's approval, and a reason).
     */
    suspend fun submit(c: StaffCtx, type: String, tableId: UUID?, orderId: UUID?, lines: List<Line>, requestId: String,
                       nc: Boolean = false, ncReason: String = "", approval: String? = null): SubmitResult {
        checkRequestId(requestId)
        if (type !in ORDER_TYPES) rule("Choose the order type.", "ऑर्डर का प्रकार चुनें।")
        if (lines.isEmpty() || lines.size > 200) rule("Add at least one item.", "कम से कम एक आइटम जोड़ें।")
        if (lines.any { it.qty !in 1..999 }) rule("Quantity must be 1–999.", "मात्रा 1–999 हो।")
        if (nc && ncReason.isBlank()) rule("Enter a reason for free (NC) items.", "फ्री (NC) आइटम का कारण लिखें।")
        c.require(Perm.TAKE_ORDER)
        val out = c.dev.outletId
        val biz = c.dev.businessId
        return db.tx(c.scope) {
            lockRequest(out, requestId)
            repeated(out, requestId)?.let { return@tx it }
            val approver = if (nc) authorize(c, Perm.NC_KOT, approval) else null
            requireCanSell(out)
            val wp = openDay(out)
            val cfg = outletCfg(out)
            val ord = if (orderId != null) lockOpenOrder(out, orderId) else orderForNew(c, wp, type, tableId)

            val items = sellItems(out, biz, lines.map { it.itemId }.toSet())
            val sellable = lines.map { l ->
                val it = items[l.itemId]?.takeIf { i -> i.listed } ?: rule("An item is no longer available. Refresh the menu.", "एक आइटम अब उपलब्ध नहीं है। मेनू रीफ़्रेश करें।")
                if (!it.available) rule("${it.name} is out of stock.", "${it.name} स्टॉक में नहीं है।")
                it
            }
            if (cfg.blockOutOfStock) checkStock(out, sellable.zip(lines).filter { it.first.trackStock }.groupBy({ it.first }, { it.second.qty }))
            val priced = price(out, biz, ord.type, sellable.zip(lines.map { it.choice }))

            // one KOT per kitchen section, in the order the sections first appear
            val groups = LinkedHashMap<UUID?, MutableList<Int>>()
            sellable.forEachIndexed { i, it -> groups.getOrPut(it.kitchenId) { ArrayList() } += i }
            val kotIds = groups.entries.mapIndexed { idx, (kitchen, idxs) ->
                val kotNo = nextSeq(out, "KOT:${ord.workPeriodId}")
                val kotId = one("""INSERT INTO kots(outlet_id, order_id, kot_no, kitchen_id, work_period_id, is_nc, nc_reason, approver_id, created_by, request_id, request_idx)
                                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
                    out, ord.id, kotNo, kitchen, ord.workPeriodId, nc, ncReason.take(120), approver?.first, c.staffId, requestId, idx) { it.uuid("id")!! }!!
                batch("""INSERT INTO order_items(outlet_id, order_id, menu_item_id, variant_id, name, name_hi, variant_name, is_veg, unit_price, tax_bps, qty, note, kitchen_id, kot_id, is_nc, addons)
                         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    idxs.map { i ->
                        val it = sellable[i]; val p = priced[i]; val l = lines[i]
                        arrayOf(out, ord.id, it.id, p.variant?.id, it.name, it.nameHi, p.variant?.name.orEmpty(), it.isVeg, p.unitPrice,
                            it.taxBps ?: cfg.defaultTaxBps, l.qty, Validators.cleanName(l.note, 80), kitchen, kotId, nc, Tx.Json(addonsJson(p.addons)))
                    })
                posAudit(c, if (nc) "KOT_NC" else "KOT_SEND", "kot", kotId,
                    "order=#${ord.orderNo} kot=#$kotNo items=${idxs.sumOf { lines[it].qty }}${if (nc) " reason=$ncReason" else ""}", approver)
                kotId
            }
            touchOrder(ord.id)
            events.kotsSent(this, out, kotIds)
            events.changed(this, out, "floor", "kitchen")
            SubmitResult(ord.id, kotIds, repeated = false)
        }
    }

    /**
     * Stock is only taken at payment, so everything on running orders is already promised: an item can be ordered only
     * if stock − promised − wanted ≥ 0. The stock rows are locked (in id order) so two devices cannot both take the last one.
     */
    private fun Tx.checkStock(outlet: UUID, want: Map<SellItem, List<Int>>) {
        want.entries.sortedBy { it.key.id }.forEach { (item, qtys) ->
            val stock = one("SELECT stock_qty FROM outlet_item_settings WHERE outlet_id = ? AND item_id = ? FOR UPDATE", outlet, item.id) { it.getLong(1) } ?: 0L
            val promised = long("""SELECT COALESCE(SUM(i.qty), 0) FROM order_items i JOIN orders o ON o.id = i.order_id
                                   WHERE o.outlet_id = ? AND o.status IN ('OPEN', 'BILLED') AND i.menu_item_id = ? AND i.status = 'ACTIVE'""", outlet, item.id)
            if (stock - promised - qtys.sum() < 0) rule("${item.name} is out of stock.", "${item.name} स्टॉक में नहीं है।")
        }
    }

    /** Waiter asks the counter for the bill. */
    suspend fun requestBill(c: StaffCtx, orderId: UUID) {
        c.require(Perm.TAKE_ORDER)
        db.tx(c.scope) {
            val o = lockOpenOrder(c.dev.outletId, orderId)
            update("UPDATE orders SET bill_requested_at = now(), version = version + 1, updated_at = now() WHERE id = ?", o.id)
            posAudit(c, "BILL_REQUEST", "order", o.id, "#${o.orderNo}")
            events.changed(this, c.dev.outletId, "floor", "bills")
        }
    }

    /** Kitchen screen progress (a kitchen screen needs no staff sign-in; [actor] names the screen). */
    suspend fun setKitchenStatus(dev: Dev, actor: Actor, kotId: UUID, status: String) {
        if (status !in KITCHEN_STATUSES) rule("Unknown kitchen status.", "गलत किचन स्टेटस।")
        db.tx(dev.scope) {
            val k = one("SELECT order_id, kot_no, status, kitchen_status FROM kots WHERE id = ? AND outlet_id = ? FOR UPDATE", kotId, dev.outletId) {
                listOf(it.uuid("order_id")!!, it.getLong("kot_no"), it.getString("status"), it.getString("kitchen_status"))
            } ?: rule("KOT not found.", "KOT नहीं मिला।")
            if (k[2] != "ACTIVE") rule("This KOT was cancelled.", "यह KOT रद्द हो चुका है।")
            if (k[3] == status) return@tx
            update("""UPDATE kots SET kitchen_status = ?,
                          started_at = CASE WHEN ? = 'NEW' THEN NULL ELSE COALESCE(started_at, now()) END,
                          ready_at = CASE WHEN ? IN ('READY', 'SERVED') THEN COALESCE(ready_at, now()) ELSE NULL END
                      WHERE id = ?""", status, status, status, kotId)
            posAudit(actor, "KOT_$status", "kot", kotId, "kot=#${k[1]}")
            if (status == "READY") readyCheck(dev.outletId, k[0] as UUID)
            events.changed(this, dev.outletId, "kitchen", "floor")
        }
    }

    /** Takeaway with a phone number: tell the customer once every active KOT of the order is ready. */
    private fun Tx.readyCheck(outlet: UUID, orderId: UUID) {
        val o = orderOf(outlet, orderId) ?: return
        if (o.type != "TAKEAWAY" || o.customerPhone.isBlank()) return
        val states = query("SELECT kitchen_status FROM kots WHERE order_id = ? AND status = 'ACTIVE'", orderId) { it.getString(1) }
        if (states.isEmpty() || states.any { it != "READY" && it != "SERVED" }) return
        events.orderReady(this, outlet, orderId)
    }

    suspend fun reprintKot(c: StaffCtx, kotId: UUID) {
        db.tx(c.scope) {
            val no = one("SELECT kot_no FROM kots WHERE id = ? AND outlet_id = ?", kotId, c.dev.outletId) { it.getLong(1) } ?: rule("KOT not found.", "KOT नहीं मिला।")
            events.kotReprint(this, c.dev.outletId, kotId)
            posAudit(c, "KOT_REPRINT", "kot", kotId, "kot=#$no")
        }
    }

    private class ItemRow(val id: UUID, val orderId: UUID, val name: String, val qty: Int, val kotId: UUID?, val status: String)

    private fun Tx.itemRow(outlet: UUID, id: UUID, lock: Boolean) =
        one("SELECT id, order_id, name, variant_name, qty, kot_id, status FROM order_items WHERE id = ? AND outlet_id = ?${if (lock) " FOR UPDATE" else ""}", id, outlet) {
            val v = it.getString("variant_name")
            ItemRow(it.uuid("id")!!, it.uuid("order_id")!!, if (v.isBlank()) it.getString("name") else "${it.getString("name")} ($v)", it.getInt("qty"), it.uuid("kot_id"), it.getString("status"))
        }

    /** Marks the KOT cancelled (or deleted) once none of its items is still active, on any order. */
    private fun Tx.closeKotIfEmpty(kotId: UUID, status: String, reason: String, by: UUID) {
        if (long("SELECT count(*) FROM order_items WHERE kot_id = ? AND status = 'ACTIVE'", kotId) == 0L)
            update("UPDATE kots SET status = ?, reason = ?, approver_id = ? WHERE id = ? AND status = 'ACTIVE'", status, reason.take(120), by, kotId)
    }

    /** Cancels [qty] of a line the kitchen already has, and prints a "do not cook" slip. */
    suspend fun cancelItem(c: StaffCtx, itemId: UUID, qty: Int, reason: String, approval: String?) {
        if (reason.isBlank()) rule("Please enter a reason.", "कृपया कारण लिखें।")
        val out = c.dev.outletId
        db.tx(c.scope) {
            val approver = authorize(c, Perm.CANCEL_ITEM, approval)
            val orderId = itemRow(out, itemId, lock = false)?.orderId ?: rule("Item not found.", "आइटम नहीं मिला।")
            lockOpenOrder(out, orderId)
            val item = itemRow(out, itemId, lock = true)!!
            if (item.orderId != orderId) rule("This order was just changed on another device. Check it and try again.", "यह ऑर्डर अभी दूसरे डिवाइस पर बदला गया है। जाँचकर फिर से करें।")
            if (item.status != "ACTIVE") rule("Already cancelled.", "पहले ही रद्द है।")
            if (qty !in 1..item.qty) rule("Choose a quantity between 1 and ${item.qty}.", "1 से ${item.qty} के बीच मात्रा चुनें।")
            val r = reason.take(120)
            val cancelledId = if (qty < item.qty) {
                update("UPDATE order_items SET qty = qty - ? WHERE id = ?", qty, item.id)
                one("""INSERT INTO order_items(outlet_id, order_id, menu_item_id, variant_id, name, name_hi, variant_name, is_veg, unit_price, tax_bps, qty, note, kitchen_id, kot_id,
                                              is_nc, status, cancel_reason, cancelled_by, cancelled_at, addons, created_at)
                       SELECT outlet_id, order_id, menu_item_id, variant_id, name, name_hi, variant_name, is_veg, unit_price, tax_bps, ?, note, kitchen_id, kot_id,
                              is_nc, 'CANCELLED', ?, ?, now(), addons, created_at FROM order_items WHERE id = ? RETURNING id""", qty, r, c.staffId, item.id) { it.uuid("id")!! }!!
            } else {
                update("UPDATE order_items SET status = 'CANCELLED', cancel_reason = ?, cancelled_by = ?, cancelled_at = now() WHERE id = ?", r, c.staffId, item.id)
                item.id
            }
            item.kotId?.let { k ->
                closeKotIfEmpty(k, "CANCELLED", reason, approver?.first ?: c.staffId)
                events.itemsCancelled(this, out, k, listOf(cancelledId), reason)
            }
            touchOrder(orderId)
            posAudit(c, "ITEM_CANCEL", "order_item", item.id, "${item.name} x$qty reason=$reason", approver)
            events.changed(this, out, "floor", "kitchen")
        }
    }

    /** Cancels (or deletes) everything still active on a KOT in its order, and prints a cancel slip. */
    suspend fun cancelKot(c: StaffCtx, kotId: UUID, reason: String, approval: String?, delete: Boolean = false) {
        if (reason.isBlank()) rule("Please enter a reason.", "कृपया कारण लिखें।")
        val out = c.dev.outletId
        db.tx(c.scope) {
            val approver = authorize(c, if (delete) Perm.DELETE_KOT else Perm.CANCEL_ITEM, approval)
            val orderId = one("SELECT order_id FROM kots WHERE id = ? AND outlet_id = ?", kotId, out) { it.getObject(1) as UUID } ?: rule("KOT not found.", "KOT नहीं मिला।")
            lockOpenOrder(out, orderId)
            val k = one("SELECT kot_no, status, order_id FROM kots WHERE id = ? FOR UPDATE", kotId) { Triple(it.getLong(1), it.getString(2), it.getObject(3) as UUID) }!!
            if (k.third != orderId) rule("This order was just changed on another device. Check it and try again.", "यह ऑर्डर अभी दूसरे डिवाइस पर बदला गया है। जाँचकर फिर से करें।")
            if (k.second != "ACTIVE") rule("This KOT is already cancelled.", "यह KOT पहले ही रद्द है।")
            val ids = query("SELECT id FROM order_items WHERE kot_id = ? AND order_id = ? AND status = 'ACTIVE' FOR UPDATE", kotId, orderId) { it.getObject(1) as UUID }
            if (ids.isEmpty()) rule("No items left on this KOT in this order.", "इस ऑर्डर में इस KOT का कोई आइटम नहीं बचा।")
            update("UPDATE order_items SET status = 'CANCELLED', cancel_reason = ?, cancelled_by = ?, cancelled_at = now() WHERE id = ANY(?)",
                (if (delete) "KOT deleted: " else "") + reason.take(100), c.staffId, uuids(ids))
            closeKotIfEmpty(kotId, if (delete) "DELETED" else "CANCELLED", reason, approver?.first ?: c.staffId)
            events.itemsCancelled(this, out, kotId, ids, reason)
            touchOrder(orderId)
            posAudit(c, if (delete) "KOT_DELETE" else "KOT_CANCEL", "kot", kotId, "kot=#${k.first} reason=$reason", approver)
            events.changed(this, out, "floor", "kitchen")
        }
    }

    /** Cancels a whole order before billing. Needs the cancel permission (and a reason) once the kitchen has items. */
    suspend fun cancelOrder(c: StaffCtx, orderId: UUID, reason: String, approval: String?, expectedVersion: Int? = null) {
        val out = c.dev.outletId
        db.tx(c.scope) {
            val o = lockOpenOrder(out, orderId)
            requireVersion(o, expectedVersion)
            val sent = query("SELECT DISTINCT kot_id FROM order_items WHERE order_id = ? AND status = 'ACTIVE' AND kot_id IS NOT NULL", orderId) { it.getObject(1) as UUID }
            val approver = if (sent.isNotEmpty()) authorize(c, Perm.CANCEL_ITEM, approval) else { c.require(Perm.TAKE_ORDER); null }
            if (sent.isNotEmpty() && reason.isBlank()) rule("Please enter a reason.", "कृपया कारण लिखें।")
            update("DELETE FROM order_items WHERE order_id = ? AND kot_id IS NULL", orderId)
            sent.sorted().forEach { k ->
                val ids = query("SELECT id FROM order_items WHERE kot_id = ? AND order_id = ? AND status = 'ACTIVE' FOR UPDATE", k, orderId) { it.getObject(1) as UUID }
                if (ids.isEmpty()) return@forEach
                update("UPDATE order_items SET status = 'CANCELLED', cancel_reason = ?, cancelled_by = ?, cancelled_at = now() WHERE id = ANY(?)", reason.take(120), c.staffId, uuids(ids))
                one("SELECT 1 FROM kots WHERE id = ? FOR UPDATE", k) { }
                closeKotIfEmpty(k, "CANCELLED", reason, approver?.first ?: c.staffId)
                events.itemsCancelled(this, out, k, ids, reason)
            }
            update("UPDATE orders SET status = 'CANCELLED', note = ?, version = version + 1, updated_at = now() WHERE id = ?",
                "${o.note} Cancelled: $reason".trim().take(200), orderId)
            posAudit(c, "ORDER_CANCEL", "order", orderId, "#${o.orderNo} sent=${sent.isNotEmpty()} reason=$reason", approver)
            events.changed(this, out, "floor", "kitchen")
        }
    }

    // ---------------------------------------------------------------- Zomato / Swiggy (called by Online inside its transaction)

    /**
     * Creates the POS order and its KOTs (one per kitchen section) for an accepted online order, inside the caller's
     * transaction: the platform is told "accepted" only if the kitchen got it. Lines are matched to the menu by item
     * code and sizes by the reference sent with the menu; a line not on the menu is still cooked and billed under the
     * platform's name. Prices are what the platform charged. Idempotent per online order.
     * Returns the order and the names of lines that did not match the menu.
     */
    internal fun Tx.placeOnline(t: Till, agg: AggOrderDto, aggId: Long, requestId: String): Pair<UUID, List<String>> {
        one("SELECT id FROM orders WHERE agg_order_id = ?", aggId) { it.uuid("id")!! }?.let { return it to emptyList() }
        val out = t.outlet
        if (agg.items.isEmpty() || agg.items.size > 200 || agg.items.any { it.qty !in 1..999 || it.unitPrice !in 0..10_000_000 || it.options.size > 30 || it.options.any { o -> o.price !in 0..10_000_000 } })
            rule("The online order has no valid items. Check it on the platform.", "ऑनलाइन ऑर्डर में सही आइटम नहीं हैं। प्लेटफ़ॉर्म पर देखें।")
        requireCanSell(out)
        val wp = openDay(out)
        val cfg = outletCfg(out)
        val no = nextSeq(out, "ORD:$wp")
        val type = onlineType(agg.platform)
        val phone = agg.customerPhone.filter { it.isDigit() }.takeLast(10).takeIf { Validators.isValidIndianMobile(it) }.orEmpty()
        val orderId = one("""INSERT INTO orders(outlet_id, order_no, type, created_by, device_id, work_period_id, customer_name, customer_phone, delivery_address,
                                                platform_ref, note, agg_order_id)
                             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
            out, no, type, t.staffId, t.deviceId, wp, Validators.cleanName(agg.customerName, 60), phone, agg.address.trim().take(200),
            agg.externalId.trim().take(40), Validators.cleanName(agg.note, 200), aggId) { it.uuid("id")!! }!!

        val byCode = HashMap<String, SellItem?>()
        val matched = agg.items.map { l ->
            l.ref.trim().takeIf { it.isNotEmpty() && it.length <= 20 }?.let { code -> byCode.getOrPut(code.lowercase()) { sellItemByCode(out, t.business, code) } }
        }
        fun sizeId(o: AggOption) = o.ref.takeIf { it.startsWith("V") }?.let { uuidOrNull(it.drop(1)) }
        val sizeIds = agg.items.flatMap { l -> l.options.mapNotNull { sizeId(it) } }.toSet()
        val sizes = if (sizeIds.isEmpty()) emptyMap() else
            query("SELECT id, item_id, name FROM item_variants WHERE id = ANY(?)", uuids(sizeIds)) { it.uuid("id")!! to (it.uuid("item_id")!! to it.getString("name")) }.toMap()

        class Row(val item: SellItem?, val name: String, val size: Pair<UUID, String>?, val addons: List<AddonPickDto>, val unit: Long, val l: AggItem)
        val rows = agg.items.mapIndexed { i, l ->
            val item = matched[i]
            val size = item?.let { m -> l.options.firstNotNullOfOrNull { o -> sizeId(o)?.takeIf { sizes[it]?.first == m.id }?.let { id -> id to sizes.getValue(id).second } } }
            val addons = l.options.filter { o -> size == null || sizeId(o) != size.first }
                .map { o -> AddonPickDto(o.ref.removePrefix("A").take(40), Validators.cleanName(o.name, 60).ifEmpty { "Add-on" }, o.price, "") }
            Row(item, item?.name ?: Validators.cleanName(l.name, 80).ifEmpty { "Item" }, size, addons, l.unitPrice + l.options.sumOf { it.price }, l)
        }
        // a line not on the menu goes on the ticket of the order's first known section (most likely the main kitchen)
        val fallback = rows.firstNotNullOfOrNull { it.item?.kitchenId }
        val groups = LinkedHashMap<UUID?, MutableList<Row>>()
        rows.forEach { groups.getOrPut(it.item?.kitchenId ?: fallback) { ArrayList() } += it }
        val kotIds = groups.entries.mapIndexed { idx, (kitchen, list) ->
            val kotNo = nextSeq(out, "KOT:$wp")
            val kotId = one("""INSERT INTO kots(outlet_id, order_id, kot_no, kitchen_id, work_period_id, created_by, request_id, request_idx)
                               VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""", out, orderId, kotNo, kitchen, wp, t.staffId, requestId, idx) { it.uuid("id")!! }!!
            batch("""INSERT INTO order_items(outlet_id, order_id, menu_item_id, variant_id, name, name_hi, variant_name, is_veg, unit_price, tax_bps, qty, note, kitchen_id, kot_id, addons)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                list.map { r ->
                    arrayOf(out, orderId, r.item?.id, r.size?.first, r.name, r.item?.nameHi.orEmpty(), r.size?.second.orEmpty(), r.item?.isVeg ?: true, r.unit,
                        r.item?.taxBps ?: cfg.defaultTaxBps, r.l.qty, Validators.cleanName(r.l.note, 80), kitchen, kotId, Tx.Json(addonsJson(r.addons)))
                })
            kotId
        }
        val unmatched = rows.filter { it.item == null }.map { it.name }
        posAudit(t.actor, "ONLINE_ORDER_CREATE", "order", orderId,
            "#$no $type ${agg.externalId.take(40)} items=${rows.sumOf { it.l.qty }}${if (unmatched.isEmpty()) "" else " not on menu: ${unmatched.joinToString().take(200)}"}")
        events.kotsSent(this, out, kotIds)
        events.changed(this, out, "floor", "kitchen")
        return orderId to unmatched
    }

    /**
     * The platform (or the customer) cancelled an accepted order: what the kitchen has is cancelled with a "do not
     * cook" slip and the order closes. A billed order is left for staff to look at; its status is returned instead.
     */
    internal fun Tx.cancelOnline(t: Till, orderId: UUID, reason: String): String? {
        val o = orderOf(t.outlet, orderId, lock = true) ?: return null
        if (o.status != "OPEN") return o.status
        val r = reason.trim().ifBlank { "Cancelled on the platform" }.take(120)
        update("DELETE FROM order_items WHERE order_id = ? AND kot_id IS NULL", orderId)
        val sent = query("SELECT DISTINCT kot_id FROM order_items WHERE order_id = ? AND status = 'ACTIVE' AND kot_id IS NOT NULL", orderId) { it.getObject(1) as UUID }
        sent.sorted().forEach { k ->
            one("SELECT 1 FROM kots WHERE id = ? FOR UPDATE", k) { }
            val ids = query("SELECT id FROM order_items WHERE kot_id = ? AND order_id = ? AND status = 'ACTIVE' FOR UPDATE", k, orderId) { it.getObject(1) as UUID }
            if (ids.isEmpty()) return@forEach
            update("UPDATE order_items SET status = 'CANCELLED', cancel_reason = ?, cancelled_by = ?, cancelled_at = now() WHERE id = ANY(?)", r, t.staffId, uuids(ids))
            if (long("SELECT count(*) FROM order_items WHERE kot_id = ? AND status = 'ACTIVE'", k) == 0L)
                update("UPDATE kots SET status = 'CANCELLED', reason = ? WHERE id = ? AND status = 'ACTIVE'", r, k)
            events.itemsCancelled(this, t.outlet, k, ids, r)
        }
        update("UPDATE orders SET status = 'CANCELLED', note = ?, version = version + 1, updated_at = now() WHERE id = ?", "${o.note} Cancelled: $r".trim().take(200), orderId)
        posAudit(t.actor, "ONLINE_ORDER_CANCEL", "order", orderId, "#${o.orderNo} $r")
        events.changed(this, t.outlet, "floor", "kitchen")
        return "CANCELLED"
    }

    /** Moves a running dine-in order to another table; if that table has a running order, the two are merged. */
    suspend fun moveToTable(c: StaffCtx, orderId: UUID, targetTable: UUID, approval: String?) {
        val out = c.dev.outletId
        db.tx(c.scope) {
            val approver = authorize(c, Perm.MOVE_TABLE, approval)
            val src0 = orderOf(out, orderId) ?: rule("Order not found.", "ऑर्डर नहीं मिला।")
            if (src0.type != "DINE_IN") rule("Only dine-in orders can change table.", "सिर्फ़ डाइन-इन ऑर्डर की टेबल बदल सकते हैं।")
            if (src0.tableId == targetTable) return@tx
            val tables = lockTables(out, listOfNotNull(src0.tableId, targetTable))
            val targetName = tables[targetTable] ?: rule("Table not found.", "टेबल नहीं मिली।")
            val existing = runningOrderOnTable(targetTable)
            val locked = listOfNotNull(orderId, existing).sorted().associateWith { lockOpenOrderOrNull(out, it) }
            val src = locked[orderId] ?: lockOpenOrder(out, orderId)
            if (src.tableId != src0.tableId) rule("This order was just changed on another device. Check it and try again.", "यह ऑर्डर अभी दूसरे डिवाइस पर बदला गया है। जाँचकर फिर से करें।")
            if (existing == null) {
                update("UPDATE orders SET table_id = ?, version = version + 1, updated_at = now() WHERE id = ?", targetTable, orderId)
                posAudit(c, "TABLE_MOVE", "order", orderId, "#${src.orderNo} to=$targetName", approver)
            } else {
                val dst = locked[existing]
                    ?: rule("Bill is already printed on $targetName. Cancel that bill first.", "$targetName का बिल बन चुका है। पहले वह बिल रद्द करें।")
                update("UPDATE order_items SET order_id = ? WHERE order_id = ?", dst.id, src.id)
                update("UPDATE kots SET order_id = ? WHERE order_id = ?", dst.id, src.id)
                update("UPDATE orders SET status = 'MERGED', note = ?, version = version + 1, updated_at = now() WHERE id = ?", "Merged into order #${dst.orderNo}", src.id)
                update("UPDATE orders SET guests = LEAST(guests + ?, 99), version = version + 1, updated_at = now() WHERE id = ?", src.guests, dst.id)
                posAudit(c, "TABLE_MERGE", "order", orderId, "#${src.orderNo} into=#${dst.orderNo} table=$targetName", approver)
            }
            events.changed(this, out, "floor", "kitchen")
        }
    }

    /** Locked order if it is still open; null if it is billed or closed (the caller decides the message). */
    private fun Tx.lockOpenOrderOrNull(outlet: UUID, id: UUID): OrderRow? = orderOf(outlet, id, lock = true)?.takeIf { it.status == "OPEN" }

    /** Split: moves the chosen lines to another table (its running order, or a new one there). */
    suspend fun moveItems(c: StaffCtx, orderId: UUID, itemIds: List<UUID>, targetTable: UUID, approval: String?) {
        if (itemIds.isEmpty()) rule("Select items to move.", "बदलने के लिए आइटम चुनें।")
        val out = c.dev.outletId
        db.tx(c.scope) {
            val approver = authorize(c, Perm.MOVE_TABLE, approval)
            val src0 = orderOf(out, orderId) ?: rule("Order not found.", "ऑर्डर नहीं मिला।")
            if (src0.tableId == targetTable) rule("Choose a different table.", "दूसरी टेबल चुनें।")
            val wp = openDay(out)
            val tables = lockTables(out, listOfNotNull(src0.tableId, targetTable))
            if (targetTable !in tables) rule("Table not found.", "टेबल नहीं मिली।")
            val existing = runningOrderOnTable(targetTable)
            listOfNotNull(orderId, existing).sorted().forEach { orderOf(out, it, lock = true) }
            val src = lockOpenOrder(out, orderId)
            val dst = existing?.let { lockOpenOrder(out, it) } ?: run { c.require(Perm.TAKE_ORDER); createOrder(c, wp, "DINE_IN", targetTable) }
            val valid = query("SELECT id FROM order_items WHERE order_id = ? AND status = 'ACTIVE' AND id = ANY(?) FOR UPDATE", src.id, uuids(itemIds.toSet())) { it.getObject(1) as UUID }
            if (valid.isEmpty()) rule("Select items to move.", "बदलने के लिए आइटम चुनें।")
            update("UPDATE order_items SET order_id = ? WHERE id = ANY(?)", dst.id, uuids(valid))
            if (long("SELECT count(*) FROM order_items WHERE order_id = ? AND status = 'ACTIVE'", src.id) == 0L)
                update("UPDATE orders SET status = 'MERGED', note = ? WHERE id = ?", "All items moved to order #${dst.orderNo}", src.id)
            touchOrder(src.id); touchOrder(dst.id)
            posAudit(c, "ITEMS_MOVE", "order", src.id, "#${src.orderNo} items=${valid.size} to=#${dst.orderNo}", approver)
            events.changed(this, out, "floor", "kitchen")
        }
    }

    /** Customer, rider, platform id and guests of a running (or billed) order. */
    suspend fun updateInfo(c: StaffCtx, orderId: UUID, customerName: String, customerPhone: String, address: String, riderId: UUID?,
                           platformRef: String, guests: Int, customerId: UUID? = null, expectedVersion: Int? = null) {
        val phone = customerPhone.trim()
        if (phone.isNotEmpty() && !Validators.isValidIndianMobile(phone)) rule("Enter a valid 10-digit mobile number.", "सही 10 अंकों का मोबाइल नंबर लिखें।")
        c.require(Perm.TAKE_ORDER)
        val out = c.dev.outletId
        db.tx(c.scope) {
            val o = orderOf(out, orderId, lock = true) ?: rule("Order not found.", "ऑर्डर नहीं मिला।")
            if (o.status != "OPEN" && o.status != "BILLED") rule("This order is already closed.", "यह ऑर्डर बंद हो चुका है।")
            requireVersion(o, expectedVersion)
            if (riderId != null && one("SELECT 1 FROM delivery_persons WHERE id = ? AND outlet_id = ? AND active", riderId, out) { } == null)
                rule("Delivery person not found.", "डिलीवरी व्यक्ति नहीं मिला।")
            if (customerId != null && one("SELECT 1 FROM customers WHERE id = ? AND business_id = ?", customerId, c.dev.businessId) { } == null)
                rule("Customer not found.", "ग्राहक नहीं मिला।")
            update("""UPDATE orders SET customer_name = ?, customer_phone = ?, delivery_address = ?, delivery_person_id = ?, platform_ref = ?, guests = ?,
                          customer_id = COALESCE(?, customer_id), version = version + 1, updated_at = now() WHERE id = ?""",
                Validators.cleanName(customerName, 60), phone, address.trim().take(200), riderId, platformRef.trim().take(40), guests.coerceIn(0, 99), customerId, orderId)
            if (o.type == "DELIVERY" && riderId != null && riderId != o.deliveryPersonId && phone.isNotEmpty()) events.riderAssigned(this, out, orderId, riderId)
            events.changed(this, out, "floor")
        }
    }
}

internal fun addonsJson(picks: List<com.tellex.pos.core.AddonPickDto>): String =
    if (picks.isEmpty()) "[]" else com.tellex.cloud.json.encodeToString(kotlinx.serialization.builtins.ListSerializer(com.tellex.pos.core.AddonPickDto.serializer()), picks)
