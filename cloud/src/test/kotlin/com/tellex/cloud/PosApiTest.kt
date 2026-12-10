package com.tellex.cloud

import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.DriverManager
import java.util.UUID

/** The POS API over HTTP: device + PIN session, website setup, KOT, bill, print station, error codes, live socket. */
class PosApiTest {
    private val url = PosTest.url; private val user = PosTest.user; private val pass = PosTest.pass
    private val owner = "9822222222"
    private val tokens = HashMap<String, String>()

    private fun run(block: suspend ApplicationTestBuilder.(CloudApp) -> Unit) {
        PosTest.db()
        assumeDb(PosTest.available, "PostgreSQL not available at $url")
        DriverManager.getConnection(url, user, pass).use { c -> c.createStatement().use { it.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;") } }
        tokens.clear()
        val app = CloudApp(CloudConfig(url, user, pass, env = "test", pepper = PosTest.PEPPER, publicUrl = "https://api.example.in", webUrl = "https://app.example.in"))
        app.db.migrate()
        try { testApplication { application { tellex(app) }; block(app) } } finally { app.db.close() }
    }

    private fun HttpRequestBuilder.jsonBody(s: String) { contentType(ContentType.Application.Json); setBody(s) }
    private suspend fun HttpResponse.obj(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject
    private suspend fun HttpResponse.arr(): JsonArray = Json.parseToJsonElement(bodyAsText()).jsonArray
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content
    private fun HttpRequestBuilder.bearer(t: String) = header("Authorization", "Bearer $t")
    private fun HttpRequestBuilder.dev(t: String, staff: String? = null) { header("Authorization", "Device $t"); staff?.let { header("X-Staff-Session", it) } }

    private suspend fun ApplicationTestBuilder.login(phone: String): String = tokens.getOrPut(phone) {
        val otp = client.post("/v1/auth/otp") { jsonBody("""{"phone":"$phone"}""") }.obj().s("testCode")
        client.post("/v1/auth/verify") { jsonBody("""{"phone":"$phone","code":"$otp","name":"Owner"}""") }.obj().s("token")
    }

    /** POST as the owner on the website; asserts 200 and returns the body. */
    private suspend fun ApplicationTestBuilder.web(path: String, body: String): JsonObject {
        val r = client.post(path) { bearer(login(owner)); jsonBody(body) }
        assertEquals("$path ${r.bodyAsText()}", HttpStatusCode.OK, r.status)
        return r.obj()
    }

    private class Device(val id: String, val token: String)
    private suspend fun ApplicationTestBuilder.device(outlet: String, kind: String): Device {
        val code = web("/v1/outlets/$outlet/device-codes", """{"kind":"$kind","name":"$kind 1"}""").s("code")
        val r = client.post("/v1/devices/register") { jsonBody("""{"code":"$code","platform":"android","appVersion":"3.0.0"}""") }.obj()
        return Device(r.s("deviceId"), r.s("token"))
    }
    private suspend fun ApplicationTestBuilder.pin(d: Device, business: String, name: String, role: String, pin: String): String {
        val staff = web("/v1/businesses/$business/staff", """{"name":"$name","role":"$role","pin":"$pin"}""").s("id")
        val r = client.post("/v1/device/login") { dev(d.token); jsonBody("""{"staffId":"$staff","pin":"$pin"}""") }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        return r.obj().s("token")
    }

    @Test fun aRestaurantDayOverHttp() = run { app ->
        val signup = client.post("/v1/signup") { bearer(login(owner)); jsonBody("""{"businessName":"Spice Route","city":"Pune","ownerName":"Asha"}""") }.obj()
        val biz = signup.s("id"); val o = signup["outlets"]!!.jsonArray[0].jsonObject.s("id")

        // website setup
        val k = web("/v1/outlets/$o/kitchens", """{"name":"Main Kitchen"}""").s("id")
        val cat = web("/v1/outlets/$o/categories", """{"name":"Starters","kitchenId":"$k"}""").s("id")
        val item = web("/v1/outlets/$o/items", """{"code":"P1","name":"Paneer Tikka","categoryId":"$cat","prices":{"dineIn":20000},"taxBps":500}""").s("id")
        val area = web("/v1/outlets/$o/areas", """{"name":"Hall"}""").s("id")
        val table = web("/v1/outlets/$o/tables", """{"areaId":"$area","name":"T1"}""").s("id")
        val counter = device(o, "COUNTER"); val phone = device(o, "WAITER")
        web("/v1/outlets/$o/printers", """{"name":"Counter","connection":"NETWORK","address":"192.168.1.60","stationDeviceId":"${counter.id}","isBillPrinter":true}""")
        assertEquals(1, client.get("/v1/outlets/$o/printers") { bearer(login(owner)) }.arr().size)

        val cashier = pin(counter, biz, "Ravi", "CASHIER", "2580")
        val waiter = pin(phone, biz, "Raju", "WAITER", "1470")

        // no staff session, no POS
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/pos/floor") { dev(counter.token) }.status)
        // the day must be open
        val early = client.post("/v1/pos/orders/submit") { dev(phone.token, waiter); jsonBody("""{"type":"DINE_IN","tableId":"$table","lines":[{"itemId":"$item","qty":1}],"requestId":"r-early-1"}""") }
        assertEquals(HttpStatusCode.Conflict, early.status); assertEquals("RULE", early.obj().s("code")); assertTrue(early.obj().s("hi").isNotBlank())
        assertEquals(HttpStatusCode.OK, client.post("/v1/pos/day/open") { dev(counter.token, cashier); jsonBody("""{"openingCash":100000}""") }.status)

        val menu = client.get("/v1/pos/menu") { dev(phone.token) }.obj()
        assertEquals("Paneer Tikka", menu["items"]!!.jsonArray.single().jsonObject.s("name"))

        // a waiter's double tap: one KOT
        val body = """{"type":"DINE_IN","tableId":"$table","lines":[{"itemId":"$item","qty":2,"note":"less spicy"}],"requestId":"r-kot-0001"}"""
        val a = client.post("/v1/pos/orders/submit") { dev(phone.token, waiter); jsonBody(body) }.obj()
        val b = client.post("/v1/pos/orders/submit") { dev(phone.token, waiter); jsonBody(body) }.obj()
        assertEquals(a.s("orderId"), b.s("orderId")); assertEquals("true", b.s("repeated"))
        val orderId = a.s("orderId")

        val floor = client.get("/v1/pos/floor") { dev(counter.token, cashier) }.obj()
        assertEquals(orderId, floor["tables"]!!.jsonArray.single().jsonObject["order"]!!.jsonObject.s("id"))
        val order = client.get("/v1/pos/orders/$orderId") { dev(phone.token, waiter) }.obj()
        assertEquals("less spicy", order["items"]!!.jsonArray.single().jsonObject.s("note"))

        // the KOT went to the bill printer (no kitchen printer); the counter prints it
        val jobs = client.post("/v1/print/claim") { dev(counter.token) }.arr()
        val kot = jobs.single().jsonObject
        assertEquals("KOT", kot.s("kind")); assertTrue(kot.s("escpos").length > 1000)
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/print/claim") { dev(phone.token) }.status)
        assertEquals(HttpStatusCode.OK, client.post("/v1/print/${kot.s("id")}/done") { dev(counter.token); jsonBody("""{"ok":true}""") }.status)

        // the waiter cannot bill; the cashier bills and takes cash
        val quick = """{"orderIds":["$orderId"],"payments":[{"mode":"CASH","amount":42000}],"requestId":"r-pay-0001"}"""
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/pos/bills/quick") { dev(phone.token, waiter); jsonBody(quick) }.status)
        val paid = client.post("/v1/pos/bills/quick") { dev(counter.token, cashier); jsonBody(quick) }
        assertEquals(paid.bodyAsText(), HttpStatusCode.OK, paid.status)
        val billId = paid.obj().s("id")
        val bill = client.get("/v1/pos/bills/$billId") { dev(counter.token, cashier) }.obj()
        assertEquals("42000", bill["brief"]!!.jsonObject.s("total")); assertEquals("PAID", bill["brief"]!!.jsonObject.s("status"))
        assertEquals(billId, client.get("/v1/outlets/$o/bills") { bearer(login(owner)) }.arr().single().jsonObject.s("id"))

        // a cashier may not cancel a paid bill alone: the refusal names the permission so the screen can ask a manager
        val void = client.post("/v1/pos/bills/$billId/void") { dev(counter.token, cashier); jsonBody("""{"reason":"wrong table"}""") }
        assertEquals(HttpStatusCode.Forbidden, void.status)
        assertEquals("APPROVAL_NEEDED", void.obj().s("code")); assertEquals("VOID_BILL", void.obj().s("perm"))

        // bad input is a clear 400, not a crash
        assertEquals("a bad id in the path is simply not found", HttpStatusCode.NotFound, client.get("/v1/pos/orders/not-a-uuid") { dev(counter.token, cashier) }.status)
        val badId = client.post("/v1/pos/orders/submit") { dev(phone.token, waiter); jsonBody("""{"type":"DINE_IN","lines":[{"itemId":"nope","qty":1}],"requestId":"r-bad-0001"}""") }
        assertEquals(HttpStatusCode.BadRequest, badId.status)
        assertEquals(HttpStatusCode.BadRequest, client.post("/v1/pos/orders/submit") { dev(phone.token, waiter); jsonBody("{") }.status)

        // another restaurant's owner sees nothing of this one
        val other = "9833333333"
        client.post("/v1/signup") { bearer(login(other)); jsonBody("""{"businessName":"Other","city":"Pune","ownerName":"B"}""") }
        assertEquals("not even told it exists", HttpStatusCode.NotFound, client.get("/v1/outlets/$o/floor") { bearer(login(other)) }.status)
    }

    @Test fun aCashierCannotGiveCreditOrLiftALimit() = run { _ ->
        val signup = client.post("/v1/signup") { bearer(login(owner)); jsonBody("""{"businessName":"Spice Route","city":"Pune","ownerName":"Asha"}""") }.obj()
        val biz = signup.s("id"); val o = signup["outlets"]!!.jsonArray[0].jsonObject.s("id")
        val counter = device(o, "COUNTER")
        val cashier = pin(counter, biz, "Ravi", "CASHIER", "2580")
        val credit = client.post("/v1/pos/customers") { dev(counter.token, cashier); jsonBody("""{"name":"Mehta","phone":"9811111111","isCredit":true,"creditLimit":0}""") }
        assertEquals(credit.bodyAsText(), HttpStatusCode.Conflict, credit.status)
        assertTrue(credit.bodyAsText().contains("manager"))
        // an ordinary customer is fine; giving that customer credit later is not
        val id = client.post("/v1/pos/customers") { dev(counter.token, cashier); jsonBody("""{"name":"Mehta","phone":"9811111111"}""") }.obj().s("id")
        assertEquals(HttpStatusCode.Conflict, client.post("/v1/pos/customers") { dev(counter.token, cashier)
            jsonBody("""{"id":"$id","name":"Mehta","phone":"9811111111","isCredit":true,"creditLimit":500000}""") }.status)
        // the owner on the website can
        assertEquals(HttpStatusCode.OK, client.post("/v1/outlets/$o/customers") { bearer(login(owner))
            jsonBody("""{"id":"$id","name":"Mehta","phone":"9811111111","isCredit":true,"creditLimit":500000}""") }.status)
    }

    @Test fun outletAccessIsCheckedOnEveryCallAndManagersStayInTheirOutlets() = run { _ ->
        val signup = client.post("/v1/signup") { bearer(login(owner)); jsonBody("""{"businessName":"Spice Route","city":"Pune","ownerName":"Asha"}""") }.obj()
        val biz = signup.s("id"); val a = signup["outlets"]!!.jsonArray[0].jsonObject.s("id")
        val b = client.post("/v1/businesses/$biz/outlets") { bearer(login(owner)); jsonBody("""{"name":"Spice Route Baner"}""") }.obj().s("id")
        val counter = device(a, "COUNTER")
        val staffId = web("/v1/businesses/$biz/staff", """{"name":"Ravi","role":"CASHIER","pin":"2580","allOutlets":false,"outlets":["$a"]}""").s("id")
        val login = client.post("/v1/device/login") { dev(counter.token); jsonBody("""{"staffId":"$staffId","pin":"2580"}""") }.obj().s("token")
        assertEquals(HttpStatusCode.OK, client.get("/v1/pos/floor") { dev(counter.token, login) }.status)
        // moved to the other outlet: the open session at this outlet stops working at once
        web("/v1/businesses/$biz/staff", """{"id":"$staffId","name":"Ravi","role":"CASHIER","allOutlets":false,"outlets":["$b"]}""")
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/pos/floor") { dev(counter.token, login) }.status)

        // a manager of outlet A only
        val mgr = "9844444444"
        web("/v1/businesses/$biz/members", """{"phone":"$mgr","name":"Manju","role":"MANAGER","allOutlets":false,"outlets":["$a"]}""")
        suspend fun asMgr(body: String) = client.post("/v1/businesses/$biz/staff") { bearer(login(mgr)); jsonBody(body) }
        assertEquals("a cashier for every outlet", HttpStatusCode.Forbidden, asMgr("""{"name":"Kiran","role":"CASHIER","pin":"3691","allOutlets":true}""").status)
        assertEquals("a cashier at outlet B", HttpStatusCode.Forbidden, asMgr("""{"name":"Kiran","role":"CASHIER","pin":"3691","allOutlets":false,"outlets":["$b"]}""").status)
        assertEquals("Ravi now works at B", HttpStatusCode.Forbidden,
            asMgr("""{"id":"$staffId","name":"Ravi","role":"CASHIER","pin":"1470","allOutlets":false,"outlets":["$a"]}""").status)
        val ok = asMgr("""{"name":"Kiran","role":"CASHIER","pin":"3691","allOutlets":false,"outlets":["$a"]}""")
        assertEquals(ok.bodyAsText(), HttpStatusCode.OK, ok.status)
        val seen = client.get("/v1/businesses/$biz/staff") { bearer(login(mgr)) }.arr().map { it.jsonObject.s("name") }
        assertTrue("$seen", "Kiran" in seen && "Ravi" !in seen)
    }

    @Test fun liveSocketPingsTheOutletsDevices() = run { app ->
        val signup = client.post("/v1/signup") { bearer(login(owner)); jsonBody("""{"businessName":"Spice Route","city":"Pune","ownerName":"Asha"}""") }.obj()
        val biz = signup.s("id"); val o = signup["outlets"]!!.jsonArray[0].jsonObject.s("id")
        val counter = device(o, "COUNTER")
        val cashier = pin(counter, biz, "Ravi", "CASHIER", "2580")
        val bg = CoroutineScope(SupervisorJob())
        app.live.listen(bg, app.cfg)
        try {
            val ws = createClient { install(WebSockets) }
            // a stranger's socket is closed straight away
            ws.webSocket("/v1/live", request = { header("Authorization", "Device nope") }) {
                assertTrue(incoming.receiveCatching().getOrNull() == null)
            }
            ws.webSocket("/v1/live", request = { dev(counter.token) }) {
                assertTrue((incoming.receive() as Frame.Text).readText().contains("hello"))
                assertEquals(1, app.live.connected(UUID.fromString(o)))
                delay(1500)   // let the LISTEN connection start
                assertEquals(HttpStatusCode.OK, client.post("/v1/pos/day/open") { dev(counter.token, cashier); jsonBody("""{"openingCash":0}""") }.status)
                val got = withTimeout(10_000) {
                    var t: String
                    do { t = (incoming.receive() as Frame.Text).readText() } while (!t.contains("changed"))
                    t
                }
                assertTrue(got, got.contains("\"day\""))
            }
        } finally { bg.cancel() }
    }

    @Test fun aWebsiteOnAnotherAddressJoinsLiveWithAOneUsePass() = run { app ->
        val signup = client.post("/v1/signup") { bearer(login(owner)); jsonBody("""{"businessName":"Spice Route","city":"Pune","ownerName":"Asha"}""") }.obj()
        val o = signup["outlets"]!!.jsonArray[0].jsonObject.s("id")
        val counter = device(o, "COUNTER")
        suspend fun pass(req: HttpRequestBuilder.() -> Unit, q: String = "") = client.post("/v1/live/ticket$q") { req() }
        assertEquals(HttpStatusCode.Unauthorized, pass({ header("X-Tellex", "1") }, "?outlet=$o").status)
        val stranger = login("9876500077"); val me = login(owner)
        assertEquals("another business's outlet", HttpStatusCode.NotFound, pass({ bearer(stranger) }, "?outlet=$o").status)
        val web = pass({ bearer(me) }, "?outlet=$o").obj().s("ticket")
        val ws = createClient { install(WebSockets) }
        ws.webSocket("/v1/live?ticket=$web") {
            assertTrue((incoming.receive() as Frame.Text).readText().contains("hello"))
            assertEquals(1, app.live.connected(UUID.fromString(o)))
        }
        ws.webSocket("/v1/live?ticket=$web") { assertTrue("a pass works once", incoming.receiveCatching().getOrNull() == null) }

        val old = pass({ dev(counter.token) }).obj().s("ticket")
        app.db.tx(Scope.SYSTEM) { update("UPDATE live_tickets SET expires_at = now() - interval '1 second'") }
        ws.webSocket("/v1/live?ticket=$old") { assertTrue("an old pass is refused", incoming.receiveCatching().getOrNull() == null) }
        val dev = pass({ dev(counter.token) }).obj().s("ticket")
        app.db.tx(Scope.SYSTEM) { update("UPDATE devices SET revoked_at = now() WHERE id = ?::uuid", counter.id) }
        ws.webSocket("/v1/live?ticket=$dev") { assertTrue("a removed device's pass is refused", incoming.receiveCatching().getOrNull() == null) }
        ws.webSocket("/v1/live?ticket=" + "x".repeat(32)) { assertTrue(incoming.receiveCatching().getOrNull() == null) }
    }

    @Test fun severalDevicesCanBeSetUpTogether() = run { _ ->
        val o = client.post("/v1/signup") { bearer(login(owner)); jsonBody("""{"businessName":"Spice Route","city":"Pune","ownerName":"Asha"}""") }.obj()["outlets"]!!.jsonArray[0].jsonObject.s("id")
        val codes = (1..6).map { web("/v1/outlets/$o/device-codes", """{"kind":"WAITER"}""").s("code") }
        // the owner made codes for six phones before walking over to them: the newest five work, the oldest was closed
        assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/devices/register") { jsonBody("""{"code":"${codes[0]}"}""") }.status)
        codes.drop(1).forEach { c ->
            val r = client.post("/v1/devices/register") { jsonBody("""{"code":"$c","platform":"android"}""") }
            assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        }
    }
}
