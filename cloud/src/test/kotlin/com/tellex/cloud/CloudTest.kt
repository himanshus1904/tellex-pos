package com.tellex.cloud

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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.BeforeClass
import org.junit.Test
import java.sql.DriverManager
import java.util.UUID

/**
 * Runs against a real PostgreSQL (non-superuser role, so row-level security is enforced).
 * Set DINEX_TEST_DB_URL / _USER / _PASSWORD; skipped when no database is reachable.
 */
class CloudTest {
    companion object {
        val url = Env.get("DINEX_TEST_DB_URL") ?: "jdbc:postgresql://localhost:55432/tellex_test"
        val user = Env.get("DINEX_TEST_DB_USER") ?: "tellex"
        val pass = Env.get("DINEX_TEST_DB_PASSWORD") ?: "tellex"
        var available = false

        @BeforeClass @JvmStatic fun db() {
            available = runCatching { DriverManager.getConnection(url, user, pass).use { true } }.getOrDefault(false)
        }
    }

    private fun cfg() = CloudConfig(url, user, pass, env = "test", adminPhones = setOf("9000000001"), pepper = "test-pepper-test-pepper-test-pepper-00",
        publicUrl = "https://api.example.in")

    private fun reset() = DriverManager.getConnection(url, user, pass).use { c ->
        c.createStatement().use { it.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;") }
    }

    private fun run(block: suspend ApplicationTestBuilder.(CloudApp) -> Unit) {
        assumeDb(available, "PostgreSQL not available at $url")
        reset()
        val app = CloudApp(cfg())
        app.db.migrate()
        try { testApplication { application { dinex(app) }; block(app) } } finally { app.db.close() }
    }

    private fun HttpRequestBuilder.jsonBody(s: String) { contentType(ContentType.Application.Json); setBody(s) }
    private suspend fun HttpResponse.obj(): JsonObject = json.parseToJsonElement(bodyAsText()).jsonObject
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content
    private fun HttpRequestBuilder.bearer(t: String) = header("Authorization", "Bearer $t")
    private fun HttpRequestBuilder.dev(t: String, staff: String? = null) { header("Authorization", "Device $t"); staff?.let { header("X-Staff-Session", it) } }

    private suspend fun ApplicationTestBuilder.login(phone: String): String {
        val otp = client.post("/v1/auth/otp") { jsonBody("""{"phone":"$phone"}""") }.obj().s("testCode")
        val r = client.post("/v1/auth/verify") { jsonBody("""{"phone":"$phone","code":"$otp","name":"Test $phone"}""") }
        assertEquals(HttpStatusCode.OK, r.status)
        return r.obj().s("token")
    }

    private class Shop(val outlet: String, val counter: String, val cashier: String, val item: String)

    /** A signed-up restaurant with one item, a counter, a cashier signed in and the day open. */
    private suspend fun ApplicationTestBuilder.shop(token: String, name: String = "Dhaba"): Shop {
        suspend fun web(path: String, body: String): JsonObject {
            val r = client.post(path) { bearer(token); jsonBody(body) }
            assertEquals("$path ${r.bodyAsText()}", HttpStatusCode.OK, r.status)
            return r.obj()
        }
        val signup = web("/v1/signup", """{"businessName":${json.encodeToString(kotlinx.serialization.serializer<String>(), name)},"city":"Pune","ownerName":"Asha"}""")
        val biz = signup.s("id"); val o = signup["outlets"]!!.jsonArray[0].jsonObject.s("id")
        val k = web("/v1/outlets/$o/kitchens", """{"name":"Main Kitchen"}""").s("id")
        val cat = web("/v1/outlets/$o/categories", """{"name":"Mains","kitchenId":"$k"}""").s("id")
        val item = web("/v1/outlets/$o/items", """{"code":"D1","name":"Dal","categoryId":"$cat","prices":{"dineIn":50000},"taxBps":500}""").s("id")
        val code = web("/v1/outlets/$o/device-codes", """{"kind":"COUNTER","name":"Front"}""").s("code")
        val counter = client.post("/v1/devices/register") { jsonBody("""{"code":"$code","platform":"android","appVersion":"3.0.0"}""") }.obj().s("token")
        val staff = web("/v1/businesses/$biz/staff", """{"name":"Ravi","role":"CASHIER","pin":"2580"}""").s("id")
        val cashier = client.post("/v1/device/login") { dev(counter); jsonBody("""{"staffId":"$staff","pin":"2580"}""") }.obj().s("token")
        assertEquals(HttpStatusCode.OK, client.post("/v1/pos/day/open") { dev(counter, cashier); jsonBody("""{"openingCash":100000}""") }.status)
        return Shop(o, counter, cashier, item)
    }

    /** A takeaway, billed; paid in cash unless [pay] is false. Returns the bill id. */
    private suspend fun ApplicationTestBuilder.bill(s: Shop, rid: String, pay: Boolean = true): String {
        val order = client.post("/v1/pos/orders/submit") { dev(s.counter, s.cashier); jsonBody("""{"type":"TAKEAWAY","lines":[{"itemId":"${s.item}","qty":1}],"requestId":"$rid-ord"}""") }.obj().s("orderId")
        if (!pay) {
            val r = client.post("/v1/pos/bills") { dev(s.counter, s.cashier); jsonBody("""{"orderIds":["$order"],"requestId":"$rid-bill"}""") }
            assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
            return r.obj().s("id")
        }
        val total = client.post("/v1/pos/bills/preview") { dev(s.counter, s.cashier); jsonBody("""{"orderIds":["$order"]}""") }.obj().s("total")
        val r = client.post("/v1/pos/bills/quick") { dev(s.counter, s.cashier); jsonBody("""{"orderIds":["$order"],"payments":[{"mode":"CASH","amount":$total}],"requestId":"$rid-pay"}""") }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        return r.obj().s("id")
    }

    @Test fun otpLoginRules() = run {
        val bad = client.post("/v1/auth/otp") { jsonBody("""{"phone":"12345"}""") }
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        val code = client.post("/v1/auth/otp") { jsonBody("""{"phone":"9876543210"}""") }.obj().s("testCode")
        assertEquals(HttpStatusCode.TooManyRequests, client.post("/v1/auth/otp") { jsonBody("""{"phone":"9876543210"}""") }.status)
        val wrong = if (code == "123456") "654321" else "123456"
        repeat(5) { assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/auth/verify") { jsonBody("""{"phone":"9876543210","code":"$wrong"}""") }.status) }
        // locked after 5 wrong tries, even with the right code
        assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/auth/verify") { jsonBody("""{"phone":"9876543210","code":"$code"}""") }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/me") { header("Authorization", "Bearer not-a-real-token-xxxxxxxxxxxx") }.status)
    }

    @Test fun aNumberGetsOnlySoManyCodesADay() = run { app ->
        app.db.tx(Scope.SYSTEM) {
            repeat(Auth.OTP_PER_DAY.toInt()) { update("INSERT INTO otp_requests(phone, code_hash, expires_at, created_at) VALUES ('9876500000', 'x', now(), now() - interval '2 hours')") }
            update("INSERT INTO otp_requests(phone, code_hash, expires_at, created_at) VALUES ('9876511111', 'x', now(), now() - interval '25 hours')")
        }
        val r = client.post("/v1/auth/otp") { jsonBody("""{"phone":"9876500000"}""") }
        assertEquals(HttpStatusCode.TooManyRequests, r.status); assertTrue(r.bodyAsText().contains("tomorrow"))
        assertEquals("yesterday's codes do not count", HttpStatusCode.OK, client.post("/v1/auth/otp") { jsonBody("""{"phone":"9876511111"}""") }.status)
        // a test server without an SMS provider shows the code on screen and says it is a test server; production never does
        // ...but only for invited numbers, and it will not start without a guest list
        assertTrue(runCatching { Auth(app.db, cfg().copy(env = "staging")) }.isFailure)
        val staging = Auth(app.db, cfg().copy(env = "staging", testPhones = setOf("9876522222")))
        assertTrue(staging.codeOnScreen)
        assertEquals(6, staging.requestOtp("98765 22222", "1.2.3.4").testCode?.length)
        assertEquals("an admin", 6, staging.requestOtp("9000000001", "1.2.3.4").testCode?.length)
        val e = runCatching { staging.requestOtp("9876533333", "1.2.3.4") }.exceptionOrNull()
        assertTrue("$e", e is ApiError && e.code == "NOT_INVITED")
        assertEquals("""{"testServer":true,"codeOnScreen":true}""", client.get("/v1/server").bodyAsText())
    }

    @Test fun portalCookieWritesNeedTheSafetyHeader() = run {
        val otp = client.post("/v1/auth/otp") { jsonBody("""{"phone":"9876543210"}""") }.obj().s("testCode")
        val r = client.post("/v1/auth/verify") { header("X-DineX-Portal", "1"); jsonBody("""{"phone":"9876543210","code":"$otp"}""") }
        val cookie = r.headers["Set-Cookie"]!!.substringBefore(';')
        assertTrue(cookie.startsWith("dx_portal=") && r.headers["Set-Cookie"]!!.contains("HttpOnly"))
        assertEquals("", r.obj().s("token"))  // the website never sees the token
        assertEquals(HttpStatusCode.OK, client.get("/v1/me") { header("Cookie", cookie) }.status)
        val body = """{"businessName":"Xy Cafe","city":"Pune","ownerName":"Xy"}"""
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/signup") { header("Cookie", cookie); jsonBody(body) }.status)
        assertEquals(HttpStatusCode.OK, client.post("/v1/signup") { header("Cookie", cookie); header("X-DineX", "1"); jsonBody(body) }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/../etc/passwd").status)
    }

    /** The QR on the website opens the DineX app: dinex://register with the server address and the one-time code. */
    @Test fun aDeviceCodeIsShownAsADineXLink() = run {
        val t = login("9876543212")
        val biz = client.post("/v1/signup") { bearer(t); jsonBody("""{"businessName":"Qr Cafe","city":"Pune","ownerName":"Q"}""") }.obj()
        val o = biz["outlets"]!!.jsonArray[0].jsonObject.s("id")
        val r = client.post("/v1/outlets/$o/device-codes") { bearer(t); jsonBody("""{"kind":"COUNTER","name":"Front"}""") }.obj()
        val link = r.s("appLink")
        // the server address is URL-encoded inside the link; the code is the typed code without its dash
        assertTrue(link, link.startsWith("dinex://register?server=https%3A%2F%2F") && link.endsWith("&code=" + r.s("code").replace("-", "")))
        assertTrue(r.s("webLink").contains("/pos/register?code="))
    }

    /** A browser signed in before the DineX rename still carries tlx_portal and sends X-Tellex: it must keep working. */
    @Test fun theOldCookieAndHeaderNamesStillWork() = run {
        val otp = client.post("/v1/auth/otp") { jsonBody("""{"phone":"9876543211"}""") }.obj().s("testCode")
        val r = client.post("/v1/auth/verify") { header("X-Tellex-Portal", "1"); jsonBody("""{"phone":"9876543211","code":"$otp"}""") }
        assertEquals(HttpStatusCode.OK, r.status)
        val token = r.headers["Set-Cookie"]!!.substringBefore(';').substringAfter('=')
        assertTrue(r.headers["Set-Cookie"]!!.startsWith("dx_portal="))           // new sign-ins get the new name
        val old = "tlx_portal=$token"
        assertEquals(HttpStatusCode.OK, client.get("/v1/me") { header("Cookie", old) }.status)
        val body = """{"businessName":"Old Cafe","city":"Pune","ownerName":"Old"}"""
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/signup") { header("Cookie", old); jsonBody(body) }.status)
        assertEquals(HttpStatusCode.OK, client.post("/v1/signup") { header("Cookie", old); header("X-Tellex", "1"); jsonBody(body) }.status)
        // signing out clears both names
        val out = client.post("/v1/auth/logout") { header("Cookie", old); header("X-DineX", "1") }
        val cleared = out.headers.getAll("Set-Cookie").orEmpty().map { it.substringBefore('=') }
        assertTrue(cleared.toString(), "dx_portal" in cleared && "tlx_portal" in cleared)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/me") { header("Cookie", old) }.status)
    }

    @Test fun theOldTabletSyncIsGone() = run { app ->
        val t = login("9876543210"); val s = shop(t)
        for (path in listOf("/v1/sync/push", "/v1/sync/snapshot/start", "/v1/outlets"))
            assertEquals(path, HttpStatusCode.NotFound, client.post(path) { dev(s.counter); jsonBody("{}") }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/device/hello") { dev(s.counter) }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/app.js").status)
        assertEquals(HttpStatusCode.OK, client.get("/bill.css").status)
        runBlocking { app.db.tx(Scope.SYSTEM) { assertEquals(0L, long("SELECT COUNT(*) FROM pg_tables WHERE tablename IN ('sync_rows', 'sync_cursors', 'config_changes')")) } }
    }

    @Test fun tenantsAreIsolated() = run { app ->
        val a = login("9876543210"); val sa = shop(a, "Outlet A")
        bill(sa, "r-iso-0001")
        val b = login("9822222222"); shop(b, "Outlet B")
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/outlets/${sa.outlet}/bills") { bearer(b) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/admin/businesses") { bearer(b) }.status)
        // the database itself hides other tenants' rows, even for a query without any WHERE
        val accountB = UUID.fromString(client.get("/v1/me") { bearer(b) }.obj()["account"]!!.jsonObject.s("id"))
        runBlocking {
            assertEquals(0L, app.db.tx(Scope(accountId = accountB)) { long("SELECT COUNT(*) FROM bills") })
            assertEquals(1L, app.db.tx(Scope(accountId = accountB)) { long("SELECT COUNT(*) FROM outlets") })
            assertEquals(1L, app.db.tx(Scope(outletId = UUID.fromString(sa.outlet))) { long("SELECT COUNT(*) FROM bills") })
        }
    }

    @Test fun billPageIsPublicByLinkAndEscaped() = run { app ->
        val t = login("9876543210"); val s = shop(t, "<script>alert(1)</script> Dhaba")
        val id = bill(s, "r-page-0001")
        val page = client.get("/b/$id")
        assertEquals(HttpStatusCode.OK, page.status)
        val html = page.bodyAsText()
        assertTrue(html, html.contains("&lt;script&gt;") && !html.contains("<script>alert"))
        assertTrue(html.contains("₹525.00"))
        assertTrue(html, html.contains("Powered by DineX · © ") && html.contains("Tellex Communications Private Limited"))
        assertTrue(page.headers["Content-Security-Policy"]!!.contains("default-src 'none'"))
        // the page links the restaurant's colour as a stylesheet of its own address (its CSP allows no inline styles): the DineX default first
        assertTrue(html, html.contains("""href="/b/$id/theme.css""""))
        assertTrue(client.get("/b/$id/theme.css").bodyAsText().contains("--brand:" + Theme.default.tokens.primary))
        runBlocking { app.db.tx(Scope.SYSTEM) { update("UPDATE businesses SET theme_primary = '#0A7D3E' WHERE id = (SELECT business_id FROM outlets WHERE id = ?)", UUID.fromString(s.outlet)) } }
        val green = client.get("/b/$id/theme.css").bodyAsText()
        assertTrue(green, green.contains("--brand:#0A7D3E;--on-brand:#FFFFFF"))
        assertEquals("a short code reaches the same colour", green, client.get("/b/${BillLinks.code(UUID.fromString(id))}/theme.css").bodyAsText())
        // the short code in SMS links opens the same page
        val code = BillLinks.code(UUID.fromString(id))
        assertEquals(html, client.get("/b/$code").bodyAsText())
        // an unpaid bill says so and offers UPI only when the outlet has a UPI ID
        val unpaid = client.get("/b/${bill(s, "r-page-0002", pay = false)}").bodyAsText()
        assertTrue(unpaid.contains("Not paid yet"))
        assertEquals(HttpStatusCode.NotFound, client.get("/b/${UUID.randomUUID()}").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/b/not-a-uuid").status)
    }

    @Test fun silentOutletAlertOncePerDay() = run { app ->
        val t = login("9876543210"); val s = shop(t)
        bill(s, "r-silent-01")
        runBlocking {
            app.jobs.silentOutlets()                                  // the counter is online: nothing to say
            assertEquals(0L, app.db.tx(Scope.SYSTEM) { long("SELECT COUNT(*) FROM cloud_audit WHERE action = 'ALERT_SILENT'") })
            app.db.tx(Scope.SYSTEM) { update("UPDATE devices SET last_seen = now() - interval '30 hours'") }
            app.jobs.silentOutlets(); app.jobs.silentOutlets()
            assertEquals(1L, app.db.tx(Scope.SYSTEM) { long("SELECT COUNT(*) FROM cloud_audit WHERE action = 'ALERT_SILENT'") })
        }
    }
}
