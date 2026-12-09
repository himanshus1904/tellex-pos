package com.tellex.cloud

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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.sql.DriverManager
import java.time.LocalDate

/**
 * Zomato / Swiggy payouts on the cloud: settlement cycles and rate cards, what each cycle should pay, recording a payout
 * (journal, UTR, double tap) and cancelling it, and the payout file check (add-on) on real bills. Roles and outlets.
 */
class PayoutsTest {
    companion object {
        var available = false
        @BeforeClass @JvmStatic fun db() { available = runCatching { DriverManager.getConnection(PosTest.url, PosTest.user, PosTest.pass).use { true } }.getOrDefault(false) }
        const val OWNER = "9855555555"
        const val OTHER = "9866666666"
        const val ACCOUNTANT = "9877777777"
        const val ADMIN = "9000000001"
    }

    private fun run(block: suspend ApplicationTestBuilder.(CloudApp) -> Unit) {
        assumeDb(available, "PostgreSQL not available")
        tokens.clear()
        DriverManager.getConnection(PosTest.url, PosTest.user, PosTest.pass).use { c -> c.createStatement().use { it.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;") } }
        val app = CloudApp(CloudConfig(PosTest.url, PosTest.user, PosTest.pass, env = "test", adminPhones = setOf(ADMIN), pepper = PosTest.PEPPER))
        app.db.migrate()
        try { testApplication { application { tellex(app) }; block(app) } } finally { app.db.close() }
    }

    private fun HttpRequestBuilder.jsonBody(s: String) { contentType(ContentType.Application.Json); setBody(s) }
    private suspend fun HttpResponse.obj(): JsonObject = json.parseToJsonElement(bodyAsText()).jsonObject
    private suspend fun HttpResponse.arr(): JsonArray = json.parseToJsonElement(bodyAsText()).jsonArray
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content
    private fun HttpRequestBuilder.bearer(t: String) = header("Authorization", "Bearer $t")
    private fun HttpRequestBuilder.dev(t: String, staff: String? = null) { header("Authorization", "Device $t"); staff?.let { header("X-Staff-Session", it) } }

    private val tokens = HashMap<String, String>()
    private suspend fun ApplicationTestBuilder.login(phone: String): String = tokens.getOrPut(phone) {
        val otp = client.post("/v1/auth/otp") { jsonBody("""{"phone":"$phone"}""") }.obj().s("testCode")
        client.post("/v1/auth/verify") { jsonBody("""{"phone":"$phone","code":"$otp","name":"Owner"}""") }.obj().s("token")
    }
    private suspend fun ApplicationTestBuilder.post(path: String, body: String, phone: String = OWNER): HttpResponse = client.post(path) { bearer(login(phone)); jsonBody(body) }
    private suspend fun ApplicationTestBuilder.web(path: String, body: String, phone: String = OWNER): JsonObject {
        val r = post(path, body, phone)
        assertEquals("$path ${r.bodyAsText()}", HttpStatusCode.OK, r.status)
        return r.obj()
    }
    private suspend fun ApplicationTestBuilder.read(path: String, phone: String = OWNER): HttpResponse = client.get(path) { bearer(login(phone)) }

    private class Shop(val biz: String, val outlet: String, val counter: String, val cashier: String, val item: String)

    private suspend fun ApplicationTestBuilder.shop(owner: String = OWNER, name: String = "Spice Route"): Shop {
        val signup = client.post("/v1/signup") { bearer(login(owner)); jsonBody("""{"businessName":"$name","city":"Pune","ownerName":"Asha"}""") }.obj()
        val biz = signup.s("id"); val o = signup["outlets"]!!.jsonArray[0].jsonObject.s("id")
        val k = web("/v1/outlets/$o/kitchens", """{"name":"Main Kitchen"}""", owner).s("id")
        val cat = web("/v1/outlets/$o/categories", """{"name":"Mains","kitchenId":"$k"}""", owner).s("id")
        val item = web("/v1/outlets/$o/items", """{"code":"D1","name":"Dal Tadka","categoryId":"$cat","prices":{"dineIn":18000},"taxBps":500}""", owner).s("id")
        val code = web("/v1/outlets/$o/device-codes", """{"kind":"COUNTER","name":"Front"}""", owner).s("code")
        val counter = client.post("/v1/devices/register") { jsonBody("""{"code":"$code","platform":"android","appVersion":"3.0.0"}""") }.obj().s("token")
        val staff = web("/v1/businesses/$biz/staff", """{"name":"Ravi","role":"CASHIER","pin":"2580"}""", owner).s("id")
        val cashier = client.post("/v1/device/login") { dev(counter); jsonBody("""{"staffId":"$staff","pin":"2580"}""") }.obj().s("token")
        assertEquals(HttpStatusCode.OK, client.post("/v1/pos/day/open") { dev(counter, cashier); jsonBody("""{"openingCash":100000}""") }.status)
        return Shop(biz, o, counter, cashier, item)
    }

    /** A Zomato order [ref], billed and paid by the platform. Returns the bill (items gross, charges, tax, total). */
    private suspend fun ApplicationTestBuilder.zomatoBill(s: Shop, ref: String, rid: String): JsonObject {
        val order = client.post("/v1/pos/orders/submit") { dev(s.counter, s.cashier); jsonBody("""{"type":"ZOMATO","lines":[{"itemId":"${s.item}","qty":1}],"requestId":"$rid-ord"}""") }
        assertEquals(order.bodyAsText(), HttpStatusCode.OK, order.status)
        val oid = order.obj().s("orderId")
        assertEquals(HttpStatusCode.OK, client.post("/v1/pos/orders/$oid/info") { dev(s.counter, s.cashier); jsonBody("""{"platformRef":"$ref"}""") }.status)
        val preview = client.post("/v1/pos/bills/preview") { dev(s.counter, s.cashier); jsonBody("""{"orderIds":["$oid"]}""") }.obj()
        val r = client.post("/v1/pos/bills/quick") { dev(s.counter, s.cashier); jsonBody("""{"orderIds":["$oid"],"payments":[{"mode":"ONLINE","amount":${preview.s("total")}}],"requestId":"$rid-pay"}""") }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        return preview
    }

    private val card = """{"platform":"ZOMATO","effectiveFrom":"2026-01-01","commissionBps":2000,"paymentFeeBps":180,"gstOnFeesBps":1800,"tdsBps":10,"tcsBps":0,"platformPaysGst":true,"commissionOnPackaging":true}"""

    private suspend fun ledger(app: CloudApp, outlet: String, account: String): Long = app.db.tx(Scope.SYSTEM) {
        long("SELECT COALESCE(SUM(debit - credit), 0) FROM ledger_entries WHERE outlet_id = ?::uuid AND account = ?", outlet, account)
    }

    @Test fun cyclesExpectedPayoutAndRecording() = run { app ->
        val s = shop()
        val b1 = zomatoBill(s, "ZMT-1001", "r-pay-0001"); zomatoBill(s, "ZMT-1002", "r-pay-0002")
        val gross = 2 * b1.s("total").toLong()

        // without a rate card the cycle shows what came in, and says the rates are missing
        val before = read("/v1/outlets/${s.outlet}/payouts/cycles?platform=ZOMATO").arr()[0].jsonObject
        assertEquals("2", before.s("delivered")); assertEquals(gross.toString(), before.s("gross")); assertEquals("true", before.s("ratesMissing"))
        assertEquals("COLLECTING", before.s("status"))

        web("/v1/outlets/${s.outlet}/payouts/rate-cards", card)
        web("/v1/outlets/${s.outlet}/payouts/cycle", """{"platform":"ZOMATO","type":"WEEKLY","windowStartDay":1,"payoutDay":3}""")
        assertEquals(HttpStatusCode.Conflict, post("/v1/outlets/${s.outlet}/payouts/rate-cards", card.replace("2000", "9000")).status)   // 90% commission is refused
        // a second card for the same date replaces the first (no duplicates)
        web("/v1/outlets/${s.outlet}/payouts/rate-cards", card.replace("\"tcsBps\":0", "\"tcsBps\":0,\"tolerancePerPayout\":500"))
        val setup = read("/v1/outlets/${s.outlet}/payouts/setup").obj()
        assertEquals(1, setup["rateCards"]!!.jsonArray.size)
        assertEquals("3", setup["cycles"]!!.jsonArray.first { it.jsonObject.s("platform") == "ZOMATO" }.jsonObject.s("payoutDay"))

        val c = read("/v1/outlets/${s.outlet}/payouts/cycles?platform=ZOMATO").arr()[0].jsonObject
        assertEquals("false", c.s("ratesMissing"))
        val exp = c["expected"]!!.jsonObject
        val net = exp.s("net").toLong()
        assertTrue(net in 1 until gross)
        val deductions = gross - net
        val orders = read("/v1/outlets/${s.outlet}/payouts/cycle-orders?platform=ZOMATO&start=${c.s("start")}").arr()
        assertEquals(setOf("ZMT-1001", "ZMT-1002"), orders.map { it.jsonObject.s("platformRef") }.toSet())

        // record what arrived: received + deductions clear the platform's receivable
        val today = LocalDate.now(IST).toString()
        val body = """{"platform":"ZOMATO","windowStart":"${c.s("start")}","windowEnd":"${c.s("end")}","receivedOn":"$today","received":$net,
            "commission":${exp.s("commission")},"fees":${exp.s("paymentFee").toLong() + exp.s("fixedFee").toLong()},"gstOnFees":${exp.s("gstOnFees")},"tds":${exp.s("tds")},
            "tcs":${exp.s("tcs")},"gstByPlatform":${exp.s("gstByPlatform")},"utr":"AXIS0000123","expected":$net,"requestId":"r-payout-0001"}"""
        val id = web("/v1/outlets/${s.outlet}/payouts", body).s("id")
        assertEquals(id, web("/v1/outlets/${s.outlet}/payouts", body).s("id"))                          // double tap: one payout
        val dupUtr = post("/v1/outlets/${s.outlet}/payouts", body.replace("r-payout-0001", "r-payout-0002"))
        assertEquals(HttpStatusCode.Conflict, dupUtr.status); assertTrue(dupUtr.bodyAsText().contains("UTR"))
        assertEquals(HttpStatusCode.Conflict, post("/v1/outlets/${s.outlet}/payouts", body.replace("\"received\":$net", "\"received\":0").replace("r-payout-0001", "r-payout-0003")).status)
        assertEquals(HttpStatusCode.Conflict, post("/v1/outlets/${s.outlet}/payouts", body.replace(today, LocalDate.now(IST).plusDays(2).toString()).replace("r-payout-0001", "r-payout-0004")).status)

        assertEquals(0L, ledger(app, s.outlet, "Online:ZOMATO"))
        assertEquals(net, ledger(app, s.outlet, "Bank"))
        assertEquals(deductions - exp.s("gstByPlatform").toLong(), listOf("Aggregator Commission & Fees", "GST Input on Aggregator Fees", "TDS Receivable", "TCS Receivable")
            .sumOf { ledger(app, s.outlet, it) })
        app.db.tx(Scope.SYSTEM) {
            assertEquals(0L, long("SELECT SUM(debit) - SUM(credit) FROM ledger_entries WHERE ref_type = 'PAYOUT'"))
        }
        val done = read("/v1/outlets/${s.outlet}/payouts/cycles?platform=ZOMATO").arr()[0].jsonObject
        assertEquals("RECEIVED", done.s("status")); assertEquals(net.toString(), done.s("received"))

        // cancelling reverses the journal; the UTR can be used again
        assertEquals(HttpStatusCode.Conflict, post("/v1/outlets/${s.outlet}/payouts/$id/void", """{"reason":""}""").status)
        assertEquals(HttpStatusCode.OK, post("/v1/outlets/${s.outlet}/payouts/$id/void", """{"reason":"Wrong cycle"}""").status)
        assertEquals(HttpStatusCode.Conflict, post("/v1/outlets/${s.outlet}/payouts/$id/void", """{"reason":"Again"}""").status)
        assertEquals(gross, ledger(app, s.outlet, "Online:ZOMATO")); assertEquals(0L, ledger(app, s.outlet, "Bank"))
        val list = read("/v1/outlets/${s.outlet}/payouts").arr()
        assertEquals("true", list[0].jsonObject.s("voided"))
        assertEquals(HttpStatusCode.OK, post("/v1/outlets/${s.outlet}/payouts", body.replace("r-payout-0001", "r-payout-0005")).status)
    }

    @Test fun rolesAndOutletsStayApart() = run { app ->
        val s = shop()
        shop(OTHER, "Other Place")
        web("/v1/businesses/${s.biz}/members", """{"phone":"$ACCOUNTANT","name":"Kiran","role":"ACCOUNTANT"}""")
        // an accountant records payouts but does not change the platform's terms
        assertEquals(HttpStatusCode.Forbidden, post("/v1/outlets/${s.outlet}/payouts/rate-cards", card, ACCOUNTANT).status)
        assertEquals(HttpStatusCode.OK, read("/v1/outlets/${s.outlet}/payouts/setup", ACCOUNTANT).status)
        // another restaurant is not told the outlet exists; a cashier's device cannot reach the website routes
        assertEquals(HttpStatusCode.NotFound, read("/v1/outlets/${s.outlet}/payouts/setup", OTHER).status)
        assertEquals(HttpStatusCode.NotFound, post("/v1/outlets/${s.outlet}/payouts/rate-cards", card, OTHER).status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/outlets/${s.outlet}/payouts/setup") { dev(s.counter, s.cashier) }.status)
        assertEquals(HttpStatusCode.Conflict, post("/v1/outlets/${s.outlet}/payouts/rate-cards", card.replace("ZOMATO", "UBER")).status)
        app.db.tx(Scope.SYSTEM) { assertEquals(0L, long("SELECT COUNT(*) FROM rate_cards")) }
    }

    private suspend fun ApplicationTestBuilder.upload(s: Shop, bytes: ByteArray, platform: String = "ZOMATO", name: String = "payout.csv", phone: String = OWNER) =
        client.post("/v1/outlets/${s.outlet}/payout-files?platform=$platform&name=$name") { bearer(login(phone)); setBody(bytes) }

    @Test fun payoutFileCheckOnRealBills() = run { app ->
        val s = shop()
        val b = zomatoBill(s, "ZMT-1001", "r-chk-0001"); zomatoBill(s, "ZMT 1002", "r-chk-0002")
        web("/v1/outlets/${s.outlet}/payouts/rate-cards", card.replace("\"commissionOnPackaging\":true", "\"commissionOnPackaging\":true,\"tolerancePerOrder\":100"))
        val day = LocalDate.now(IST)
        val item = b.s("itemsGross").toLong(); assertEquals(0L, b.s("chargesGross").toLong())
        val l1 = L("ZMT-1001", day, item, commission = 110_00, pack = 0); val l2 = L("ZMT-1002", day, item, pack = 0); val l3 = L("=HYPERLINK(1)", day, 120_00, pack = 0)
        assertEquals(b.s("total").toLong(), total(l1))
        val file = csvOf(listOf(l1, l2, l3)).toByteArray()

        // the add-on must be on
        assertEquals(HttpStatusCode.PaymentRequired, upload(s, file).status)
        web("/v1/admin/outlets/${s.outlet}/plan", """{"addons":"RECON"}""", ADMIN)

        assertEquals(HttpStatusCode.BadRequest, upload(s, file, platform = "UBER").status)
        val up = upload(s, file); assertEquals(up.bodyAsText(), HttpStatusCode.OK, up.status)
        val f = up.obj(); val fid = f.s("id")
        val sum = f["summary"]!!.jsonObject
        assertEquals("2", sum.s("matched")); assertEquals("3", sum.s("lines"))
        assertEquals("true", upload(s, file).obj().s("duplicate"))                       // same file twice: one copy

        val issues = read("/v1/outlets/${s.outlet}/payout-files/$fid").obj()["issues"]!!.jsonArray.map { it.jsonObject }
        assertEquals(setOf("COMMISSION_WRONG" to "ZMT-1001", "MISSING_IN_POS" to "=HYPERLINK(1)"), issues.map { it.s("category") to it.s("orderRef") }.toSet())

        // mark one raised; a re-run keeps it
        val iid = issues.first { it.s("category") == "COMMISSION_WRONG" }.s("id")
        assertEquals(HttpStatusCode.BadRequest, post("/v1/outlets/${s.outlet}/recon-issues/$iid", """{"status":"MAYBE"}""").status)
        web("/v1/outlets/${s.outlet}/recon-issues/$iid", """{"status":"RAISED","note":"Ticket 42"}""")
        assertEquals(HttpStatusCode.OK, client.post("/v1/outlets/${s.outlet}/payout-files/$fid/rerun") { bearer(login(OWNER)) }.status)
        val kept = read("/v1/outlets/${s.outlet}/payout-files/$fid").obj()["issues"]!!.jsonArray.map { it.jsonObject }.first { it.s("category") == "COMMISSION_WRONG" }
        assertEquals("RAISED", kept.s("status")); assertEquals("Ticket 42", kept.s("note"))

        // export opens safely in Excel
        val csv = read("/v1/outlets/${s.outlet}/payout-files/$fid/export")
        assertEquals(HttpStatusCode.OK, csv.status)
        assertTrue(csv.headers["Content-Disposition"]!!.startsWith("attachment"))
        val text = csv.bodyAsText()
        assertTrue(text.contains("commission wrong")); assertTrue(text.contains("'=HYPERLINK(1)")); assertFalse(text.contains(",=HYPERLINK"))

        // the same orders in an Excel file are read the same way
        assertEquals("2", upload(s, xlsx(csvOf(listOf(l1, l2, l3)), dateAsSerial = true), name = "payout.xlsx").obj()["summary"]!!.jsonObject.s("matched"))

        // other restaurants see nothing; an accountant can look but only the owner deletes
        shop(OTHER, "Other Place")
        assertEquals(HttpStatusCode.NotFound, read("/v1/outlets/${s.outlet}/payout-files/$fid", OTHER).status)
        web("/v1/businesses/${s.biz}/members", """{"phone":"$ACCOUNTANT","name":"Kiran","role":"ACCOUNTANT"}""")
        assertEquals(HttpStatusCode.OK, read("/v1/outlets/${s.outlet}/payout-files", ACCOUNTANT).status)
        assertEquals(HttpStatusCode.Forbidden, client.delete("/v1/outlets/${s.outlet}/payout-files/$fid") { bearer(login(ACCOUNTANT)) }.status)
        assertEquals(HttpStatusCode.OK, client.delete("/v1/outlets/${s.outlet}/payout-files/$fid") { bearer(login(OWNER)) }.status)
        assertEquals(1, read("/v1/outlets/${s.outlet}/payout-files").arr().size)
        assertEquals(HttpStatusCode.NotFound, read("/v1/outlets/${s.outlet}/payout-files/$fid").status)
    }
}
