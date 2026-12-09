package com.tellex.cloud

import com.tellex.pos.cloudproto.CounterPack
import com.tellex.pos.cloudproto.MenuPricer
import com.tellex.pos.cloudproto.OfflineBillUp
import com.tellex.pos.cloudproto.OfflineLine
import com.tellex.pos.cloudproto.OfflinePay
import com.tellex.pos.cloudproto.OfflineSeries
import com.tellex.pos.cloudproto.OfflineUploadReq
import com.tellex.pos.cloudproto.OfflineUploadRes
import com.tellex.pos.cloudproto.OrderDto
import com.tellex.pos.core.BillItem
import com.tellex.pos.core.BillMath
import com.tellex.pos.core.PinHasher
import io.ktor.client.call.body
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
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.DriverManager
import java.util.UUID

/**
 * The dashboard and the 25 reports on a seeded day with known answers: the dashboard equals the day (X) report to the
 * paisa, each report adds up, cashiers see only their few reports, and an owner sees several outlets together.
 */
class InsightsTest {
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

    private suspend fun ApplicationTestBuilder.web(path: String, body: String): JsonObject {
        val r = client.post(path) { bearer(login(owner)); jsonBody(body) }
        assertEquals("$path ${r.bodyAsText()}", HttpStatusCode.OK, r.status)
        return r.obj()
    }

    private class Device(val id: String, val token: String, val label: String)
    private suspend fun ApplicationTestBuilder.device(outlet: String, kind: String): Device {
        val code = web("/v1/outlets/$outlet/device-codes", """{"kind":"$kind","name":"$kind 1"}""").s("code")
        val r = client.post("/v1/devices/register") { jsonBody("""{"code":"$code","platform":"android","appVersion":"3.0.0"}""") }.obj()
        return Device(r.s("deviceId"), r.s("token"), r.s("label"))
    }
    private suspend fun ApplicationTestBuilder.staff(business: String, name: String, role: String, pin: String): String =
        web("/v1/businesses/$business/staff", """{"name":"$name","role":"$role","pin":"$pin"}""").s("id")
    private suspend fun ApplicationTestBuilder.signIn(d: Device, staffId: String, pin: String): String {
        val r = client.post("/v1/device/login") { dev(d.token); jsonBody("""{"staffId":"$staffId","pin":"$pin"}""") }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        return r.obj().s("token")
    }


    private class Day(val biz: String, val outlet: String, val counter: Device, val cashier: String, val desk: Device, val owner: String, val waiter: String,
                      val cash: Long, val upi: Long, val voided: Long, val paneer: String)

    private suspend fun ApplicationTestBuilder.submit(d: Device, s: String, body: String): String {
        val r = client.post("/v1/pos/orders/submit") { dev(d.token, s); jsonBody(body) }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        return r.obj().s("orderId")
    }
    private suspend fun ApplicationTestBuilder.total(d: Device, s: String, order: String): Long =
        client.post("/v1/pos/bills/preview") { dev(d.token, s); jsonBody("""{"orderIds":["$order"]}""") }.obj().s("total").toLong()
    private suspend fun ApplicationTestBuilder.pay(d: Device, s: String, order: String, mode: String, rid: String): Long {
        val t = total(d, s, order)
        val r = client.post("/v1/pos/bills/quick") { dev(d.token, s); jsonBody("""{"orderIds":["$order"],"payments":[{"mode":"$mode","amount":$t}],"requestId":"$rid"}""") }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        return t
    }

    /** Table 1: 2 paneer + 1 lassi paid cash; a takeaway paneer paid by UPI; a takeaway lassi billed then voided; a cash expense of ₹50. */
    private suspend fun ApplicationTestBuilder.day(): Day {
        val signup = client.post("/v1/signup") { bearer(login(owner)); jsonBody("""{"businessName":"Spice Route","city":"Pune","ownerName":"Asha"}""") }.obj()
        val biz = signup.s("id"); val o = signup["outlets"]!!.jsonArray[0].jsonObject.s("id")
        val k = web("/v1/outlets/$o/kitchens", """{"name":"Main Kitchen"}""").s("id")
        val starters = web("/v1/outlets/$o/categories", """{"name":"Starters","kitchenId":"$k"}""").s("id")
        val drinks = web("/v1/outlets/$o/categories", """{"name":"Drinks","kitchenId":"$k"}""").s("id")
        val paneer = web("/v1/outlets/$o/items", """{"code":"P1","name":"Paneer Tikka","categoryId":"$starters","prices":{"dineIn":20000,"takeaway":21000},"taxBps":500,"trackStock":true}""").s("id")
        val lassi = web("/v1/outlets/$o/items", """{"code":"L1","name":"Lassi","categoryId":"$drinks","prices":{"dineIn":6000},"taxBps":500}""").s("id")
        val area = web("/v1/outlets/$o/areas", """{"name":"Hall"}""").s("id")
        val table = web("/v1/outlets/$o/tables", """{"areaId":"$area","name":"T1"}""").s("id")
        val counter = device(o, "COUNTER"); val phone = device(o, "WAITER")
        val cashier = signIn(counter, staff(biz, "Ravi", "CASHIER", "2580"), "2580")
        val desk = device(o, "COUNTER")
        val boss = signIn(desk, staff(biz, "Meena", "OWNER", "735146"), "735146")
        val waiter = signIn(phone, staff(biz, "Raju", "WAITER", "1470"), "1470")
        assertEquals(HttpStatusCode.OK, client.post("/v1/pos/day/open") { dev(counter.token, cashier); jsonBody("""{"openingCash":100000}""") }.status)

        val t1 = submit(phone, waiter, """{"type":"DINE_IN","tableId":"$table","lines":[{"itemId":"$paneer","qty":2},{"itemId":"$lassi","qty":1}],"requestId":"r-ins-0001"}""")
        val cash = pay(counter, cashier, t1, "CASH", "r-ins-pay1")
        val ta = submit(counter, cashier, """{"type":"TAKEAWAY","lines":[{"itemId":"$paneer","qty":1}],"requestId":"r-ins-0002"}""")
        val upi = pay(counter, cashier, ta, "UPI", "r-ins-pay2")
        val tb = submit(counter, cashier, """{"type":"TAKEAWAY","lines":[{"itemId":"$lassi","qty":1}],"requestId":"r-ins-0003"}""")
        val voided = total(counter, cashier, tb)
        val bill = client.post("/v1/pos/bills") { dev(counter.token, cashier); jsonBody("""{"orderIds":["$tb"],"print":false}""") }.obj().s("id")
        val v = client.post("/v1/pos/bills/$bill/void") { dev(desk.token, boss); jsonBody("""{"reason":"Customer left"}""") }
        assertEquals(v.bodyAsText(), HttpStatusCode.OK, v.status)
        val head = web("/v1/outlets/$o/expense-heads", """{"name":"Milk"}""").s("id")
        val e = client.post("/v1/pos/expenses") { dev(counter.token, cashier)
            jsonBody("""{"expense":{"headId":"$head","spentAt":${System.currentTimeMillis()},"amount":5000,"mode":"CASH"},"requestId":"r-ins-exp1"}""") }
        assertEquals(e.bodyAsText(), HttpStatusCode.OK, e.status)
        return Day(biz, o, counter, cashier, desk, boss, waiter, cash, upi, voided, paneer)
    }

    private fun JsonObject.l(k: String) = s(k).toLong()

    @Test fun theDashboardEqualsTheDayReport() = run { _ ->
        val d = day()
        val dash = client.get("/v1/pos/dashboard") { dev(d.desk.token, d.owner) }.obj()
        val sum = client.get("/v1/pos/day") { dev(d.desk.token, d.owner) }.obj()["summary"]!!.jsonObject
        assertEquals(d.cash + d.upi, dash.l("net"))
        for ((a, b) in listOf("net" to "netTotal", "gross" to "grossSales", "bills" to "billCount", "tax" to "tax", "discount" to "discount", "voids" to "voidCount",
            "voidValue" to "voidAmount", "expectedCash" to "expectedCash")) assertEquals("$a = $b", sum.l(b), dash.l(a))
        assertEquals(d.voided, dash.l("voidValue"))
        assertEquals("true", dash.s("dayOpen")); assertEquals("true", dash.s("cashKnown"))
        assertEquals(100000L + d.cash - 5000, dash.l("expectedCash"))
        assertEquals(d.cash, dash.l("cashSales")); assertEquals(5000L, dash.l("cashOut")); assertEquals(0L, dash.l("otherCash"))
        val modes = dash["byMode"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("CASH" to d.cash, "UPI" to d.upi), modes.map { it.s("key") to it.l("amount") })
        val top = dash["topItems"]!!.jsonArray.map { it.jsonObject }
        assertEquals("Paneer Tikka", top.first().s("name")); assertEquals(3L, top.first().l("qty")); assertEquals(2 * 20000L + 21000, top.first().l("amount"))
        assertEquals("5% slab", dash.s("gstSlabLabel"))
        assertEquals(listOf("DINE_IN", "TAKEAWAY"), dash["channelMix"]!!.jsonArray.map { it.jsonObject.s("key") })
        assertTrue(dash["periods"]!!.jsonArray.single().jsonObject.s("label").contains("open"))

        // the website: the same day for the outlet, and a date range over the business
        val webDay = client.get("/v1/outlets/${d.outlet}/dashboard") { bearer(login(owner)) }.obj()
        assertEquals(dash.l("net"), webDay.l("net"))
        val now = System.currentTimeMillis()
        val range = client.get("/v1/businesses/${d.biz}/dashboard?from=${now - 3_600_000}&to=$now") { bearer(login(owner)) }.obj()
        for (k in listOf("net", "gross", "bills", "tax", "voids", "voidValue", "expectedCash", "cashSales", "cashOut", "cancelledItems")) assertEquals(k, dash.l(k), range.l(k))
        assertEquals("a day really open", "true", range.s("dayOpen"))
        // a range in the past: nothing sold, and no "open day" just because of the dates
        val past = client.get("/v1/businesses/${d.biz}/dashboard?from=${now - 90 * 86_400_000L}&to=${now - 80 * 86_400_000L}") { bearer(login(owner)) }.obj()
        assertEquals(0L, past.l("net")); assertEquals("false", past.s("dayOpen")); assertEquals("false", past.s("cashKnown"))
    }

    @Test fun eachReportAddsUp() = run { app ->
        val d = day()
        val now = System.currentTimeMillis()
        suspend fun report(t: String, extra: String = ""): JsonObject {
            val r = client.get("/v1/businesses/${d.biz}/reports/$t?from=${now - 3_600_000}&to=${now + 60_000}$extra") { bearer(login(owner)) }
            assertEquals("$t ${r.bodyAsText()}", HttpStatusCode.OK, r.status)
            return r.obj()
        }
        fun JsonObject.rows() = this["rows"]!!.jsonArray.map { r -> r.jsonArray.map { it.jsonPrimitive.content } }
        fun JsonObject.totals() = this["totals"]!!.jsonArray.map { it.jsonPrimitive.content }
        fun rs(p: Long) = com.tellex.pos.core.Money.plain(p)

        // every report runs
        com.tellex.pos.cloudproto.ReportType.entries.forEach { report(it.name) }

        assertEquals(listOf(listOf("Paneer Tikka", "3", "610.00"), listOf("Lassi", "1", "60.00")), report("ITEM_SALES").rows())
        assertEquals(listOf(listOf("Starters", "3", "610.00"), listOf("Drinks", "1", "60.00")), report("CATEGORY_SALES").rows())
        val modes = report("PAYMENT_MODES"); assertEquals(rs(d.cash + d.upi), modes.totals().last())
        assertEquals(rs(d.cash + d.upi), report("SALES_SUMMARY").totals().last())
        assertEquals("2", report("HOURLY").totals()[1])
        val paid = report("PAID_BILLS").rows(); assertEquals(2, paid.size); assertEquals(setOf("CASH", "UPI"), paid.map { it.last() }.toSet())
        val void = report("VOID_BILLS").rows().single(); assertEquals("Customer left", void[5]); assertEquals("Meena", void[6]); assertEquals(rs(d.voided), void[4])
        val tax = report("TAX"); assertEquals("B2C 5%", tax.rows().single()[0])
        val book = report("DAY_BOOK").totals(); assertEquals("debits equal credits", book[3], book[4])
        assertEquals("a balanced book closes at zero", "0.00", report("TRIAL_BALANCE").totals().last())
        assertEquals(listOf("TOTAL", "", "", "", "", "50.00", ""), report("EXPENSES").totals())
        assertEquals("-3", report("STOCK_OUT").totals()[3])
        assertTrue(report("AUDIT").rows().any { it[3] == "BILL_VOID" })
        assertEquals("Raju", report("WAITER_SALES").rows().first { it[1] == "1" && it[2] == rs(d.cash) }[0])

        // downloads: Excel is a real workbook, CSV starts with the header
        val x = client.get("/v1/businesses/${d.biz}/reports/ITEM_SALES?format=xlsx") { bearer(login(owner)) }
        assertEquals(HttpStatusCode.OK, x.status)
        val bytes = x.body<ByteArray>()
        assertEquals("PK", String(bytes.copyOfRange(0, 2)))
        val sheet = java.util.zip.ZipInputStream(bytes.inputStream()).use { z -> generateSequence { z.nextEntry }.first { it.name == "xl/worksheets/sheet1.xml" }; z.readBytes().decodeToString() }
        assertTrue(sheet, sheet.contains("<v>610.00</v>") || sheet.contains("<v>610</v>"))
        assertTrue(client.get("/v1/businesses/${d.biz}/reports/ITEM_SALES?format=csv") { bearer(login(owner)) }.bodyAsText().removePrefix("﻿").startsWith("Item,Qty,Amount"))
        // text never runs as a formula in Excel
        val evil = com.tellex.pos.cloudproto.ReportTable("X", "X", listOf(com.tellex.pos.cloudproto.ReportCol("Name"), com.tellex.pos.cloudproto.ReportCol("Amount", "MONEY")),
            listOf(listOf("=HYPERLINK(\"x\")", "-12.50")))
        val csv = app.pos.reports.csv(evil)
        assertTrue(csv, csv.contains("'=HYPERLINK") && csv.contains(",-12.50"))
        assertFalse(String(Xlsx.report(evil)).contains("<f>"))
    }

    @Test fun whoSeesWhat() = run { _ ->
        val d = day()
        assertEquals("a cashier has no dashboard", HttpStatusCode.Forbidden, client.get("/v1/pos/dashboard") { dev(d.counter.token, d.cashier) }.status)
        assertEquals(HttpStatusCode.OK, client.get("/v1/pos/reports/PAYMENT_MODES") { dev(d.counter.token, d.cashier) }.status)
        assertEquals("not a cashier report", HttpStatusCode.Forbidden, client.get("/v1/pos/reports/TAX") { dev(d.counter.token, d.cashier) }.status)
        assertEquals(HttpStatusCode.OK, client.get("/v1/pos/reports/TAX") { dev(d.desk.token, d.owner) }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/pos/reports/NOPE") { dev(d.desk.token, d.owner) }.status)

        // a second outlet: the owner sees both together; outlet lists are checked
        val o2 = client.post("/v1/businesses/${d.biz}/outlets") { bearer(login(owner)); jsonBody("""{"name":"Spice Route Baner"}""") }.obj().s("id")
        val both = client.get("/v1/businesses/${d.biz}/dashboard") { bearer(login(owner)) }.obj()
        assertEquals("Spice Route + Spice Route Baner", both.s("outlet"))
        assertEquals(d.cash + d.upi, both.l("net"))
        assertEquals("the drawer is per outlet", "false", both.s("cashKnown"))
        val only2 = client.get("/v1/businesses/${d.biz}/dashboard?outlets=$o2") { bearer(login(owner)) }.obj()
        assertEquals(0L, only2.l("net"))
        val paid = client.get("/v1/businesses/${d.biz}/reports/PAID_BILLS") { bearer(login(owner)) }.obj()
        assertEquals("Outlet", paid["cols"]!!.jsonArray.first().jsonObject.s("title"))
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/businesses/${d.biz}/dashboard?outlets=${UUID.randomUUID()}") { bearer(login(owner)) }.status)
        // someone from another business sees nothing
        val stranger = login("9811111111")
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/businesses/${d.biz}/dashboard") { bearer(stranger) }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/outlets/${d.outlet}/dashboard") { bearer(stranger) }.status)
    }
}
