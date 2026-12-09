package com.tellex.cloud

import com.tellex.cloud.pos.AddonGroupIn
import com.tellex.cloud.pos.AddonIn
import com.tellex.cloud.pos.ItemIn
import com.tellex.cloud.pos.ItemOverrideIn
import com.tellex.cloud.pos.PriceOverride
import com.tellex.cloud.pos.Prices
import com.tellex.cloud.pos.PrinterIn
import com.tellex.cloud.pos.Setup
import com.tellex.cloud.pos.TableIn
import com.tellex.cloud.pos.VariantIn
import com.tellex.cloud.pos.Who
import com.tellex.cloud.pos.sellItems
import com.tellex.pos.core.PosError
import com.tellex.pos.core.Role
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.sql.DriverManager
import java.util.UUID

/** Restaurant setup in the cloud: shared menu, outlet overrides, printers, floor, CSV import, sample menu. */
class SetupTest {
    private lateinit var app: CloudApp
    private lateinit var setup: Setup
    private lateinit var biz: UUID; private lateinit var outlet: UUID; private lateinit var outlet2: UUID; private lateinit var ownerAcc: UUID
    private lateinit var owner: Who; private lateinit var owner2: Who; private lateinit var cashier: Who; private lateinit var waiter: Who
    private lateinit var counterDev: UUID; private lateinit var helperDev: UUID
    private var devNo = 0

    @Before fun setUp() {
        PosTest.db()
        assumeDb(PosTest.available, "PostgreSQL not available at ${PosTest.url}")
        DriverManager.getConnection(PosTest.url, PosTest.user, PosTest.pass).use { c -> c.createStatement().use { it.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;") } }
        app = CloudApp(CloudConfig(PosTest.url, PosTest.user, PosTest.pass, env = "test", pepper = PosTest.PEPPER))
        app.db.migrate()
        setup = Setup(app.db, app.devices)
        sys {
            ownerAcc = one("INSERT INTO accounts(phone, name) VALUES ('9876500001', 'Asha') RETURNING id") { it.getObject(1) as UUID }!!
            biz = one("INSERT INTO businesses(name, created_by) VALUES ('Spice Route', ?) RETURNING id", ownerAcc) { it.getObject(1) as UUID }!!
            update("INSERT INTO business_members(business_id, account_id, role) VALUES (?, ?, 'OWNER')", biz, ownerAcc)
            outlet = newOutlet("MG Road"); outlet2 = newOutlet("Indiranagar")
        }
        val me = Me(ownerAcc, "9876500001", "Asha", admin = false)
        owner = go { Who.web(app.db, app.tenancy, me, outlet, "test") }
        owner2 = go { Who.web(app.db, app.tenancy, me, outlet2, "test") }
        val c = onDevice(outlet, Role.CASHIER, "Ravi", "COUNTER"); cashier = c.second; counterDev = c.first
        waiter = onDevice(outlet, Role.WAITER, "Raju", "WAITER").second
        helperDev = onDevice(outlet, Role.CASHIER, "PC", "PRINTER").first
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

    private fun onDevice(o: UUID, role: Role, name: String, kind: String): Pair<UUID, Who> {
        val label = "D${++devNo}"
        val (d, s) = sys {
            val d = one("INSERT INTO devices(outlet_id, token_hash, name, kind, label) VALUES (?, ?, ?, ?, ?) RETURNING id", o, UUID.randomUUID().toString(), name, kind, label) { it.getObject(1) as UUID }!!
            d to one("INSERT INTO staff(business_id, name, role) VALUES (?, ?, ?) RETURNING id", biz, name, role.name) { it.getObject(1) as UUID }!!
        }
        return d to Who.OnDevice(StaffCtx(Dev(d, o, biz, kind, label, name), s, name, role, ownerOnlyVoid = true, ip = "test"))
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

    private fun sell(o: UUID, item: UUID) = sys { sellItems(o, biz, listOf(item))[item]!! }

    private fun basicMenu(): Triple<UUID, UUID, UUID> {
        val k = go { setup.saveKitchen(owner, null, "Main Kitchen") }
        val cat = go { setup.saveCategory(owner, null, "Starters", "स्टार्टर", k) }
        val item = go { setup.saveItem(owner, ItemIn(code = "p1", name = " Paneer  Tikka ", categoryId = cat, prices = Prices(20000), taxBps = 500)) }
        return Triple(k, cat, item)
    }

    @Test fun theMenuIsSharedAndEachOutletCanChangeItsOwnPrices() {
        val (k, _, item) = basicMenu()
        val bar = go { setup.saveKitchen(owner, null, "Bar") }
        go { setup.setOutletItem(owner2, ItemOverrideIn(item, prices = PriceOverride(dineIn = 25000), taxBps = 1200, kitchenId = bar)) }

        val here = sell(outlet, item); val there = sell(outlet2, item)
        assertEquals("Paneer Tikka", here.name); assertEquals("P1", here.code)
        assertEquals(20000, here.prices.forType("DINE_IN")); assertEquals(500, here.taxBps); assertEquals(k, here.kitchenId)
        assertEquals(25000, there.prices.forType("DINE_IN")); assertEquals(1200, there.taxBps); assertEquals(bar, there.kitchenId)
        assertEquals("takeaway falls back to the outlet's dine-in price", 25000, there.prices.forType("TAKEAWAY"))

        go { setup.setOutletItem(owner2, ItemOverrideIn(item, hidden = true)) }
        assertFalse("hidden at this outlet", sell(outlet2, item).listed)
        assertTrue(sell(outlet, item).listed)
        assertEquals("clearing the override brings back the menu price", 20000, sell(outlet2, item).prices.forType("DINE_IN"))

        // the counter marks it out of stock during service; a waiter may not
        go { setup.setAvailable(cashier, item, false) }
        assertFalse(sell(outlet, item).available)
        assertTrue("only at this outlet", sell(outlet2, item).available)
        assertDenied { setup.setAvailable(waiter, item, true) }

        val menu = go { setup.menu(owner2) }
        val row = menu.items.single()
        assertTrue(row.hidden); assertNull(row.priceOverride.dineIn)
    }

    @Test fun menuRulesHold() {
        val (_, cat, item) = basicMenu()
        assertRule("already used by Paneer Tikka") { setup.saveItem(owner, ItemIn(code = "P1", name = "X", categoryId = cat, prices = Prices(100))) }
        // switched-off items keep their code
        go { setup.saveItem(owner, ItemIn(id = item, code = "P1", name = "Paneer Tikka", categoryId = cat, prices = Prices(20000), active = false)) }
        assertRule("already used") { setup.saveItem(owner, ItemIn(code = "p1", name = "X", categoryId = cat, prices = Prices(100))) }
        assertRule("1–20 letters") { setup.saveItem(owner, ItemIn(code = "A B", name = "X", categoryId = cat, prices = Prices(100))) }
        assertRule("valid price") { setup.saveItem(owner, ItemIn(code = "X1", name = "X", categoryId = cat, prices = Prices(0))) }
        assertRule("online price") { setup.saveItem(owner, ItemIn(code = "X1", name = "X", categoryId = cat, prices = Prices(100, swiggy = 0))) }
        assertRule("GST must be") { setup.saveItem(owner, ItemIn(code = "X1", name = "X", categoryId = cat, prices = Prices(100), taxBps = 3000)) }
        assertRule("Choose a category") { setup.saveItem(owner, ItemIn(code = "X1", name = "X", categoryId = UUID.randomUUID(), prices = Prices(100))) }
        assertRule("already exists") { setup.saveCategory(owner, null, " starters ") }
        assertDenied { setup.saveItem(cashier, ItemIn(code = "X1", name = "X", categoryId = cat, prices = Prices(100))) }

        val g = go { setup.saveAddonGroup(owner, AddonGroupIn(name = "Toppings", minSelect = 0, maxSelect = 2)) }
        assertRule("Minimum must be") { setup.saveAddonGroup(owner, AddonGroupIn(name = "Bad", minSelect = 3, maxSelect = 2)) }
        go { setup.saveAddon(owner, AddonIn(groupId = g, name = "Cheese", price = 3000)) }
        go { setup.setItemGroups(owner, item, listOf(g, g)) }
        assertEquals(listOf(g), go { setup.menu(owner) }.items.single().addonGroupIds)
        assertRule("Group not found") { setup.setItemGroups(owner, item, listOf(UUID.randomUUID())) }

        go { setup.saveVariant(owner, VariantIn(itemId = item, name = "Half", prices = Prices(12000))) }
        assertRule("already has a size called half") { setup.saveVariant(owner, VariantIn(itemId = item, name = "half", prices = Prices(12000))) }
    }

    @Test fun printersAreCheckedAndMappedToKitchens() {
        val (k, _, _) = basicMenu()
        assertRule("valid IP") { setup.savePrinter(owner, PrinterIn(name = "Kitchen", connection = "NETWORK", address = "192.168.1")) }
        assertRule("58 mm or 80 mm") { setup.savePrinter(owner, PrinterIn(name = "Kitchen", connection = "NETWORK", address = "192.168.1.50", paperMm = 76)) }
        assertRule("print helper") { setup.savePrinter(owner, PrinterIn(name = "USB", connection = "WINDOWS", address = "TVS RP3160", stationDeviceId = counterDev)) }
        val kot = go { setup.savePrinter(owner, PrinterIn(name = "Kitchen", connection = "NETWORK", address = "192.168.1.50", stationDeviceId = counterDev)) }
        val b1 = go { setup.savePrinter(owner, PrinterIn(name = "Counter USB", connection = "WINDOWS", address = "TVS RP3160 Gold", stationDeviceId = helperDev, isBillPrinter = true, paperMm = 58)) }
        val b2 = go { setup.savePrinter(owner, PrinterIn(name = "Counter BT", connection = "BLUETOOTH", address = "aa:bb:cc:dd:ee:ff", isBillPrinter = true)) }
        val list = go { setup.printers(owner) }
        assertEquals("one bill printer per outlet", listOf(b2), list.filter { it.isBillPrinter }.map { it.id })
        assertEquals("AA:BB:CC:DD:EE:FF", list.single { it.id == b2 }.address)
        assertEquals("PC", list.single { it.id == b1 }.stationName)

        assertRule("Print the KOT or show it") { setup.setOutletKitchen(owner, k, kot, printKot = false, showOnScreen = false) }
        go { setup.setOutletKitchen(owner, k, kot, printKot = true, showOnScreen = true) }
        assertEquals(kot, go { setup.menu(owner) }.kitchens.single().printerId)
        assertRule("Printer not found") { setup.setOutletKitchen(owner2, k, kot, printKot = true, showOnScreen = true) }
        // switching the printer off unmaps it, so KOTs do not wait for a printer that is gone
        go { setup.savePrinter(owner, PrinterIn(id = kot, name = "Kitchen", connection = "NETWORK", address = "192.168.1.50", active = false)) }
        assertNull(go { setup.menu(owner) }.kitchens.single().printerId)
    }

    @Test fun theFloorKeepsRunningTablesSafe() {
        val hall = go { setup.saveArea(owner, null, "Hall") }
        assertEquals(10, go { setup.addTables(owner, hall, "T", 1, 10) })
        assertRule("already exist: T5, T6") { setup.addTables(owner, hall, "t", 5, 2) }
        assertRule("Table T3 already exists") { setup.saveTable(owner, TableIn(areaId = hall, name = "t3")) }
        val t1 = go { setup.floor(owner) }.second.single { it.name == "T1" }.id
        sys {
            val staff = one("SELECT id FROM staff LIMIT 1") { it.getObject(1) as UUID }!!
            val wp = one("INSERT INTO work_periods(outlet_id, opened_by, opening_cash) VALUES (?, ?, 0) RETURNING id", outlet, staff) { it.getObject(1) as UUID }!!
            update("INSERT INTO orders(outlet_id, order_no, type, table_id, work_period_id) VALUES (?, 1, 'DINE_IN', ?, ?)", outlet, t1, wp)
        }
        assertRule("running order") { setup.saveTable(owner, TableIn(id = t1, areaId = hall, name = "T1", active = false)) }
        assertRule("running order") { setup.saveArea(owner, hall, "Hall", active = false) }
        val garden = go { setup.saveArea(owner, null, "Garden") }
        go { setup.addTables(owner, garden, "G", 1, 3) }
        go { setup.saveArea(owner, garden, "Garden", active = false) }
        assertEquals("the area's tables go with it", 10, go { setup.floor(owner) }.second.count { it.active })
        assertEquals("the other outlet has its own floor", 0, go { setup.floor(owner2) }.second.size)
        assertRule("Choose an area") { setup.saveTable(owner2, TableIn(areaId = hall, name = "X1")) }
        assertRule("valid 10-digit") { setup.saveRider(owner, null, "Sonu", "12345") }
        go { setup.saveRider(owner, null, "Sonu", "9123456780") }
    }

    @Test fun menuCsvIsCheckedThenSavedWhole() {
        go { setup.saveItem(owner, ItemIn(code = "OLD", name = "Old", categoryId = go { setup.saveCategory(owner, null, "Misc") }, prices = Prices(100))) }
        val csv = "code,name,hindi_name,category,veg,price,takeaway,delivery,swiggy,zomato,gst,track\n" +
            "1,Masala Dosa,मसाला डोसा,South Indian,Y,120,,,140,145,5,N\n" +
            "2,\"Idli, 2 pc\",,South Indian,Y,60\n" +
            "3,Chicken Roll,,Rolls,N,abc\n" +
            "old,Dup,,Misc,Y,10\n"
        val check = go { setup.importMenu(owner, csv, apply = false) }
        assertEquals(listOf("Invalid price", "Code already exists (Old)"), check.errors.map { it.error })
        assertEquals(1, go { setup.menu(owner) }.items.size)
        assertEquals("rows with errors are never saved", 0, go { setup.importMenu(owner, csv, apply = true) }.added)

        val ok = go { setup.importMenu(owner, csv.lines().take(3).joinToString("\n"), apply = true) }
        assertEquals(2, ok.added)
        val m = go { setup.menu(owner) }
        val dosa = m.items.single { it.code == "1" }
        assertEquals(12000, dosa.prices.dineIn); assertEquals(14000L, dosa.prices.swiggy); assertEquals(500, dosa.taxBps)
        assertEquals("Idli, 2 pc", m.items.single { it.code == "2" }.name)
        assertEquals(listOf("Misc", "South Indian"), m.categories.map { it.name }.sorted())
        assertDenied { setup.importMenu(cashier, csv, apply = false) }
    }

    @Test fun theSampleMenuGetsANewRestaurantStarted() {
        go { setup.seedSample(owner, withMenu = true, tables = 8) }
        val m = go { setup.menu(owner) }
        assertEquals(22, m.items.size); assertEquals(6, m.categories.size); assertEquals(3, m.kitchens.size)
        assertEquals(8, go { setup.floor(owner) }.second.size)
        assertRule("already has a menu") { setup.seedSample(owner2, withMenu = true, tables = 4) }
        go { setup.seedSample(owner2, withMenu = false, tables = 4) }
        assertEquals(4, go { setup.floor(owner2) }.second.size)
        assertEquals("kitchens are shared, not duplicated", 3, go { setup.menu(owner2) }.kitchens.size)
    }
}
