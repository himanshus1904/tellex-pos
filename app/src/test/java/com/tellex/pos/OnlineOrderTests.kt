package com.tellex.pos

import com.tellex.cloud.CloudApp
import com.tellex.cloud.CloudConfig
import com.tellex.cloud.Scope
import com.tellex.cloud.tellex
import com.tellex.pos.cloudproto.AggItem
import com.tellex.pos.cloudproto.AggOption
import com.tellex.pos.cloudproto.AggOrderDto
import com.tellex.pos.core.PosError
import com.tellex.pos.data.SecretBox
import com.tellex.pos.data.db.BillStatus
import com.tellex.pos.data.db.ItemStatus
import com.tellex.pos.data.db.KotStatus
import com.tellex.pos.data.db.OrderStatus
import com.tellex.pos.data.repo.CloudRepository
import com.tellex.pos.data.repo.OnlineOrderRepository
import com.tellex.pos.domain.Accounts
import com.tellex.pos.sync.cloud.CloudSync
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
import javax.crypto.KeyGenerator

private fun order(id: Long, state: String = "NEW", ext: String = "Z-$id", actedBy: String = "", updatedAt: Long = System.currentTimeMillis()) = AggOrderDto(
    id, "ZOMATO", ext, state, customerName = "Asha", items = listOf(AggItem("1", "Dal Makhani", 2, 250_00, listOf(AggOption("b", "Butter", 20_00))), AggItem("ZZ", "Mystery Item", 1, 100_00)),
    subtotal = 640_00, taxes = 32_00, total = 672_00, receivedAt = System.currentTimeMillis(), actedBy = actedBy, updatedAt = updatedAt,
)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class OnlineOrderRepoTest {
    private lateinit var e: Env
    private lateinit var online: OnlineOrderRepository
    @Before fun setUp() { e = Env(); e.start(); online = OnlineOrderRepository(e.db, e.auth, e.audit, e.orders, e.billing, e.session) }
    @After fun tearDown() = e.close()

    @Test fun acceptTwiceMakesOneKotAndOneCall() = runBlocking {
        e.item("1", 250_00, "Dal Makhani")
        online.ingest(listOf(order(1)))
        val local = e.db.online().byCloudId(1)!!
        // two screens at once
        listOf(async { runCatching { online.accept(local.id, 20) } }, async { runCatching { online.accept(local.id, 30) } }).awaitAll()
        val o = e.db.online().byCloudId(1)!!
        assertEquals("ACCEPTED", o.state)
        val kots = e.db.orders().kotsFor(listOf(o.orderId!!))
        assertEquals(1, e.db.orders().items(o.orderId!!).map { it.kotId }.distinct().size.coerceAtMost(kots.size))
        assertEquals(1, online.pendingActions().size)
        val items = e.db.orders().items(o.orderId!!)
        assertEquals(270_00, items.first { it.name == "Dal Makhani" }.unitPrice)         // platform price incl. add-on
        assertEquals(0L, items.first { it.name == "Mystery Item" }.menuItemId)          // unknown item still cooked & billed
        try { online.reject(o.id, "Kitchen busy", null); fail() } catch (_: PosError) {}
    }

    @Test fun readyBillsAsOnlineAndKeepsBooksBalanced() = runBlocking {
        e.item("1", 250_00, "Dal Makhani")
        online.ingest(listOf(order(2)))
        val id = e.db.online().byCloudId(2)!!.id
        online.accept(id, 20); online.ready(id)
        val ord = e.db.orders().get(e.db.online().get(id)!!.orderId!!)!!
        assertEquals(OrderStatus.SETTLED, ord.status)
        assertEquals("Z-2", e.db.bills().get(ord.billId!!)!!.platformRef)
        assertTrue(e.db.ledger().balanceBefore(Accounts.online("ZOMATO"), Long.MAX_VALUE) > 0)
        assertEquals(0L, e.db.ledger().imbalance())
    }

    @Test fun acceptedElsewhereOrCancelledIsFollowed() = runBlocking {
        // accepted in the owner app while the tablet was offline: the tablet makes the KOT when it hears about it
        online.ingest(listOf(order(3, "ACCEPTED", actedBy = "Owner (owner app)")))
        val o = e.db.online().byCloudId(3)!!
        assertTrue(o.orderId != null)
        // the customer cancels afterwards: KOT cancelled, "do not cook" slip
        online.ingest(listOf(order(3, "CANCELLED", updatedAt = System.currentTimeMillis() + 1000)))
        val ord = e.db.orders().get(o.orderId!!)!!
        assertEquals(OrderStatus.CANCELLED, ord.status)
        assertTrue(e.db.orders().kotsFor(listOf(ord.id)).all { it.status == KotStatus.CANCELLED })
        assertTrue(e.db.orders().items(ord.id).all { it.status == ItemStatus.CANCELLED })
        // ingesting the same news again changes nothing
        online.ingest(listOf(order(3, "CANCELLED", updatedAt = System.currentTimeMillis() + 2000)))
        assertEquals(1, e.db.online().recent(0).size)
    }

    @Test fun closedDayStopsAcceptBeforeAnythingIsPromised() = runBlocking {
        e.day.closeDay(0, "")
        online.ingest(listOf(order(4)))
        val id = e.db.online().byCloudId(4)!!.id
        try { online.accept(id, 20); fail("day is closed") } catch (_: PosError) {}
        assertEquals("NEW", e.db.online().get(id)!!.state)
        assertEquals(0, online.pendingActions().size)
    }
}

/** Integrator webhook → cloud → tablet → accept → integrator call, all real. Needs PostgreSQL. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class OnlineOrderE2ETest {
    private val dbUrl = System.getenv("TELLEX_TEST_DB_URL") ?: "jdbc:postgresql://localhost:55432/tellex_test"
    private lateinit var cloud: CloudApp
    private var server: io.ktor.server.engine.EmbeddedServer<*, *>? = null
    private var port = 0
    private var e: Env? = null
    private val calls = java.util.concurrent.CopyOnWriteArrayList<String>()

    @Before fun up() {
        Assume.assumeTrue("PostgreSQL not available", runCatching { DriverManager.getConnection(dbUrl, "tellex", "tellex").use { true } }.getOrDefault(false))
        DriverManager.getConnection(dbUrl, "tellex", "tellex").use { c -> c.createStatement().use { it.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;") } }
        SecretBox.testKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        cloud = CloudApp(CloudConfig(dbUrl, "tellex", "tellex", env = "test", pepper = "e2e-pepper-e2e-pepper-e2e-pepper-000000"))
        cloud.db.migrate()
        cloud.online.transport = com.tellex.pos.integrations.HttpTransport { r -> calls += r.url; com.tellex.pos.integrations.HttpResponse(200, "{}") }
        port = ServerSocket(0).use { it.localPort }
        server = embeddedServer(CIO, port = port, host = "127.0.0.1") { tellex(cloud) }.start(wait = false)
    }

    @After fun down() { e?.close(); server?.stop(100, 1000); if (::cloud.isInitialized) cloud.db.close(); SecretBox.testKey = null }

    @Test fun webhookToTabletToIntegrator() = runBlocking {
        val env = Env().also { e = it }; env.start(); env.item("1", 250_00, "Dal Makhani")
        val online = OnlineOrderRepository(env.db, env.auth, env.audit, env.orders, env.billing, env.session)
        val sync = CloudSync(env.ctx, env.db, env.licRepo, online, env.scope)
        val repo = CloudRepository(env.ctx, env.db, env.auth, env.audit, sync, env.licRepo)
        val code = repo.requestOtp("http://127.0.0.1:$port", "9876543210").testCode!!
        repo.verify("9876543210", code, "Owner")
        val outlet = repo.createOutlet("Test Dhaba")
        repo.connect(outlet.id, false)
        // the owner connects the integrator (portal call, same account)
        val me = cloud.db.tx(Scope.SYSTEM) { one("SELECT id, phone, name FROM accounts") { com.tellex.cloud.Me(it.getObject(1) as java.util.UUID, it.getString(2), it.getString(3), false) } }!!
        val ch = cloud.online.saveChannel(me, java.util.UUID.fromString(outlet.id), com.tellex.pos.cloudproto.ChannelReq("GENERIC", "https://integrator.test", secret = "s"), "")
        // the platform's order arrives (twice, as integrators retry)
        repeat(2) {
            cloud.online.webhook("generic", java.util.UUID.fromString(outlet.id), ch.webhookToken!!,
                """{"platform":"zomato","externalId":"ZMT-9","integratorId":"UP-9","items":[{"ref":"1","name":"Dal Makhani","qty":1,"unitPrice":25000}],"total":26250,"taxes":1250}""")
        }
        sync.pollOnline(0)
        val local = env.db.online().recent(0).single()
        assertEquals("NEW", local.state)
        assertTrue(cloud.db.tx(Scope.SYSTEM) { one("SELECT device_got_at IS NOT NULL FROM agg_orders") { it.getBoolean(1) } }!!)
        online.accept(local.id, 15)
        sync.sendActions()
        assertEquals("ACCEPTED", cloud.db.tx(Scope.SYSTEM) { one("SELECT state FROM agg_orders") { it.getString(1) } })
        cloud.online.drainOutbox()
        assertTrue(calls.any { it.endsWith("/orders/UP-9/status") })
        assertEquals(1, env.db.orders().kotsFor(listOf(env.db.online().get(local.id)!!.orderId!!)).size)
        assertTrue(env.db.bills().search(0, Long.MAX_VALUE, BillStatus.PAID, "").first().isEmpty())
    }
}
