package com.tellex.cloud

import com.tellex.pos.core.Perm
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.BeforeClass
import org.junit.Test
import java.sql.DriverManager
import java.util.UUID

/** v3 tenancy: sign-up, Tellex-created restaurants, staff with PINs, registered devices, approvals, isolation. Real PostgreSQL. */
class TenancyTest {
    companion object {
        val url = System.getenv("TELLEX_TEST_DB_URL") ?: "jdbc:postgresql://localhost:55432/tellex_test"
        val user = System.getenv("TELLEX_TEST_DB_USER") ?: "tellex"
        val pass = System.getenv("TELLEX_TEST_DB_PASSWORD") ?: "tellex"
        var available = false
        const val ADMIN = "9000000001"
        const val WEB = "https://app.example.in"

        @BeforeClass @JvmStatic fun db() { available = runCatching { DriverManager.getConnection(url, user, pass).use { true } }.getOrDefault(false) }
    }

    private fun cfg() = CloudConfig(url, user, pass, env = "test", adminPhones = setOf(ADMIN), pepper = "test-pepper-test-pepper-test-pepper-00",
        publicUrl = "https://api.example.in", webUrl = WEB)

    private val tokens = HashMap<String, String>()

    private fun run(block: suspend ApplicationTestBuilder.(CloudApp) -> Unit) {
        assumeDb(available, "PostgreSQL not available at $url")
        DriverManager.getConnection(url, user, pass).use { c -> c.createStatement().use { it.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;") } }
        tokens.clear()
        val app = CloudApp(cfg())
        app.db.migrate()
        try { testApplication { application { tellex(app) }; block(app) } } finally { app.db.close() }
    }

    /** Direct SQL as Tellex admin (row-level security is forced even for the table owner). */
    private fun sql(q: String) = DriverManager.getConnection(url, user, pass).use { c -> c.createStatement().use { it.execute("SELECT set_config('app.admin', 'on', false)"); it.execute(q) } }

    private fun HttpRequestBuilder.jsonBody(s: String) { contentType(ContentType.Application.Json); setBody(s) }
    private suspend fun HttpResponse.obj(): JsonObject = kotlinx.serialization.json.Json.parseToJsonElement(bodyAsText()).jsonObject
    private suspend fun HttpResponse.arr(): JsonArray = kotlinx.serialization.json.Json.parseToJsonElement(bodyAsText()).jsonArray
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content

    private suspend fun ApplicationTestBuilder.login(phone: String): String = tokens.getOrPut(phone) {
        val otp = client.post("/v1/auth/otp") { jsonBody("""{"phone":"$phone"}""") }.obj().s("testCode")
        client.post("/v1/auth/verify") { jsonBody("""{"phone":"$phone","code":"$otp","name":"P $phone"}""") }.obj().s("token")
    }
    private fun HttpRequestBuilder.bearer(t: String) = header("Authorization", "Bearer $t")
    private fun HttpRequestBuilder.dev(t: String, staff: String? = null) { header("Authorization", "Device $t"); staff?.let { header("X-Staff-Session", it) } }

    /** Self sign-up; returns business id and outlet id. */
    private suspend fun ApplicationTestBuilder.signup(phone: String, name: String = "Sharma Dhaba"): Pair<String, String> {
        val r = client.post("/v1/signup") { bearer(login(phone)); jsonBody("""{"businessName":"$name","city":"Indore","ownerName":"Ramesh"}""") }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        val b = r.obj()
        return b.s("id") to b["outlets"]!!.jsonArray[0].jsonObject.s("id")
    }

    private suspend fun ApplicationTestBuilder.code(owner: String, outlet: String, kind: String): String {
        val r = client.post("/v1/outlets/$outlet/device-codes") { bearer(login(owner)); jsonBody("""{"kind":"$kind","name":"Counter 1"}""") }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        return r.obj().s("code")
    }

    private suspend fun ApplicationTestBuilder.register(code: String): JsonObject {
        val r = client.post("/v1/devices/register") { jsonBody("""{"code":"$code","platform":"android","appVersion":"3.0.0"}""") }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        return r.obj()
    }

    private suspend fun ApplicationTestBuilder.addStaff(owner: String, business: String, name: String, role: String, pin: String): String {
        val r = client.post("/v1/businesses/$business/staff") { bearer(login(owner)); jsonBody("""{"name":"$name","role":"$role","pin":"$pin"}""") }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        return r.obj().s("id")
    }

    private suspend fun ApplicationTestBuilder.pinLogin(device: String, staffId: String, pin: String): HttpResponse =
        client.post("/v1/device/login") { dev(device); jsonBody("""{"staffId":"$staffId","pin":"$pin"}""") }

    @Test fun selfSignupStartsATrialThatTellexReviews() = run { _ ->
        val (b, o) = signup("9811111111")
        val mine = client.get("/v1/businesses") { bearer(login("9811111111")) }.arr()
        assertEquals(1, mine.size)
        val biz = mine[0].jsonObject
        assertEquals("PENDING", biz.s("status")); assertEquals("OWNER", biz.s("role"))
        val outlet = biz["outlets"]!!.jsonArray[0].jsonObject
        assertEquals("TRIAL", outlet.s("status")); assertEquals("true", outlet.s("usable"))
        // the owner also gets a staff profile (PIN set later) linked to their account
        val staff = client.get("/v1/businesses/$b/staff") { bearer(login("9811111111")) }.arr()
        assertEquals("OWNER", staff[0].jsonObject.s("role")); assertEquals("false", staff[0].jsonObject.s("hasPin")); assertEquals("true", staff[0].jsonObject.s("linkedAccount"))

        // Tellex sees it under new sign-ups, approves it; a stopped business can no longer be used
        val pending = client.get("/v1/admin/businesses?status=PENDING") { bearer(login(ADMIN)) }.arr()
        assertEquals(b, pending[0].jsonObject.s("id"))
        assertEquals(HttpStatusCode.OK, client.post("/v1/admin/businesses/$b/status") { bearer(login(ADMIN)); jsonBody("""{"status":"ACTIVE"}""") }.status)
        assertEquals("ACTIVE", client.get("/v1/businesses") { bearer(login("9811111111")) }.arr()[0].jsonObject.s("status"))
        client.post("/v1/admin/businesses/$b/status") { bearer(login(ADMIN)); jsonBody("""{"status":"STOPPED","note":"unpaid"}""") }
        val stopped = client.get("/v1/businesses") { bearer(login("9811111111")) }.arr()[0].jsonObject["outlets"]!!.jsonArray[0].jsonObject
        assertEquals("false", stopped.s("usable"))
        assertEquals(HttpStatusCode.BadRequest, client.post("/v1/outlets/$o/device-codes") { bearer(login("9811111111")); jsonBody("""{"kind":"COUNTER"}""") }.status)

        // non-admins cannot use the admin console; sign-ups can be switched off
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/admin/businesses") { bearer(login("9811111111")) }.status)
        client.post("/v1/admin/settings") { bearer(login(ADMIN)); jsonBody("""{"signupEnabled":false,"trialDays":7}""") }
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/signup") { bearer(login("9822222222")); jsonBody("""{"businessName":"Late Cafe"}""") }.status)
    }

    @Test fun tellexCreatesARestaurantAndInvitesTheOwner() = run { _ ->
        val r = client.post("/v1/admin/businesses") { bearer(login(ADMIN)); jsonBody("""{"name":"Gupta Bhojnalaya","city":"Pune","ownerPhone":"98333 33333","ownerName":"Gupta","plan":"YEARLY","planExpires":"2099-12-31"}""") }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        val mine = client.get("/v1/businesses") { bearer(login("9833333333")) }.arr()
        assertEquals("Gupta Bhojnalaya", mine[0].jsonObject.s("name")); assertEquals("ACTIVE", mine[0].jsonObject.s("status"))
        val outlet = mine[0].jsonObject["outlets"]!!.jsonArray[0].jsonObject
        assertEquals("ACTIVE", outlet.s("status")); assertEquals("2099-12-31", outlet.s("planExpires"))
        // an expired plan makes the outlet unusable with a clear reason
        client.post("/v1/admin/outlets/${outlet.s("id")}/plan") { bearer(login(ADMIN)); jsonBody("""{"planExpires":"2020-01-01","addons":"ai, recon"}""") }
        val after = client.get("/v1/businesses") { bearer(login("9833333333")) }.arr()[0].jsonObject["outlets"]!!.jsonArray[0].jsonObject
        assertEquals("false", after.s("usable")); assertTrue(after.s("reason").contains("renew"))
        assertEquals(listOf("AI", "RECON"), after["addons"]!!.jsonArray.map { it.jsonPrimitive.content })
        // admins managed in the console; server-set admins cannot be removed there
        client.post("/v1/admin/admins") { bearer(login(ADMIN)); jsonBody("""{"phone":"9844444444","name":"Asha"}""") }
        assertEquals(HttpStatusCode.OK, client.get("/v1/admin/businesses") { bearer(login("9844444444")) }.status)
        assertEquals(HttpStatusCode.BadRequest, client.delete("/v1/admin/admins/$ADMIN") { bearer(login("9844444444")) }.status)
    }

    @Test fun profileAndSettingsAreValidatedAndIsolated() = run { _ ->
        val (_, o) = signup("9811111111")
        val (_, other) = signup("9822222222", "Other Cafe")
        val good = """{"name":"Sharma Dhaba MG Road","gstin":"27AAPFU0939F1ZV","fssai":"12345678901234","phone":"9811111111","upiId":"sharma@okaxis","billPrefix":"MG/","timezone":"Asia/Kolkata","setupDone":true}"""
        val saved = client.put("/v1/outlets/$o/profile") { bearer(login("9811111111")); jsonBody(good) }
        assertEquals(saved.bodyAsText(), HttpStatusCode.OK, saved.status)
        assertEquals("27AAPFU0939F1ZV", client.get("/v1/outlets/$o/profile") { bearer(login("9811111111")) }.obj().s("gstin"))
        assertEquals(HttpStatusCode.BadRequest, client.put("/v1/outlets/$o/profile") { bearer(login("9811111111")); jsonBody(good.replace("27AAPFU0939F1ZV", "27AAPFU0939F1ZX")) }.status)
        assertEquals(HttpStatusCode.BadRequest, client.put("/v1/outlets/$o/settings") { bearer(login("9811111111")); jsonBody("""{"idleLockMinutes":0}""") }.status)
        assertEquals(HttpStatusCode.OK, client.put("/v1/outlets/$o/settings") { bearer(login("9811111111")); jsonBody("""{"idleLockMinutes":5,"discountCapBps":800}""") }.status)
        // another restaurant cannot see or change it (row-level security plus role checks)
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/outlets/$o/profile") { bearer(login("9822222222")) }.status)
        assertEquals(HttpStatusCode.NotFound, client.put("/v1/outlets/$o/settings") { bearer(login("9822222222")); jsonBody("""{}""") }.status)
        // Tellex support can look (audited) but not change
        assertEquals(HttpStatusCode.OK, client.get("/v1/outlets/$other/profile") { bearer(login(ADMIN)) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.put("/v1/outlets/$other/settings") { bearer(login(ADMIN)); jsonBody("""{}""") }.status)
        val audited = DriverManager.getConnection(url, user, pass).use { c -> c.createStatement().use { s -> s.executeQuery("SELECT COUNT(*) FROM cloud_audit WHERE action = 'SUPPORT_VIEW'").use { it.next(); it.getInt(1) } } }
        assertEquals(1, audited)
    }

    @Test fun managersAndAccountantsGetTheRightAccess() = run { _ ->
        val (b, o) = signup("9811111111")
        val r = client.post("/v1/businesses/$b/members") { bearer(login("9811111111")); jsonBody("""{"phone":"9855555555","name":"Manoj","role":"MANAGER"}""") }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        client.post("/v1/businesses/$b/members") { bearer(login("9811111111")); jsonBody("""{"phone":"9866666666","role":"ACCOUNTANT"}""") }
        // manager: settings yes, people no, owners/managers on devices no
        assertEquals(HttpStatusCode.OK, client.put("/v1/outlets/$o/settings") { bearer(login("9855555555")); jsonBody("""{}""") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/businesses/$b/members") { bearer(login("9855555555")); jsonBody("""{"phone":"9877777777","role":"MANAGER"}""") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/businesses/$b/staff") { bearer(login("9855555555")); jsonBody("""{"name":"Big Boss","role":"ADMIN","pin":"2580"}""") }.status)
        assertEquals(HttpStatusCode.OK, client.post("/v1/businesses/$b/staff") { bearer(login("9855555555")); jsonBody("""{"name":"Raju","role":"WAITER","pin":"2580"}""") }.status)
        // accountant: reads only
        assertEquals(HttpStatusCode.OK, client.get("/v1/outlets/$o/settings") { bearer(login("9866666666")) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.put("/v1/outlets/$o/settings") { bearer(login("9866666666")); jsonBody("""{}""") }.status)
        // a second outlet is visible to members who see all outlets
        val o2 = client.post("/v1/businesses/$b/outlets") { bearer(login("9811111111")); jsonBody("""{"name":"Sharma Dhaba Vijay Nagar"}""") }.obj().s("id")
        assertEquals(HttpStatusCode.OK, client.get("/v1/outlets/$o2/profile") { bearer(login("9855555555")) }.status)
        // removed people lose access at once
        client.delete("/v1/businesses/$b/members/9855555555") { bearer(login("9811111111")) }
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/outlets/$o/profile") { bearer(login("9855555555")) }.status)
    }

    @Test fun staffRules() = run { _ ->
        val (b, _) = signup("9811111111")
        assertEquals(HttpStatusCode.BadRequest, client.post("/v1/businesses/$b/staff") { bearer(login("9811111111")); jsonBody("""{"name":"Raju","role":"WAITER","pin":"1234"}""") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.post("/v1/businesses/$b/staff") { bearer(login("9811111111")); jsonBody("""{"name":"Raju","role":"WAITER","pin":"25801"}""") }.status)
        val raju = addStaff("9811111111", b, "Raju", "WAITER", "2580")
        assertEquals(HttpStatusCode.BadRequest, client.post("/v1/businesses/$b/staff") { bearer(login("9811111111")); jsonBody("""{"name":"raju ","role":"CASHIER","pin":"3691"}""") }.status)
        // the owner's own profile cannot be switched off
        val ownerId = client.get("/v1/businesses/$b/staff") { bearer(login("9811111111")) }.arr().first { it.jsonObject.s("role") == "OWNER" }.jsonObject.s("id")
        assertEquals(HttpStatusCode.BadRequest, client.post("/v1/businesses/$b/staff") { bearer(login("9811111111")); jsonBody("""{"id":"$ownerId","name":"Ramesh","role":"OWNER","active":false}""") }.status)
        assertEquals(HttpStatusCode.OK, client.post("/v1/businesses/$b/staff") { bearer(login("9811111111")); jsonBody("""{"id":"$raju","name":"Raju Kumar","role":"WAITER","active":true}""") }.status)
    }

    @Test fun deviceRegistrationPinSignInAndRevoke() = run { app ->
        val (b, o) = signup("9811111111")
        val cashier = addStaff("9811111111", b, "Sunita", "CASHIER", "3691")
        val c = code("9811111111", o, "COUNTER")
        assertTrue(Regex("^[A-Z2-9]{4}-[A-Z2-9]{4}$").matches(c))
        val reg = register(c)
        assertEquals("COUNTER", reg.s("kind")); assertEquals("C1", reg.s("label")); assertEquals("https://api.example.in", reg.s("server"))
        val token = reg.s("token")
        // a code works once
        assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/devices/register") { jsonBody("""{"code":"$c"}""") }.status)
        // second counter gets the next label
        assertEquals("C2", register(code("9811111111", o, "COUNTER")).s("label"))

        val hello = client.get("/v1/device/hello2") { dev(token) }.obj()
        assertEquals("C1", hello.s("label")); assertEquals("true", hello["entitlement"]!!.jsonObject.s("usable"))
        val list = client.get("/v1/device/staff") { dev(token) }.arr()
        assertEquals(listOf("Sunita"), list.map { it.jsonObject.s("name") })   // owner has no PIN yet, so is not listed

        // wrong PINs count down, then lock (30 s and growing)
        repeat(4) { i ->
            val r = pinLogin(token, cashier, "1111")
            assertEquals(HttpStatusCode.Unauthorized, r.status); assertTrue(r.bodyAsText(), r.bodyAsText().contains("${4 - i} tries left"))
        }
        assertEquals(HttpStatusCode.Locked, pinLogin(token, cashier, "1111").status)
        assertEquals(HttpStatusCode.Locked, pinLogin(token, cashier, "3691").status)
        sql("UPDATE staff SET locked_until = now() - interval '1 second'")
        val ok = pinLogin(token, cashier, "3691")
        assertEquals(ok.bodyAsText(), HttpStatusCode.OK, ok.status)
        val session = ok.obj().s("token")
        val perms = ok.obj()["perms"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("BILL_AND_PAY" in perms); assertFalse("VOID_BILL" in perms)
        assertEquals("Sunita", client.get("/v1/device/hello2") { dev(token, session) }.obj()["staff"]!!.jsonObject.s("name"))

        // idle sessions end
        sql("UPDATE staff_sessions SET last_active = now() - interval '11 minutes'")
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/device/approvers?perm=HIGH_DISCOUNT") { dev(token, session) }.status)

        // the website lists devices; removing one cuts it off and ends its sessions
        val devices = client.get("/v1/outlets/$o/registered-devices") { bearer(login("9811111111")) }.arr()
        assertEquals(2, devices.size)
        var revoked: UUID? = null
        app.devices.onRevoke = { revoked = it }
        assertEquals(HttpStatusCode.OK, client.delete("/v1/outlets/$o/registered-devices/${reg.s("deviceId")}") { bearer(login("9811111111")) }.status)
        assertEquals(reg.s("deviceId"), revoked.toString())
        val gone = client.get("/v1/device/hello2") { dev(token) }
        assertEquals(HttpStatusCode.Unauthorized, gone.status); assertTrue(gone.bodyAsText().contains("DEVICE_REVOKED"))

        // device limit
        client.post("/v1/admin/outlets/$o/plan") { bearer(login(ADMIN)); jsonBody("""{"maxDevices":1}""") }
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/devices/register") { jsonBody("""{"code":"${code("9811111111", o, "WAITER")}"}""") }.status)
    }

    @Test fun managerApprovalIsOneTimeAndShortLived() = run { app ->
        val (b, o) = signup("9811111111")
        val cashier = addStaff("9811111111", b, "Sunita", "CASHIER", "3691")
        val manager = addStaff("9811111111", b, "Manoj", "ADMIN", "4826")
        val waiter = addStaff("9811111111", b, "Raju", "WAITER", "2580")
        val token = register(code("9811111111", o, "COUNTER")).s("token")
        val session = pinLogin(token, cashier, "3691").obj().s("token")
        val approvers = client.get("/v1/device/approvers?perm=HIGH_DISCOUNT") { dev(token, session) }.arr().map { it.jsonObject.s("name") }
        assertEquals(listOf("Manoj"), approvers)
        // a waiter cannot approve; a wrong manager PIN is refused
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/device/approve") { dev(token, session); jsonBody("""{"approverId":"$waiter","pin":"2580","perm":"HIGH_DISCOUNT"}""") }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/device/approve") { dev(token, session); jsonBody("""{"approverId":"$manager","pin":"9999","perm":"HIGH_DISCOUNT"}""") }.status)
        val approval = client.post("/v1/device/approve") { dev(token, session); jsonBody("""{"approverId":"$manager","pin":"4826","perm":"HIGH_DISCOUNT"}""") }.obj().s("approval")

        val dev = app.devices.deviceByToken(token, "127.0.0.1")
        val ctx = StaffCtx(dev, UUID.fromString(cashier), "Sunita", com.tellex.pos.core.Role.CASHIER, true, "")
        // used for another permission: refused; used for the right one: once
        assertFails { app.db.tx(ctx.scope) { with(app.devices) { authorize(ctx, Perm.VOID_BILL, approval) } } }
        val who = app.db.tx(ctx.scope) { with(app.devices) { authorize(ctx, Perm.HIGH_DISCOUNT, approval) } }
        assertEquals("Manoj", who!!.second)
        assertFails { app.db.tx(ctx.scope) { with(app.devices) { authorize(ctx, Perm.HIGH_DISCOUNT, approval) } } }
        // the cashier's own permissions need no approval
        assertNull(app.db.tx(ctx.scope) { with(app.devices) { authorize(ctx, Perm.BILL_AND_PAY, null) } })
        // expired approvals do not work
        val late = client.post("/v1/device/approve") { dev(token, session); jsonBody("""{"approverId":"$manager","pin":"4826","perm":"HIGH_DISCOUNT"}""") }.obj().s("approval")
        sql("UPDATE approvals SET expires_at = now() - interval '1 second' WHERE used_at IS NULL")
        assertFails { app.db.tx(ctx.scope) { with(app.devices) { authorize(ctx, Perm.HIGH_DISCOUNT, late) } } }
    }

    @Test fun websiteOriginMayCallWithCookies() = run { _ ->
        val pre = client.options("/v1/businesses") { header("Origin", WEB); header("Access-Control-Request-Method", "POST") }
        assertEquals(HttpStatusCode.NoContent, pre.status)
        assertEquals(WEB, pre.headers["Access-Control-Allow-Origin"]); assertEquals("true", pre.headers["Access-Control-Allow-Credentials"])
        val other = client.options("/v1/businesses") { header("Origin", "https://evil.example.com"); header("Access-Control-Request-Method", "POST") }
        assertNull(other.headers["Access-Control-Allow-Origin"])
        // cookie sign-in from the website; writes need the safety header, and only from the allowed website
        val otp = client.post("/v1/auth/otp") { jsonBody("""{"phone":"9811111111"}""") }.obj().s("testCode")
        val v = client.post("/v1/auth/verify") { header("X-Tellex-Portal", "1"); jsonBody("""{"phone":"9811111111","code":"$otp"}""") }
        val cookie = v.headers["Set-Cookie"]!!.substringBefore(';')
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/signup") { header("Cookie", cookie); header("Origin", WEB); jsonBody("""{"businessName":"Cafe"}""") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/signup") { header("Cookie", cookie); header("X-Tellex", "1"); header("Origin", "https://evil.example.com"); jsonBody("""{"businessName":"Cafe"}""") }.status)
        assertEquals(HttpStatusCode.OK, client.post("/v1/signup") { header("Cookie", cookie); header("X-Tellex", "1"); header("Origin", WEB); jsonBody("""{"businessName":"Cafe"}""") }.status)
    }

    private inline fun assertFails(block: () -> Unit) {
        val failed = try { block(); false } catch (e: ApiError) { true }
        assertTrue("expected a refusal", failed)
    }
}
