package com.tellex.cloud

import com.tellex.pos.integrations.HttpResponse
import com.tellex.pos.integrations.HttpTransport
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse as KResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Zomato / Swiggy end to end on the cloud's own tables: the webhook, accepting (one POS order and KOT, even when two
 * counters tap at once), ready and rider pick-up billing it as paid online, platform cancellations, auto-accept and
 * alerts, the menu each platform gets, item and store switches, test connection, and row-level security.
 */
class OnlineTest {
    companion object {
        var available = false
        @BeforeClass @JvmStatic fun db() { available = runCatching { DriverManager.getConnection(PosTest.url, PosTest.user, PosTest.pass).use { true } }.getOrDefault(false) }
        const val ADMIN = "9000000001"
        const val OWNER = "9833333333"
        const val OTHER = "9844444444"
    }

    private fun cfg() = CloudConfig(PosTest.url, PosTest.user, PosTest.pass, env = "test", adminPhones = setOf(ADMIN), pepper = PosTest.PEPPER,
        publicUrl = "https://api.example.in", webUrl = "https://app.example.in")

    /** What the fake integrator was sent: "METHOD path body". */
    private val calls = CopyOnWriteArrayList<String>()
    @Volatile private var code = 200

    private fun run(block: suspend ApplicationTestBuilder.(CloudApp) -> Unit) {
        assumeDb(available, "PostgreSQL not available")
        tokens.clear(); calls.clear(); code = 200
        DriverManager.getConnection(PosTest.url, PosTest.user, PosTest.pass).use { c -> c.createStatement().use { it.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;") } }
        val app = CloudApp(cfg())
        app.db.migrate()
        app.online.transport = HttpTransport { r ->
            calls += "${r.method} ${r.url.substringAfter("example.test")} ${r.body?.let { String(it) }.orEmpty()}"
            HttpResponse(code, "{}")
        }
        try { testApplication { application { tellex(app) }; block(app) } } finally { app.db.close() }
    }

    private fun HttpRequestBuilder.jsonBody(s: String) { contentType(ContentType.Application.Json); setBody(s) }
    private suspend fun KResponse.obj(): JsonObject = json.parseToJsonElement(bodyAsText()).jsonObject
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content
    private fun HttpRequestBuilder.bearer(t: String) = header("Authorization", "Bearer $t")
    private fun HttpRequestBuilder.dev(t: String, staff: String? = null) { header("Authorization", "Device $t"); staff?.let { header("X-Staff-Session", it) } }

    private val tokens = HashMap<String, String>()
    private suspend fun ApplicationTestBuilder.login(phone: String): String = tokens.getOrPut(phone) {
        val otp = client.post("/v1/auth/otp") { jsonBody("""{"phone":"$phone"}""") }.obj().s("testCode")
        client.post("/v1/auth/verify") { jsonBody("""{"phone":"$phone","code":"$otp","name":"Owner $phone"}""") }.obj().s("token")
    }
    private suspend fun ApplicationTestBuilder.web(path: String, body: String, phone: String = OWNER): JsonObject {
        val r = client.post(path) { bearer(login(phone)); jsonBody(body) }
        assertEquals("$path ${r.bodyAsText()}", HttpStatusCode.OK, r.status)
        return r.obj()
    }
    private suspend fun ApplicationTestBuilder.webGet(path: String, phone: String = OWNER): KResponse = client.get(path) { bearer(login(phone)) }

    private class Device(val token: String)
    private suspend fun ApplicationTestBuilder.device(outlet: String, kind: String, owner: String = OWNER): Device {
        val c = web("/v1/outlets/$outlet/device-codes", """{"kind":"$kind","name":"$kind"}""", owner).s("code")
        return Device(client.post("/v1/devices/register") { jsonBody("""{"code":"$c","platform":"android","appVersion":"3.0.0"}""") }.obj().s("token"))
    }
    private suspend fun ApplicationTestBuilder.signIn(d: Device, business: String, name: String, role: String, pin: String, owner: String = OWNER): String {
        val id = web("/v1/businesses/$business/staff", """{"name":"$name","role":"$role","pin":"$pin"}""", owner).s("id")
        val r = client.post("/v1/device/login") { dev(d.token); jsonBody("""{"staffId":"$id","pin":"$pin"}""") }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        return r.obj().s("token")
    }

    private class Shop(val biz: String, val outlet: String, val counter: Device, val cashier: String, val desk: Device, val boss: String,
                       val dal: String, val naan: String, val hook: String)

    /** One outlet with the ONLINE add-on, a Generic integrator connected, an open day and two counters. */
    private suspend fun ApplicationTestBuilder.shop(owner: String = OWNER, name: String = "Spice Route", autoAccept: Boolean = false): Shop {
        val signup = client.post("/v1/signup") { bearer(login(owner)); jsonBody("""{"businessName":"$name","city":"Pune","ownerName":"Asha"}""") }.obj()
        val biz = signup.s("id"); val o = signup["outlets"]!!.jsonArray[0].jsonObject.s("id")
        val k = web("/v1/outlets/$o/kitchens", """{"name":"Main Kitchen"}""", owner).s("id")
        val bar = web("/v1/outlets/$o/kitchens", """{"name":"Bar"}""", owner).s("id")
        val cat = web("/v1/outlets/$o/categories", """{"name":"Mains","kitchenId":"$k"}""", owner).s("id")
        val drinks = web("/v1/outlets/$o/categories", """{"name":"Drinks","kitchenId":"$bar"}""", owner).s("id")
        val dal = web("/v1/outlets/$o/items", """{"code":"D1","name":"Dal Tadka","categoryId":"$cat","prices":{"dineIn":18000,"swiggy":21000},"taxBps":500}""", owner).s("id")
        val naan = web("/v1/outlets/$o/items", """{"code":"N1","name":"Butter Naan","categoryId":"$cat","prices":{"dineIn":5000,"delivery":6000},"taxBps":500}""", owner).s("id")
        web("/v1/outlets/$o/items", """{"code":"L1","name":"Lassi","categoryId":"$drinks","prices":{"dineIn":9000},"taxBps":500}""", owner)
        val counter = device(o, "COUNTER", owner); val desk = device(o, "COUNTER", owner)
        val cashier = signIn(counter, biz, "Ravi", "CASHIER", "2580", owner)
        val boss = signIn(desk, biz, "Meena", "OWNER", "735146", owner)
        assertEquals(HttpStatusCode.OK, client.post("/v1/pos/day/open") { dev(counter.token, cashier); jsonBody("""{"openingCash":100000}""") }.status)
        web("/v1/admin/outlets/$o/plan", """{"addons":"ONLINE"}""", ADMIN)
        val ch = web("/v1/outlets/$o/online/channel",
            """{"provider":"GENERIC","apiBase":"https://example.test","secret":"s3cret","storeRef":"S1","autoAccept":$autoAccept,"autoAcceptSecs":15,"escalateSecs":10}""", owner)
        return Shop(biz, o, counter, cashier, desk, boss, dal, naan, ch.s("webhookToken"))
    }

    private fun order(ext: String, platform: String = "zomato", items: String = """[{"ref":"D1","name":"Dal Tadka","qty":2,"unitPrice":22000},{"ref":"L1","name":"Lassi","qty":1,"unitPrice":9500},{"ref":"ZX9","name":"Chef Special","qty":1,"unitPrice":30000}]""") =
        """{"platform":"$platform","externalId":"$ext","integratorId":"UP-$ext","customerName":"Asha","customerPhone":"+91 98765 43210","address":"12 MG Road","items":$items,"subtotal":83500,"total":87675}"""

    private suspend fun ApplicationTestBuilder.hook(s: Shop, body: String, token: String = s.hook, provider: String = "generic"): KResponse =
        client.post("/v1/hooks/$provider/${s.outlet}") { header("X-Tellex-Token", token); jsonBody(body) }

    private suspend fun ApplicationTestBuilder.aggId(app: CloudApp, ext: String): Long =
        app.db.tx(Scope.SYSTEM) { one("SELECT id FROM agg_orders WHERE external_id = ?", ext) { it.getLong(1) }!! }

    private suspend fun ApplicationTestBuilder.act(d: Device, staff: String, id: Long, body: String): KResponse =
        client.post("/v1/pos/online/$id/action") { dev(d.token, staff); jsonBody(body) }

    private suspend fun <T> sql(app: CloudApp, q: String, vararg a: Any?, f: (java.sql.ResultSet) -> T): T? = app.db.tx(Scope.SYSTEM) { one(q, *a) { f(it) } }

    // ------------------------------------------------------------------ webhook

    /** The counter alarm asks with the device key only, so it rings on the PIN screen; it learns a count, nothing else. */
    @Test fun counterAlarmSeesWaitingOrdersWithoutStaff() = run { app ->
        val s = shop()
        suspend fun waiting(d: Device) = client.get("/v1/device/online-waiting") { dev(d.token) }
        assertEquals(0, waiting(s.counter).obj().s("waiting").toInt())
        assertEquals(HttpStatusCode.OK, hook(s, order("Z-W1")).status)
        assertEquals(HttpStatusCode.OK, hook(s, order("Z-W2", "swiggy")).status)
        val w = waiting(s.counter).obj()
        assertEquals(2, w.s("waiting").toInt())
        assertTrue(w["oldest"]!!.jsonPrimitive.content.toLong() > 0)
        assertNull(w["orders"])
        // a waiter phone cannot ask; a revoked or unknown device cannot either
        val waiter = device(s.outlet, "WAITER")
        assertEquals(HttpStatusCode.Forbidden, waiting(waiter).status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/device/online-waiting") { dev("x".repeat(40)) }.status)
        // answered orders stop the alarm
        val acc = act(s.counter, s.cashier, aggId(app, "Z-W1"), """{"action":"ACCEPT","prepMinutes":20,"requestId":"acc-zw1-counter"}""")
        assertEquals(acc.bodyAsText(), HttpStatusCode.OK, acc.status)
        assertEquals(1, waiting(s.counter).obj().s("waiting").toInt())
        // add-on switched off: silent
        web("/v1/admin/outlets/${s.outlet}/plan", """{"addons":""}""", ADMIN)
        assertEquals(0, waiting(s.counter).obj().s("waiting").toInt())
    }

    @Test fun webhookIsSavedOnceAndChecked() = run { app ->
        val s = shop()
        assertEquals(HttpStatusCode.Unauthorized, hook(s, order("Z-1"), token = "x".repeat(32)).status)
        assertEquals(HttpStatusCode.Unauthorized, hook(s, order("Z-1"), provider = "urbanpiper").status)   // not this outlet's integrator
        repeat(20) { hook(s, order("Z-1"), token = "y".repeat(32)) }
        assertEquals("wrong tokens do not use up the outlet's allowance", 0L, sql(app, "SELECT count(*) FROM rate_hits WHERE key LIKE 'agghook:%'") { it.getLong(1) })
        assertEquals(0L, sql(app, "SELECT count(*) FROM agg_events") { it.getLong(1) })
        assertEquals(HttpStatusCode.OK, hook(s, order("Z-1")).status)
        assertEquals(HttpStatusCode.OK, hook(s, order("Z-1")).status)                                       // the integrator's retry
        assertEquals(1L, sql(app, "SELECT count(*) FROM agg_orders") { it.getLong(1) })
        assertEquals(1L, sql(app, "SELECT count(*) FROM agg_events WHERE kind = 'RECEIVED'") { it.getLong(1) })

        // a counter sees it (and that is recorded, so the alert can say so)
        val board = client.get("/v1/pos/online") { dev(s.counter.token, s.cashier) }.obj()
        assertEquals(true, board["connected"]!!.jsonPrimitive.content.toBoolean())
        val o = board["orders"]!!.jsonArray.single().jsonObject
        assertEquals("NEW", o.s("state")); assertEquals("ZOMATO", o.s("platform"))
        assertTrue(sql(app, "SELECT device_got_at IS NOT NULL FROM agg_orders") { it.getBoolean(1) }!!)

        // the add-on switched off: orders are refused (the integrator keeps them) and the counter shows nothing
        web("/v1/admin/outlets/${s.outlet}/plan", """{"addons":""}""", ADMIN)
        assertEquals(HttpStatusCode.PaymentRequired, hook(s, order("Z-2")).status)
        assertEquals("false", client.get("/v1/pos/online") { dev(s.counter.token, s.cashier) }.obj().s("connected"))
    }

    // ------------------------------------------------------------------ accept

    @Test fun acceptMakesOnePosOrderEvenWhenTwoCountersTap() = run { app ->
        val s = shop()
        hook(s, order("Z-10"))
        val id = aggId(app, "Z-10")
        val (a, b) = coroutineScope {
            val x = async { act(s.counter, s.cashier, id, """{"action":"ACCEPT","prepMinutes":25,"requestId":"acc-z10-counter"}""") }
            val y = async { act(s.desk, s.boss, id, """{"action":"ACCEPT","requestId":"acc-z10-desk01"}""") }
            x.await() to y.await()
        }
        assertEquals(HttpStatusCode.OK, a.status); assertEquals(HttpStatusCode.OK, b.status)
        assertEquals("ACCEPTED", a.obj().s("state")); assertEquals("ACCEPTED", b.obj().s("state"))
        // a retry with the same request id is answered once
        assertEquals(HttpStatusCode.OK, act(s.counter, s.cashier, id, """{"action":"ACCEPT","requestId":"acc-z10-counter"}""").status)

        assertEquals(1L, sql(app, "SELECT count(*) FROM orders WHERE agg_order_id = ?", id) { it.getLong(1) })
        val (type, ref, phone, cust) = sql(app, "SELECT type, platform_ref, customer_phone, customer_name FROM orders WHERE agg_order_id = ?", id) {
            listOf(it.getString(1), it.getString(2), it.getString(3), it.getString(4)) }!!
        assertEquals("ZOMATO", type); assertEquals("Z-10", ref); assertEquals("9876543210", phone); assertEquals("Asha", cust)
        // one KOT per kitchen section (Main Kitchen: dal + the unknown special; Bar: lassi), each printed
        assertEquals(2L, sql(app, "SELECT count(*) FROM kots k JOIN orders o ON o.id = k.order_id WHERE o.agg_order_id = ?", id) { it.getLong(1) })
        val lines = app.db.tx(Scope.SYSTEM) { query("SELECT name, menu_item_id IS NOT NULL AS known, unit_price, qty FROM order_items i JOIN orders o ON o.id = i.order_id WHERE o.agg_order_id = ? ORDER BY name", id) {
            "${it.getString(1)}|${it.getBoolean(2)}|${it.getLong(3)}|${it.getInt(4)}" } }
        assertEquals(listOf("Chef Special|false|30000|1", "Dal Tadka|true|22000|2", "Lassi|true|9500|1"), lines)   // the platform's prices
        // an item the menu does not know is still cooked, and staff are told
        val board = client.get("/v1/pos/online") { dev(s.counter.token, s.cashier) }.obj()["orders"]!!.jsonArray.single().jsonObject
        assertTrue(board.s("issue").contains("Chef Special")); assertTrue(board.s("orderId").isNotEmpty())
        assertEquals(1L, sql(app, "SELECT count(*) FROM agg_outbox WHERE action = 'ACCEPT'") { it.getLong(1) })
        assertEquals(1L, sql(app, "SELECT count(*) FROM agg_events WHERE kind = 'ACCEPT'") { it.getLong(1) })

        // the integrator is told once; a busy integrator is retried
        code = 503; app.online.drainOutbox()
        assertEquals("PENDING", sql(app, "SELECT status FROM agg_outbox WHERE action = 'ACCEPT'") { it.getString(1) })
        app.db.tx(Scope.SYSTEM) { update("UPDATE agg_outbox SET next_at = now()") }
        code = 200; app.online.drainOutbox()
        assertEquals("DONE", sql(app, "SELECT status FROM agg_outbox WHERE action = 'ACCEPT'") { it.getString(1) })
        // whichever counter's tap won decides the preparation time (25 typed, or the outlet's usual 20)
        assertTrue(calls.toString(), calls.last().startsWith("POST /orders/UP-Z-10/status ") && calls.last().contains("\"status\":\"ACCEPT\"") &&
            (calls.last().contains("\"prepMinutes\":25") || calls.last().contains("\"prepMinutes\":20")))

        // a waiter cannot accept; a second accept after a reject is refused with who did it
        hook(s, order("Z-11")); val id2 = aggId(app, "Z-11")
        assertEquals(HttpStatusCode.OK, client.post("/v1/outlets/${s.outlet}/online/orders/$id2/action") { bearer(login(OWNER)); jsonBody("""{"action":"REJECT","reason":"Kitchen closing"}""") }.status)
        val late = act(s.counter, s.cashier, id2, """{"action":"ACCEPT"}""")
        assertEquals(HttpStatusCode.Conflict, late.status); assertTrue(late.obj().s("error").startsWith("Already rejected by"))
        assertEquals(0L, sql(app, "SELECT count(*) FROM orders WHERE agg_order_id = ?", id2) { it.getLong(1) })
    }

    @Test fun acceptNeedsAnOpenDayAndNothingIsPromisedOtherwise() = run { app ->
        val s = shop()
        hook(s, order("Z-20")); val id = aggId(app, "Z-20")
        app.db.tx(Scope.SYSTEM) { update("UPDATE work_periods SET closed_at = now()") }
        val r = act(s.counter, s.cashier, id, """{"action":"ACCEPT"}""")
        assertEquals(HttpStatusCode.Conflict, r.status); assertTrue(r.obj().s("error").startsWith("Day is not started"))
        assertEquals("NEW", sql(app, "SELECT state FROM agg_orders WHERE id = ?", id) { it.getString(1) })
        assertEquals(0L, sql(app, "SELECT count(*) FROM agg_outbox") { it.getLong(1) })
    }

    // ------------------------------------------------------------------ ready, rider, cancellations

    @Test fun readyBillsAsPaidOnlineAndPlatformNewsFollows() = run { app ->
        val s = shop()
        hook(s, order("Z-30")); val id = aggId(app, "Z-30")
        act(s.counter, s.cashier, id, """{"action":"ACCEPT"}""")
        assertEquals("READY", act(s.counter, s.cashier, id, """{"action":"READY","requestId":"ready-z30-01"}""").obj().s("state"))
        val bill = sql(app, "SELECT b.status, b.total, b.created_by IS NOT NULL, b.platform_ref, b.order_type FROM bills b JOIN orders o ON o.bill_id = b.id WHERE o.agg_order_id = ?", id) {
            listOf(it.getString(1), it.getLong(2), it.getBoolean(3), it.getString(4), it.getString(5)) }!!
        assertEquals("PAID", bill[0]); assertEquals(true, bill[2]); assertEquals("Z-30", bill[3]); assertEquals("ZOMATO", bill[4])
        assertEquals(bill[1], sql(app, "SELECT sum(amount) FROM payments WHERE mode = 'ONLINE'") { it.getLong(1) })
        assertEquals(bill[1], sql(app, "SELECT sum(debit) FROM ledger_entries WHERE account = 'Online:ZOMATO'") { it.getLong(1) })
        assertEquals(1L, sql(app, "SELECT count(*) FROM print_jobs WHERE kind = 'BILL'") { it.getLong(1) })

        // the rider picks up an order nobody marked ready: Tellex bills it
        hook(s, order("S-31", "swiggy")); val id2 = aggId(app, "S-31")
        act(s.counter, s.cashier, id2, """{"action":"ACCEPT"}""")
        hook(s, """{"platform":"swiggy","externalId":"S-31","state":"DISPATCHED","riderName":"Ajay","riderStatus":"picked_up"}""")
        val b2 = sql(app, "SELECT b.status, b.created_by FROM bills b JOIN orders o ON o.bill_id = b.id WHERE o.agg_order_id = ?", id2) { it.getString(1) to it.getObject(2) }!!
        assertEquals("PAID", b2.first); assertNull(b2.second)
        assertEquals("SWIGGY", sql(app, "SELECT order_type FROM bills WHERE platform_ref = 'S-31'") { it.getString(1) })

        // cancelled on the platform while cooking: the kitchen gets "do not cook" slips and the order closes
        hook(s, order("Z-32")); val id3 = aggId(app, "Z-32")
        act(s.counter, s.cashier, id3, """{"action":"ACCEPT"}""")
        hook(s, """{"platform":"zomato","externalId":"Z-32","state":"CANCELLED","reason":"Customer cancelled"}""")
        assertEquals("CANCELLED", sql(app, "SELECT status FROM orders WHERE agg_order_id = ?", id3) { it.getString(1) })
        assertEquals(0L, sql(app, "SELECT count(*) FROM kots k JOIN orders o ON o.id = k.order_id WHERE o.agg_order_id = ? AND k.status = 'ACTIVE'", id3) { it.getLong(1) })
        assertEquals(2L, sql(app, "SELECT count(*) FROM print_jobs j JOIN kots k ON k.id = j.ref_id JOIN orders o ON o.id = k.order_id WHERE o.agg_order_id = ? AND j.kind = 'CANCEL'", id3) { it.getLong(1) })

        // cancelled after billing: the bill is left alone and staff are asked to look
        hook(s, """{"platform":"zomato","externalId":"Z-30","state":"CANCELLED"}""")
        assertEquals("PAID", sql(app, "SELECT b.status FROM bills b JOIN orders o ON o.bill_id = b.id WHERE o.agg_order_id = ?", id) { it.getString(1) })
        assertTrue(sql(app, "SELECT issue FROM agg_orders WHERE id = ?", id) { it.getString(1) }!!.startsWith("Cancelled after billing"))
        // news about an unknown order is acknowledged and ignored
        assertEquals(HttpStatusCode.OK, hook(s, """{"platform":"zomato","externalId":"NOPE","state":"CANCELLED"}""").status)
    }

    // ------------------------------------------------------------------ the watcher

    @Test fun aTestServerSendsPretendOrdersThroughTheWholeFlow() = run { app ->
        val s = shop()
        hook(s, order("Z-REAL")); val real = aggId(app, "Z-REAL")
        val notYet = client.post("/v1/outlets/${s.outlet}/online/test-order") { bearer(login(OWNER)); jsonBody("""{"platform":"zomato"}""") }
        assertEquals(HttpStatusCode.BadRequest, notYet.status); assertTrue(notYet.bodyAsText().contains("Test integrator"))
        // the Test integrator needs no address, key or store id
        web("/v1/outlets/${s.outlet}/online/channel", """{"provider":"TEST","autoAccept":false}""")
        assertEquals("true", client.post("/v1/outlets/${s.outlet}/online/check") { bearer(login(OWNER)); jsonBody("{}") }.obj().s("ok"))

        val id = web("/v1/outlets/${s.outlet}/online/test-order", """{"platform":"zomato"}""").s("id").toLong()
        val o = client.get("/v1/pos/online") { dev(s.counter.token, s.cashier) }.obj()["orders"]!!.jsonArray.map { it.jsonObject }.first { it.s("id").toLong() == id }
        assertEquals("NEW", o.s("state")); assertEquals("ZOMATO", o.s("platform")); assertTrue(o.s("externalId").startsWith("TEST-"))
        assertEquals("ACCEPTED", act(s.counter, s.cashier, id, """{"action":"ACCEPT"}""").obj().s("state"))
        assertTrue(sql(app, "SELECT count(*) FROM kots k JOIN orders o ON o.id = k.order_id WHERE o.agg_order_id = ?", id) { it.getLong(1) }!! >= 1)
        app.online.drainOutbox()
        assertEquals("the pretend platform answers at once", "DONE", sql(app, "SELECT status FROM agg_outbox WHERE action = 'ACCEPT' ORDER BY id DESC LIMIT 1") { it.getString(1) })
        // the rider picks it up: billed as paid online, like a real one
        assertEquals(HttpStatusCode.OK, client.post("/v1/outlets/${s.outlet}/online/orders/$id/test-update") { bearer(login(OWNER)); jsonBody("""{"state":"DISPATCHED"}""") }.status)
        assertEquals("PAID", sql(app, "SELECT b.status FROM bills b JOIN orders o ON o.bill_id = b.id WHERE o.agg_order_id = ?", id) { it.getString(1) })

        // a customer cancels another one while it cooks
        val id2 = web("/v1/outlets/${s.outlet}/online/test-order", """{"platform":"swiggy"}""").s("id").toLong()
        act(s.counter, s.cashier, id2, """{"action":"ACCEPT"}""")
        client.post("/v1/outlets/${s.outlet}/online/orders/$id2/test-update") { bearer(login(OWNER)); jsonBody("""{"state":"CANCELLED"}""") }
        assertEquals("CANCELLED", sql(app, "SELECT status FROM orders WHERE agg_order_id = ?", id2) { it.getString(1) })

        // real orders cannot be changed this way, and test bills stay out of payout checks
        assertEquals(HttpStatusCode.BadRequest, client.post("/v1/outlets/${s.outlet}/online/orders/$real/test-update") { bearer(login(OWNER)); jsonBody("""{"state":"COMPLETED"}""") }.status)
        assertEquals(0L, sql(app, "SELECT count(*) FROM bills WHERE outlet_id = ?::uuid AND order_type = 'ZOMATO' AND platform_ref NOT LIKE 'TEST-%'", s.outlet) { it.getLong(1) })
        assertEquals(HttpStatusCode.BadRequest, client.post("/v1/outlets/${s.outlet}/online/test-order") { bearer(login(OWNER)); jsonBody("""{"platform":"ubereats"}""") }.status)
    }

    @Test fun autoAcceptAlertsAndTimeouts() = run { app ->
        val s = shop(autoAccept = true)
        hook(s, order("Z-40"))
        app.db.tx(Scope.SYSTEM) { update("UPDATE agg_orders SET received_at = now() - interval '20 seconds'") }
        app.online.watch()
        assertEquals("ACCEPTED", sql(app, "SELECT state FROM agg_orders WHERE external_id = 'Z-40'") { it.getString(1) })
        assertEquals("Auto-accept", sql(app, "SELECT acted_by FROM agg_orders WHERE external_id = 'Z-40'") { it.getString(1) })
        assertNull(sql(app, "SELECT created_by FROM orders WHERE platform_ref = 'Z-40'") { it.getObject(1) })

        // auto-accept off: nobody answers in time → the owner is alerted once, even though a counter showed it
        web("/v1/outlets/${s.outlet}/online/channel", """{"provider":"GENERIC","apiBase":"https://example.test","storeRef":"S1","autoAccept":false,"escalateSecs":10}""")
        hook(s, order("Z-41"))
        client.get("/v1/pos/online") { dev(s.counter.token, s.cashier) }
        app.db.tx(Scope.SYSTEM) { update("UPDATE agg_orders SET received_at = now() - interval '30 seconds' WHERE external_id = 'Z-41'") }
        app.online.watch(); app.online.watch()
        assertEquals(1L, sql(app, "SELECT count(*) FROM cloud_audit WHERE action = 'ALERT_ORDER_WAITING'") { it.getLong(1) })
        assertTrue(sql(app, "SELECT details FROM agg_events WHERE kind = 'OWNER_ALERTED'") { it.getString(1) }!!.contains("shown on a counter"))

        // past the platform's deadline it times out
        app.db.tx(Scope.SYSTEM) { update("UPDATE agg_orders SET accept_by = now() - interval '1 second' WHERE external_id = 'Z-41'") }
        app.online.watch()
        assertEquals("TIMED_OUT", sql(app, "SELECT state FROM agg_orders WHERE external_id = 'Z-41'") { it.getString(1) })
        assertEquals(HttpStatusCode.Conflict, act(s.counter, s.cashier, aggId(app, "Z-41"), """{"action":"ACCEPT"}""").status)

        // auto-accept that cannot place the order (day closed) says why and leaves it for staff
        web("/v1/outlets/${s.outlet}/online/channel", """{"provider":"GENERIC","apiBase":"https://example.test","storeRef":"S1","autoAccept":true,"autoAcceptSecs":15}""")
        hook(s, order("Z-42"))
        app.db.tx(Scope.SYSTEM) { update("UPDATE agg_orders SET received_at = now() - interval '20 seconds' WHERE external_id = 'Z-42'"); update("UPDATE work_periods SET closed_at = now()") }
        app.online.watch()
        assertEquals("NEW", sql(app, "SELECT state FROM agg_orders WHERE external_id = 'Z-42'") { it.getString(1) })
        assertTrue(sql(app, "SELECT issue FROM agg_orders WHERE external_id = 'Z-42'") { it.getString(1) }!!.startsWith("Auto-accept failed: Day is not started"))
    }

    // ------------------------------------------------------------------ menu, items, store, connection

    @Test fun menuItemsAndStoreReachTheIntegrator() = run { app ->
        val s = shop()
        val pizza = web("/v1/outlets/${s.outlet}/items", """{"code":"P1","name":"Pizza","categoryId":"${sql(app, "SELECT id FROM menu_categories WHERE name = 'Mains'") { it.getString(1) }}","prices":{"dineIn":30000},"taxBps":500}""").s("id")
        web("/v1/outlets/${s.outlet}/variants", """{"itemId":"$pizza","name":"Large","prices":{"dineIn":45000,"zomato":47000}}""")
        assertEquals(4, web("/v1/outlets/${s.outlet}/online/menu-push", "{}")["items"]!!.jsonPrimitive.content.toInt())
        app.online.drainOutbox()
        val menus = calls.filter { it.startsWith("POST /menu ") }.map { json.parseToJsonElement(it.substringAfter("POST /menu ")).jsonObject }
        assertEquals(listOf("ZOMATO", "SWIGGY"), menus.map { it.s("platform") })
        fun price(m: JsonObject, ref: String) = (m["items"]!!.jsonArray + m["options"]!!.jsonArray).map { it.jsonObject }.first { it.s("ref") == ref }.s("price").toLong()
        assertEquals(18000L, price(menus[0], "D1")); assertEquals(21000L, price(menus[1], "D1"))   // each platform its own price (Swiggy was never sent before)
        assertEquals(6000L, price(menus[0], "N1"))                                                    // falls back to the delivery price
        assertEquals(0L, price(menus[0], "P1")); assertEquals(47000L, price(menus[0], "V" + sql(app, "SELECT id FROM item_variants") { it.getString(1) }))

        // out of stock at the counter switches the item off online too
        assertEquals(HttpStatusCode.OK, client.post("/v1/pos/items/${s.dal}/available") { dev(s.counter.token, s.cashier); jsonBody("""{"available":false}""") }.status)
        app.online.drainOutbox()
        assertTrue(calls.last().startsWith("POST /items ") && calls.last().contains("\"refs\":[\"D1\"]") && calls.last().contains("\"available\":false"))

        // pausing needs the reject permission (a cashier needs a manager); the owner's counter can
        val denied = client.post("/v1/pos/online/store") { dev(s.counter.token, s.cashier); jsonBody("""{"platform":"ZOMATO","open":false}""") }
        assertEquals(HttpStatusCode.Forbidden, denied.status)
        assertEquals(HttpStatusCode.OK, client.post("/v1/pos/online/store") { dev(s.desk.token, s.boss); jsonBody("""{"platform":"ZOMATO","open":false}""") }.status)
        app.online.drainOutbox()
        assertTrue(calls.last().startsWith("POST /store ") && calls.last().contains("\"platform\":\"ZOMATO\""))
        assertEquals("false", client.get("/v1/pos/online") { dev(s.counter.token, s.cashier) }.obj()["storeOpen"]!!.jsonObject.s("ZOMATO"))

        // a refused call stops, alerts and can be retried from the website
        code = 401
        web("/v1/outlets/${s.outlet}/online/store", """{"platform":"ZOMATO","open":true}""")
        app.online.drainOutbox()
        val failed = json.parseToJsonElement(webGet("/v1/outlets/${s.outlet}/online/calls").bodyAsText()).jsonArray.first().jsonObject
        assertEquals("FAILED", failed.s("status")); assertTrue(failed.s("lastError").contains("keys"))
        code = 200
        web("/v1/outlets/${s.outlet}/online/calls/${failed.s("id")}/retry", "{}")
        app.online.drainOutbox()
        assertEquals("DONE", sql(app, "SELECT status FROM agg_outbox WHERE id = ?", failed.s("id").toLong()) { it.getString(1) })

        // test connection
        code = 401
        val bad = web("/v1/outlets/${s.outlet}/online/check", "{}")
        assertEquals("false", bad.s("ok")); assertTrue(calls.last().startsWith("GET /ping"))
        code = 200
        assertEquals("true", web("/v1/outlets/${s.outlet}/online/check", "{}").s("ok"))
        assertEquals("OK", json.parseToJsonElement(webGet("/v1/outlets/${s.outlet}/online/channel").bodyAsText()).jsonObject.s("status"))
    }

    @Test fun onlyTheOwnerConnectsAndOutletsStayApart() = run { app ->
        val s = shop()
        val t = shop(owner = OTHER, name = "Other Dhaba")
        hook(s, order("Z-50")); hook(t, order("Z-50"))   // the same platform id at two restaurants is two orders
        assertEquals(2L, sql(app, "SELECT count(*) FROM agg_orders") { it.getLong(1) })
        // row-level security: one outlet's events are invisible to another's
        val seen = app.db.tx(Scope(outletId = UUID.fromString(t.outlet))) { long("SELECT count(*) FROM agg_events") }
        assertEquals(1L, seen)
        assertEquals(HttpStatusCode.Forbidden, webGet("/v1/outlets/${s.outlet}/online", OTHER).status.let { if (it == HttpStatusCode.NotFound) HttpStatusCode.Forbidden else it })
        val other = aggId(app, "Z-50")
        val cross = client.get("/v1/pos/online/${sql(app, "SELECT id FROM agg_orders WHERE outlet_id = ?::uuid", t.outlet) { it.getLong(1) }}") { dev(s.counter.token, s.cashier) }
        assertEquals(HttpStatusCode.NotFound, cross.status)
        assertTrue(other > 0)
        // the order's detail keeps exactly what the integrator sent
        val d = json.parseToJsonElement(client.get("/v1/pos/online/${sql(app, "SELECT id FROM agg_orders WHERE outlet_id = ?::uuid", s.outlet) { it.getLong(1) }}") { dev(s.counter.token, s.cashier) }.bodyAsText()).jsonObject
        assertTrue(d.s("raw").contains("UP-Z-50")); assertEquals("RECEIVED", d["events"]!!.jsonArray.first().jsonObject.s("kind"))
        // a manager may not change the connection
        val mgrPhone = "9855555555"
        web("/v1/businesses/${s.biz}/members", """{"phone":"$mgrPhone","name":"Manager","role":"MANAGER"}""")
        val r = client.post("/v1/outlets/${s.outlet}/online/channel") { bearer(login(mgrPhone)); jsonBody("""{"provider":"GENERIC","apiBase":"https://evil.test","storeRef":"S1"}""") }
        assertEquals(HttpStatusCode.Forbidden, r.status)
        assertFalse(sql(app, "SELECT api_base FROM outlet_channels WHERE outlet_id = ?::uuid", s.outlet) { it.getString(1) }!!.contains("evil"))
    }
}
