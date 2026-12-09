package com.tellex.cloud

import com.tellex.pos.cloudproto.CustomerIn
import com.tellex.cloud.pos.Customers
import com.tellex.pos.cloudproto.ExpenseIn
import com.tellex.cloud.pos.Expenses
import com.tellex.cloud.pos.PosEvents
import com.tellex.cloud.pos.Stock
import com.tellex.cloud.pos.Who
import com.tellex.pos.core.PosError
import com.tellex.pos.core.Role
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.UUID

/** Customers, dues receipts, wallet top-ups, expenses and stock in the cloud, from a counter and from the website. */
class BackofficeTest {
    private val url get() = PosTest.url
    private lateinit var app: CloudApp
    private lateinit var customers: Customers
    private lateinit var expenses: Expenses
    private lateinit var stock: Stock
    private val log: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val ev = object : PosEvents {
        override fun receiptCreated(tx: Tx, outlet: UUID, receiptId: UUID) { log += "receipt" }
        override fun walletToppedUp(tx: Tx, outlet: UUID, walletTxnId: UUID) { log += "topup" }
    }

    private lateinit var biz: UUID; private lateinit var outlet: UUID; private lateinit var outlet2: UUID
    private lateinit var ownerAcc: UUID; private lateinit var ownerStaff: UUID
    private lateinit var owner: Who; private lateinit var cashier: Who; private lateinit var waiter: Who; private lateinit var cashier2: Who
    private lateinit var coke: UUID; private lateinit var tea: UUID

    @Before fun setUp() {
        PosTest.db()
        assumeDb(PosTest.available, "PostgreSQL not available at $url")
        DriverManager.getConnection(url, PosTest.user, PosTest.pass).use { c -> c.createStatement().use { it.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;") } }
        app = CloudApp(CloudConfig(url, PosTest.user, PosTest.pass, env = "test", pepper = PosTest.PEPPER))
        app.db.migrate()
        customers = Customers(app.db, app.devices, ev); expenses = Expenses(app.db, app.devices, ev); stock = Stock(app.db, app.devices, ev)
        sys {
            ownerAcc = one("INSERT INTO accounts(phone, name) VALUES ('9876500001', 'Asha') RETURNING id") { it.getObject(1) as UUID }!!
            biz = one("INSERT INTO businesses(name, created_by) VALUES ('Spice Route', ?) RETURNING id", ownerAcc) { it.getObject(1) as UUID }!!
            update("INSERT INTO business_members(business_id, account_id, role) VALUES (?, ?, 'OWNER')", biz, ownerAcc)
            outlet = newOutlet("Spice Route MG Road"); outlet2 = newOutlet("Spice Route Indiranagar")
            ownerStaff = one("INSERT INTO staff(business_id, name, role, account_id) VALUES (?, 'Asha', 'OWNER', ?) RETURNING id", biz, ownerAcc) { it.getObject(1) as UUID }!!
            update("UPDATE outlet_settings SET wallet_bonus_bps = 1000 WHERE outlet_id = ?", outlet)
            val drinks = one("INSERT INTO menu_categories(business_id, name) VALUES (?, 'Drinks') RETURNING id", biz) { it.getObject(1) as UUID }!!
            coke = one("INSERT INTO menu_items(business_id, code, name, category_id, price_dine_in, track_stock) VALUES (?, 'C1', 'Coke', ?, 5000, true) RETURNING id", biz, drinks) { it.getObject(1) as UUID }!!
            tea = one("INSERT INTO menu_items(business_id, code, name, category_id, price_dine_in) VALUES (?, 'T1', 'Tea', ?, 2000) RETURNING id", biz, drinks) { it.getObject(1) as UUID }!!
        }
        owner = onDevice(outlet, Role.OWNER, "Owner PIN"); cashier = onDevice(outlet, Role.CASHIER, "Ravi"); waiter = onDevice(outlet, Role.WAITER, "Raju")
        cashier2 = onDevice(outlet2, Role.CASHIER, "Meena")
    }

    @After fun tearDown() { if (::app.isInitialized) app.db.close() }

    private fun <T> sys(block: Tx.() -> T): T = runBlocking { app.db.tx(Scope.SYSTEM, block) }
    private fun <T> go(block: suspend () -> T): T = runBlocking { block() }

    private fun Tx.newOutlet(name: String): UUID {
        val o = one("INSERT INTO outlets(name, created_by, business_id) VALUES (?, ?, ?) RETURNING id", name, ownerAcc, biz) { it.getObject(1) as UUID }!!
        update("INSERT INTO outlet_settings(outlet_id) VALUES (?)", o)
        update("INSERT INTO outlet_members(outlet_id, account_id, role) VALUES (?, ?, 'OWNER')", o, ownerAcc)
        return o
    }

    private var devNo = 0
    private fun onDevice(o: UUID, role: Role, name: String): Who {
        val label = "C${++devNo}"
        val (d, s) = sys {
            val d = one("INSERT INTO devices(outlet_id, token_hash, name, kind, label) VALUES (?, ?, 'Counter', 'COUNTER', ?) RETURNING id", o, UUID.randomUUID().toString(), label) { it.getObject(1) as UUID }!!
            d to one("INSERT INTO staff(business_id, name, role) VALUES (?, ?, ?) RETURNING id", biz, name, role.name) { it.getObject(1) as UUID }!!
        }
        return Who.OnDevice(StaffCtx(Dev(d, o, biz, "COUNTER", label, "Counter"), s, name, role, ownerOnlyVoid = true, ip = "test"))
    }

    /** A website member of this business with [role] at all outlets. */
    private fun webMember(role: String, phone: String): Me {
        val acc = sys {
            val a = one("INSERT INTO accounts(phone, name) VALUES (?, ?) RETURNING id", phone, role.lowercase()) { it.getObject(1) as UUID }!!
            update("INSERT INTO business_members(business_id, account_id, role) VALUES (?, ?, ?)", biz, a, role)
            listOf(outlet, outlet2).forEach { update("INSERT INTO outlet_members(outlet_id, account_id, role) VALUES (?, ?, ?)", it, a, role) }
            a
        }
        return Me(acc, phone, role.lowercase(), admin = false)
    }

    private fun fails(block: suspend () -> Unit): Throwable {
        try { runBlocking { block() } } catch (e: Throwable) { return e }
        fail("should have been refused"); throw IllegalStateException()
    }
    private fun assertRule(contains: String, block: suspend () -> Unit) {
        val e = fails(block)
        assertTrue("expected rule '$contains', got $e", e is PosError && e.msg.en.contains(contains))
        assertTrue("every rule has a Hindi text", (e as PosError).msg.hi.isNotBlank())
    }
    private fun assertDenied(block: suspend () -> Unit) {
        val e = fails(block)
        assertTrue("expected a refusal, got $e", e is ApiError && (e.code == "FORBIDDEN" || e.code == "APPROVAL_NEEDED"))
    }

    private fun rid() = "req-" + UUID.randomUUID()
    private fun balance(o: UUID, account: String) = sys { long("SELECT COALESCE(SUM(debit - credit), 0) FROM ledger_entries WHERE outlet_id = ? AND account = ?", o, account) }
    private fun ledgerBalanced() = sys { long("SELECT COALESCE(SUM(debit), 0) - COALESCE(SUM(credit), 0) FROM ledger_entries") } == 0L

    /** A credit sale of [paise] to [customer] at [o], as Billing books it. */
    private fun creditSale(o: UUID, customer: UUID, paise: Long) = sys {
        update("INSERT INTO customer_accounts(outlet_id, customer_id, is_credit) VALUES (?, ?, true) ON CONFLICT (outlet_id, customer_id) DO UPDATE SET is_credit = true", o, customer)
        update("UPDATE customer_accounts SET outstanding = outstanding + ? WHERE outlet_id = ? AND customer_id = ?", paise, o, customer)
        val t = UUID.randomUUID()
        update("INSERT INTO ledger_entries(outlet_id, txn_id, at, account, debit, credit, ref_type, ref_id) VALUES (?, ?, now(), ?, ?, 0, 'BILL', 'x'), (?, ?, now(), 'Sales', 0, ?, 'BILL', 'x')",
            o, t, "Customer:$customer", paise, o, t, paise)
    }

    // ---------------------------------------------------------------- customers

    @Test fun customersAreSharedAcrossOutletsButCreditIsPerOutlet() {
        assertRule("Only an owner or manager can give credit") { customers.save(cashier, CustomerIn(name = "Ramesh", phone = "9812345678", isCredit = true)) }
        val id = go { customers.save(owner, CustomerIn(name = "  Ramesh   Kumar ", phone = "9812345678", isCredit = true, creditLimit = 500000, gstin = "29abcde1234f1zw")) }
        val here = go { customers.get(cashier, id) }
        assertEquals("Ramesh Kumar", here.name)
        assertEquals("29ABCDE1234F1ZW", here.gstin)
        assertTrue(here.isCredit); assertEquals(500000, here.creditLimit)
        val there = go { customers.get(cashier2, id) }
        assertEquals("the other outlet sees the same customer", "Ramesh Kumar", there.name)
        assertTrue("credit is not shared", !there.isCredit)
        assertEquals(listOf(id), go { customers.search(cashier2, "98123") }.map { it.id })
        assertEquals(listOf(id), go { customers.search(cashier2, "rames") }.map { it.id })
        assertEquals("% is not a wildcard", 0, go { customers.search(cashier, "%") }.size)

        assertRule("already belongs to Ramesh Kumar") { customers.save(cashier2, CustomerIn(name = "Someone", phone = "9812345678")) }
        assertRule("valid 10-digit mobile") { customers.save(cashier, CustomerIn(name = "X", phone = "5812345678")) }
        assertRule("GSTIN is not valid") { customers.save(cashier, CustomerIn(name = "X", phone = "9812345679", gstin = "29ABC")) }
        assertRule("Enter customer name") { customers.save(cashier, CustomerIn(name = "   ", phone = "9812345679")) }
        assertDenied { customers.save(waiter, CustomerIn(name = "X", phone = "9812345679")) }
        assertDenied { customers.search(waiter, "") }

        // order screen: found by phone, consent recorded once and never removed from there
        assertEquals(id, go { customers.findOrCreate(cashier, "Other name", "9812345678", consent = true) })
        assertTrue(go { customers.get(cashier, id) }.consent)
        assertEquals(id, go { customers.findOrCreate(cashier, "Other name", "9812345678", consent = false) })
        assertTrue(go { customers.get(cashier, id) }.consent)
        // opting out on the customer's screen clears consent
        go { customers.save(cashier, CustomerIn(id = id, name = "Ramesh Kumar", phone = "9812345678", isCredit = true, creditLimit = 500000, consent = true, optOut = true)) }
        val c = go { customers.get(cashier, id) }
        assertTrue(c.optOut); assertTrue(!c.consent)
    }

    @Test fun duesReceiptsAreExactIdempotentAndBalanced() {
        val id = go { customers.save(owner, CustomerIn(name = "Ramesh", phone = "9812345678", isCredit = true)) }
        assertRule("no dues") { customers.receive(cashier, id, 100, "CASH") }
        creditSale(outlet, id, 50000)
        assertEquals(listOf(id), go { customers.withDues(cashier) }.map { it.id })
        assertEquals("dues are per outlet", 0, go { customers.withDues(cashier2) }.size)

        assertRule("more than the due") { customers.receive(cashier, id, 50001, "CASH") }
        assertRule("Choose Cash, UPI or Card") { customers.receive(cashier, id, 100, "CREDIT") }
        assertRule("Enter the amount") { customers.receive(cashier, id, 0, "CASH") }

        val req = rid()
        val r1 = go { customers.receive(cashier, id, 20000, "UPI", "UTR123", requestId = req) }
        val again = go { customers.receive(cashier, id, 20000, "UPI", "UTR123", requestId = req) }
        assertEquals("a repeated request gives the same receipt", r1, again)
        assertRule("already used") { customers.receive(cashier, id, 5000, "UPI", requestId = req) }
        assertEquals(1, r1.no); assertEquals(30000, r1.dueAfter)
        val r2 = go { customers.receive(owner, id, 30000, "CASH") }
        assertEquals(2, r2.no); assertEquals(0, r2.dueAfter)
        assertEquals(listOf("receipt", "receipt"), log)

        assertEquals(0, go { customers.get(cashier, id) }.outstanding)
        assertEquals(0, balance(outlet, "Customer:$id"))
        assertEquals(20000, balance(outlet, "UPI")); assertEquals(30000, balance(outlet, "Cash"))
        assertTrue(ledgerBalanced())

        val (opening, lines) = go { customers.ledger(cashier, id, Instant.now().minus(Duration.ofDays(1)), Instant.now().plusSeconds(60)) }
        assertEquals(0, opening)
        assertEquals(listOf(50000L, 30000L, 0L), lines.map { it.balance })
    }

    @Test fun parallelReceiptsNeverTakeMoreThanTheDue() {
        val id = go { customers.save(owner, CustomerIn(name = "Ramesh", phone = "9812345678", isCredit = true)) }
        creditSale(outlet, id, 50000)
        val ok = runBlocking(Dispatchers.IO) {
            (1..10).map { async { runCatching { customers.receive(cashier, id, 10000, "CASH") }.isSuccess } }.awaitAll()
        }.count { it }
        assertEquals(5, ok)
        assertEquals(0, go { customers.get(cashier, id) }.outstanding)
        assertEquals("receipt numbers have no gaps", (1L..5L).toList(), sys { query("SELECT receipt_no FROM customer_receipts ORDER BY 1") { it.getLong(1) } })
    }

    @Test fun walletTopUpAddsTheOutletBonusOnce() {
        val id = go { customers.save(cashier, CustomerIn(name = "Priya", phone = "9898989898")) }
        val req = rid()
        val t = go { customers.topUp(cashier, id, 100000, "CASH", req) }
        assertEquals(10000, t.bonus); assertEquals(110000, t.balance)
        assertEquals("a double tap tops up once", t, go { customers.topUp(cashier, id, 100000, "CASH", req) })
        assertEquals(110000, go { customers.get(cashier, id) }.wallet)
        assertEquals("the other outlet has no bonus and its own wallet", 0L, go { customers.topUp(cashier2, id, 5000, "UPI") }.bonus)
        assertEquals(5000, go { customers.get(cashier2, id) }.wallet)
        assertEquals(100000, balance(outlet, "Cash"))
        assertEquals(10000, balance(outlet, "Discount Allowed"))
        assertEquals(-110000, balance(outlet, "Customer Wallets"))
        assertTrue(ledgerBalanced())
        assertEquals(listOf("topup", "topup"), log)
        assertRule("Choose Cash, UPI or Card") { customers.topUp(cashier, id, 100, "WALLET") }
    }

    @Test fun csvImportSavesAllOrNothing() {
        go { customers.save(cashier, CustomerIn(name = "Existing", phone = "9000000001")) }
        val bad = go { customers.importCsv(cashier, "name,mobile,address,gstin,credit,limit\nAmit,9000000002,,,Y,1000\n,9000000003\nRavi,123\n") }
        assertEquals(0, bad.added)
        assertEquals(listOf("Row 3: Enter customer name.", "Row 4: Enter a valid 10-digit mobile number."), bad.errors)
        assertEquals("nothing was saved", 1, go { customers.search(cashier, "") }.size)

        val dup = go { customers.importCsv(cashier, "Amit,9000000002\nAmit 2,9000000002\n") }
        assertTrue(dup.errors.single().contains("more than once"))
        val exists = go { customers.importCsv(cashier, "Amit,9000000002\nOld,9000000001\n") }
        assertEquals(listOf("Mobile 9000000001 already exists."), exists.errors)

        val good = go { customers.importCsv(cashier, "﻿name,mobile,address,gstin,credit,limit\r\n\"Sharma, Amit\",9000000002,\"12, MG Road\",,Y,1500\r\nNeha,9000000003\r\n") }
        assertEquals(2, good.added); assertEquals(emptyList<String>(), good.errors)
        val amit = go { customers.byPhone(cashier, "9000000002") }!!
        assertEquals("Sharma, Amit", amit.name); assertEquals("12, MG Road", amit.address)
        assertTrue(amit.isCredit); assertEquals(150000, amit.creditLimit)
        assertDenied { customers.importCsv(waiter, "Neha,9000000004\n") }
    }

    // ---------------------------------------------------------------- expenses

    @Test fun expenseEditsAndDeletesReverseTheBooks() {
        val head = go { expenses.saveHead(cashier, null, "Vegetables") }
        assertRule("already exists") { expenses.saveHead(cashier, null, " vegetables ") }
        val now = Instant.now()
        val req = rid()
        val (v, no) = go { expenses.create(cashier, ExpenseIn(head, now, 120000, "CASH", "Sabzi Mandi"), req) }
        assertEquals("a double tap makes one voucher", v to no, go { expenses.create(cashier, ExpenseIn(head, now, 120000, "CASH", "Sabzi Mandi"), req) })
        assertEquals(1, no)
        assertEquals(120000, balance(outlet, "Expense:$head")); assertEquals(-120000, balance(outlet, "Cash"))

        assertDenied { expenses.update(cashier, v, ExpenseIn(head, now, 100000, "UPI")) }
        go { expenses.update(owner, v, ExpenseIn(head, now, 100000, "UPI", "Sabzi Mandi")) }
        assertEquals(100000, balance(outlet, "Expense:$head"))
        assertEquals("the cash leaves the drawer only once", 0, balance(outlet, "Cash"))
        assertEquals(-100000, balance(outlet, "UPI"))

        go { expenses.delete(owner, v) }
        assertEquals(0, balance(outlet, "Expense:$head")); assertEquals(0, balance(outlet, "UPI"))
        assertRule("Voucher not found") { expenses.delete(owner, v) }
        assertTrue(ledgerBalanced())
        assertEquals(0, go { expenses.list(cashier, now.minusSeconds(3600), now.plusSeconds(3600)) }.size)
        assertEquals(1, go { expenses.list(cashier, now.minusSeconds(3600), now.plusSeconds(3600), includeDeleted = true) }.size)

        assertRule("cannot be in the future") { expenses.create(cashier, ExpenseIn(head, now.plus(Duration.ofDays(3)), 100, "CASH")) }
        assertRule("Choose expense head") { expenses.create(cashier, ExpenseIn(UUID.randomUUID(), now, 100, "CASH")) }
        assertDenied { expenses.create(waiter, ExpenseIn(head, now, 100, "CASH")) }
        // a voucher of the other outlet cannot be touched from here
        val (other, _) = go { expenses.create(cashier2, ExpenseIn(head, now, 100, "CASH")) }
        assertRule("Voucher not found") { expenses.delete(owner, other) }
    }

    // ---------------------------------------------------------------- stock

    @Test fun stockEntriesFollowTheRules() {
        go { stock.adjust(owner, coke, 24, "IN", "Crate from distributor") }
        go { stock.adjust(owner, coke, -2, "OUT", "Broken bottles") }
        assertEquals(22, go { stock.current(owner) }.single { it.itemId == coke }.qty)
        assertEquals("stock is per outlet", 0, go { stock.current(cashier2) }.single { it.itemId == coke }.qty)
        assertRule("Turn on stock tracking") { stock.adjust(owner, tea, 5, "IN", "") }
        assertRule("Stock in must add") { stock.adjust(owner, coke, -5, "IN", "x") }
        assertRule("Enter the reason") { stock.adjust(owner, coke, -1, "OUT", " ") }
        assertRule("valid quantity") { stock.adjust(owner, coke, 0, "ADJUST", "count") }
        assertRule("Invalid stock entry") { stock.adjust(owner, coke, 1, "SALE", "x") }
        assertDenied { stock.adjust(cashier, coke, 1, "IN", "x") }
        assertEquals(listOf(-2L, 24L), go { stock.history(owner, coke) }.map { it.qty })
    }

    // ---------------------------------------------------------------- website

    @Test fun websiteUsersActWithTheirRole() {
        val me = Me(ownerAcc, "9876500001", "Asha", admin = false)
        val web = go { Who.web(app.db, app.tenancy, me, outlet, "test") }
        assertEquals("the owner's PIN profile is linked", ownerStaff, web.staffId)
        val id = go { customers.save(web, CustomerIn(name = "Web Customer", phone = "9111111111")) }
        assertEquals(10000L, go { customers.topUp(web, id, 100000, "UPI") }.bonus)

        val acct = go { Who.web(app.db, app.tenancy, webMember("ACCOUNTANT", "9876500002"), outlet, "test") }
        assertNull("an accountant has no PIN profile", acct.staffId)
        val head = go { expenses.saveHead(acct, null, "Rent") }
        val (v, _) = go { expenses.create(acct, ExpenseIn(head, Instant.now(), 2500000, "UPI", "Landlord")) }
        assertNotNull(sys { one("SELECT created_by_account FROM expense_vouchers WHERE id = ?", v) { it.getObject(1) } })
        go { expenses.update(acct, v, ExpenseIn(head, Instant.now(), 2400000, "UPI", "Landlord")) }
        assertEquals("Landlord", go { expenses.list(acct, Instant.now().minusSeconds(60), Instant.now().plusSeconds(60)) }.single().paidTo)

        // Tellex support may look but not act; someone from another business cannot even find the outlet
        val supportAcc = sys { one("INSERT INTO accounts(phone, name) VALUES ('9876500009', 'Support') RETURNING id") { it.getObject(1) as UUID }!! }
        assertDenied { Who.web(app.db, app.tenancy, Me(supportAcc, "9876500009", "Support", admin = true), outlet, "test") }
        val strangerAcc = sys { one("INSERT INTO accounts(phone, name) VALUES ('9876500010', 'Stranger') RETURNING id") { it.getObject(1) as UUID }!! }
        val e = fails { Who.web(app.db, app.tenancy, Me(strangerAcc, "9876500010", "Stranger", admin = false), outlet, "test") }
        assertTrue(e is ApiError && e.code == "NOT_FOUND")
    }

    @Test fun anotherRestaurantCannotSeeThisOnesCustomers() {
        val id = go { customers.save(cashier, CustomerIn(name = "Ramesh", phone = "9812345678")) }
        val otherBiz = sys {
            val a = one("INSERT INTO accounts(phone, name) VALUES ('9000099999', 'Other') RETURNING id") { it.getObject(1) as UUID }!!
            val b = one("INSERT INTO businesses(name, created_by) VALUES ('Other', ?) RETURNING id", a) { it.getObject(1) as UUID }!!
            val o = one("INSERT INTO outlets(name, created_by, business_id) VALUES ('Other', ?, ?) RETURNING id", a, b) { it.getObject(1) as UUID }!!
            update("INSERT INTO outlet_settings(outlet_id) VALUES (?)", o)
            val d = one("INSERT INTO devices(outlet_id, token_hash, name, kind, label) VALUES (?, ?, 'C', 'COUNTER', 'C1') RETURNING id", o, "t-" + UUID.randomUUID()) { it.getObject(1) as UUID }!!
            val s = one("INSERT INTO staff(business_id, name, role) VALUES (?, 'Boss', 'OWNER') RETURNING id", b) { it.getObject(1) as UUID }!!
            Who.OnDevice(StaffCtx(Dev(d, o, b, "COUNTER", "C1", "C"), s, "Boss", Role.OWNER, true, "test"))
        }
        assertRule("Customer not found") { customers.get(otherBiz, id) }
        assertEquals(0, go { customers.search(otherBiz, "98123") }.size)
        assertRule("Customer not found") { customers.topUp(otherBiz, id, 100, "CASH") }
        // the same phone is a different customer there
        go { customers.save(otherBiz, CustomerIn(name = "Ramesh elsewhere", phone = "9812345678")) }
    }
}
