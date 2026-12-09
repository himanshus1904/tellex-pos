package com.tellex.pos

import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.tellex.pos.core.PosError
import com.tellex.pos.data.db.Addon
import com.tellex.pos.data.db.AddonGroup
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.BillStatus
import com.tellex.pos.data.db.Category
import com.tellex.pos.data.db.Customer
import com.tellex.pos.data.db.ItemVariant
import com.tellex.pos.data.db.MenuItem
import com.tellex.pos.data.db.MessageEventConfig
import com.tellex.pos.data.db.MessageTemplate
import com.tellex.pos.data.db.MsgStatus
import com.tellex.pos.data.db.OrderType
import com.tellex.pos.data.db.PayMode
import com.tellex.pos.data.db.RateCard
import com.tellex.pos.data.db.RestaurantProfile
import com.tellex.pos.core.Role
import com.tellex.pos.data.db.SyncState
import com.tellex.pos.data.db.SyncSchema
import com.tellex.pos.data.repo.AuthRepository
import com.tellex.pos.data.repo.BillingRepository
import com.tellex.pos.data.repo.CustomerRepository
import com.tellex.pos.data.repo.DayRepository
import com.tellex.pos.data.repo.LicenseRepository
import com.tellex.pos.data.repo.MasterRepository
import com.tellex.pos.data.repo.MessagingRepository
import com.tellex.pos.data.repo.OrderRepository
import com.tellex.pos.data.repo.PayoutRepository
import com.tellex.pos.domain.Accounts
import com.tellex.pos.domain.AuditLogger
import com.tellex.pos.domain.LicenseGuard
import com.tellex.pos.domain.Sequences
import com.tellex.pos.domain.Session
import com.tellex.pos.domain.model.PayInput
import com.tellex.pos.integrations.MsgChannel
import com.tellex.pos.integrations.MsgEvent
import com.tellex.pos.print.DocFactory
import com.tellex.pos.print.PrintManager
import com.tellex.pos.recon.Base
import com.tellex.pos.recon.Cycle
import com.tellex.pos.recon.CycleRule
import com.tellex.pos.recon.OrderAmounts
import com.tellex.pos.recon.PayoutMath
import com.tellex.pos.recon.Rates
import com.tellex.pos.recon.SettlementCalendar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.util.UUID

/** Real repositories on a real (in-memory) Room database. */
class Env {
    val ctx: Context = ApplicationProvider.getApplicationContext()
    val db: AppDatabase = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).allowMainThreadQueries().addCallback(SyncSchema.callback).build()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val session = Session()
    val audit = AuditLogger(db)
    val seq = Sequences(db)
    val auth = AuthRepository(db, session, audit)
    val printer = PrintManager(ctx, db, DocFactory(db), scope)
    val licRepo = LicenseRepository(ctx, db, auth, audit, session)
    val license = LicenseGuard(licRepo, db)
    val messaging = MessagingRepository(db, auth, audit)
    val orders = OrderRepository(db, auth, audit, seq, session, printer, license, messaging)
    val billing = BillingRepository(db, auth, audit, seq, session, printer, license, messaging)
    val day = DayRepository(db, auth, audit, printer, license, messaging)
    val masters = MasterRepository(db, auth, audit)
    val payouts = PayoutRepository(db, auth, audit)
    val customers = CustomerRepository(db, auth, audit, seq, printer, messaging)

    fun start() = runBlocking {
        auth.completeSetup(RestaurantProfile(name = "Test Dhaba"), "Owner", "9876543210", "258036")
        session.login(db.users().byRoles(listOf(Role.OWNER)).first())
        licRepo.ensure()
        day.openDay(0)
    }

    fun close() { scope.cancel(); db.close() }

    suspend fun item(code: String, price: Long, name: String = "Item $code"): MenuItem {
        val cat = db.masters().categoryByName("Main") ?: db.masters().category(db.masters().upsertCategory(Category(name = "Main")))!!
        masters.saveItem(MenuItem(code = code, name = name, categoryId = cat.id, priceDineIn = price))
        return db.masters().itemByCode(code)!!
    }

    suspend fun pay(orderId: Long, mode: PayMode = PayMode.CASH): Long {
        val pv = billing.preview(listOf(orderId), null)
        return billing.billAndSettle(listOf(orderId), null, "", listOf(PayInput(mode, pv.tax.grandTotal)), UUID.randomUUID().toString(), null, null)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class OrderBillingRepoTest {
    private lateinit var e: Env
    @Before fun setUp() { e = Env(); e.start() }
    @After fun tearDown() = e.close()

    private suspend fun pizza(): MenuItem {
        val p = e.item("1", 100_00, "Pizza")
        e.masters.saveVariant(ItemVariant(menuItemId = p.id, name = "Half", priceDineIn = 100_00))
        e.masters.saveVariant(ItemVariant(menuItemId = p.id, name = "Full", priceDineIn = 180_00))
        val g = e.masters.saveAddonGroup(AddonGroup(name = "Toppings", minSelect = 0, maxSelect = 2))
        e.masters.saveAddon(Addon(groupId = g, name = "Cheese", price = 30_00))
        e.masters.saveAddon(Addon(groupId = g, name = "Olive", price = 20_00))
        e.masters.saveAddon(Addon(groupId = g, name = "Corn", price = 10_00))
        e.masters.setItemGroups(p.id, listOf(g))
        return p
    }

    @Test fun sizesAndAddonsArePricedSplitAndBilled() = runBlocking {
        val p = pizza()
        val v = e.db.options().variants(p.id); val a = e.db.options().addons(e.db.options().activeGroups().first().id)
        val full = v.first { it.name == "Full" }.id; val cheese = a.first { it.name == "Cheese" }.id; val olive = a.first { it.name == "Olive" }.id
        val oid = e.orders.createOrder(OrderType.TAKEAWAY, null)
        e.orders.addItem(oid, p, 1, OrderRepository.Choice(full, listOf(cheese)))
        e.orders.addItem(oid, p, 1, OrderRepository.Choice(full, listOf(cheese)))   // same choice merges
        e.orders.addItem(oid, p, 1, OrderRepository.Choice(full, listOf(cheese, olive)))
        val lines = e.db.orders().items(oid)
        assertEquals(2, lines.size)
        assertEquals(210_00, lines[0].unitPrice); assertEquals(2, lines[0].qty); assertEquals("Full", lines[0].variantName)
        assertEquals(230_00, lines[1].unitPrice)
        e.orders.sendKot(oid, UUID.randomUUID().toString())
        val pv = e.billing.preview(listOf(oid), null)
        assertEquals(listOf("Pizza (Full)", "Pizza (Full)"), pv.lines.map { it.name })
        assertEquals("+ Cheese, + Olive", pv.lines[1].detail)
        assertEquals(2 * 210_00 + 230_00, pv.tax.itemsGross)
        val billId = e.pay(oid)
        assertEquals(BillStatus.PAID, e.db.bills().get(billId)!!.status)
        assertEquals(0L, e.db.ledger().imbalance())
    }

    @Test fun choicesAreValidatedOnTheMainDevice() = runBlocking {
        val p = pizza()
        val oid = e.orders.createOrder(OrderType.TAKEAWAY, null)
        val a = e.db.options().addons(e.db.options().activeGroups().first().id).map { it.id }
        val full = e.db.options().variants(p.id).first().id
        fun expectError(block: suspend () -> Unit) = runBlocking { try { block(); fail("expected an error") } catch (_: PosError) {} }
        expectError { e.orders.addItem(oid, p, 1, OrderRepository.Choice(null, emptyList())) }          // size required
        expectError { e.orders.addItem(oid, p, 1, OrderRepository.Choice(full, a)) }                     // 3 > max 2
        expectError { e.orders.addItem(oid, p, 1, OrderRepository.Choice(full, listOf(a[0], a[0]))) }  // duplicate
        val plain = e.item("2", 50_00)
        expectError { e.orders.addItem(oid, plain, 1, OrderRepository.Choice(full, emptyList())) }      // size of another item
        expectError { e.orders.addItem(oid, plain, 1, OrderRepository.Choice(null, listOf(a[0]))) }    // add-on not offered
        val g2 = e.masters.saveAddonGroup(AddonGroup(name = "Base", minSelect = 1, maxSelect = 1))
        e.masters.saveAddon(Addon(groupId = g2, name = "Thin"))
        e.masters.setItemGroups(plain.id, listOf(g2))
        expectError { e.orders.addItem(oid, plain, 1, OrderRepository.Choice(null, emptyList())) }      // min 1
        e.orders.addItem(oid, plain, 1, OrderRepository.Choice(null, e.db.options().addons(g2).map { it.id }))
    }

    @Test fun waiterSubmitIsIdempotentWithChoices() = runBlocking {
        val p = pizza()
        val half = e.db.options().variants(p.id).first { it.name == "Half" }.id
        val req = UUID.randomUUID().toString()
        val lines = listOf(OrderRepository.SubmitLine(p.id, 2, "", OrderRepository.Choice(half, emptyList())))
        val r1 = e.orders.submitOrderItems(OrderType.TAKEAWAY, null, null, lines, req)
        val r2 = e.orders.submitOrderItems(OrderType.TAKEAWAY, null, null, lines, req)
        assertTrue(r2.repeated); assertEquals(r1.orderId, r2.orderId); assertEquals(r1.kotIds, r2.kotIds)
        assertEquals(1, e.db.orders().items(r1.orderId).size)
        assertEquals(100_00, e.db.orders().items(r1.orderId).single().unitPrice)
    }

    @Test fun aggregatorBillNeedsItsOrderId() = runBlocking {
        val i = e.item("5", 200_00)
        val oid = e.orders.createOrder(OrderType.ZOMATO, null)
        e.orders.addItem(oid, i); e.orders.sendKot(oid, UUID.randomUUID().toString())
        try { e.pay(oid, PayMode.ONLINE); fail("needs the order id") } catch (_: PosError) {}
        e.orders.updateInfo(oid, "", "", "", null, "ZMT-1234", 0)
        val billId = e.pay(oid, PayMode.ONLINE)
        assertEquals("ZMT-1234", e.db.bills().get(billId)!!.platformRef)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MessagingRepoTest {
    private lateinit var e: Env
    @Before fun setUp() { e = Env(); e.start() }
    @After fun tearDown() = e.close()

    private suspend fun enableBillSms() {
        e.messaging.saveTemplate(MessageTemplate(MsgEvent.BILL_PAID.name, MsgChannel.SMS.name, text = "Dear {customer}, bill {bill} Rs {amount}."))
        e.messaging.saveEvent(MessageEventConfig(MsgEvent.BILL_PAID.name, enabled = true, channels = "SMS"))
    }

    @Test fun paidBillQueuesExactlyOneMessageAndVoidDropsIt() = runBlocking {
        enableBillSms()
        val i = e.item("1", 100_00)
        val oid = e.orders.createOrder(OrderType.TAKEAWAY, null)
        e.orders.addItem(oid, i); e.orders.updateInfo(oid, "Rahul", "9812345678", "", null, "", 0)
        e.orders.sendKot(oid, UUID.randomUUID().toString())
        val pv = e.billing.preview(listOf(oid), null)
        val billId = e.billing.createBill(listOf(oid), null, "", null)
        val req = UUID.randomUUID().toString()
        e.billing.settle(billId, listOf(PayInput(PayMode.CASH, pv.tax.grandTotal)), req)
        e.billing.settle(billId, listOf(PayInput(PayMode.CASH, pv.tax.grandTotal)), req)   // retried request
        val q = e.db.messaging().due(Long.MAX_VALUE, 50)
        assertEquals(1, q.size)
        assertEquals("9812345678", q.single().toPhone)
        assertTrue(q.single().varsJson.contains("Rahul"))
        e.billing.voidBill(billId, "test", false, null)
        assertEquals(MsgStatus.SKIPPED, e.db.messaging().message(q.single().id)!!.status)
    }

    @Test fun optedOutCustomerIsNeverMessaged() = runBlocking {
        enableBillSms()
        e.customers.save(Customer(name = "Asha", phone = "9811111111", createdAt = 0, msgOptOut = true))
        val i = e.item("1", 100_00)
        val oid = e.orders.createOrder(OrderType.TAKEAWAY, null)
        e.orders.addItem(oid, i); e.orders.updateInfo(oid, "Asha", "9811111111", "", null, "", 0)
        e.orders.sendKot(oid, UUID.randomUUID().toString())
        e.pay(oid)
        val rows = e.db.messaging().logFlow(null).first()
        assertEquals(MsgStatus.SKIPPED, rows.single().status)
    }

    @Test fun switchedOffOrNoPhoneQueuesNothing() = runBlocking {
        val i = e.item("1", 100_00)
        val oid = e.orders.createOrder(OrderType.TAKEAWAY, null)
        e.orders.addItem(oid, i); e.orders.sendKot(oid, UUID.randomUUID().toString())
        e.pay(oid)
        assertEquals(0, e.db.messaging().due(Long.MAX_VALUE, 50).size)
    }

    @Test fun templateNamesAreChecked() = runBlocking {
        try { e.messaging.saveTemplate(MessageTemplate(MsgEvent.BILL_PAID.name, MsgChannel.SMS.name, text = "Hi {name}")); fail() } catch (_: PosError) {}
        try { e.messaging.saveEvent(MessageEventConfig(MsgEvent.ORDER_READY.name, enabled = true, channels = "SMS")); fail("no text yet") } catch (_: PosError) {}
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PayoutRepoTest {
    private lateinit var e: Env
    @Before fun setUp() { e = Env(); e.start() }
    @After fun tearDown() = e.close()

    @Test fun payoutClearsTheReceivableAndCanBeCancelled() = runBlocking {
        e.payouts.saveRateCard(RateCard(platform = "ZOMATO", effectiveFrom = 0, commissionBps = 2000, paymentFeeBps = 200))
        val i = e.item("9", 500_00)
        val oid = e.orders.createOrder(OrderType.ZOMATO, null)
        e.orders.addItem(oid, i); e.orders.updateInfo(oid, "", "", "", null, "Z-1", 0); e.orders.sendKot(oid, UUID.randomUUID().toString())
        val billId = e.pay(oid, PayMode.ONLINE)
        val total = e.db.bills().get(billId)!!.total
        suspend fun owed() = e.db.ledger().balanceBefore(Accounts.online("ZOMATO"), Long.MAX_VALUE)
        assertEquals(total, owed())
        val s = e.payouts.recent("ZOMATO").first { it.delivered == 1 }
        assertTrue(s.expected.net in 1 until total)
        val e1 = s.expected
        val id = e.payouts.recordPayout(PayoutRepository.PayoutInput("ZOMATO", s.window.start, s.window.end, LocalDate.now(), e1.net,
            e1.commission, e1.paymentFee + e1.fixedFee, e1.gstOnFees, e1.tds, e1.tcs, e1.gstByPlatform, 0, "UTR123456", "", e1.net))
        assertEquals(0L, owed())
        assertEquals(0L, e.db.ledger().imbalance())
        assertEquals(com.tellex.pos.recon.CycleStatus.RECEIVED, e.payouts.recent("ZOMATO").first { it.delivered == 1 }.status)
        try { e.payouts.recordPayout(PayoutRepository.PayoutInput("ZOMATO", s.window.start, s.window.end, LocalDate.now(), 1, 0, 0, 0, 0, 0, 0, 0, "UTR123456", "", 0)); fail("same UTR") } catch (_: PosError) {}
        e.payouts.voidPayout(id, "entered twice")
        assertEquals(total, owed())
        assertEquals(0L, e.db.ledger().imbalance())
    }
}

class SettlementMathTest {
    @Test fun expectedPayout() {
        // food 1000, packing 20, GST 5% = 51, total 1071; 20% on food+packing, 2% payment fee, 18% GST on fees, 0.1% TDS
        val x = PayoutMath.expected(OrderAmounts(100_000, 0, 2_000, 5_100, 107_100), Rates(2000, Base.AFTER_DISCOUNT_BEFORE_TAX, true, 200))
        assertEquals(20_400, x.commission); assertEquals(2_142, x.paymentFee); assertEquals(4_058, x.gstOnFees)
        assertEquals(102, x.tds); assertEquals(5_100, x.gstByPlatform); assertEquals(75_298, x.net)
        assertEquals(107_100, x.net + x.deductions)
    }

    @Test fun weeklyWindowsAndDueDates() {
        val r = CycleRule(Cycle.WEEKLY, windowStartDay = 1, payoutDay = 4)
        val w = SettlementCalendar.window(r, LocalDate.of(2026, 12, 3)) // a Thursday
        assertEquals(LocalDate.of(2026, 11, 30), w.start); assertEquals(LocalDate.of(2026, 12, 6), w.end)
        assertEquals(LocalDate.of(2026, 12, 10), w.due)
        val daily = SettlementCalendar.window(CycleRule(Cycle.DAILY, payoutDay = 1), LocalDate.of(2026, 12, 5)) // Saturday → paid Sunday → Monday
        assertEquals(LocalDate.of(2026, 12, 7), daily.due)
        val list = SettlementCalendar.windows(r, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 12, 3))
        assertEquals(LocalDate.of(2026, 11, 30), list.first().start)
        assertTrue(list.zipWithNext().all { (a, b) -> a.start.minusDays(7) == b.start })
        val n = CycleRule(Cycle.EVERY_N_DAYS, everyNDays = 10, payoutDay = 2, anchor = LocalDate.of(2026, 1, 1), skipSunday = false)
        assertEquals(LocalDate.of(2025, 12, 22), SettlementCalendar.window(n, LocalDate.of(2025, 12, 31)).start)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SyncSchemaTest {
    private lateinit var e: Env
    @Before fun setUp() { e = Env(); e.start() }
    @After fun tearDown() = e.close()

    private fun logCount() = e.db.query("SELECT COUNT(*) FROM sync_log", null).use { it.moveToFirst(); it.getInt(0) }

    @Test fun changesAreLoggedOnlyWhileSyncIsOn() = runBlocking {
        e.item("1", 100_00)
        assertEquals(0, logCount())
        e.db.sync().upsertState(SyncState(enabled = true))
        val i = e.item("2", 100_00)
        val oid = e.orders.createOrder(OrderType.TAKEAWAY, null)
        e.orders.addItem(oid, i); e.orders.sendKot(oid, UUID.randomUUID().toString()); e.pay(oid)
        val tables = e.db.query("SELECT DISTINCT tbl FROM sync_log", null).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
        assertTrue(tables.containsAll(setOf("menu_items", "orders", "order_items", "kots", "bills", "payments", "ledger_entries", "audit_log", "bill_orders")))
        assertTrue("integrations" !in tables && "print_jobs" !in tables && "message_outbox" !in tables)
        e.db.query("SELECT rowKey FROM sync_log WHERE tbl = 'bill_orders' LIMIT 1", null).use { it.moveToFirst(); assertTrue(it.getString(0).contains(":")) }
    }

    @Test fun stableIdsAreFilledAndNeverChange() = runBlocking {
        val i = e.item("1", 100_00)
        // a screen saving a freshly built object must not change the stable id
        e.masters.saveItem(i.copy(name = "Renamed", uuid = UUID.randomUUID().toString()))
        assertEquals(i.uuid, e.db.masters().item(i.id)!!.uuid)
        e.db.openHelper.writableDatabase.execSQL("INSERT INTO categories(name, nameHi, sortOrder, active, uuid) VALUES ('Old', '', 0, 1, '')")
        SyncSchema.install(e.db.openHelper.writableDatabase)
        assertNotEquals("", e.db.masters().categoryByName("Old")!!.uuid)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MigrationTest {
    @get:Rule val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), AppDatabase::class.java, emptyList(), FrameworkSQLiteOpenHelperFactory())

    @Test fun v3DataSurvivesUpgradeToV4() {
        val name = "migration-test"
        helper.createDatabase(name, 3).apply {
            execSQL("INSERT INTO customers(id, name, phone, address, gstin, isCredit, creditLimit, outstanding, walletBalance, active, createdAt) VALUES (1, 'Rahul', '9812345678', '', '', 1, 0, 5000, 0, 1, 1)")
            execSQL("INSERT INTO categories(id, name, nameHi, kitchenId, sortOrder, active) VALUES (1, 'Main', '', NULL, 0, 1)")
            execSQL("INSERT INTO menu_items(id, code, name, nameHi, categoryId, kitchenId, isVeg, taxBps, priceDineIn, trackStock, stockQty, lowStockAlert, sortOrder, active, updatedAt) VALUES (1, '1', 'Dal', '', 1, NULL, 1, NULL, 12000, 0, 0, 0, 0, 1, 0)")
            close()
        }
        val db = helper.runMigrationsAndValidate(name, AppDatabase.VERSION, true)
        db.query("SELECT name, outstanding, msgOptOut, msgConsentAt FROM customers WHERE id = 1").use { c ->
            c.moveToFirst(); assertEquals("Rahul", c.getString(0)); assertEquals(5000, c.getLong(1)); assertEquals(0, c.getInt(2)); assertTrue(c.isNull(3))
        }
        db.query("SELECT priceDineIn FROM menu_items WHERE id = 1").use { it.moveToFirst(); assertEquals(12000, it.getLong(0)) }
        SyncSchema.install(db)
        db.query("SELECT uuid FROM menu_items WHERE id = 1").use { it.moveToFirst(); assertEquals(32, it.getString(0).length) }
        db.query("SELECT COUNT(*) FROM sync_log").use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
    }
}
