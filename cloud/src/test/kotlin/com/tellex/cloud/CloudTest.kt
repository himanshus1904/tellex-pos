package com.tellex.cloud

import com.tellex.pos.cloudproto.*

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.BeforeClass
import org.junit.Test
import java.sql.DriverManager
import java.util.UUID

/**
 * Runs against a real PostgreSQL (non-superuser role, so row-level security is enforced).
 * Set TELLEX_TEST_DB_URL / _USER / _PASSWORD; skipped when no database is reachable.
 */
class CloudTest {
    companion object {
        val url = System.getenv("TELLEX_TEST_DB_URL") ?: "jdbc:postgresql://localhost:55432/tellex_test"
        val user = System.getenv("TELLEX_TEST_DB_USER") ?: "tellex"
        val pass = System.getenv("TELLEX_TEST_DB_PASSWORD") ?: "tellex"
        var available = false

        @BeforeClass @JvmStatic fun db() {
            available = runCatching { DriverManager.getConnection(url, user, pass).use { true } }.getOrDefault(false)
        }
    }

    private fun cfg() = CloudConfig(url, user, pass, env = "test", adminPhones = setOf("9000000001"), pepper = "test-pepper-test-pepper-test-pepper-00")

    private fun reset() = DriverManager.getConnection(url, user, pass).use { c ->
        c.createStatement().use { it.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;") }
    }

    private fun run(block: suspend ApplicationTestBuilder.(CloudApp) -> Unit) {
        assumeDb(available, "PostgreSQL not available at $url")
        reset()
        val app = CloudApp(cfg())
        app.db.migrate()
        try { testApplication { application { tellex(app) }; block(app) } } finally { app.db.close() }
    }

    private fun HttpRequestBuilder.jsonBody(s: String) { contentType(ContentType.Application.Json); setBody(s) }
    private suspend fun HttpResponse.obj(): JsonObject = json.parseToJsonElement(bodyAsText()).jsonObject
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content

    private suspend fun ApplicationTestBuilder.login(phone: String): String {
        val otp = client.post("/v1/auth/otp") { jsonBody("""{"phone":"$phone"}""") }.obj().s("testCode")
        val r = client.post("/v1/auth/verify") { jsonBody("""{"phone":"$phone","code":"$otp","name":"Test $phone"}""") }
        assertEquals(HttpStatusCode.OK, r.status)
        return r.obj().s("token")
    }

    private suspend fun ApplicationTestBuilder.outlet(token: String, name: String = "Dhaba"): String =
        client.post("/v1/outlets") { header("Authorization", "Bearer $token"); jsonBody("""{"name":"$name"}""") }.obj().s("id")

    private suspend fun ApplicationTestBuilder.register(token: String, outlet: String, takeover: Boolean = false): HttpResponse =
        client.post("/v1/outlets/$outlet/devices") { header("Authorization", "Bearer $token"); jsonBody("""{"name":"Tablet","takeover":$takeover}""") }

    private fun bill(id: Int, total: Long, status: String = "PAID", at: Long = System.currentTimeMillis()) = buildJsonObject {
        put("id", id); put("billLabel", "B$id"); put("status", status); put("total", total); put("discount", 0); put("cgst", total / 42); put("sgst", total / 42); put("igst", 0)
        put("createdAt", at); put("orderType", "DINE_IN"); put("tableLabel", "T1"); put("customerName", ""); put("customerPhone", ""); put("platformRef", "")
        put("itemsJson", """[{"name":"Dal","qty":2,"rate":${total / 2},"amount":$total,"taxBps":500}]""")
        put("taxRowsJson", """[{"taxBps":500,"taxable":${total - 2 * (total / 42)},"cgst":${total / 42},"sgst":${total / 42},"igst":0}]""")
    }

    private fun row(t: String, k: String, s: Long, d: JsonObject?, op: String = "U") = buildJsonObject {
        put("t", t); put("k", k); put("op", op); put("s", s); if (d != null) put("d", d)
    }

    private suspend fun ApplicationTestBuilder.push(device: String, epoch: Int, toSeq: Long, rows: List<JsonObject>, snapshot: String = ""): HttpResponse =
        client.post("/v1/sync/push") {
            header("Authorization", "Device $device")
            jsonBody(buildJsonObject { put("epoch", epoch); put("toSeq", toSeq); put("snapshot", snapshot); put("rows", kotlinx.serialization.json.JsonArray(rows)) }.toString())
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

    @Test fun oneMainDeviceAndTakeover() = run {
        val t = login("9876543210")
        val o = outlet(t)
        val first = register(t, o).obj()
        assertEquals(HttpStatusCode.Conflict, register(t, o).status)
        val second = register(t, o, takeover = true).obj()
        assertEquals(2, second["epoch"]!!.jsonPrimitive.content.toInt())
        val old = push(first.s("token"), 1, 1, listOf(row("bills", "1", 1, bill(1, 1000))))
        assertEquals(HttpStatusCode.Conflict, old.status)
        assertTrue(old.bodyAsText().contains("DEVICE_REPLACED"))
        assertEquals(HttpStatusCode.OK, push(second.s("token"), 2, 1, listOf(row("bills", "1", 1, bill(1, 1000)))).status)
        // a manager cannot connect devices
        val m = login("9811111111")
        client.post("/v1/outlets/$o/members") { header("Authorization", "Bearer $t"); jsonBody("""{"phone":"9811111111","role":"MANAGER"}""") }
        assertEquals(HttpStatusCode.Forbidden, register(m, o, takeover = true).status)
    }

    @Test fun newerWritesWinAndReportsAreRight() = run {
        val t = login("9876543210")
        val o = outlet(t)
        val dev = register(t, o).obj().s("token")
        push(dev, 1, 5, listOf(row("bills", "1", 5, bill(1, 840_00)), row("bills", "2", 5, bill(2, 420_00)), row("bills", "3", 5, bill(3, 100_00, "VOID")),
            row("payments", "1", 5, buildJsonObject { put("billId", 1); put("mode", "CASH"); put("amount", 840_00); put("createdAt", System.currentTimeMillis()) }),
            row("payments", "2", 5, buildJsonObject { put("billId", 2); put("mode", "UPI"); put("amount", 420_00); put("createdAt", System.currentTimeMillis()) })))
        // an older read arriving late must not overwrite the newer one
        val stale = push(dev, 1, 4, listOf(row("bills", "1", 4, bill(1, 1))))
        assertEquals(0, stale.obj()["stored"]!!.jsonPrimitive.content.toInt())
        val d = client.get("/v1/reports/dashboard?outlet=$o&from=${System.currentTimeMillis() - 86_400_000}&to=${System.currentTimeMillis() + 1000}") { header("Authorization", "Bearer $t") }.obj()
        assertEquals(1260_00L, d.s("sales").toLong()); assertEquals(2L, d.s("bills").toLong()); assertEquals(1L, d.s("voids").toLong())
        assertEquals(setOf("CASH", "UPI"), d["byMode"]!!.jsonArray.map { it.jsonObject.s("key") }.toSet())
        assertEquals("Dal", d["topItems"]!!.jsonArray.first().jsonObject.s("name"))
        assertEquals(5L, client.post("/v1/sync/push") { header("Authorization", "Device $dev"); jsonBody("""{"epoch":1,"toSeq":3,"rows":[]}""") }.obj().s("confirmedSeq").toLong())
    }

    @Test fun snapshotRemovesWhatTheDeviceNoLongerHas() = run {
        val t = login("9876543210")
        val o = outlet(t)
        val dev = register(t, o).obj().s("token")
        push(dev, 1, 10, (1..3).map { row("bills", "$it", 10, bill(it, 100_00)) })
        val snap = client.post("/v1/sync/snapshot/start") { header("Authorization", "Device $dev"); jsonBody("""{"epoch":1,"seq":20}""") }.obj().s("snapshot")
        push(dev, 1, 20, listOf(row("bills", "1", 20, bill(1, 100_00)), row("bills", "3", 20, bill(3, 100_00))), snap)
        push(dev, 1, 21, listOf(row("bills", "9", 21, bill(9, 100_00))))   // written during the snapshot: kept
        val removed = client.post("/v1/sync/snapshot/finish") { header("Authorization", "Device $dev"); jsonBody("""{"epoch":1,"snapshot":"$snap"}""") }.obj().s("removed")
        assertEquals("1", removed)
        val rows = client.get("/v1/sync/rows") { header("Authorization", "Device $dev") }.obj()["rows"]!!.jsonArray.map { it.jsonObject.s("k") }.toSet()
        assertEquals(setOf("1", "3", "9"), rows)
    }

    @Test fun tenantsAreIsolated() = run { app ->
        val a = login("9876543210"); val oa = outlet(a, "Outlet A")
        val dev = register(a, oa).obj().s("token")
        push(dev, 1, 1, listOf(row("bills", "1", 1, bill(1, 500_00))))
        val b = login("9822222222"); val ob = outlet(b, "Outlet B")
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/reports/dashboard?outlet=$oa") { header("Authorization", "Bearer $b") }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/outlets/$oa/members") { header("Authorization", "Bearer $b") }.status)
        assertEquals(HttpStatusCode.NotFound, register(b, oa, takeover = true).status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/admin/outlets") { header("Authorization", "Bearer $b") }.status)
        // the database itself hides other tenants' rows, even for a query without any WHERE
        val accountB = UUID.fromString(client.get("/v1/me") { header("Authorization", "Bearer $b") }.obj()["account"]!!.jsonObject.s("id"))
        runBlocking {
            assertEquals(0L, app.db.tx(Scope(accountId = accountB)) { long("SELECT COUNT(*) FROM sync_rows") })
            assertEquals(1L, app.db.tx(Scope(accountId = accountB)) { long("SELECT COUNT(*) FROM outlets") })
            assertEquals(1L, app.db.tx(Scope(outletId = UUID.fromString(oa))) { long("SELECT COUNT(*) FROM sync_rows") })
        }
        // an accountant member can read reports
        client.post("/v1/outlets/$ob/members") { header("Authorization", "Bearer $b"); jsonBody("""{"phone":"9876543210","role":"ACCOUNTANT"}""") }
        assertEquals(HttpStatusCode.OK, client.get("/v1/reports/dashboard?outlet=$ob") { header("Authorization", "Bearer $a") }.status)
    }

    @Test fun adminLicenceReachesTheDevice() = run {
        val owner = login("9876543210"); val o = outlet(owner)
        val dev = register(owner, o).obj().s("token")
        val admin = login("9000000001")
        val list = client.get("/v1/admin/outlets") { header("Authorization", "Bearer $admin") }
        assertEquals(HttpStatusCode.OK, list.status)
        assertEquals(HttpStatusCode.BadRequest, client.post("/v1/admin/outlets/$o/license") { header("Authorization", "Bearer $admin"); jsonBody("""{"licenseKey":"nope"}""") }.status)
        client.post("/v1/admin/outlets/$o/license") { header("Authorization", "Bearer $admin"); jsonBody("""{"plan":"Yearly","planExpires":"2027-12-31","licenseKey":"TLX1-ABC","addons":"recon"}""") }
        val h = client.get("/v1/device/hello") { header("Authorization", "Device $dev") }.obj()
        assertEquals("TLX1-ABC", h.s("licenseKey")); assertEquals("RECON", h["addons"]!!.jsonArray.single().jsonPrimitive.content)
    }

    @Test fun portalCookieWritesNeedTheSafetyHeader() = run {
        val otp = client.post("/v1/auth/otp") { jsonBody("""{"phone":"9876543210"}""") }.obj().s("testCode")
        val r = client.post("/v1/auth/verify") { header("X-Tellex-Portal", "1"); jsonBody("""{"phone":"9876543210","code":"$otp"}""") }
        val cookie = r.headers["Set-Cookie"]!!.substringBefore(';')
        assertTrue(cookie.startsWith("tlx_portal=") && r.headers["Set-Cookie"]!!.contains("HttpOnly"))
        assertEquals("", r.obj().s("token"))  // the portal never sees the token
        assertEquals(HttpStatusCode.OK, client.get("/v1/me") { header("Cookie", cookie) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/outlets") { header("Cookie", cookie); jsonBody("""{"name":"Xy Cafe"}""") }.status)
        assertEquals(HttpStatusCode.OK, client.post("/v1/outlets") { header("Cookie", cookie); header("X-Tellex", "1"); jsonBody("""{"name":"Xy Cafe"}""") }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/../etc/passwd").status)
    }

    @Test fun billPageIsPublicByLinkAndEscaped() = run { app ->
        val t = login("9876543210"); val o = outlet(t)
        val dev = register(t, o).obj().s("token")
        val uuid = UUID.randomUUID().toString()
        val b = buildJsonObject { bill(7, 525_00).forEach { (k, v) -> put(k, v) }; put("uuid", uuid) }
        val prof = buildJsonObject { put("id", 1); put("name", "<script>alert(1)</script> Dhaba"); put("address", "MG Road"); put("billFooter", "Thanks") }
        push(dev, 1, 2, listOf(row("bills", "7", 2, b), row("restaurant_profile", "1", 2, prof)))
        val page = client.get("/b/$uuid")
        assertEquals(HttpStatusCode.OK, page.status)
        val html = page.bodyAsText()
        assertTrue(html.contains("&lt;script&gt;") && !html.contains("<script>alert"))
        assertTrue(html.contains("₹525.00"))
        assertEquals(HttpStatusCode.NotFound, client.get("/b/${UUID.randomUUID()}").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/b/not-a-uuid").status)
    }

    @Test fun silentOutletAlertOncePerDay() = run { app ->
        val t = login("9876543210"); val o = outlet(t)
        val dev = register(t, o).obj().s("token")
        push(dev, 1, 1, listOf(row("bills", "1", 1, bill(1, 100))))
        runBlocking {
            app.db.tx(Scope.SYSTEM) { update("UPDATE sync_cursors SET last_push_at = now() - interval '30 hours'") }
            app.jobs.silentOutlets(); app.jobs.silentOutlets()
            assertEquals(1L, app.db.tx(Scope.SYSTEM) { long("SELECT COUNT(*) FROM cloud_audit WHERE action = 'ALERT_SILENT'") })
        }
    }

    // ---------------------------------------------------------------- online orders

    private val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
    @Volatile private var integratorCode = 200

    private suspend fun ApplicationTestBuilder.connectGeneric(app: CloudApp, owner: String, outlet: String, autoAccept: Boolean = false): String {
        app.online.transport = com.tellex.pos.integrations.HttpTransport { r -> calls += r.url.substringAfter("example.test"); com.tellex.pos.integrations.HttpResponse(integratorCode, "{}") }
        val r = client.post("/v1/outlets/$outlet/channel") { header("Authorization", "Bearer $owner")
            jsonBody("""{"provider":"GENERIC","apiBase":"https://example.test","secret":"s3cret","storeRef":"S1","autoAccept":$autoAccept,"autoAcceptSecs":15,"escalateSecs":10}""") }.obj()
        return (r["webhookToken"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()  // only issued the first time
    }

    private fun aggOrder(ext: String) = """{"platform":"zomato","externalId":"$ext","integratorId":"UP-$ext","items":[{"ref":"1","name":"Paneer Tikka","qty":2,"unitPrice":24000}],"subtotal":48000,"taxes":2400,"total":50400}"""

    @Test fun webhookIsIdempotentAndTokenChecked() = run { app ->
        val t = login("9876543210"); val o = outlet(t); register(t, o)
        val token = connectGeneric(app, t, o)
        repeat(3) { assertEquals(HttpStatusCode.OK, client.post("/v1/hooks/generic/$o") { header("X-Tellex-Token", token); jsonBody(aggOrder("Z1")) }.status) }
        assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/hooks/generic/$o") { header("X-Tellex-Token", "wrong-token-wrong-token-xx"); jsonBody(aggOrder("Z2")) }.status)
        runBlocking { assertEquals(1L, app.db.tx(Scope.SYSTEM) { long("SELECT COUNT(*) FROM agg_orders") }) }
    }

    @Test fun deviceFeedAcceptOnceAndRetries() = run { app ->
        val t = login("9876543210"); val o = outlet(t); val dev = register(t, o).obj().s("token")
        val token = connectGeneric(app, t, o)
        client.post("/v1/hooks/generic/$o") { header("X-Tellex-Token", token); jsonBody(aggOrder("Z9")) }
        val feed = client.get("/v1/device/orders") { header("Authorization", "Device $dev") }.obj()
        val ord = feed["orders"]!!.jsonArray.single().jsonObject
        assertEquals("ZOMATO", ord.s("platform")); assertEquals(50400L, ord.s("total").toLong())
        val id = ord.s("id")
        client.post("/v1/device/orders/ack") { header("Authorization", "Device $dev"); jsonBody("""{"ids":[$id]}""") }
        // two screens tap Accept at once: one transition, one integrator call
        val a1 = client.post("/v1/device/orders/$id/action") { header("Authorization", "Device $dev"); jsonBody("""{"action":"ACCEPT","actor":"Ramesh","prepMinutes":25}""") }
        val a2 = client.post("/v1/device/orders/$id/action") { header("Authorization", "Device $dev"); jsonBody("""{"action":"ACCEPT","actor":"Suresh"}""") }
        assertEquals("ACCEPTED", a1.obj().s("state")); assertEquals("ACCEPTED", a2.obj().s("state"))
        val rej = client.post("/v1/device/orders/$id/action") { header("Authorization", "Device $dev"); jsonBody("""{"action":"REJECT","reason":"Item out of stock"}""") }
        assertEquals(HttpStatusCode.Conflict, rej.status); assertTrue(rej.bodyAsText().contains("Ramesh"))
        runBlocking {
            integratorCode = 503; app.online.drainOutbox()
            assertEquals("PENDING", app.db.tx(Scope.SYSTEM) { one("SELECT status FROM agg_outbox") { it.getString(1) } })
            app.db.tx(Scope.SYSTEM) { update("UPDATE agg_outbox SET next_at = now()") }
            integratorCode = 200; app.online.drainOutbox()
            assertEquals("DONE", app.db.tx(Scope.SYSTEM) { one("SELECT status FROM agg_outbox") { it.getString(1) } })
            assertEquals(1L, app.db.tx(Scope.SYSTEM) { long("SELECT COUNT(*) FROM agg_outbox") })
        }
        assertEquals(2, calls.count { it.contains("/orders/UP-Z9/status") })
        // the device sees the new state in its feed
        val after = client.get("/v1/device/orders?cursor=${feed.s("cursor")}") { header("Authorization", "Device $dev") }.obj()["orders"]!!.jsonArray.single().jsonObject
        assertEquals("ACCEPTED", after.s("state")); assertEquals("Ramesh", after.s("actedBy"))
    }

    @Test fun unansweredOrdersEscalateOrAutoAccept() = run { app ->
        val t = login("9876543210"); val o = outlet(t); register(t, o)
        val token = connectGeneric(app, t, o)
        client.post("/v1/hooks/generic/$o") { header("X-Tellex-Token", token); jsonBody(aggOrder("Z5")) }
        runBlocking {
            app.db.tx(Scope.SYSTEM) { update("UPDATE agg_orders SET received_at = now() - interval '12 seconds'") }
            app.online.watch(); app.online.watch()
            assertEquals(1L, app.db.tx(Scope.SYSTEM) { long("SELECT COUNT(*) FROM agg_events WHERE kind = 'OWNER_ALERTED'") })
        }
        // with auto-accept on, the cloud accepts by itself after the set time
        connectGeneric(app, t, o, autoAccept = true)
        runBlocking {
            app.db.tx(Scope.SYSTEM) { update("UPDATE agg_orders SET received_at = now() - interval '20 seconds'") }
            app.online.watch()
            assertEquals("ACCEPTED" to "Auto-accept", app.db.tx(Scope.SYSTEM) { one("SELECT state, acted_by FROM agg_orders") { it.getString(1) to it.getString(2) } })
            app.db.tx(Scope.SYSTEM) { update("UPDATE agg_orders SET state = 'NEW', accept_by = now() - interval '1 second'") }
            app.online.watch()
            assertEquals("TIMED_OUT", app.db.tx(Scope.SYSTEM) { one("SELECT state FROM agg_orders") { it.getString(1) } })
        }
        // accountants cannot act from the portal
        val acc = login("9833333333")
        client.post("/v1/outlets/$o/members") { header("Authorization", "Bearer $t"); jsonBody("""{"phone":"9833333333","role":"ACCOUNTANT"}""") }
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/outlets/$o/online-orders/1/action") { header("Authorization", "Bearer $acc"); jsonBody("""{"action":"ACCEPT"}""") }.status)
    }

    @Test fun urbanPiperPayloadIsNormalised() {
        val raw = json.parseToJsonElement("""{"customer":{"name":"Asha","phone":"+919800000000","address":{"line_1":"12 MG Road","city":"Jaipur"}},
            "order":{"details":{"id":98765,"channel":"swiggy","ext_platforms":[{"id":"SW-778","name":"swiggy"}],"order_subtotal":420.5,"order_total":462.0,"total_taxes":21.03,"total_charges":20,"discount":0,"instructions":"less spicy"},
            "items":[{"merchant_id":"12","title":"Dal Makhani","quantity":1,"price":260.5,"options_to_add":[{"merchant_id":"a1","title":"Butter","price":20}]},{"id":7,"title":"Roti","quantity":4,"price":35}],
            "payment":[{"option":"prepaid","amount":462}]}}""").jsonObject
        val m = UrbanPiperAdapter().parse(raw) as Inbound.NewOrder
        assertEquals("SWIGGY", m.order.platform); assertEquals("SW-778", m.order.externalId); assertEquals("98765", m.integratorId)
        assertEquals(26050L, m.order.items[0].unitPrice); assertEquals(2000L, m.order.items[0].options[0].price); assertEquals(4, m.order.items[1].qty)
        assertEquals(46200L, m.order.total); assertEquals(2103L, m.order.taxes); assertEquals("12 MG Road, Jaipur", m.order.address)
    }

    @Test fun menuPushUsesItemCodesAndSizes() = run { app ->
        val t = login("9876543210"); val o = outlet(t); val dev = register(t, o).obj().s("token")
        connectGeneric(app, t, o)
        push(dev, 1, 3, listOf(
            row("categories", "1", 3, buildJsonObject { put("id", 1); put("name", "Main"); put("active", 1); put("sortOrder", 0) }),
            row("menu_items", "5", 3, buildJsonObject { put("id", 5); put("code", "12"); put("name", "Pizza"); put("categoryId", 1); put("isVeg", 1); put("active", 1); put("priceDineIn", 20000); put("priceZomato", 24000) }),
            row("menu_items", "6", 3, buildJsonObject { put("id", 6); put("code", "13"); put("name", "Old dish"); put("categoryId", 1); put("isVeg", 1); put("active", 0); put("priceDineIn", 100) }),
            row("item_variants", "1", 3, buildJsonObject { put("id", 1); put("menuItemId", 5); put("name", "Large"); put("priceDineIn", 30000); put("active", 1) })))
        val r = client.post("/v1/device/menu") { header("Authorization", "Device $dev"); jsonBody("""{"open":true,"actor":"Ramesh"}""") }
        assertEquals("1", r.obj().s("items"))
        val payload = runBlocking { app.db.tx(Scope.SYSTEM) { one("SELECT payload FROM agg_outbox WHERE action = 'MENU'") { it.getString(1) } } }!!
        val c = json.parseToJsonElement(payload).jsonObject
        val item = c["items"]!!.jsonArray.single().jsonObject
        assertEquals("12", item.s("ref")); assertEquals(24000L, item.s("price").toLong())
        assertEquals("S5", c["groups"]!!.jsonArray.single().jsonObject.s("ref"))
        assertEquals("Large", c["options"]!!.jsonArray.single().jsonObject.s("name"))
    }
}
