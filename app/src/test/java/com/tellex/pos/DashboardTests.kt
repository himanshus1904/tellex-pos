package com.tellex.pos

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.tellex.pos.cloudproto.DashMath
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.OrderType
import com.tellex.pos.data.db.PayMode
import com.tellex.pos.data.repo.DashboardRepository
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DashboardRepoTest {
    private lateinit var e: Env
    private lateinit var dash: DashboardRepository
    @Before fun setUp() { e = Env(); e.start(); dash = DashboardRepository(e.db, e.day) }
    @After fun tearDown() = e.close()

    private suspend fun order(vararg lines: Pair<com.tellex.pos.data.db.MenuItem, Int>): Long {
        val oid = e.orders.createOrder(OrderType.TAKEAWAY, null)
        lines.forEach { (it, q) -> e.orders.addItem(oid, it, q) }
        e.orders.sendKot(oid, UUID.randomUUID().toString())
        return oid
    }

    @Test fun dashboardAgreesWithDaySummaryAndBreaksDownTheDay() = runBlocking {
        val dal = e.item("1", 120_00, "Dal"); val roti = e.item("2", 20_00, "Roti")
        e.pay(order(dal to 1, roti to 4), PayMode.CASH)
        e.pay(order(dal to 2), PayMode.UPI)
        val running = order(roti to 3, dal to 1)
        val dalLine = e.db.orders().items(running).first { it.name == "Dal" }
        e.orders.cancelSentItem(dalLine.id, 1, "Customer changed mind", null)

        val d = dash.build()
        val wp = e.db.workPeriods().current()!!
        val s = e.day.summary(wp)
        assertTrue(d.dayOpen); assertEquals("wp:${wp.id}", d.periodId); assertEquals("Today (open)", d.periodLabel)
        assertEquals(s.netTotal, d.net); assertEquals(2L, d.bills); assertEquals(s.tax, d.tax); assertEquals(s.netTotal - s.tax, d.netAfterTax)
        assertEquals(DashMath.avg(s.netTotal, 2), d.avg)

        // payments: cash first, both modes, amounts add up to net
        assertEquals(listOf("CASH", "UPI"), d.byMode.map { it.key })
        assertEquals(d.net, d.byMode.sumOf { it.amount })
        val cash = d.byMode.first { it.key == "CASH" }.amount
        assertEquals(cash, d.cashSales)
        assertEquals(s.expectedCash, d.expectedCash)
        assertEquals(d.expectedCash, d.openingCash + d.cashSales + d.otherCash - d.cashOut)

        // top items by qty: Roti (4) before Dal (3); the running order is not billed yet
        assertEquals(listOf("Roti", "Dal"), d.topItems.map { it.name })
        assertEquals(4L, d.topItems[0].qty); assertEquals(3L, d.topItems[1].qty); assertEquals(360_00L, d.topItems[1].amount)

        // cancelled log and tile
        assertEquals(1, d.cancelLog.size)
        assertEquals("Dal", d.cancelLog[0].item); assertEquals(120_00L, d.cancelLog[0].value); assertEquals("Customer changed mind", d.cancelLog[0].reason)
        assertEquals("Owner", d.cancelLog[0].by); assertEquals("Takeaway", d.cancelLog[0].table)
        assertEquals(1L, d.cancelledItems); assertEquals(120_00L, d.cancelledValue)

        // running floor: one open order worth 3 rotis
        assertEquals(1, d.runningOrders); assertEquals(60_00L, d.runningValue)

        // hourly and channels
        assertEquals(2L, d.hourly.sumOf { it.bills }); assertEquals(d.net, d.hourly.sumOf { it.sales })
        assertTrue(d.hourly.any { it.peak })
        assertEquals(listOf("TAKEAWAY"), d.channelMix.map { it.key })
        assertEquals(500, d.discountCapBps); assertEquals(0L, d.avgTarget)
        assertNull(d.compareNet)
    }

    @Test fun comparesWithThePreviousDayAtTheSameTime() = runBlocking {
        val dal = e.item("1", 100_00, "Dal")
        e.pay(order(dal to 1), PayMode.CASH)
        val first = e.db.workPeriods().current()!!
        e.day.closeDay(e.day.summary(first).expectedCash, "")
        e.day.openDay(0)
        e.pay(order(dal to 2), PayMode.CARD)

        // an hour into the new day: yesterday's bill (made seconds after opening) counts
        dash.clock = { System.currentTimeMillis() + 3_600_000 }
        val d = dash.build()
        assertEquals(e.day.summary(first).netTotal, d.compareNet)
        assertEquals("vs previous day, same time", d.compareLabel)

        // the closed day can be picked; it has no running floor and is compared with nothing
        val old = dash.build("wp:${first.id}")
        assertFalse(old.dayOpen); assertEquals(0, old.runningOrders); assertNull(old.compareNet)
        assertEquals(2, old.periods.size)

        // unknown / malformed ids fall back to the open day instead of failing
        assertEquals(d.periodId, dash.build("wp:999999").periodId)
        assertEquals(d.periodId, dash.build("garbage").periodId)
    }

    @Test fun targetsComeFromSettingsAndAreValidated() = runBlocking {
        val settings = com.tellex.pos.data.repo.SettingsRepository(e.db, e.auth, e.audit)
        val p = e.db.settings().pos() ?: com.tellex.pos.data.db.PosSettings()
        settings.savePos(p.copy(avgBillTarget = 450_00, discountCapBps = 300))
        val d = dash.build()
        assertEquals(450_00L, d.avgTarget); assertEquals(300, d.discountCapBps)
        for (bad in listOf(p.copy(avgBillTarget = -1), p.copy(discountCapBps = 10001))) {
            try { settings.savePos(bad); org.junit.Assert.fail("expected an error") } catch (_: com.tellex.pos.core.PosError) {}
        }
    }

    @Test fun mathHelpers() {
        val h = DashMath.hours(mapOf(11 to (10L to 1L), 13 to (50L to 2L), 18 to (70L to 3L), 20 to (5L to 1L)))
        assertEquals((11..20).toList(), h.map { it.hour })
        assertEquals(setOf(13, 18), h.filter { it.peak }.map { it.hour }.toSet())
        assertEquals(0L, h.first { it.hour == 12 }.sales)
        assertEquals(listOf("TAKEAWAY", "SWIGGY"), DashMath.channels(mapOf("SWIGGY" to (90L to 1L), "TAKEAWAY" to (10L to 1L))).map { it.key })
        assertEquals("5% slab", DashMath.slabLabel(setOf(500)))
        assertEquals(0, DashMath.pctBps(5, 0))
        assertEquals(0L, DashMath.avg(100, 0))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class Migration5To6Test {
    @get:Rule val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), AppDatabase::class.java, emptyList(), FrameworkSQLiteOpenHelperFactory())

    /** Inserts a row with every NOT NULL column filled from the v5 schema file, so the test tracks the real schema. */
    private fun insertV5(db: androidx.sqlite.db.SupportSQLiteDatabase, table: String) {
        val schema = Json.parseToJsonElement(File("schemas/com.tellex.pos.data.db.AppDatabase/5.json").readText())
        val entity = schema.jsonObject["database"]!!.jsonObject["entities"]!!.jsonArray.map { it.jsonObject }.first { it["tableName"]!!.jsonPrimitive.content == table }
        val cols = entity["fields"]!!.jsonArray.map { it.jsonObject }.filter { it["notNull"]?.jsonPrimitive?.boolean == true }
        val names = cols.map { it["columnName"]!!.jsonPrimitive.content }
        val values = cols.map { if (it["columnName"]!!.jsonPrimitive.content == "id") "1" else if (it["affinity"]!!.jsonPrimitive.content == "TEXT") "''" else "0" }
        db.execSQL("INSERT INTO $table(${names.joinToString()}) VALUES (${values.joinToString()})")
    }

    @Test fun v5SettingsGetDashboardDefaults() {
        val name = "migration-5-6"
        helper.createDatabase(name, 5).apply { insertV5(this, "pos_settings"); insertV5(this, "sync_state"); close() }
        val db = helper.runMigrationsAndValidate(name, 6, true)
        db.query("SELECT avgBillTarget, discountCapBps FROM pos_settings WHERE id = 1").use { c -> c.moveToFirst(); assertEquals(0L, c.getLong(0)); assertEquals(500, c.getInt(1)) }
        db.query("SELECT addons FROM sync_state WHERE id = 1").use { c -> c.moveToFirst(); assertEquals("", c.getString(0)) }
    }
}
