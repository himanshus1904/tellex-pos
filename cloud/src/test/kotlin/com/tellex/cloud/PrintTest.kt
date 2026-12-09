package com.tellex.cloud

import com.tellex.cloud.pos.ItemIn
import com.tellex.cloud.pos.Line
import com.tellex.cloud.pos.PayIn
import com.tellex.cloud.pos.PrintJobs
import com.tellex.cloud.pos.PrinterIn
import com.tellex.cloud.pos.Prices
import com.tellex.cloud.pos.Render
import com.tellex.cloud.pos.TableIn
import com.tellex.cloud.pos.Who
import com.tellex.pos.core.Block
import com.tellex.pos.core.PosError
import com.tellex.pos.core.ReceiptDoc
import com.tellex.pos.core.Role
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.postgresql.PGConnection
import java.sql.DriverManager
import java.util.Base64
import java.util.UUID

/** Print jobs (enqueue in the business transaction, claim with a lease, done, retry), cloud rendering, live pings, screens. */
class PrintTest {
    private lateinit var app: CloudApp
    private lateinit var biz: UUID; private lateinit var outlet: UUID; private lateinit var ownerAcc: UUID
    private lateinit var owner: Who.OnWeb; private lateinit var cashier: Who.OnDevice; private lateinit var waiter: Who.OnDevice
    private lateinit var counter: Dev; private lateinit var helper: Dev
    private lateinit var kitchen: UUID; private lateinit var item: UUID; private lateinit var table: UUID
    private var devNo = 0

    @Before fun setUp() {
        PosTest.db()
        assumeDb(PosTest.available, "PostgreSQL not available at ${PosTest.url}")
        DriverManager.getConnection(PosTest.url, PosTest.user, PosTest.pass).use { c -> c.createStatement().use { it.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;") } }
        app = CloudApp(CloudConfig(PosTest.url, PosTest.user, PosTest.pass, env = "test", pepper = PosTest.PEPPER))
        app.db.migrate()
        sys {
            ownerAcc = one("INSERT INTO accounts(phone, name) VALUES ('9876500001', 'Asha') RETURNING id") { it.getObject(1) as UUID }!!
            biz = one("INSERT INTO businesses(name, created_by) VALUES ('Spice Route', ?) RETURNING id", ownerAcc) { it.getObject(1) as UUID }!!
            update("INSERT INTO business_members(business_id, account_id, role) VALUES (?, ?, 'OWNER')", biz, ownerAcc)
            outlet = one("INSERT INTO outlets(name, created_by, business_id) VALUES ('MG Road', ?, ?) RETURNING id", ownerAcc, biz) { it.getObject(1) as UUID }!!
            update("INSERT INTO outlet_settings(outlet_id) VALUES (?)", outlet)
            update("INSERT INTO outlet_members(outlet_id, account_id, role) VALUES (?, ?, 'OWNER')", outlet, ownerAcc)
        }
        owner = go { Who.web(app.db, app.tenancy, Me(ownerAcc, "9876500001", "Asha", admin = false), outlet, "test") }
        onDevice(Role.CASHIER, "Ravi", "COUNTER").let { counter = it.first; cashier = it.second }
        waiter = onDevice(Role.WAITER, "Raju", "WAITER").second
        helper = onDevice(Role.CASHIER, "Billing PC", "PRINTER").first

        val s = app.pos.setup
        kitchen = go { s.saveKitchen(owner, null, "Main Kitchen") }
        val cat = go { s.saveCategory(owner, null, "Starters", "स्टार्टर", kitchen) }
        item = go { s.saveItem(owner, ItemIn(code = "P1", name = "Paneer Tikka", nameHi = "पनीर टिक्का", categoryId = cat, prices = Prices(20000), taxBps = 500)) }
        val area = go { s.saveArea(owner, null, "Hall") }
        table = go { s.saveTable(owner, TableIn(areaId = area, name = "T1")) }
        go { app.pos.day.open(cashier.c, 0) }
    }

    @After fun tearDown() { if (::app.isInitialized) app.db.close() }

    private fun <T> sys(block: Tx.() -> T): T = runBlocking { app.db.tx(Scope.SYSTEM, block) }
    private fun <T> go(block: suspend () -> T): T = runBlocking { block() }

    private fun onDevice(role: Role, name: String, kind: String): Pair<Dev, Who.OnDevice> {
        val label = "D${++devNo}"
        val (d, s) = sys {
            val d = one("INSERT INTO devices(outlet_id, token_hash, name, kind, label) VALUES (?, ?, ?, ?, ?) RETURNING id", outlet, UUID.randomUUID().toString(), name, kind, label) { it.getObject(1) as UUID }!!
            d to one("INSERT INTO staff(business_id, name, role) VALUES (?, ?, ?) RETURNING id", biz, name, role.name) { it.getObject(1) as UUID }!!
        }
        val dev = Dev(d, outlet, biz, kind, label, name)
        return dev to Who.OnDevice(StaffCtx(dev, s, name, role, ownerOnlyVoid = true, ip = "test"))
    }

    private fun kitchenPrinter(station: UUID?): UUID {
        val p = go { app.pos.setup.savePrinter(owner, PrinterIn(name = "Kitchen", connection = "WINDOWS", address = "EPSON TM-T82", stationDeviceId = station)) }
        go { app.pos.setup.setOutletKitchen(owner, kitchen, p, printKot = true, showOnScreen = true) }
        return p
    }

    private var req = 0
    private fun kot(by: Who.OnDevice = waiter, qty: Int = 2) =
        go { app.pos.orders.submit(by.c, "DINE_IN", table, null, listOf(Line(item, qty)), "req-${++req}-${UUID.randomUUID()}") }

    private data class Job(val id: UUID, val kind: String, val status: String, val station: UUID?, val error: String, val refId: UUID?)
    private fun jobs(): List<Job> = sys {
        query("SELECT id, kind, status, station_device_id, error, ref_id FROM print_jobs WHERE outlet_id = ? ORDER BY created_at, kind", outlet) {
            Job(it.uuid("id")!!, it.getString("kind"), it.getString("status"), it.uuid("station_device_id"), it.getString("error"), it.uuid("ref_id"))
        }
    }

    private fun fails(block: suspend () -> Unit): Throwable {
        try { runBlocking { block() } } catch (e: Throwable) { return e }
        fail("should have been refused"); throw IllegalStateException()
    }

    @Test fun aKotIsPrintedOnceByItsStationAndAReclaimIsMarkedReprint() {
        kitchenPrinter(helper.id)
        val sent = kot()
        val job = jobs().single()
        assertEquals("KOT", job.kind); assertEquals("WAITING", job.status); assertEquals(helper.id, job.station); assertEquals(sent.kotIds.single(), job.refId)

        // a double-tapped submit (same request id) makes no second KOT and no second print job
        val id = "same-${UUID.randomUUID()}"
        go { app.pos.orders.submit(waiter.c, "DINE_IN", table, sent.orderId, listOf(Line(item, 1)), id) }
        go { app.pos.orders.submit(waiter.c, "DINE_IN", table, sent.orderId, listOf(Line(item, 1)), id) }
        assertEquals(2, jobs().size)

        assertTrue("another station sees nothing", go { app.pos.print.claim(counter) }.isEmpty())
        val got = go { app.pos.print.claim(helper) }
        assertEquals(2, got.size)
        val first = got.first { it.id == job.id.toString() }
        assertFalse(first.again); assertEquals("EPSON TM-T82", first.address); assertEquals("WINDOWS", first.connection); assertEquals(80, first.paperMm)
        val bytes = Base64.getDecoder().decode(first.escpos)
        assertTrue("starts with ESC @", bytes[0] == 0x1B.toByte() && bytes[1] == '@'.code.toByte())
        assertTrue("prints a raster image", bytes.indices.any { bytes[it] == 0x1D.toByte() && bytes.getOrNull(it + 1) == 'v'.code.toByte() })
        assertTrue("claimed jobs are not handed out twice while leased", go { app.pos.print.claim(helper) }.isEmpty())

        // only the station that has it may report it
        go { app.pos.print.done(counter, job.id, true, "") }
        assertEquals("PRINTING", jobs().first { it.id == job.id }.status)
        go { app.pos.print.done(helper, job.id, true, "") }
        assertEquals("PRINTED", jobs().first { it.id == job.id }.status)
        go { app.pos.print.done(helper, job.id, false, "late report") }
        assertEquals("a late report changes nothing", "PRINTED", jobs().first { it.id == job.id }.status)

        // the station went away mid-print: after the lease, the job is handed out again, marked as a reprint
        val other = jobs().first { it.id != job.id }.id
        sys { update("UPDATE print_jobs SET lease_until = now() - interval '1 second' WHERE id = ?", other) }
        val again = go { app.pos.print.claim(helper) }.single()
        assertTrue(again.again)
        val banner = again.doc.blocks.first() as Block.Text
        assertTrue(banner.text.startsWith("REPRINT"))
        go { app.pos.print.done(helper, other, false, "Paper out") }
        val failed = go { app.pos.print.problems(cashier) }.single()
        assertEquals("FAILED", failed.status); assertEquals("Paper out", failed.error)

        // fixed the paper: send it again
        go { app.pos.print.retry(waiter, other) }
        assertEquals("WAITING", jobs().first { it.id == other }.status)
        assertTrue(go { app.pos.print.problems(cashier) }.isEmpty())
    }

    @Test fun withoutAPrinterOrStationTheSenderIsToldAndCanRetryAfterSetup() {
        kot()
        val j = jobs().single()
        assertEquals("NO_PRINTER", j.status); assertTrue(j.error.contains("No printer"))
        assertEquals("the waiter's phone sees it", "NO_PRINTER", go { app.pos.print.status(waiter, listOf(j.refId!!)) }.single().status)

        val p = kitchenPrinter(null)
        kot()
        val j2 = jobs().last()
        assertEquals("NO_PRINTER", j2.status); assertTrue(j2.error.contains("print station"))
        val e = fails { app.pos.print.retry(waiter, j2.id) }
        assertTrue(e is PosError && e.msg.en.contains("print station"))

        go { app.pos.setup.savePrinter(owner, PrinterIn(id = p, name = "Kitchen", connection = "WINDOWS", address = "EPSON TM-T82", stationDeviceId = helper.id)) }
        go { app.pos.print.retry(waiter, j.id) }
        go { app.pos.print.retry(waiter, j2.id) }
        assertEquals(2, go { app.pos.print.claim(helper) }.size)

        // a waiting job nobody picked up for 20 s shows as late ("printer offline")
        kot()
        val j3 = jobs().last()
        assertTrue(go { app.pos.print.problems(cashier) }.isEmpty())
        sys { update("UPDATE print_jobs SET created_at = now() - interval '30 seconds' WHERE id = ?", j3.id) }
        assertTrue(go { app.pos.print.problems(cashier) }.single().late)
        go { app.pos.print.cancel(cashier, j3.id) }
        assertEquals("CANCELLED", jobs().first { it.id == j3.id }.status)
    }

    @Test fun stationsAndPermissionsAreChecked() {
        kitchenPrinter(helper.id)
        val waiterDev = sys { one("SELECT id FROM devices WHERE kind = 'WAITER'") { it.uuid("id")!! }!! }
        val e = fails { app.pos.print.claim(Dev(waiterDev, outlet, biz, "WAITER", "D2", "Raju")) }
        assertTrue(e is ApiError && e.code == "FORBIDDEN")

        // the kitchen section is set to screen only: no print job
        go { app.pos.setup.setOutletKitchen(owner, kitchen, null, printKot = false, showOnScreen = true) }
        val sent = kot()
        assertTrue(jobs().isEmpty())
        assertEquals("the kitchen screen still shows it", sent.kotIds.single(), go { app.pos.screens.kitchen(counter.scope, outlet, null) }.tickets.single().id)

        // printers can be tested from the website; a waiter may not resend a bill
        go { app.pos.setup.savePrinter(owner, PrinterIn(name = "Counter", connection = "NETWORK", address = "192.168.1.51", stationDeviceId = counter.id, isBillPrinter = true)) }
        val bill = go { app.pos.billing.createBill(cashier.c, listOf(sent.orderId), null, "", null) }
        val billJob = jobs().single { it.kind == "BILL" }
        assertEquals(bill, billJob.refId); assertEquals(counter.id, billJob.station)
        go { app.pos.print.claim(counter) }; go { app.pos.print.done(counter, billJob.id, false, "jam") }
        assertTrue(fails { app.pos.print.retry(waiter, billJob.id) } is ApiError)
        go { app.pos.print.retry(cashier, billJob.id) }
    }

    @Test fun thePrintHelperReportsItsComputersPrinters() {
        go { app.pos.print.reportPrinters(helper, listOf("EPSON TM-T82", " EPSON TM-T82 ", "Microsoft Print to PDF", "bad\u0007name", "x".repeat(121), "")) }
        val me = Me(ownerAcc, "9876500001", "Asha", admin = false)
        val row = go { app.devices.list(me, outlet) }.single { it.id == helper.id.toString() }
        assertEquals(listOf("EPSON TM-T82", "Microsoft Print to PDF"), row.printers)
        // only the print helper reports printers; a counter is refused
        assertTrue(fails { app.pos.print.reportPrinters(counter, listOf("X")) } is ApiError)
        // a later list replaces the earlier one
        go { app.pos.print.reportPrinters(helper, listOf("TVS RP3160")) }
        assertEquals(listOf("TVS RP3160"), go { app.devices.list(me, outlet) }.single { it.id == helper.id.toString() }.printers)
    }

    @Test fun payingABillAndClosingTheDayPrintOnTheBillPrinter() {
        go { app.pos.setup.savePrinter(owner, PrinterIn(name = "Counter", connection = "BLUETOOTH", address = "00:11:22:33:44:55", paperMm = 58, stationDeviceId = counter.id, isBillPrinter = true)) }
        val sent = kot(cashier, 1)
        assertEquals("no kitchen printer: the KOT goes to the bill printer", counter.id, jobs().single().station)
        go { app.pos.billing.billAndSettle(cashier.c, listOf(sent.orderId), null, "", listOf(PayIn("CASH", 21000)), "pay-${UUID.randomUUID()}", null, null) }
        assertTrue(jobs().any { it.kind == "BILL" })
        go { app.pos.day.close(cashier.c, 21000, "") }
        assertTrue(jobs().any { it.kind == "REPORT" })
        val claimed = go { app.pos.print.claim(counter) }
        assertEquals(setOf("KOT", "BILL", "REPORT"), claimed.map { it.kind }.toSet())
        assertTrue(claimed.all { it.paperMm == 58 && it.connection == "BLUETOOTH" })
        val bill = claimed.single { it.kind == "BILL" }
        assertTrue("the bill has the total", bill.doc.blocks.any { it is Block.LeftRight && it.right.contains("210") })
    }

    @Test fun hindiAndEnglishRenderToPrinterBytes() {
        val doc = ReceiptDoc(listOf(
            Block.Text("Spice Route", 2, true, 1), Block.Text("पनीर टिक्का x 2", 1), Block.LeftRight("Paneer Tikka / पनीर", "₹420.00"),
            Block.Divider(), Block.Qr("upi://pay?pa=test@upi&am=420.00"), Block.Feed(2),
        ))
        for (mm in listOf(58, 80)) {
            val img = Render.render(doc, Render.widthPx(mm))
            assertEquals(Render.widthPx(mm), img.width)
            assertTrue(img.height > 200)
            // the Devanagari line actually puts ink on paper (font loaded, not empty boxes skipped)
            var ink = 0
            for (y in 0 until img.height) for (x in 0 until img.width) if (img.getRGB(x, y) and 0xFFFFFF < 0x808080) ink++
            assertTrue(ink > 1000)
            val bytes = Render.escPos(doc, mm)
            assertTrue(bytes.size > Render.widthPx(mm) / 8 * 100)
        }
    }

    @Test fun businessEventsPingLiveScreensOnlyAfterCommit() {
        DriverManager.getConnection(PosTest.url, PosTest.user, PosTest.pass).use { c ->
            c.createStatement().use { it.execute("LISTEN tellex_live") }
            val pg = c.unwrap(PGConnection::class.java)
            pg.getNotifications(10)
            kot()
            val got = generateSequence { pg.getNotifications(2000)?.takeIf { it.isNotEmpty() } }.take(5).flatMap { it.asSequence() }.map { it.parameter }.toList()
            assertTrue(got.toString(), got.any { it.startsWith("$outlet|") && it.contains("kitchen") && it.contains("floor") })

            // a refused action rolls back, and so does its ping
            pg.getNotifications(10)
            fails { app.pos.orders.submit(waiter.c, "DINE_IN", table, null, listOf(Line(UUID.randomUUID(), 1)), "bad-${UUID.randomUUID()}") }
            assertTrue((pg.getNotifications(500) ?: emptyArray()).isEmpty())
        }

        val hub = LiveHub()
        val here = LiveHub.Session(outlet, counter.id, null); val there = LiveHub.Session(UUID.randomUUID(), null, null)
        hub.add(here); hub.add(there)
        hub.onNotify("$outlet|kitchen,floor")
        hub.onNotify("not-a-uuid|x")
        assertTrue(here.out.tryReceive().getOrNull()!!.contains("kitchen"))
        assertTrue(there.out.tryReceive().isFailure)
        hub.closeDevice(counter.id)
        assertEquals("a revoked device is disconnected", 0, hub.connected(outlet))
    }

    @Test fun screensShowTheFloorTheOrderAndTheKitchen() {
        val sent = kot(qty = 3)
        val floor = go { app.pos.screens.floor(waiter) }
        assertEquals("Hall", floor.areas.single().name); assertTrue(floor.dayOpen)
        val t = floor.tables.single()
        assertEquals("T1", t.name); assertEquals(sent.orderId, t.order!!.id); assertEquals(60000, t.order!!.amount)
        val order = go { app.pos.screens.order(cashier, sent.orderId) }
        assertEquals(3, order.items.single().qty); assertEquals(20000, order.items.single().unitPrice); assertEquals(1, order.kots.size)
        val q = go { app.pos.screens.kitchen(counter.scope, outlet, kitchen) }
        assertEquals("पनीर टिक्का", q.tickets.single().items.single().nameHi)
        val menu = go { app.pos.screens.sellMenu(counter.scope, outlet, biz) }
        assertEquals(item, menu.items.single().id)
        assertTrue("menu version moves when the menu changes", menu.version > 0)
    }
}
