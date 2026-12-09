package com.tellex.cloud.pos

import com.tellex.pos.cloudproto.*
import com.tellex.cloud.Actor
import com.tellex.cloud.Db
import com.tellex.cloud.Devices
import com.tellex.cloud.StaffCtx
import com.tellex.cloud.Tx
import com.tellex.cloud.json
import com.tellex.cloud.uuid
import com.tellex.pos.core.Accounts
import com.tellex.pos.core.AddonPickDto
import com.tellex.pos.core.BillItem
import com.tellex.pos.core.BillLine
import com.tellex.pos.core.BillMath
import com.tellex.pos.core.Bps
import com.tellex.pos.core.ChargeLine
import com.tellex.pos.core.Discount
import com.tellex.pos.core.JournalLines
import com.tellex.pos.core.Money
import com.tellex.pos.core.Perm
import com.tellex.pos.core.TaxResult
import com.tellex.pos.core.TaxRowDto
import com.tellex.pos.core.TimeUtil
import kotlinx.serialization.builtins.ListSerializer
import java.util.UUID

val PAY_MODES = setOf("CASH", "CARD", "UPI", "CREDIT", "WALLET", "ONLINE")

/** One payment the cashier entered. [customerId] is needed for CREDIT and WALLET. */
data class PayIn(val mode: String, val amount: Long, val reference: String = "", val customerId: UUID? = null)

data class BillPreview(
    val orderIds: List<UUID>, val lines: List<BillLine>, val charges: List<ChargeLine>, val tax: TaxResult,
    val ncValue: Long, val unsentCount: Int,
)

/**
 * Who is at the till for a bill: a staff member on a device, or Tellex itself for an online order ([staffId] null).
 * [authorize] asks for a permission (with a manager's approval where the device allows one).
 */
internal class Till(
    val outlet: UUID, val business: UUID, val staffId: UUID?, val deviceId: UUID?, val actor: Actor,
    val authorize: Tx.(Perm, String?) -> Pair<UUID, String>?,
)

/** The till for a back-office caller: a staff member on a device (approvals allowed) or a website user (their role). */
internal fun tillOf(devices: Devices, who: Who) =
    Till(who.outletId, who.businessId, who.staffId, (who as? Who.OnDevice)?.c?.dev?.id, who.actor) { p, a -> authorize(devices, who, p, a) }

/** Tellex itself (auto-accept, a rider picking up an order). It is never allowed anything that needs a manager. */
internal fun systemTill(outlet: UUID, business: UUID, name: String) =
    Till(outlet, business, null, null, Actor(businessId = business, outletId = outlet, name = name)) { p, _ ->
        rule("${p.label.en} needs a manager.", "${p.label.hi} के लिए मैनेजर चाहिए।")
    }

class Billing(private val db: Db, private val devices: Devices, private val events: PosEvents = PosEvents.None) {

    private fun Tx.authorize(c: StaffCtx, perm: Perm, approval: String?) = with(devices) { authorize(c, perm, approval) }

    private fun StaffCtx.till() = Till(dev.outletId, dev.businessId, staffId, dev.id, actor) { p, a -> authorize(this@till, p, a) }

    private fun checkDiscount(d: Discount?) {
        when (d) {
            is Discount.Percent -> if (d.bps !in 0..10_000) rule("Enter a valid discount.", "सही छूट लिखें।")
            is Discount.Flat -> if (d.paise !in 0..Money.MAX_PAISE) rule("Enter a valid discount.", "सही छूट लिखें।")
            null -> {}
        }
    }

    // ---------------------------------------------------------------- preview

    suspend fun preview(c: StaffCtx, orderIds: List<UUID>, discount: Discount?): BillPreview {
        checkDiscount(discount)
        return db.tx(c.scope) { previewIn(outletCfg(c.dev.outletId), orderIds, discount) }
    }

    private fun addonsText(raw: String): String =
        if (raw == "[]") "" else runCatching { json.decodeFromString(ListSerializer(AddonPickDto.serializer()), raw) }.getOrDefault(emptyList()).joinToString(", ") { "+ ${it.name}" }

    private fun Tx.previewIn(cfg: OutletCfg, orderIds: List<UUID>, discount: Discount?): BillPreview {
        val ids = orderIds.distinct()
        val types = query("SELECT type FROM orders WHERE id = ANY(?) AND outlet_id = ?", uuids(ids), cfg.id) { it.getString(1) }
        if (ids.isEmpty() || types.size != ids.size) rule("Order not found.", "ऑर्डर नहीं मिला।")
        val items = query("""SELECT id, menu_item_id, variant_id, name, name_hi, variant_name, is_veg, unit_price, tax_bps, qty, is_nc, kot_id, addons::text AS addons
                             FROM order_items WHERE order_id = ANY(?) AND status = 'ACTIVE' ORDER BY line_seq""", uuids(ids)) {
            BillItem(it.uuid("id").toString(), it.uuid("menu_item_id")?.toString(), it.uuid("variant_id")?.toString(), it.getString("name"), it.getString("name_hi"),
                it.getString("variant_name"), it.getBoolean("is_veg"), it.getLong("unit_price"), it.getInt("tax_bps"), it.getInt("qty"), it.getBoolean("is_nc"),
                it.uuid("kot_id") != null, addonsText(it.getString("addons")))
        }
        val c = BillMath.compute(cfg.rules, types, items, discount)
        return BillPreview(ids, c.lines, c.charges, c.tax, c.ncValue, c.unsentCount)
    }

    // ---------------------------------------------------------------- create

    /**
     * The first bill number of the outlet's main series is the configured starting number (when moving from another
     * POS); every later financial year starts at 1. Gapless: the number is taken inside the bill's transaction.
     */
    private fun Tx.nextBillNo(outlet: UUID, fy: String, start: Long): Long {
        val name = "BILL:$fy"
        val exists = one("SELECT 1 FROM outlet_sequences WHERE outlet_id = ? AND name = ?", outlet, name) { true } == true
        val seed = if (exists || one("SELECT 1 FROM bills WHERE outlet_id = ? AND series = '' LIMIT 1", outlet) { true } == true) 1 else start
        return nextSeq(outlet, name, seed)
    }

    /**
     * Bills one or more running orders (group billing). The orders become BILLED (locked for changes).
     * [expectedVersions] (order id → version the cashier saw) refuses the bill if a waiter changed an order meanwhile.
     */
    suspend fun createBill(c: StaffCtx, orderIds: List<UUID>, discount: Discount?, discountReason: String, approval: String?,
                           print: Boolean = true, expectedVersions: Map<UUID, Int> = emptyMap()): UUID {
        c.require(Perm.BILL_AND_PAY)
        checkDiscount(discount)
        return db.tx(c.scope) { createIn(c.till(), orderIds, discount, discountReason, approval, print, expectedVersions) }
    }

    private fun Tx.createIn(t: Till, orderIds: List<UUID>, discount: Discount?, discountReason: String, approval: String?,
                            print: Boolean, expectedVersions: Map<UUID, Int>): UUID {
        val out = t.outlet
        requireCanSell(out)
        val wp = openDay(out)
        val cfg = outletCfg(out)
        val ids = orderIds.distinct()
        if (ids.isEmpty() || ids.size > 20) rule("Order not found.", "ऑर्डर नहीं मिला।")
        val orders = ids.sorted().map { orderOf(out, it, lock = true) ?: rule("Order not found.", "ऑर्डर नहीं मिला।") }.associateBy { it.id }
        orders.values.forEach {
            if (it.status != "OPEN") rule("This order is already billed or closed.", "इस ऑर्डर का बिल बन चुका है या बंद है।")
            requireVersion(it, expectedVersions[it.id])
        }
        val pv = previewIn(cfg, ids, discount)
        if (pv.unsentCount > 0) rule("Some items are not sent to the kitchen yet. Send KOT first.", "कुछ आइटम अभी किचन नहीं गए। पहले KOT भेजें।")
        if (pv.lines.isEmpty()) rule("No items in this order.", "इस ऑर्डर में कोई आइटम नहीं।")
        val inOrder = ids.map { orders.getValue(it) }
        inOrder.firstOrNull { (it.type == "SWIGGY" || it.type == "ZOMATO") && it.platformRef.isBlank() }?.let {
            val p = it.type.lowercase().replaceFirstChar(Char::uppercase)
            rule("Enter the $p order ID first.", "पहले $p ऑर्डर ID लिखें।")
        }
        var approver: Pair<UUID, String>? = null
        if (pv.tax.discount > 0) {
            if (discountReason.isBlank()) rule("Please enter a reason for the discount.", "छूट का कारण लिखें।")
            val pct = BillMath.discountBps(pv.tax)
            if (pct > cfg.cashierMaxDiscountBps) approver = t.authorize(this, Perm.HIGH_DISCOUNT, approval)
        }

        val nowMs = long("SELECT (extract(epoch FROM now()) * 1000)::bigint")
        val fy = TimeUtil.financialYear(nowMs, cfg.zone)
        val no = nextBillNo(out, fy, cfg.billStartNo)
        val first = inOrder.first()
        val tableIds = inOrder.mapNotNull { it.tableId }
        val tableNames = if (tableIds.isEmpty()) emptyMap() else
            query("SELECT id, name FROM dining_tables WHERE id = ANY(?)", uuids(tableIds)) { it.uuid("id")!! to it.getString("name") }.toMap()
        val tableLabel = when {
            tableIds.isNotEmpty() -> tableIds.mapNotNull { tableNames[it] }.joinToString("+")
            first.type == "SWIGGY" || first.type == "ZOMATO" -> "${first.type} ${first.platformRef}".trim()
            else -> "#${first.orderNo}"
        }
        val customer = first.customerId?.let { id ->
            one("SELECT name, phone, gstin FROM customers WHERE id = ? AND business_id = ?", id, cfg.businessId) { Triple(it.getString(1), it.getString(2), it.getString(3)) }
        }
        val label = "${cfg.billPrefix}$no"
        val tx = pv.tax
        val billId = one("""INSERT INTO bills(outlet_id, fy, bill_no, bill_label, order_type, table_label, customer_id, customer_name, customer_phone, customer_gstin,
                               items_gross, discount, discount_label, discount_reason, charges, taxable, cgst, sgst, igst, round_off, total, nc_value,
                               items, tax_rows, charge_lines, work_period_id, created_by, device_id, delivery_person_id, platform_ref)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
            out, fy, no, label, first.type, tableLabel.take(120), first.customerId, first.customerName.ifBlank { customer?.first.orEmpty() },
            first.customerPhone.ifBlank { customer?.second.orEmpty() }, customer?.third.orEmpty(),
            tx.itemsGross, tx.discount, (discount as? Discount.Percent)?.let { Bps.format(it.bps) }.orEmpty(), discountReason.take(120),
            tx.chargesGross, tx.taxable, tx.cgst, tx.sgst, tx.igst, tx.roundOff, tx.grandTotal, pv.ncValue,
            Tx.Json(json.encodeToString(ListSerializer(BillLine.serializer()), pv.lines)),
            Tx.Json(json.encodeToString(ListSerializer(TaxRowDto.serializer()), tx.rows.map { TaxRowDto(it.taxBps, it.taxable, it.cgst, it.sgst, it.igst) })),
            Tx.Json(json.encodeToString(ListSerializer(ChargeLine.serializer()), pv.charges)),
            wp, t.staffId, t.deviceId, first.deliveryPersonId,
            if (first.type == "SWIGGY" || first.type == "ZOMATO") first.platformRef.trim() else "") { it.uuid("id")!! }!!
        batch("INSERT INTO bill_orders(bill_id, order_id, outlet_id) VALUES (?, ?, ?)", ids.map { arrayOf(billId, it, out) })
        update("UPDATE orders SET status = 'BILLED', bill_id = ?, version = version + 1, updated_at = now() WHERE id = ANY(?)", billId, uuids(ids))
        posAudit(t.actor, "BILL_CREATE", "bill", billId,
            "$label total=${Money.plain(tx.grandTotal)} disc=${Money.plain(tx.discount)} orders=${inOrder.joinToString(",") { "#${it.orderNo}" }}", approver)
        events.billCreated(this, out, billId, print && cfg.autoPrintBill)
        events.changed(this, out, "floor", "bills")
        return billId
    }

    // ---------------------------------------------------------------- settle

    private fun accountFor(p: PayIn, orderType: String): String = when (p.mode) {
        "CASH" -> Accounts.CASH
        "CARD" -> Accounts.CARD
        "UPI" -> Accounts.UPI
        "CREDIT" -> Accounts.customer(p.customerId!!)
        "WALLET" -> Accounts.WALLET
        else -> Accounts.online(if (orderType == "SWIGGY" || orderType == "ZOMATO") orderType else "OTHER")
    }

    private class BillRow(val id: UUID, val label: String, val status: String, val total: Long, val taxable: Long, val cgst: Long, val sgst: Long,
                          val igst: Long, val roundOff: Long, val orderType: String, val customerId: UUID?)

    private fun Tx.lockBill(outlet: UUID, id: UUID): BillRow =
        one("""SELECT id, bill_label, status, total, taxable, cgst, sgst, igst, round_off, order_type, customer_id FROM bills
               WHERE id = ? AND outlet_id = ? FOR UPDATE""", id, outlet) {
            BillRow(it.uuid("id")!!, it.getString("bill_label"), it.getString("status"), it.getLong("total"), it.getLong("taxable"), it.getLong("cgst"),
                it.getLong("sgst"), it.getLong("igst"), it.getLong("round_off"), it.getString("order_type"), it.uuid("customer_id"))
        } ?: rule("Bill not found.", "बिल नहीं मिला।")

    private class Account(val customerId: UUID, val name: String, val isCredit: Boolean, val limit: Long, val outstanding: Long, val wallet: Long)

    /** The customer's credit / wallet at this outlet, locked (a missing account is created empty). */
    private fun Tx.lockAccount(outlet: UUID, business: UUID, customerId: UUID): Account? {
        val name = one("SELECT name FROM customers WHERE id = ? AND business_id = ?", customerId, business) { it.getString(1) } ?: return null
        update("INSERT INTO customer_accounts(outlet_id, customer_id) VALUES (?, ?) ON CONFLICT DO NOTHING", outlet, customerId)
        return one("SELECT is_credit, credit_limit, outstanding, wallet_balance FROM customer_accounts WHERE outlet_id = ? AND customer_id = ? FOR UPDATE", outlet, customerId) {
            Account(customerId, name, it.getBoolean(1), it.getLong(2), it.getLong(3), it.getLong(4))
        }
    }

    /**
     * Records the payment(s) of a bill. They must add up to the bill total exactly. Payments, ledger, customer credit /
     * wallet, stock-out and closing the orders happen atomically. Idempotent on [requestId].
     */
    suspend fun settle(c: StaffCtx, billId: UUID, payments: List<PayIn>, requestId: String, approval: String? = null) {
        c.require(Perm.BILL_AND_PAY)
        checkRequestId(requestId)
        checkPayments(payments)
        db.tx(c.scope) {
            lockRequest(c.dev.outletId, requestId)
            settleIn(c.till(), billId, payments, requestId, approval)
        }
    }

    private fun checkPayments(payments: List<PayIn>) {
        if (payments.size > 10 || payments.any { it.mode !in PAY_MODES }) rule("Check the payment modes.", "भुगतान का तरीका जाँचें।")
        if (payments.any { it.amount <= 0 || it.amount > Money.MAX_PAISE }) rule("Enter payment amount.", "भुगतान राशि लिखें।")
        if (payments.any { (it.mode == "CREDIT" || it.mode == "WALLET") && it.customerId == null })
            rule("Choose the customer for credit or wallet.", "उधार या वॉलेट के लिए ग्राहक चुनें।")
    }

    private fun Tx.settleIn(t: Till, billId: UUID, payments: List<PayIn>, requestId: String, approval: String?) {
        val out = t.outlet
        val wp = openDay(out)
        val bill = lockBill(out, billId)
        if (bill.status == "PAID" && one("SELECT 1 FROM payments WHERE bill_id = ? AND request_id = ?", billId, requestId) { true } == true) return
        if (bill.status != "UNPAID") rule("This bill is already paid or cancelled.", "इस बिल का भुगतान हो चुका है या रद्द है।")
        if (payments.isEmpty() && bill.total != 0L) rule("Enter payment amount.", "भुगतान राशि लिखें।")
        val sum = payments.sumOf { it.amount }
        if (sum != bill.total) rule("Payment ${Money.format(sum)} does not match bill ${Money.format(bill.total)}.", "भुगतान ${Money.format(sum)} बिल ${Money.format(bill.total)} के बराबर नहीं है।")
        val orderIds = query("SELECT order_id FROM bill_orders WHERE bill_id = ? ORDER BY order_id", billId) { it.getObject(1) as UUID }
        orderIds.forEach { orderOf(out, it, lock = true) }

        // customers' accounts, locked in id order
        val accounts = payments.mapNotNull { it.customerId }.toSortedSet().associateWith { id ->
            lockAccount(out, t.business, id) ?: rule("Customer not found.", "ग्राहक नहीं मिला।")
        }.toMutableMap()
        var approver: Pair<UUID, String>? = null
        payments.forEachIndexed { i, p ->
            when (p.mode) {
                "CREDIT" -> {
                    val a = accounts.getValue(p.customerId!!)
                    if (!a.isCredit) rule("${a.name} is not a credit customer.", "${a.name} उधार ग्राहक नहीं है।")
                    if (a.limit > 0 && a.outstanding + p.amount > a.limit) approver = t.authorize(this, Perm.CREDIT_OVER_LIMIT, approval)
                    update("UPDATE customer_accounts SET outstanding = outstanding + ?, updated_at = now() WHERE outlet_id = ? AND customer_id = ?", p.amount, out, a.customerId)
                    accounts[a.customerId] = Account(a.customerId, a.name, a.isCredit, a.limit, a.outstanding + p.amount, a.wallet)
                }
                "WALLET" -> {
                    val a = accounts.getValue(p.customerId!!)
                    if (a.wallet < p.amount) rule("Wallet balance is only ${Money.format(a.wallet)}.", "वॉलेट में सिर्फ़ ${Money.format(a.wallet)} हैं।")
                    update("UPDATE customer_accounts SET wallet_balance = wallet_balance - ?, updated_at = now() WHERE outlet_id = ? AND customer_id = ?", p.amount, out, a.customerId)
                    update("INSERT INTO wallet_txns(outlet_id, customer_id, type, amount, bill_id, created_by) VALUES (?, ?, 'SPEND', ?, ?, ?)", out, a.customerId, -p.amount, billId, t.staffId)
                    accounts[a.customerId] = Account(a.customerId, a.name, a.isCredit, a.limit, a.outstanding, a.wallet - p.amount)
                }
            }
            update("""INSERT INTO payments(outlet_id, bill_id, mode, amount, reference, customer_id, work_period_id, created_by, request_id, request_idx)
                      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", out, billId, p.mode, p.amount, p.reference.trim().take(60), p.customerId, wp, t.staffId, requestId, i)
        }

        val j = JournalLines("BILL", billId.toString(), "Bill ${bill.label}")
        payments.forEach { j.dr(accountFor(it, bill.orderType), it.amount) }
        j.cr(Accounts.SALES, bill.taxable).cr(Accounts.CGST, bill.cgst).cr(Accounts.SGST, bill.sgst).cr(Accounts.IGST, bill.igst).cr(Accounts.ROUND_OFF, bill.roundOff)
        postJournal(out, j)

        moveStock(t, orderIds, billId, -1, bill.label)
        update("UPDATE bills SET status = 'PAID', settled_at = now(), customer_id = COALESCE(customer_id, ?) WHERE id = ?", payments.firstNotNullOfOrNull { it.customerId }, billId)
        // a credit / wallet customer becomes the bill's customer (name and phone for the bill, its link and searches)
        update("""UPDATE bills b SET customer_name = CASE WHEN b.customer_name = '' THEN c.name ELSE b.customer_name END,
                                    customer_phone = CASE WHEN b.customer_phone = '' THEN c.phone ELSE b.customer_phone END,
                                    customer_gstin = CASE WHEN b.customer_gstin = '' THEN c.gstin ELSE b.customer_gstin END
                  FROM customers c WHERE b.id = ? AND c.id = b.customer_id""", billId)
        update("UPDATE orders SET status = 'SETTLED', version = version + 1, updated_at = now() WHERE id = ANY(?)", uuids(orderIds))
        posAudit(t.actor, "BILL_SETTLE", "bill", billId, "${bill.label} " + payments.joinToString { "${it.mode}:${Money.plain(it.amount)}" }, approver)
        events.billPaid(this, out, billId)
        events.changed(this, out, "floor", "bills", "day")
    }

    /** Stock of tracked items on the bill's orders: out at payment ([sign] −1), back on void (+1). NC items count too. */
    private fun Tx.moveStock(t: Till, orderIds: List<UUID>, billId: UUID, sign: Int, label: String) {
        val out = t.outlet
        val used = query("""SELECT i.menu_item_id, SUM(i.qty) FROM order_items i JOIN menu_items m ON m.id = i.menu_item_id
                            WHERE i.order_id = ANY(?) AND i.status = 'ACTIVE' AND m.track_stock GROUP BY i.menu_item_id ORDER BY i.menu_item_id""", uuids(orderIds)) {
            it.getObject(1) as UUID to it.getLong(2)
        }
        used.forEach { (item, qty) ->
            val q = sign * qty
            update("""INSERT INTO outlet_item_settings(outlet_id, item_id, stock_qty) VALUES (?, ?, ?)
                      ON CONFLICT (outlet_id, item_id) DO UPDATE SET stock_qty = outlet_item_settings.stock_qty + EXCLUDED.stock_qty, updated_at = now()""", out, item, q)
            update("INSERT INTO stock_txns(outlet_id, item_id, type, qty, reason, ref_id, created_by) VALUES (?, ?, ?, ?, ?, ?, ?)",
                out, item, if (sign < 0) "SALE" else "SALE_REVERSAL", q, if (sign < 0) label else "Void $label", billId, t.staffId)
        }
    }

    /** Express / takeaway: bill and settle in one step. Idempotent on [requestId]: a repeat returns the same bill. */
    suspend fun billAndSettle(c: StaffCtx, orderIds: List<UUID>, discount: Discount?, discountReason: String, payments: List<PayIn>, requestId: String,
                              discountApproval: String?, creditApproval: String?, expectedVersions: Map<UUID, Int> = emptyMap()): UUID {
        c.require(Perm.BILL_AND_PAY)
        checkDiscount(discount)
        checkRequestId(requestId)
        checkPayments(payments)
        return db.tx(c.scope) {
            lockRequest(c.dev.outletId, requestId)
            one("SELECT bill_id FROM payments WHERE outlet_id = ? AND request_id = ? LIMIT 1", c.dev.outletId, requestId) { it.getObject(1) as UUID }?.let { return@tx it }
            val till = c.till()
            val billId = createIn(till, orderIds, discount, discountReason, discountApproval, print = false, expectedVersions)
            settleIn(till, billId, payments, requestId, creditApproval)
            events.billCreated(this, c.dev.outletId, billId, outletCfg(c.dev.outletId).autoPrintBill)
            billId
        }
    }

    /**
     * Bills an online order and records the platform's payment (ONLINE) inside the caller's transaction: when it is
     * marked ready, or when the platform says the rider has it. Nothing happens if the order is no longer open (billed
     * by hand, or cancelled). Returns the new bill, or null.
     */
    internal fun Tx.settleOnline(t: Till, orderId: UUID, requestId: String): UUID? {
        val o = orderOf(t.outlet, orderId, lock = true) ?: return null
        if (o.status != "OPEN") return null
        lockRequest(t.outlet, requestId)
        val billId = createIn(t, listOf(orderId), null, "", null, print = false, emptyMap())
        val total = one("SELECT total FROM bills WHERE id = ?", billId) { it.getLong(1) }!!
        settleIn(t, billId, if (total > 0) listOf(PayIn("ONLINE", total, o.platformRef)) else emptyList(), requestId, null)
        events.billCreated(this, t.outlet, billId, outletCfg(t.outlet).autoPrintBill)
        return billId
    }

    // ---------------------------------------------------------------- void / reprint

    /**
     * Cancels a bill. Its number stays (marked VOID) for the audit. A paid bill is fully reversed: ledger, credit,
     * wallet, stock. An unpaid bill can reopen its orders for changes.
     */
    suspend fun voidBill(c: StaffCtx, billId: UUID, reason: String, reopenOrder: Boolean, approval: String?) {
        if (reason.isBlank()) rule("Please enter a reason.", "कृपया कारण लिखें।")
        val out = c.dev.outletId
        db.tx(c.scope) {
            val approver = authorize(c, Perm.VOID_BILL, approval)
            val bill = lockBill(out, billId)
            if (bill.status == "VOID") rule("Bill is already cancelled.", "बिल पहले ही रद्द है।")
            val orderIds = query("SELECT order_id FROM bill_orders WHERE bill_id = ? ORDER BY order_id", billId) { it.getObject(1) as UUID }
            orderIds.forEach { orderOf(out, it, lock = true) }
            val wasPaid = bill.status == "PAID"
            if (wasPaid) {
                val j = JournalLines("BILL_VOID", billId.toString(), "Void ${bill.label}: $reason".take(200))
                query("SELECT account, debit, credit FROM ledger_entries WHERE outlet_id = ? AND ref_type = 'BILL' AND ref_id = ? ORDER BY id", out, billId.toString()) {
                    Triple(it.getString(1), it.getLong(2), it.getLong(3))
                }.forEach { (acc, d, cr) -> j.dr(acc, cr).cr(acc, d) }
                postJournal(out, j)
                val pays = query("SELECT mode, amount, customer_id FROM payments WHERE bill_id = ? AND mode IN ('CREDIT', 'WALLET') ORDER BY customer_id", billId) {
                    Triple(it.getString(1), it.getLong(2), it.uuid("customer_id"))
                }
                pays.mapNotNull { it.third }.toSortedSet().forEach { lockAccount(out, c.dev.businessId, it) }
                pays.forEach { (mode, amount, cust) ->
                    if (cust == null) return@forEach
                    if (mode == "CREDIT") update("UPDATE customer_accounts SET outstanding = outstanding - ?, updated_at = now() WHERE outlet_id = ? AND customer_id = ?", amount, out, cust)
                    else {
                        update("UPDATE customer_accounts SET wallet_balance = wallet_balance + ?, updated_at = now() WHERE outlet_id = ? AND customer_id = ?", amount, out, cust)
                        update("INSERT INTO wallet_txns(outlet_id, customer_id, type, amount, bill_id, note, created_by) VALUES (?, ?, 'REFUND', ?, ?, 'Bill void', ?)", out, cust, amount, billId, c.staffId)
                    }
                }
                moveStock(c.till(), orderIds, billId, +1, bill.label)
            }
            update("UPDATE bills SET status = 'VOID', void_reason = ?, void_by = ?, void_at = now() WHERE id = ?", reason.take(200), approver?.first ?: c.staffId, billId)
            val reopen = reopenOrder && !wasPaid
            if (reopen) update("UPDATE orders SET status = 'OPEN', bill_id = NULL, version = version + 1, updated_at = now() WHERE id = ANY(?)", uuids(orderIds))
            else update("UPDATE orders SET status = 'CANCELLED', version = version + 1, updated_at = now() WHERE id = ANY(?)", uuids(orderIds))
            posAudit(c, "BILL_VOID", "bill", billId, "${bill.label} total=${Money.plain(bill.total)} paid=$wasPaid reopen=$reopen reason=$reason", approver)
            events.billVoided(this, out, billId)
            events.changed(this, out, "floor", "bills", "day")
        }
    }

    suspend fun reprint(c: StaffCtx, billId: UUID) {
        db.tx(c.scope) {
            val r = one("SELECT bill_label, print_count FROM bills WHERE id = ? AND outlet_id = ?", billId, c.dev.outletId) { it.getString(1) to it.getInt(2) }
                ?: rule("Bill not found.", "बिल नहीं मिला।")
            events.billReprint(this, c.dev.outletId, billId, duplicate = r.second > 0)
            posAudit(c, "BILL_REPRINT", "bill", billId, r.first)
        }
    }
}
