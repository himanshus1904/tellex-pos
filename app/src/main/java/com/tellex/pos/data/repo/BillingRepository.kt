package com.tellex.pos.data.repo

import androidx.room.withTransaction
import com.tellex.pos.core.Discount
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.PosError
import com.tellex.pos.core.TaxEngine
import com.tellex.pos.core.TaxInput
import com.tellex.pos.core.TaxLine
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.core.Bps
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.Bill
import com.tellex.pos.data.db.BillOrder
import com.tellex.pos.data.db.BillStatus
import com.tellex.pos.data.db.ChargeType
import com.tellex.pos.data.db.ItemStatus
import com.tellex.pos.data.db.OrderStatus
import com.tellex.pos.data.db.OrderType
import com.tellex.pos.data.db.PayMode
import com.tellex.pos.data.db.Payment
import com.tellex.pos.data.db.PosOrder
import com.tellex.pos.data.db.StockTxn
import com.tellex.pos.data.db.StockTxnType
import com.tellex.pos.data.db.WalletTxn
import com.tellex.pos.data.db.WalletTxnType
import com.tellex.pos.data.db.addonsText
import com.tellex.pos.data.db.fullName
import com.tellex.pos.domain.Accounts
import com.tellex.pos.domain.AuditLogger
import com.tellex.pos.domain.Journal
import com.tellex.pos.core.Perm
import com.tellex.pos.domain.Sequences
import com.tellex.pos.domain.Session
import com.tellex.pos.domain.model.BillLine
import com.tellex.pos.domain.model.BillPreview
import com.tellex.pos.domain.model.ChargeLine
import com.tellex.pos.domain.model.PayInput
import com.tellex.pos.domain.model.TaxRowDto
import com.tellex.pos.print.PrintManager
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class BillingRepository @Inject constructor(
    private val db: AppDatabase,
    private val auth: AuthRepository,
    private val audit: AuditLogger,
    private val seq: Sequences,
    private val session: Session,
    private val printer: PrintManager,
    private val license: com.tellex.pos.domain.LicenseGuard,
    private val messaging: MessagingRepository,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun billFlow(id: Long): Flow<Bill?> = db.bills().flow(id)
    fun paymentsFlow(id: Long) = db.bills().paymentsFlow(id)
    fun search(from: Long, to: Long, status: BillStatus?, q: String) = db.bills().search(from, to, status, q)
    val unpaid = db.bills().unpaid()
    suspend fun bill(id: Long) = db.bills().get(id)
    suspend fun payments(id: Long) = db.bills().payments(id)
    fun lines(b: Bill): List<BillLine> = json.decodeFromString(b.itemsJson)
    fun charges(b: Bill): List<ChargeLine> = json.decodeFromString(b.chargesJson)
    fun taxRows(b: Bill): List<TaxRowDto> = json.decodeFromString(b.taxRowsJson)

    // ---------------- Preview ----------------

    suspend fun preview(orderIds: List<Long>, discount: Discount?): BillPreview {
        val profile = db.settings().profile() ?: throw PosError(L("Setup not done.", "सेटअप नहीं हुआ।"))
        val pos = db.settings().pos() ?: com.tellex.pos.data.db.PosSettings()
        val orders = db.orders().getMany(orderIds)
        if (orders.size != orderIds.toSet().size) throw PosError(L("Order not found.", "ऑर्डर नहीं मिला।"))
        val items = db.orders().itemsFor(orderIds).filter { it.status == ItemStatus.ACTIVE }
        val unsent = items.count { it.kotId == null }
        val paid = items.filter { !it.isNc }
        val nc = items.filter { it.isNc }

        // one bill line per item + size + add-ons + price; the same item with different choices stays separate
        data class Key(val item: Long, val variant: Long?, val addons: String, val price: Long, val nc: Boolean)
        val lines = (paid + nc).groupBy { Key(it.menuItemId, it.variantId, it.addonsJson, it.unitPrice, it.isNc) }
            .map { (k, its) ->
                val f = its.first(); val q = its.sumOf { it.qty }
                BillLine(f.fullName, f.nameHi, q, f.unitPrice, if (k.nc) 0 else f.unitPrice * q, f.taxBps, k.nc, f.isVeg, f.addonsText)
            }.sortedBy { it.isNc }

        val itemsGross = paid.sumOf { it.lineTotal }
        val charges = ArrayList<ChargeLine>()
        val types = orders.map { it.type }.toSet()
        fun charge(type: ChargeType, value: Long): Long = when (type) {
            ChargeType.NONE -> 0
            ChargeType.FIXED -> value
            ChargeType.PERCENT -> Money.divRound(itemsGross * value, 10000)
        }
        if (itemsGross > 0 && types.any { it in setOf(OrderType.TAKEAWAY, OrderType.DELIVERY, OrderType.SWIGGY, OrderType.ZOMATO) }) {
            charge(pos.parcelChargeType, pos.parcelChargeValue).takeIf { it > 0 }?.let { charges += ChargeLine("Packing Charge", it, profile.defaultTaxBps) }
        }
        if (itemsGross > 0 && OrderType.DELIVERY in types) {
            charge(pos.deliveryChargeType, pos.deliveryChargeValue).takeIf { it > 0 }?.let { charges += ChargeLine("Delivery Charge", it, profile.defaultTaxBps) }
        }
        val tax = TaxEngine.compute(
            TaxInput(
                items = paid.map { TaxLine(it.uuid, it.lineTotal, it.taxBps) },
                charges = charges.map { TaxLine(it.label, it.amount, it.taxBps, discountable = false) },
                mode = profile.taxMode, priceInclusive = profile.priceInclusive, interState = profile.interState,
                discount = discount, roundOff = profile.roundOff,
            )
        )
        return BillPreview(orders, lines, charges, tax, nc.sumOf { it.lineTotal }, unsent)
    }

    // ---------------- Create bill ----------------

    /**
     * Gapless per-FY numbering. The configured starting number seeds only the very first series
     * (e.g. when migrating from another POS); every later financial year starts again at 1.
     * Changing the setting never makes numbers jump or repeat inside a running series.
     */
    private suspend fun nextBillNo(fy: String, start: Long): Long {
        val name = "BILL:$fy"
        val exists = db.sequences().get(name) != null
        val seed = if (exists) 1 else if (db.query("SELECT 1 FROM bills LIMIT 1", null).use { it.moveToFirst() }) 1L else start
        return seq.next(name, seed)
    }

    /**
     * Generates a bill for one or more running orders (group billing). Number is allocated
     * gaplessly inside the transaction. Orders become BILLED (locked for edits).
     */
    suspend fun createBill(orderIds: List<Long>, discount: Discount?, discountReason: String, approval: String?, print: Boolean = true): Long {
        val (actor, _) = auth.authorize(Perm.BILL_AND_PAY, null)
        license.requireCanSell()
        val id = db.withTransaction {
            val profile = db.settings().profile()!!
            val pos = db.settings().pos() ?: com.tellex.pos.data.db.PosSettings()
            val wp = db.workPeriods().current() ?: throw PosError(L("Day is not started. Please tap 'Start Day' first.", "दिन शुरू नहीं हुआ। पहले 'दिन शुरू करें' दबाएँ।"))
            val pv = preview(orderIds, discount)
            pv.orders.forEach { if (it.status != OrderStatus.OPEN) throw PosError(L("This order is already billed or closed.", "इस ऑर्डर का बिल बन चुका है या बंद है।")) }
            if (pv.unsentCount > 0) throw PosError(L("Some items are not sent to the kitchen yet. Send KOT first.", "कुछ आइटम अभी किचन नहीं गए। पहले KOT भेजें।"))
            if (pv.lines.isEmpty()) throw PosError(L("No items in this order.", "इस ऑर्डर में कोई आइटम नहीं।"))
            pv.orders.firstOrNull { (it.type == OrderType.SWIGGY || it.type == OrderType.ZOMATO) && it.platformRef.isBlank() }?.let {
                throw PosError(L("Enter the ${it.type.name.lowercase().replaceFirstChar(Char::uppercase)} order ID first.", "पहले ${it.type.name} ऑर्डर ID लिखें।"))
            }

            var approver: com.tellex.pos.data.db.User? = null
            if (pv.tax.discount > 0) {
                if (discountReason.isBlank()) throw PosError(L("Please enter a reason for the discount.", "छूट का कारण लिखें।"))
                val pct = if (pv.tax.itemsGross == 0L) 0 else (pv.tax.discount * 10000 / pv.tax.itemsGross)
                if (pct > pos.cashierMaxDiscountBps) approver = auth.authorize(Perm.HIGH_DISCOUNT, approval).second
            }

            val now = System.currentTimeMillis()
            val fy = TimeUtil.financialYear(now)
            val no = nextBillNo(fy, profile.billStartNo)
            val first = pv.orders.first()
            val tables = pv.orders.mapNotNull { it.tableId }.mapNotNull { db.masters().table(it)?.name }
            val tableLabel = when {
                tables.isNotEmpty() -> tables.joinToString("+")
                first.type == OrderType.SWIGGY || first.type == OrderType.ZOMATO -> "${first.type.name} ${first.platformRef}".trim()
                else -> "#${first.orderNo}"
            }
            val customer = first.customerId?.let { db.customers().get(it) }
            val discountLabel = when (discount) { is Discount.Percent -> Bps.format(discount.bps); else -> "" }
            val bill = Bill(
                uuid = UUID.randomUUID().toString(), fy = fy, billNo = no, billLabel = "${profile.billPrefix}$no", orderType = first.type,
                tableLabel = tableLabel, customerId = first.customerId, customerName = first.customerName.ifBlank { customer?.name ?: "" },
                customerPhone = first.customerPhone.ifBlank { customer?.phone ?: "" }, customerGstin = customer?.gstin ?: "",
                itemsGross = pv.tax.itemsGross, discount = pv.tax.discount, discountLabel = discountLabel, discountReason = discountReason.take(120),
                charges = pv.tax.chargesGross, taxable = pv.tax.taxable, cgst = pv.tax.cgst, sgst = pv.tax.sgst, igst = pv.tax.igst,
                roundOff = pv.tax.roundOff, total = pv.tax.grandTotal, ncValue = pv.ncValue,
                itemsJson = json.encodeToString(pv.lines),
                taxRowsJson = json.encodeToString(pv.tax.rows.map { TaxRowDto(it.taxBps, it.taxable, it.cgst, it.sgst, it.igst) }),
                chargesJson = json.encodeToString(pv.charges),
                workPeriodId = wp.id, createdBy = actor.id, createdAt = now, deliveryPersonId = first.deliveryPersonId,
                platformRef = if (first.type == OrderType.SWIGGY || first.type == OrderType.ZOMATO) first.platformRef.trim() else "",
            )
            val billId = db.bills().insert(bill)
            pv.orders.forEach {
                db.bills().insertBillOrder(BillOrder(billId, it.id))
                db.orders().update(it.copy(status = OrderStatus.BILLED, billId = billId, updatedAt = now))
            }
            audit.log(actor, "BILL_CREATE", "bill", billId, "${bill.billLabel} total=${Money.plain(bill.total)} disc=${Money.plain(bill.discount)} orders=${orderIds.joinToString(",")}", approver)
            if (print && pos.autoPrintBill) printer.enqueueBill(billId, duplicate = false, copies = pos.billCopies)
            billId
        }
        printer.kick()
        return id
    }

    // ---------------- Settle ----------------

    private fun accountFor(p: PayInput, orderType: OrderType): String = when (p.mode) {
        PayMode.CASH -> Accounts.CASH
        PayMode.CARD -> Accounts.CARD
        PayMode.UPI -> Accounts.UPI
        PayMode.CREDIT -> Accounts.customer(p.customerId!!)
        PayMode.WALLET -> Accounts.WALLET
        PayMode.ONLINE -> Accounts.online(if (orderType == OrderType.SWIGGY || orderType == OrderType.ZOMATO) orderType.name else "OTHER")
    }

    /**
     * Records payment(s) for a bill. Sum must equal the bill total exactly. Writes payments, ledger,
     * customer credit/wallet, stock-out and closes the orders, all atomically. Idempotent on [requestId].
     */
    suspend fun settle(billId: Long, payments: List<PayInput>, requestId: String, approval: String? = null) {
        val (actor, _) = auth.authorize(Perm.BILL_AND_PAY, null)
        db.withTransaction {
            val bill = db.bills().get(billId) ?: throw PosError(L("Bill not found.", "बिल नहीं मिला।"))
            if (bill.status == BillStatus.PAID && db.bills().payments(billId).any { it.uuid.startsWith("$requestId:") }) return@withTransaction
            if (bill.status != BillStatus.UNPAID) throw PosError(L("This bill is already paid or cancelled.", "इस बिल का भुगतान हो चुका है या रद्द है।"))
            val wp = db.workPeriods().current() ?: throw PosError(L("Day is not started. Please tap 'Start Day' first.", "दिन शुरू नहीं हुआ। पहले 'दिन शुरू करें' दबाएँ।"))
            if ((payments.isEmpty() && bill.total != 0L) || payments.any { it.amount <= 0 }) throw PosError(L("Enter payment amount.", "भुगतान राशि लिखें।"))
            val sum = payments.sumOf { it.amount }
            if (sum != bill.total) throw PosError(L("Payment ${Money.format(sum)} does not match bill ${Money.format(bill.total)}.", "भुगतान ${Money.format(sum)} बिल ${Money.format(bill.total)} के बराबर नहीं है।"))
            val now = System.currentTimeMillis()
            var approver: com.tellex.pos.data.db.User? = null

            payments.forEachIndexed { i, p ->
                when (p.mode) {
                    PayMode.CREDIT -> {
                        val c = p.customerId?.let { db.customers().get(it) } ?: throw PosError(L("Choose a customer for credit.", "उधार के लिए ग्राहक चुनें।"))
                        if (!c.isCredit) throw PosError(L("${c.name} is not a credit customer.", "${c.name} उधार ग्राहक नहीं है।"))
                        if (c.creditLimit > 0 && c.outstanding + p.amount > c.creditLimit) approver = auth.authorize(Perm.CREDIT_OVER_LIMIT, approval).second
                        db.customers().addOutstanding(c.id, p.amount)
                    }
                    PayMode.WALLET -> {
                        val c = p.customerId?.let { db.customers().get(it) } ?: throw PosError(L("Choose the customer's wallet.", "ग्राहक का वॉलेट चुनें।"))
                        if (c.walletBalance < p.amount) throw PosError(L("Wallet balance is only ${Money.format(c.walletBalance)}.", "वॉलेट में सिर्फ़ ${Money.format(c.walletBalance)} हैं।"))
                        db.customers().addWallet(c.id, -p.amount)
                        db.customers().insertWalletTxn(WalletTxn(customerId = c.id, type = WalletTxnType.SPEND, amount = -p.amount, billId = billId, createdBy = actor.id, createdAt = now))
                    }
                    else -> {}
                }
                db.bills().insertPayment(Payment(uuid = "$requestId:$i", billId = billId, mode = p.mode, amount = p.amount, reference = p.reference.take(60), customerId = p.customerId, workPeriodId = wp.id, createdBy = actor.id, createdAt = now))
            }

            val j = Journal(now, "BILL", billId, "Bill ${bill.billLabel}")
            payments.forEach { j.dr(accountFor(it, bill.orderType), it.amount) }
            j.cr(Accounts.SALES, bill.taxable).cr(Accounts.CGST, bill.cgst).cr(Accounts.SGST, bill.sgst).cr(Accounts.IGST, bill.igst).cr(Accounts.ROUND_OFF, bill.roundOff)
            db.ledger().insertAll(j.build())

            // stock-out for tracked items (NC items are consumed too)
            val orderIds = db.bills().orderIds(billId)
            db.orders().itemsFor(orderIds).filter { it.status == ItemStatus.ACTIVE }.groupBy { it.menuItemId }.forEach { (mid, its) ->
                val mi = db.masters().item(mid) ?: return@forEach
                if (mi.trackStock) {
                    val q = its.sumOf { it.qty }.toLong()
                    db.masters().adjustStock(mid, -q, now)
                    db.stock().insert(StockTxn(menuItemId = mid, type = StockTxnType.SALE, qty = -q, refId = billId, reason = bill.billLabel, createdBy = actor.id, createdAt = now))
                }
            }
            val paid = bill.copy(status = BillStatus.PAID, settledAt = now, customerId = bill.customerId ?: payments.firstNotNullOfOrNull { it.customerId })
            db.bills().update(paid)
            db.orders().getMany(orderIds).forEach { db.orders().update(it.copy(status = OrderStatus.SETTLED, updatedAt = now)) }
            audit.log(actor, "BILL_SETTLE", "bill", billId, payments.joinToString { "${it.mode}:${Money.plain(it.amount)}" }, approver)
            queueBillMessages(paid, payments)
        }
    }

    /**
     * Customer messages for a paid bill, queued in the same transaction. Aggregator orders are skipped:
     * those customers belong to the platform and their numbers are masked.
     */
    private suspend fun queueBillMessages(b: Bill, payments: List<PayInput>) {
        if (b.orderType == OrderType.SWIGGY || b.orderType == OrderType.ZOMATO) return
        val linked = b.customerId?.let { db.customers().get(it) }
        val phone = b.customerPhone.ifBlank { linked?.phone.orEmpty() }
        val vars = messaging.billVars(if (b.customerName.isBlank() && linked != null) b.copy(customerName = linked.name) else b)
        messaging.enqueue(com.tellex.pos.integrations.MsgEvent.BILL_PAID, phone, vars, "BILL_PAID:${b.uuid}", "BILL", b.id)
        messaging.enqueue(com.tellex.pos.integrations.MsgEvent.FEEDBACK, phone, vars, "FEEDBACK:${b.uuid}", "BILL", b.id)
        payments.filter { it.mode == PayMode.CREDIT }.forEach { p ->
            val c = p.customerId?.let { db.customers().get(it) } ?: return@forEach // already includes this bill's amount
            messaging.enqueue(
                com.tellex.pos.integrations.MsgEvent.CREDIT_BILL, c.phone,
                mapOf("customer" to c.name, "restaurant" to vars["restaurant"].orEmpty(), "bill" to b.billLabel, "amount" to Money.plain(p.amount), "due" to Money.plain(c.outstanding)),
                "CREDIT_BILL:${b.uuid}:${c.id}", "BILL", b.id,
            )
        }
    }

    /** Express / takeaway: bill and settle in one atomic step. */
    suspend fun billAndSettle(orderIds: List<Long>, discount: Discount?, discountReason: String, payments: List<PayInput>, requestId: String, discountApproval: String?, creditApproval: String?): Long {
        var billId = 0L
        db.withTransaction {
            billId = createBill(orderIds, discount, discountReason, discountApproval, print = false)
            settle(billId, payments, requestId, creditApproval)
            val pos = db.settings().pos()
            if (pos?.autoPrintBill != false) printer.enqueueBill(billId, duplicate = false, copies = pos?.billCopies ?: 1)
        }
        printer.kick()
        return billId
    }

    // ---------------- Void / reprint ----------------

    /**
     * Voids a bill. The bill number stays (marked VOID) for audit. Paid bills are fully reversed
     * (ledger, credit, wallet, stock). Unpaid bills can optionally reopen the order for changes.
     */
    suspend fun voidBill(billId: Long, reason: String, reopenOrder: Boolean, approval: String?) {
        val (actor, approver) = auth.authorize(Perm.VOID_BILL, approval)
        if (reason.isBlank()) throw PosError(L("Please enter a reason.", "कृपया कारण लिखें।"))
        db.withTransaction {
            val bill = db.bills().get(billId) ?: throw PosError(L("Bill not found.", "बिल नहीं मिला।"))
            if (bill.status == BillStatus.VOID) throw PosError(L("Bill is already cancelled.", "बिल पहले ही रद्द है।"))
            val now = System.currentTimeMillis()
            val orderIds = db.bills().orderIds(billId)
            val wasPaid = bill.status == BillStatus.PAID
            if (wasPaid) {
                // reverse ledger
                val rows = db.ledger().byRef("BILL", billId)
                val txn = UUID.randomUUID().toString()
                db.ledger().insertAll(rows.map { it.copy(id = 0, txnId = txn, date = now, debit = it.credit, credit = it.debit, refType = "BILL_VOID", narration = "Void ${bill.billLabel}: $reason".take(200)) })
                db.bills().payments(billId).forEach { p ->
                    when (p.mode) {
                        PayMode.CREDIT -> p.customerId?.let { db.customers().addOutstanding(it, -p.amount) }
                        PayMode.WALLET -> p.customerId?.let {
                            db.customers().addWallet(it, p.amount)
                            db.customers().insertWalletTxn(WalletTxn(customerId = it, type = WalletTxnType.REFUND, amount = p.amount, billId = billId, note = "Bill void", createdBy = actor.id, createdAt = now))
                        }
                        else -> {}
                    }
                }
                db.orders().itemsFor(orderIds).filter { it.status == ItemStatus.ACTIVE }.groupBy { it.menuItemId }.forEach { (mid, its) ->
                    val mi = db.masters().item(mid) ?: return@forEach
                    if (mi.trackStock) {
                        val q = its.sumOf { it.qty }.toLong()
                        db.masters().adjustStock(mid, q, now)
                        db.stock().insert(StockTxn(menuItemId = mid, type = StockTxnType.SALE_REVERSAL, qty = q, refId = billId, reason = "Void ${bill.billLabel}", createdBy = actor.id, createdAt = now))
                    }
                }
            }
            db.bills().update(bill.copy(status = BillStatus.VOID, voidReason = reason.take(200), voidBy = approver?.id ?: actor.id, voidAt = now))
            db.messaging().cancelPending("BILL", billId, "Bill cancelled", now)
            val reopen = reopenOrder && !wasPaid
            db.orders().getMany(orderIds).forEach {
                db.orders().update(if (reopen) it.copy(status = OrderStatus.OPEN, billId = null, updatedAt = now) else it.copy(status = OrderStatus.CANCELLED, updatedAt = now))
            }
            audit.log(actor, "BILL_VOID", "bill", billId, "${bill.billLabel} total=${Money.plain(bill.total)} paid=$wasPaid reopen=$reopen reason=$reason", approver)
        }
    }

    suspend fun reprint(billId: Long) {
        val actor = session.requireUser()
        db.withTransaction {
            val b = db.bills().get(billId) ?: throw PosError(L("Bill not found.", "बिल नहीं मिला।"))
            printer.enqueueBill(billId, duplicate = b.printCount > 0, copies = 1)
            audit.log(actor, "BILL_REPRINT", "bill", billId, b.billLabel)
        }
        printer.kick()
    }
}
