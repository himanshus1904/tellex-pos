package com.tellex.cloud

import com.tellex.cloud.pos.Billing
import com.tellex.cloud.pos.Choice
import com.tellex.cloud.pos.Day
import com.tellex.cloud.pos.Line
import com.tellex.cloud.pos.Orders
import com.tellex.cloud.pos.PayIn
import com.tellex.cloud.pos.PosEvents
import com.tellex.pos.core.Discount
import com.tellex.pos.core.PosError
import com.tellex.pos.core.Role
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.sql.DriverManager
import java.util.Collections
import java.util.UUID

/** The POS rules in the cloud (ported from the device repositories), on a real PostgreSQL, including concurrency. */
class PosTest {
    companion object {
        val url = System.getenv("TELLEX_TEST_DB_URL") ?: "jdbc:postgresql://localhost:55432/tellex_test"
        val user = System.getenv("TELLEX_TEST_DB_USER") ?: "tellex"
        val pass = System.getenv("TELLEX_TEST_DB_PASSWORD") ?: "tellex"
        var available = false
        const val PEPPER = "test-pepper-test-pepper-test-pepper-00"
        @BeforeClass @JvmStatic fun db() { available = runCatching { DriverManager.getConnection(url, user, pass).use { true } }.getOrDefault(false) }
    }

    /** Records the follow-ups the services ask for, so tests can check they happen inside the transaction. */
    class Recorder : PosEvents {
        val log: MutableList<String> = Collections.synchronizedList(ArrayList())
        override fun kotsSent(tx: Tx, outlet: UUID, kotIds: List<UUID>) { log += "kots:${kotIds.size}" }
        override fun itemsCancelled(tx: Tx, outlet: UUID, kotId: UUID, itemIds: List<UUID>, reason: String) { log += "cancelSlip:${itemIds.size}" }
        override fun billCreated(tx: Tx, outlet: UUID, billId: UUID, print: Boolean) { log += "bill:$print" }
        override fun billPaid(tx: Tx, outlet: UUID, billId: UUID) { log += "paid" }
        override fun billVoided(tx: Tx, outlet: UUID, billId: UUID) { log += "void" }
        override fun orderReady(tx: Tx, outlet: UUID, orderId: UUID) { log += "ready" }
        override fun dayClosed(tx: Tx, outlet: UUID, workPeriodId: UUID) { log += "dayClosed" }
    }

    private lateinit var app: CloudApp
    private lateinit var orders: Orders
    private lateinit var billing: Billing
    private lateinit var day: Day
    private val ev = Recorder()

    // fixture ids
    private lateinit var biz: UUID; private lateinit var outlet: UUID; private lateinit var dev: Dev
    private lateinit var owner: StaffCtx; private lateinit var cashier: StaffCtx; private lateinit var waiter: StaffCtx
    private lateinit var paneer: UUID; private lateinit var lassi: UUID; private lateinit var pizza: UUID; private lateinit var coke: UUID
    private lateinit var regular: UUID; private lateinit var large: UUID; private lateinit var cheese: UUID; private lateinit var olives: UUID
    private val tables = ArrayList<UUID>()

    @Before fun setUp() {
        assumeDb(available, "PostgreSQL not available at $url")
        DriverManager.getConnection(url, user, pass).use { c -> c.createStatement().use { it.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;") } }
        app = CloudApp(CloudConfig(url, user, pass, env = "test", pepper = PEPPER))
        app.db.migrate()
        orders = Orders(app.db, app.devices, ev); billing = Billing(app.db, app.devices, ev); day = Day(app.db, ev)
        val f = restaurant("Spice Route")
        biz = f.biz; outlet = f.outlet; dev = f.dev
        owner = staff(Role.OWNER, "Owner"); cashier = staff(Role.CASHIER, "Cashier"); waiter = staff(Role.WAITER, "Waiter")
        sys {
            fun id(q: String, vararg a: Any?) = one(q, *a) { it.getObject(1) as UUID }!!
            val main = id("INSERT INTO kitchens(business_id, name) VALUES (?, 'Main') RETURNING id", biz)
            val bar = id("INSERT INTO kitchens(business_id, name) VALUES (?, 'Bar') RETURNING id", biz)
            val food = id("INSERT INTO menu_categories(business_id, name, kitchen_id) VALUES (?, 'Food', ?) RETURNING id", biz, main)
            val drinks = id("INSERT INTO menu_categories(business_id, name, kitchen_id) VALUES (?, 'Drinks', ?) RETURNING id", biz, bar)
            paneer = id("INSERT INTO menu_items(business_id, code, name, category_id, price_dine_in, price_takeaway) VALUES (?, 'P1', 'Paneer Tikka', ?, 20000, 19000) RETURNING id", biz, food)
            lassi = id("INSERT INTO menu_items(business_id, code, name, category_id, price_dine_in, tax_bps) VALUES (?, 'L1', 'Lassi', ?, 8000, 1200) RETURNING id", biz, drinks)
            pizza = id("INSERT INTO menu_items(business_id, code, name, category_id, price_dine_in) VALUES (?, 'Z1', 'Pizza', ?, 0) RETURNING id", biz, food)
            coke = id("INSERT INTO menu_items(business_id, code, name, category_id, price_dine_in, track_stock) VALUES (?, 'C1', 'Coke', ?, 5000, true) RETURNING id", biz, drinks)
            regular = id("INSERT INTO item_variants(business_id, item_id, name, price_dine_in, sort_order) VALUES (?, ?, 'Regular', 30000, 1) RETURNING id", biz, pizza)
            large = id("INSERT INTO item_variants(business_id, item_id, name, price_dine_in, sort_order) VALUES (?, ?, 'Large', 45000, 2) RETURNING id", biz, pizza)
            val toppings = id("INSERT INTO addon_groups(business_id, name, min_select, max_select) VALUES (?, 'Toppings', 0, 1) RETURNING id", biz)
            cheese = id("INSERT INTO addons(business_id, group_id, name, price, sort_order) VALUES (?, ?, 'Cheese', 5000, 1) RETURNING id", biz, toppings)
            olives = id("INSERT INTO addons(business_id, group_id, name, price, sort_order) VALUES (?, ?, 'Olives', 3000, 2) RETURNING id", biz, toppings)
            update("INSERT INTO item_addon_groups(item_id, group_id, business_id) VALUES (?, ?, ?)", pizza, toppings, biz)
            // this outlet sells paneer dearer, and has 3 cokes
            update("INSERT INTO outlet_item_settings(outlet_id, item_id, price_dine_in) VALUES (?, ?, 22000)", outlet, paneer)
            update("INSERT INTO outlet_item_settings(outlet_id, item_id, stock_qty) VALUES (?, ?, 3)", outlet, coke)
            update("UPDATE outlet_settings SET block_out_of_stock = true, cashier_max_discount_bps = 1000 WHERE outlet_id = ?", outlet)
            val area = id("INSERT INTO table_areas(outlet_id, name) VALUES (?, 'Hall') RETURNING id", outlet)
            (1..4).forEach { tables += id("INSERT INTO dining_tables(outlet_id, area_id, name) VALUES (?, ?, ?) RETURNING id", outlet, area, "T$it") }
        }
    }

    @After fun tearDown() { if (::app.isInitialized) app.db.close() }

    private fun <T> sys(block: Tx.() -> T): T = runBlocking { app.db.tx(Scope.SYSTEM, block) }

    private class Restaurant(val biz: UUID, val outlet: UUID, val dev: Dev)

    private fun restaurant(name: String): Restaurant = sys {
        val acc = one("INSERT INTO accounts(phone, name) VALUES (?, 'Owner') RETURNING id", "9" + (100000000..999999999).random()) { it.getObject(1) as UUID }!!
        val b = one("INSERT INTO businesses(name, created_by) VALUES (?, ?) RETURNING id", name, acc) { it.getObject(1) as UUID }!!
        val o = one("INSERT INTO outlets(name, created_by, business_id) VALUES (?, ?, ?) RETURNING id", name, acc, b) { it.getObject(1) as UUID }!!
        update("INSERT INTO outlet_settings(outlet_id) VALUES (?)", o)
        val d = one("INSERT INTO devices(outlet_id, token_hash, name, kind, label) VALUES (?, ?, 'Counter', 'COUNTER', 'C1') RETURNING id", o, UUID.randomUUID().toString()) { it.getObject(1) as UUID }!!
        Restaurant(b, o, Dev(d, o, b, "COUNTER", "C1", "Counter"))
    }

    private fun staff(role: Role, name: String, d: Dev = dev): StaffCtx {
        val id = sys { one("INSERT INTO staff(business_id, name, role) VALUES (?, ?, ?) RETURNING id", d.businessId, name, role.name) { it.getObject(1) as UUID }!! }
        return StaffCtx(d, id, name, role, ownerOnlyVoid = true, ip = "test")
    }

    /** A one-time manager approval for [perm], as if the owner typed their PIN on this device. */
    private fun approval(perm: String, forWho: StaffCtx): String {
        val t = Secrets.token()
        sys { update("INSERT INTO approvals(token_hash, outlet_id, perm, approver_id, requested_by, expires_at) VALUES (?, ?, ?, ?, ?, now() + interval '2 minutes')",
            Secrets.sha256("$PEPPER:approval:$t"), outlet, perm, owner.staffId, forWho.staffId) }
        return t
    }

    private fun rid() = "req-" + UUID.randomUUID()
    private fun <T> go(block: suspend () -> T): T = runBlocking { block() }
    private fun fails(block: suspend () -> Unit): Throwable {
        try { runBlocking { block() } } catch (e: Throwable) { return e }
        fail("should have been refused"); throw IllegalStateException()
    }
    private fun assertRule(contains: String, block: suspend () -> Unit) {
        val e = fails(block)
        assertTrue("expected rule '$contains', got $e", e is PosError && e.msg.en.contains(contains))
        assertTrue("every rule has a Hindi text", (e as PosError).msg.hi.isNotBlank())
    }
    private fun assertApproval(block: suspend () -> Unit) {
        val e = fails(block)
        assertTrue("expected APPROVAL_NEEDED, got $e", e is ApiError && e.code == "APPROVAL_NEEDED")
    }
    private fun long(q: String, vararg a: Any?) = sys { long(q, *a) }

    private fun openDay(cash: Long = 100000) = go { day.open(cashier, cash) }
    private fun dineIn(table: Int, vararg lines: Line, who: StaffCtx = waiter, req: String = rid()) = go { orders.submit(who, "DINE_IN", tables[table], null, lines.toList(), req) }
    private fun takeaway(vararg lines: Line, req: String = rid()) = go { orders.submit(cashier, "TAKEAWAY", null, null, lines.toList(), req) }
    private fun billTotal(bill: UUID) = long("SELECT total FROM bills WHERE id = ?", bill)

    // ------------------------------------------------------------------------------------------------ orders

    @Test fun submitPricesFromTheMenuAndSplitsKotsByKitchen() {
        openDay()
        val req = rid()
        val r = dineIn(0, Line(paneer, 2), Line(lassi, 1), Line(pizza, 1, "less spicy", Choice(large, listOf(cheese))), req = req)
        assertFalse(r.repeated)
        assertEquals("one KOT per kitchen section", 2, r.kotIds.size)
        assertEquals("outlet override price", 22000L, long("SELECT unit_price FROM order_items WHERE order_id = ? AND menu_item_id = ?", r.orderId, paneer))
        assertEquals("size + add-on", 50000L, long("SELECT unit_price FROM order_items WHERE order_id = ? AND menu_item_id = ?", r.orderId, pizza))
        assertEquals("item tax rate", 1200L, long("SELECT tax_bps FROM order_items WHERE order_id = ? AND menu_item_id = ?", r.orderId, lassi))
        assertEquals("outlet default tax rate", 500L, long("SELECT tax_bps FROM order_items WHERE order_id = ? AND menu_item_id = ?", r.orderId, paneer))

        // a retry after a network drop returns the same KOTs and adds nothing
        val again = dineIn(0, Line(paneer, 2), req = req)
        assertTrue(again.repeated)
        assertEquals(r.kotIds, again.kotIds)
        assertEquals(2L, long("SELECT count(*) FROM kots"))
        assertEquals(3L, long("SELECT count(*) FROM order_items"))
        assertEquals(listOf("kots:2"), ev.log)

        // the next round on the same table joins the same order with the next KOT numbers
        val next = dineIn(0, Line(lassi, 1))
        assertEquals(r.orderId, next.orderId)
        assertEquals(3L, long("SELECT max(kot_no) FROM kots"))
    }

    @Test fun theMenuRulesHold() {
        assertRule("Day is not started") { orders.submit(waiter, "DINE_IN", tables[0], null, listOf(Line(paneer, 1)), rid()) }
        openDay()
        assertRule("Choose a size") { orders.submit(waiter, "DINE_IN", tables[0], null, listOf(Line(pizza, 1)), rid()) }
        assertRule("has no sizes") { orders.submit(waiter, "DINE_IN", tables[0], null, listOf(Line(paneer, 1, choice = Choice(large))), rid()) }
        assertRule("at most 1 from Toppings") { orders.submit(waiter, "DINE_IN", tables[0], null, listOf(Line(pizza, 1, choice = Choice(regular, listOf(cheese, olives)))), rid()) }
        assertRule("Quantity must be") { orders.submit(waiter, "DINE_IN", tables[0], null, listOf(Line(paneer, 1000)), rid()) }
        assertRule("Choose a table") { orders.submit(waiter, "DINE_IN", null, null, listOf(Line(paneer, 1)), rid()) }
        sys { update("UPDATE outlet_item_settings SET available = false WHERE item_id = ?", paneer) }
        assertRule("Paneer Tikka is out of stock") { orders.submit(waiter, "DINE_IN", tables[0], null, listOf(Line(paneer, 1)), rid()) }
        sys { update("UPDATE outlet_item_settings SET available = true, hidden = true WHERE item_id = ?", paneer) }
        assertRule("no longer available") { orders.submit(waiter, "DINE_IN", tables[0], null, listOf(Line(paneer, 1)), rid()) }
        sys { update("UPDATE item_variants SET active = false WHERE id = ?", large) }
        assertRule("That size of Pizza") { orders.submit(waiter, "DINE_IN", tables[0], null, listOf(Line(pizza, 1, choice = Choice(large))), rid()) }
        // takeaway price, and nothing was saved by the refused attempts
        val t = takeaway(Line(lassi, 1), Line(pizza, 1, choice = Choice(regular, listOf(olives))))
        assertEquals(33000L, long("SELECT unit_price FROM order_items WHERE order_id = ? AND menu_item_id = ?", t.orderId, pizza))
        assertEquals(1L, long("SELECT count(*) FROM orders"))
        // free (NC) items need a reason and a manager
        assertRule("reason for free") { orders.submit(waiter, "DINE_IN", tables[1], null, listOf(Line(lassi, 1)), rid(), nc = true) }
        assertApproval { orders.submit(waiter, "DINE_IN", tables[1], null, listOf(Line(lassi, 1)), rid(), nc = true, ncReason = "Guest of owner") }
        go { orders.submit(waiter, "DINE_IN", tables[1], null, listOf(Line(lassi, 1)), rid(), nc = true, ncReason = "Guest of owner", approval = approval("NC_KOT", waiter)) }
        assertEquals(1L, long("SELECT count(*) FROM order_items WHERE is_nc"))
        assertEquals(owner.staffId, sys { one("SELECT approver_id FROM kots WHERE is_nc") { it.getObject(1) } })
    }

    @Test fun concurrentDevicesMakeOneKotPerRequestAndOneOrderPerTable() = runBlocking {
        openDay()
        // a double tap / retries racing each other: one set of KOTs
        val req = rid()
        val same = (1..10).map { async(Dispatchers.IO) { orders.submit(waiter, "DINE_IN", tables[0], null, listOf(Line(paneer, 1), Line(lassi, 1)), req) } }.awaitAll()
        assertEquals(1, same.map { it.kotIds }.toSet().size)
        assertEquals(2L, long("SELECT count(*) FROM kots"))
        // eight waiters on one empty table at the same moment: one order, eight KOTs
        val many = (1..8).map { async(Dispatchers.IO) { orders.submit(staff(Role.WAITER, "W$it"), "DINE_IN", tables[1], null, listOf(Line(paneer, 1)), rid()) } }.awaitAll()
        assertEquals(1, many.map { it.orderId }.toSet().size)
        assertEquals(1L, long("SELECT count(*) FROM orders WHERE table_id = ?", tables[1]))
        assertEquals("KOT numbers stay unique and gapless", (1L..10L).toList(), sys { query("SELECT kot_no FROM kots ORDER BY kot_no") { it.getLong(1) } })
    }

    @Test fun stockIsNeverOversold() = runBlocking {
        openDay()
        val results = (0..5).map { i -> async(Dispatchers.IO) { runCatching { orders.submit(cashier, "TAKEAWAY", null, null, listOf(Line(coke, 1)), "coke-$i-${UUID.randomUUID()}") } } }.awaitAll()
        assertEquals("only 3 cokes exist", 3, results.count { it.isSuccess })
        assertTrue(results.filter { it.isFailure }.all { (it.exceptionOrNull() as PosError).msg.en == "Coke is out of stock." })
        // stock moves only when paid
        val order = results.first { it.isSuccess }.getOrThrow().orderId
        assertEquals(3L, long("SELECT stock_qty FROM outlet_item_settings WHERE item_id = ?", coke))
        val bill = billing.billAndSettle(cashier, listOf(order), null, "", listOf(PayIn("CASH", 5300)), rid(), null, null)
        assertEquals("52.50 rounded to the rupee", 5300L, billTotal(bill))
        assertEquals(2L, long("SELECT stock_qty FROM outlet_item_settings WHERE item_id = ?", coke))
        assertEquals(-1L, long("SELECT qty FROM stock_txns WHERE type = 'SALE'"))
    }

    // ------------------------------------------------------------------------------------------------ bills

    @Test fun billNumbersAreGaplessUnderLoad() = runBlocking {
        openDay()
        sys { update("UPDATE outlets SET bill_prefix = 'SR/', bill_start_no = 101 WHERE id = ?", outlet) }
        val orderIds = (1..20).map { takeaway(Line(lassi, 1)).orderId }
        val bills = orderIds.map { o -> async(Dispatchers.IO) { billing.createBill(cashier, listOf(o), null, "", null) } }.awaitAll()
        assertEquals(20, bills.toSet().size)
        assertEquals("starts at the configured number, no gaps, no repeats", (101L..120L).toList(),
            sys { query("SELECT bill_no FROM bills ORDER BY bill_no") { it.getLong(1) } })
        assertEquals("SR/101", sys { one("SELECT bill_label FROM bills WHERE bill_no = 101") { it.getString(1) } })
        // a refused bill takes no number
        assertRule("already billed or closed") { billing.createBill(cashier, listOf(takeaway(Line(lassi, 1)).orderId.also { o -> orders.cancelOrder(owner, o, "test", null) }), null, "", null) }
        val next = billing.createBill(cashier, listOf(takeaway(Line(lassi, 1)).orderId), null, "", null)
        assertEquals(121L, long("SELECT bill_no FROM bills WHERE id = ?", next))
    }

    @Test fun billTotalsDiscountsAndApprovals() {
        openDay()
        val o = dineIn(0, Line(paneer, 2)).orderId                                   // 2 × 220.00
        val pv = go { billing.preview(cashier, listOf(o), null) }
        assertEquals(44000L, pv.tax.itemsGross)
        assertEquals(1100L, pv.tax.cgst); assertEquals(1100L, pv.tax.sgst)
        assertEquals(46200L, pv.tax.grandTotal)
        assertEquals("Paneer Tikka", pv.lines.single().name)

        assertRule("reason for the discount") { billing.createBill(cashier, listOf(o), Discount.Percent(500), "", null) }
        assertApproval { billing.createBill(cashier, listOf(o), Discount.Percent(2000), "Regular", null) }
        val version = sys { one("SELECT version FROM orders WHERE id = ?", o) { it.getInt(1) } }!!
        assertRule("changed on another device") { billing.createBill(cashier, listOf(o), null, "", null, expectedVersions = mapOf(o to version - 1)) }
        val bill = go { billing.createBill(cashier, listOf(o), Discount.Percent(2000), "Regular", approval("HIGH_DISCOUNT", cashier), expectedVersions = mapOf(o to version)) }
        assertEquals("20%", sys { one("SELECT discount_label FROM bills WHERE id = ?", bill) { it.getString(1) } })
        assertEquals(8800L, long("SELECT discount FROM bills WHERE id = ?", bill))
        assertEquals("BILLED", sys { one("SELECT status FROM orders WHERE id = ?", o) { it.getString(1) } })
        assertEquals(owner.staffId, sys { one("SELECT approver_id FROM cloud_audit WHERE action = 'BILL_CREATE'") { it.getObject(1) } })
        // an approval works once only
        assertRule("Bill is already printed") { orders.submit(waiter, "DINE_IN", tables[0], null, listOf(Line(lassi, 1)), rid()) }
        assertTrue(ev.log.contains("bill:true"))
    }

    @Test fun settlementIsExactIdempotentAndBalanced() {
        openDay()
        val o = dineIn(0, Line(paneer, 1), Line(lassi, 1)).orderId
        val bill = go { billing.createBill(cashier, listOf(o), null, "", null) }
        val total = billTotal(bill)
        assertRule("does not match") { billing.settle(cashier, bill, listOf(PayIn("CASH", total - 1)), rid()) }
        assertRule("customer for credit") { billing.settle(cashier, bill, listOf(PayIn("CREDIT", total)), rid()) }
        val req = rid()
        go { billing.settle(cashier, bill, listOf(PayIn("CASH", 10000), PayIn("UPI", total - 10000, "UTR123")), req) }
        go { billing.settle(cashier, bill, listOf(PayIn("CASH", 10000), PayIn("UPI", total - 10000, "UTR123")), req) }   // retry: nothing new
        assertRule("already paid") { billing.settle(cashier, bill, listOf(PayIn("CASH", total)), rid()) }
        assertEquals(2L, long("SELECT count(*) FROM payments"))
        assertEquals(long("SELECT sum(debit) FROM ledger_entries"), long("SELECT sum(credit) FROM ledger_entries"))
        assertEquals(10000L, long("SELECT debit FROM ledger_entries WHERE account = 'Cash'"))
        assertEquals("SETTLED", sys { one("SELECT status FROM orders WHERE id = ?", o) { it.getString(1) } })
        assertEquals("the table is free again", 0L, long("SELECT count(*) FROM orders WHERE table_id = ? AND status IN ('OPEN','BILLED')", tables[0]))
        assertEquals(listOf("kots:2", "bill:true", "paid"), ev.log)
    }

    @Test fun creditWalletAndVoidReverseEverything() {
        openDay()
        val cust = sys {
            val c = one("INSERT INTO customers(business_id, name, phone) VALUES (?, 'Ravi', '9876543210') RETURNING id", biz) { it.getObject(1) as UUID }!!
            update("INSERT INTO customer_accounts(outlet_id, customer_id, is_credit, credit_limit, wallet_balance) VALUES (?, ?, true, 10000, 5000)", outlet, c); c
        }
        val o = takeaway(Line(paneer, 1), Line(coke, 1)).orderId                    // 190 + 50 + 5% = 252.00
        val bill = go { billing.createBill(cashier, listOf(o), null, "", null) }
        val total = billTotal(bill)
        assertEquals(25200L, total)
        assertRule("Wallet balance is only") { billing.settle(cashier, bill, listOf(PayIn("WALLET", 6000, customerId = cust), PayIn("CASH", total - 6000)), rid()) }
        assertApproval { billing.settle(cashier, bill, listOf(PayIn("WALLET", 5000, customerId = cust), PayIn("CREDIT", total - 5000, customerId = cust)), rid()) }
        go { billing.settle(cashier, bill, listOf(PayIn("WALLET", 5000, customerId = cust), PayIn("CREDIT", total - 5000, customerId = cust)), rid(), approval("CREDIT_OVER_LIMIT", cashier)) }
        assertEquals(20200L, long("SELECT outstanding FROM customer_accounts WHERE customer_id = ?", cust))
        assertEquals(0L, long("SELECT wallet_balance FROM customer_accounts WHERE customer_id = ?", cust))
        assertEquals(2L, long("SELECT stock_qty FROM outlet_item_settings WHERE item_id = ?", coke))
        assertEquals("the credit customer is on the bill", "Ravi|9876543210", sys { one("SELECT customer_name || '|' || customer_phone FROM bills WHERE id = ?", bill) { it.getString(1) } })

        assertApproval { billing.voidBill(cashier, bill, "Wrong customer", false, null) }
        go { billing.voidBill(owner, bill, "Wrong customer", false, null) }
        assertEquals("credit taken back", 0L, long("SELECT outstanding FROM customer_accounts WHERE customer_id = ?", cust))
        assertEquals("wallet refunded", 5000L, long("SELECT wallet_balance FROM customer_accounts WHERE customer_id = ?", cust))
        assertEquals("stock returned", 3L, long("SELECT stock_qty FROM outlet_item_settings WHERE item_id = ?", coke))
        assertEquals("every account nets to zero", 0L, long("SELECT count(*) FROM (SELECT account FROM ledger_entries GROUP BY account HAVING sum(debit) <> sum(credit)) x"))
        assertEquals("VOID", sys { one("SELECT status FROM bills WHERE id = ?", bill) { it.getString(1) } })
        assertRule("already cancelled") { billing.voidBill(owner, bill, "again", false, null) }
    }

    @Test fun anUnpaidBillCanReopenItsOrder() {
        openDay()
        val o = dineIn(0, Line(paneer, 1)).orderId
        val bill = go { billing.createBill(cashier, listOf(o), null, "", null) }
        go { billing.voidBill(owner, bill, "Add dessert", reopenOrder = true, approval = null) }
        assertEquals("OPEN", sys { one("SELECT status FROM orders WHERE id = ?", o) { it.getString(1) } })
        assertEquals(o, dineIn(0, Line(lassi, 1)).orderId)
        val again = go { billing.createBill(cashier, listOf(o), null, "", null) }
        assertEquals("the void keeps its number; the new bill takes the next", 2L, long("SELECT bill_no FROM bills WHERE id = ?", again))
    }

    // ------------------------------------------------------------------------------------------------ cancel, move

    @Test fun cancellationsNeedReasonsAndRights() {
        openDay()
        val r = dineIn(0, Line(paneer, 3), Line(lassi, 1))
        val paneerLine = sys { one("SELECT id FROM order_items WHERE menu_item_id = ?", paneer) { it.getObject(1) as UUID }!! }
        assertRule("enter a reason") { orders.cancelItem(waiter, paneerLine, 1, "", null) }
        assertApproval { orders.cancelItem(waiter, paneerLine, 1, "Customer changed mind", null) }
        go { orders.cancelItem(waiter, paneerLine, 1, "Customer changed mind", approval("CANCEL_ITEM", waiter)) }
        assertEquals(2L, long("SELECT qty FROM order_items WHERE id = ?", paneerLine))
        assertEquals(1L, long("SELECT qty FROM order_items WHERE menu_item_id = ? AND status = 'CANCELLED'", paneer))
        assertRule("between 1 and 2") { orders.cancelItem(owner, paneerLine, 5, "x", null) }
        // a manager's approval is for the person who asked: another waiter cannot use it
        val other = staff(Role.WAITER, "Other waiter")
        val forWaiter = approval("CANCEL_ITEM", waiter)
        assertApproval { orders.cancelItem(other, paneerLine, 1, "Customer changed mind", forWaiter) }
        go { orders.cancelItem(waiter, paneerLine, 1, "Customer changed mind", forWaiter) }
        assertEquals(1L, long("SELECT qty FROM order_items WHERE id = ?", paneerLine))

        val barKot = sys { one("SELECT k.id FROM kots k JOIN kitchens c ON c.id = k.kitchen_id WHERE c.name = 'Bar'") { it.getObject(1) as UUID }!! }
        go { orders.cancelKot(owner, barKot, "Spilled", null) }
        assertEquals("CANCELLED", sys { one("SELECT status FROM kots WHERE id = ?", barKot) { it.getString(1) } })
        assertRule("already cancelled") { orders.cancelKot(owner, barKot, "again", null) }

        go { orders.cancelOrder(owner, r.orderId, "Left", null) }
        assertEquals("CANCELLED", sys { one("SELECT status FROM orders WHERE id = ?", r.orderId) { it.getString(1) } })
        assertEquals(0L, long("SELECT count(*) FROM order_items WHERE status = 'ACTIVE'"))
        assertEquals(listOf("kots:2", "cancelSlip:1", "cancelSlip:1", "cancelSlip:1", "cancelSlip:1"), ev.log)
    }

    @Test fun moveMergeAndSplitTables() {
        openDay()
        val a = dineIn(0, Line(paneer, 1)).orderId
        go { orders.moveToTable(cashier, a, tables[2], null) }
        assertEquals(tables[2], sys { one("SELECT table_id FROM orders WHERE id = ?", a) { it.getObject(1) } })
        val b = dineIn(1, Line(lassi, 2)).orderId
        sys { update("UPDATE orders SET guests = 2 WHERE id IN (?, ?)", a, b) }
        assertApproval { orders.moveToTable(waiter, b, tables[2], null) }
        go { orders.moveToTable(cashier, b, tables[2], null) }                          // merge into a
        assertEquals("MERGED", sys { one("SELECT status FROM orders WHERE id = ?", b) { it.getString(1) } })
        assertEquals(2L, long("SELECT count(*) FROM order_items WHERE order_id = ?", a))
        assertEquals(4L, long("SELECT guests FROM orders WHERE id = ?", a))
        val lassiLine = sys { one("SELECT id FROM order_items WHERE menu_item_id = ?", lassi) { it.getObject(1) as UUID }!! }
        go { orders.moveItems(cashier, a, listOf(lassiLine), tables[3], null) }       // split onto an empty table
        val c = sys { one("SELECT id FROM orders WHERE table_id = ? AND status = 'OPEN'", tables[3]) { it.getObject(1) as UUID }!! }
        assertEquals(c, sys { one("SELECT order_id FROM order_items WHERE id = ?", lassiLine) { it.getObject(1) } })
        val bill = go { billing.createBill(cashier, listOf(a, c), null, "", null) }   // group bill for both tables
        assertEquals("T3+T4", sys { one("SELECT table_label FROM bills WHERE id = ?", bill) { it.getString(1) } })
    }

    // ------------------------------------------------------------------------------------------------ day

    @Test fun theDayClosesOnlyWhenEverythingIsSettled() {
        assertRule("Day is not started") { billing.createBill(cashier, listOf(UUID.randomUUID()), null, "", null) }
        openDay(50000)
        assertRule("already started") { day.open(cashier, 0) }
        val o = takeaway(Line(lassi, 1)).orderId
        assertRule("1 orders are still running") { day.close(cashier, 0, "") }
        go { billing.billAndSettle(cashier, listOf(o), null, "", listOf(PayIn("CASH", 9000)), rid(), null, null) }
        val ready = dineIn(0, Line(paneer, 1)).orderId
        go { billing.billAndSettle(cashier, listOf(ready), null, "", listOf(PayIn("CARD", 23100)), rid(), null, null) }
        val s = go { day.close(cashier, 58000, "short by 10") }
        assertEquals(2, s.billCount)
        assertEquals(9000L + 23100L, s.netTotal)
        assertEquals(listOf("CARD" to 23100L, "CASH" to 9000L), s.byMode)
        assertEquals("opening cash + cash sales", 59000L, s.expectedCash)
        assertEquals(58000L, s.wp.countedCash)
        assertTrue(ev.log.contains("dayClosed"))
        assertRule("Day is not started") { orders.submit(waiter, "DINE_IN", tables[0], null, listOf(Line(paneer, 1)), rid()) }
        openDay()                                                                       // the next day opens
        assertEquals(2L, long("SELECT count(*) FROM work_periods"))
    }

    // ------------------------------------------------------------------------------------------------ isolation and plan

    @Test fun anotherRestaurantCanNeitherSeeNorUseThisOne() {
        openDay()
        val o = dineIn(0, Line(paneer, 1)).orderId
        val other = restaurant("Other Place")
        val otherOwner = staff(Role.OWNER, "Other Owner", other.dev)
        go { day.open(otherOwner, 0) }
        assertRule("Order not found") { orders.cancelOrder(otherOwner, o, "x", null) }
        assertRule("Order not found") { billing.createBill(otherOwner, listOf(o), null, "", null) }
        assertRule("no longer available") { orders.submit(otherOwner, "TAKEAWAY", null, null, listOf(Line(paneer, 1)), rid()) }
        // row-level security: the other device's queries see none of this restaurant's rows
        assertEquals(0L, runBlocking { app.db.tx(other.dev.scope) { long("SELECT count(*) FROM orders") + long("SELECT count(*) FROM menu_items") + long("SELECT count(*) FROM order_items") } })
    }

    @Test fun aStoppedAccountCannotSellButCanFinishItsBills() {
        openDay()
        val o = dineIn(0, Line(paneer, 1)).orderId
        val bill = go { billing.createBill(cashier, listOf(o), null, "", null) }
        sys { update("UPDATE businesses SET status = 'STOPPED' WHERE id = ?", biz) }
        assertRule("account is stopped") { orders.submit(waiter, "DINE_IN", tables[1], null, listOf(Line(paneer, 1)), rid()) }
        go { billing.settle(cashier, bill, listOf(PayIn("CASH", billTotal(bill))), rid()) }
        assertEquals("PAID", sys { one("SELECT status FROM bills WHERE id = ?", bill) { it.getString(1) } })
    }

    @Test fun takeawayReadyTellsTheCustomerOnce() {
        openDay()
        val r = takeaway(Line(paneer, 1), Line(lassi, 1))
        go { orders.updateInfo(cashier, r.orderId, "Asha", "9811112222", "", null, "", 0) }
        val actor = Actor(deviceId = dev.id, outletId = outlet, businessId = biz, name = "Kitchen")
        go { orders.setKitchenStatus(dev, actor, r.kotIds[0], "READY") }
        assertFalse("one KOT still cooking", ev.log.contains("ready"))
        go { orders.setKitchenStatus(dev, actor, r.kotIds[1], "PREPARING") }
        go { orders.setKitchenStatus(dev, actor, r.kotIds[1], "READY") }
        assertEquals(1, ev.log.count { it == "ready" })
        assertRule("valid 10-digit") { orders.updateInfo(cashier, r.orderId, "Asha", "12345", "", null, "", 0) }
    }
}
