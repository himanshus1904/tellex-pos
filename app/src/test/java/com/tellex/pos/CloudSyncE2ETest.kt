package com.tellex.pos

import com.tellex.cloud.CloudApp
import com.tellex.cloud.CloudConfig
import com.tellex.cloud.Scope
import com.tellex.cloud.tellex
import com.tellex.pos.data.SecretBox
import com.tellex.pos.data.db.OrderType
import com.tellex.pos.data.db.PayMode
import com.tellex.pos.core.Role
import com.tellex.pos.data.repo.CloudRepository
import com.tellex.pos.sync.cloud.CloudSync
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.ServerSocket
import java.sql.DriverManager
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * Device ↔ cloud, end to end: real repositories on the device side, the real cloud server and PostgreSQL on the other.
 * Skipped when no PostgreSQL is available (see CloudTest for the settings).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CloudSyncE2ETest {
    private val dbUrl = System.getenv("TELLEX_TEST_DB_URL") ?: "jdbc:postgresql://localhost:55432/tellex_test"
    private lateinit var cloud: CloudApp
    private var server: io.ktor.server.engine.EmbeddedServer<*, *>? = null
    private var port = 0
    private val envs = ArrayList<Env>()
    /** Scripted model: "slow" questions hang (to test Stop), others look up today's sales and answer. */
    private val fake = com.tellex.cloud.ai.FakeProvider { v ->
        val today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata")).toString()
        when {
            v.users.firstOrNull()?.contains("slow") == true -> com.tellex.cloud.ai.FakeMove("Thinking", delayMs = 90_000)
            v.steps == 1 -> com.tellex.cloud.ai.FakeMove("Let me check.", listOf("sales_summary" to kotlinx.serialization.json.buildJsonObject { put("from", kotlinx.serialization.json.JsonPrimitive(today)); put("to", kotlinx.serialization.json.JsonPrimitive(today)) }))
            else -> com.tellex.cloud.ai.FakeMove("Net sales today: " + (v.results.lastOrNull()?.second?.get("net_sales")?.let { (it as kotlinx.serialization.json.JsonPrimitive).content } ?: "unknown"))
        }
    }

    @Before fun up() {
        Assume.assumeTrue("PostgreSQL not available", runCatching { DriverManager.getConnection(dbUrl, "tellex", "tellex").use { true } }.getOrDefault(false))
        DriverManager.getConnection(dbUrl, "tellex", "tellex").use { c -> c.createStatement().use { it.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;") } }
        SecretBox.testKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        cloud = CloudApp(CloudConfig(dbUrl, "tellex", "tellex", env = "test", pepper = "e2e-pepper-e2e-pepper-e2e-pepper-000000"), aiProvider = fake)
        cloud.db.migrate()
        port = ServerSocket(0).use { it.localPort }
        server = embeddedServer(CIO, port = port, host = "127.0.0.1") { tellex(cloud) }.start(wait = false)
    }

    @After fun down() {
        envs.forEach { it.close() }
        server?.stop(100, 1000)
        if (::cloud.isInitialized) cloud.db.close()
        SecretBox.testKey = null
    }

    private fun device(): Pair<Env, Pair<CloudRepository, CloudSync>> {
        val e = Env().also { envs += it }
        val sync = CloudSync(e.ctx, e.db, e.licRepo, com.tellex.pos.data.repo.OnlineOrderRepository(e.db, e.auth, e.audit, e.orders, e.billing, e.session), e.scope)
        return e to (CloudRepository(e.ctx, e.db, e.auth, e.audit, sync, e.licRepo) to sync)
    }

    private suspend fun CloudRepository.signIn(phone: String) {
        val code = requestOtp("http://127.0.0.1:$port", phone).testCode!!
        verify(phone, code, "Owner")
    }

    private fun cloudCount(sql: String): Long = runBlocking { cloud.db.tx(Scope.SYSTEM) { long(sql) } }

    @Test fun billsReachTheCloudCatchUpAfterOfflineAndRestoreOnANewDevice() = runBlocking {
        val (a, pair) = device(); val (repo, sync) = pair
        a.start()
        val item = a.item("1", 250_00)
        suspend fun sale(): Long {
            val o = a.orders.createOrder(OrderType.TAKEAWAY, null)
            a.orders.addItem(o, item); a.orders.sendKot(o, UUID.randomUUID().toString())
            return a.pay(o, PayMode.CASH)
        }
        repeat(3) { sale() }   // made before the cloud was switched on: must arrive through the first full upload
        repo.signIn("9876543210")
        val outlet = repo.createOutlet("Test Dhaba")
        repo.connect(outlet.id, takeover = false)
        assertTrue(sync.syncOnce())
        assertEquals(3, cloudCount("SELECT COUNT(*) FROM sync_rows WHERE tbl = 'bills' AND NOT deleted"))
        assertEquals(0, cloudCount("SELECT COUNT(*) FROM sync_rows WHERE tbl = 'users' AND jsonb_exists(data, 'pinHash')"))   // PINs never leave
        assertTrue(a.db.sync().state()!!.backfillDone)

        // "offline": two more bills and a void are only in the change log until the next round
        val b4 = sale(); sale()
        a.billing.voidBill(b4, "test", false, null)
        assertTrue(a.db.sync().pending(a.db.sync().state()!!.confirmedSeq) > 0)
        assertTrue(sync.syncOnce())
        assertEquals(0, a.db.sync().pending(a.db.sync().state()!!.confirmedSeq))
        assertEquals(5, cloudCount("SELECT COUNT(*) FROM sync_rows WHERE tbl = 'bills' AND NOT deleted"))
        assertEquals(1, cloudCount("SELECT COUNT(*) FROM sync_rows WHERE tbl = 'bills' AND data->>'status' = 'VOID'"))
        val deviceLedger = a.db.ledger().imbalance()
        assertEquals(0L, deviceLedger)

        // a brand-new device restores the outlet and becomes the main device; the old one is cut off
        val (b, pairB) = device(); val (repoB, syncB) = pairB
        runBlocking { cloud.db.tx(Scope.SYSTEM) { update("UPDATE otp_requests SET created_at = created_at - interval '1 minute'") } }  // skip the 30 s resend wait
        repoB.signIn("9876543210")
        repoB.restore(outlet.id, "258036") {}
        assertEquals(5, b.db.bills().search(0, Long.MAX_VALUE, null, "").first().size)
        assertEquals(0L, b.db.ledger().imbalance())
        val owner = b.db.users().byRoles(listOf(Role.OWNER)).single()
        assertTrue(b.auth.checkPin(owner.id, "258036") is com.tellex.pos.data.repo.LoginResult.Success)
        assertTrue(syncB.syncOnce())
        sale()
        assertTrue(!sync.syncOnce())                     // old device refused…
        assertTrue(!a.db.sync().state()!!.enabled)       // …and switched itself off
        assertTrue(a.db.sync().state()!!.lastError.contains("main device"))
    }

    /** The tablet asks the cloud assistant with the logged-in staff member's permissions and streams the answer; Stop closes the call. */
    @Test fun aiAnswersStreamToTheDeviceAndStopCancels() = runBlocking {
        val (a, pair) = device(); val (repo, sync) = pair
        a.start()
        val dal = a.item("1", 120_00, "Dal")
        val o = a.orders.createOrder(OrderType.TAKEAWAY, null); a.orders.addItem(o, dal, 2); a.orders.sendKot(o, UUID.randomUUID().toString())
        a.pay(o, PayMode.CASH)
        repo.signIn("9876543210")
        val outlet = repo.createOutlet("Test Dhaba")
        repo.connect(outlet.id, takeover = false)
        assertTrue(sync.syncOnce())
        val ai = com.tellex.pos.sync.cloud.AiAssistant(a.db, a.session)
        val owner = a.db.users().byRoles(listOf(Role.OWNER)).single()
        assertTrue(!ai.isAvailable())
        try { ai.chat(ai.request(owner, "hi", null, "en", emptyMap())) { _, _ -> }; fail() } catch (e: com.tellex.pos.sync.cloud.CloudError) { assertEquals("ADDON_REQUIRED", e.code) }

        // Tellex switches the add-on on; the next sync round tells the device
        runBlocking { cloud.db.tx(Scope.SYSTEM) { update("UPDATE outlets SET addons = 'AI'") } }
        assertTrue(sync.syncOnce())
        assertTrue(ai.isAvailable())

        val events = ArrayList<Pair<String, String>>()
        ai.chat(ai.request(owner, "sales today?", null, "en", mapOf("screen" to "dashboard"))) { e, d -> events += e to d }
        val names = events.map { it.first }
        assertEquals("start", names.first())
        assertEquals(2, names.count { it == "tool" })
        assertTrue(names.indexOf("tool") > names.indexOf("delta") && names.lastIndexOf("delta") > names.lastIndexOf("tool"))
        assertEquals("done", events.last().first)
        val text = events.filter { it.first == "delta" }.joinToString("") { kotlinx.serialization.json.Json.parseToJsonElement(it.second).let { j -> (j as kotlinx.serialization.json.JsonObject)["text"]!!.toString().trim('"') } }
        val deviceNet = com.tellex.pos.data.repo.DashboardRepository(a.db, a.day).build().net
        assertTrue(text, text.endsWith("Net sales today: " + com.tellex.pos.core.Money.format(deviceNet)))   // the same figure as the tablet's dashboard
        val session = fake.sessions.last()
        assertTrue(session.system.contains("Owner") || session.system.contains("owner"))
        assertTrue(session.tools.any { it.name == "sales_summary" })

        // a waiter on the same tablet only gets help articles
        ai.chat(ai.request(owner.copy(role = Role.WAITER, name = "Ajay"), "sales today?", null, "en", emptyMap())) { _, _ -> }
        assertTrue(fake.sessions.last().tools.none { it.name == "sales_summary" })

        // Stop: the caller returns at once, and within seconds the cloud notices the closed connection and stops the model
        val started = System.currentTimeMillis()
        val job = launch(kotlinx.coroutines.Dispatchers.IO) { ai.chat(ai.request(owner, "slow question", null, "en", emptyMap())) { _, _ -> } }
        kotlinx.coroutines.delay(1_000); job.cancelAndJoin()
        assertTrue(System.currentTimeMillis() - started < 5_000)
        var stopped = 0L
        repeat(200) { if (stopped == 0L) { kotlinx.coroutines.delay(100); stopped = cloudCount("SELECT COUNT(*) FROM ai_messages WHERE error = 'STOPPED'") } }
        assertEquals(1L, stopped)
    }

    /** The owner portal and the tablet must show the same dashboard for the same day, to the paisa. */
    @Test fun portalDashboardMatchesTheTablet() = runBlocking {
        val (a, pair) = device(); val (repo, sync) = pair
        a.start()
        val dal = a.item("1", 120_00, "Dal"); val roti = a.item("2", 20_00, "Roti")
        suspend fun order(vararg l: Pair<com.tellex.pos.data.db.MenuItem, Int>): Long {
            val o = a.orders.createOrder(OrderType.TAKEAWAY, null); l.forEach { (i, q) -> a.orders.addItem(o, i, q) }
            a.orders.sendKot(o, UUID.randomUUID().toString()); return o
        }
        a.pay(order(dal to 1, roti to 4), PayMode.CASH)
        a.pay(order(dal to 2), PayMode.UPI)
        a.pay(order(roti to 5), PayMode.CARD)
        val running = order(roti to 3, dal to 1)
        a.orders.cancelSentItem(a.db.orders().items(running).first { it.name == "Dal" }.id, 1, "Late", null)
        repo.signIn("9876543210")
        val outlet = repo.createOutlet("Test Dhaba")
        repo.connect(outlet.id, takeover = false)
        assertTrue(sync.syncOnce())

        val dev = com.tellex.pos.data.repo.DashboardRepository(a.db, a.day).build()
        val account = runBlocking { cloud.db.tx(Scope.SYSTEM) { one("SELECT id FROM accounts LIMIT 1") { it.getObject(1) as UUID }!! } }
        val me = com.tellex.cloud.Me(account, "9876543210", "Owner", false)
        val web = cloud.reports.dashboard(me, outlet.id, dev.from, System.currentTimeMillis()).v2!!

        assertEquals(dev.net, web.net); assertEquals(dev.bills, web.bills); assertEquals(dev.gross, web.gross)
        assertEquals(dev.discount, web.discount); assertEquals(dev.tax, web.tax); assertEquals(dev.avg, web.avg)
        assertEquals(dev.byMode.map { it.key to it.amount }, web.byMode.map { it.key to it.amount })
        assertEquals(dev.channelMix.map { it.key to it.amount }, web.channelMix.map { it.key to it.amount })
        assertEquals(dev.topItems.map { Triple(it.name, it.qty, it.amount) }, web.topItems.map { Triple(it.name, it.qty, it.amount) })
        assertEquals(dev.cancelledItems, web.cancelledItems); assertEquals(dev.cancelledValue, web.cancelledValue)
        assertEquals(dev.cancelLog.map { listOf(it.item, it.qty, it.value, it.reason, it.by, it.table) }, web.cancelLog.map { listOf(it.item, it.qty, it.value, it.reason, it.by, it.table) })
        assertEquals(dev.hourly.sumOf { it.sales }, web.hourly.sumOf { it.sales })
        assertEquals(dev.runningOrders, web.runningOrders); assertEquals(dev.runningValue, web.runningValue)
        assertEquals(dev.gstSlabLabel, web.gstSlabLabel)
        assertTrue(web.cashKnown)
        assertEquals(dev.openingCash, web.openingCash); assertEquals(dev.cashSales, web.cashSales); assertEquals(dev.expectedCash, web.expectedCash)
        assertEquals(dev.discountCapBps, web.discountCapBps)
    }
}
