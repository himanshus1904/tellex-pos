package com.tellex.cloud

import com.tellex.pos.integrations.HttpResponse as PResponse
import com.tellex.pos.integrations.HttpTransport
import com.tellex.pos.integrations.MsgEvent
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
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Customer messages on the cloud: set-up and checks, the queue written inside the business transaction (a rolled-back
 * bill sends nothing; one event queues once), sending with retry and channel fallback, consent and opt-in, a void
 * dropping unsent messages, delivery reports, STOP replies, owner day-end messages and outlet separation.
 */
class MessagesTest {
    companion object {
        var available = false
        @BeforeClass @JvmStatic fun db() { available = runCatching { DriverManager.getConnection(PosTest.url, PosTest.user, PosTest.pass).use { true } }.getOrDefault(false) }
        const val OWNER = "9855555555"
        const val OTHER = "9866666666"
        const val CUSTOMER = "9812345678"
    }

    /** What the fake provider was asked: "METHOD url body". [reply] decides the answer per request. */
    private val sent = CopyOnWriteArrayList<String>()
    @Volatile private var reply: (String) -> PResponse = { PResponse(200, """{"status":"ok","data":{"id":"P-${sent.size}"}}""") }

    private fun run(block: suspend ApplicationTestBuilder.(CloudApp) -> Unit) {
        assumeDb(available, "PostgreSQL not available")
        tokens.clear(); sent.clear()
        reply = { PResponse(200, """{"status":"ok","data":{"id":"P-${sent.size}"}}""") }
        DriverManager.getConnection(PosTest.url, PosTest.user, PosTest.pass).use { c -> c.createStatement().use { it.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;") } }
        val app = CloudApp(CloudConfig(PosTest.url, PosTest.user, PosTest.pass, env = "test", pepper = PosTest.PEPPER, publicUrl = "https://api.example.in", webUrl = "https://app.example.in"))
        app.db.migrate()
        app.messages.transport = HttpTransport { r ->
            val line = "${r.method} ${r.url} ${r.body?.let { String(it) }.orEmpty()}"
            sent += line
            reply(line)
        }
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

    private class Shop(val biz: String, val outlet: String, val counter: String, val cashier: String, val desk: String, val boss: String, val item: String)

    private suspend fun ApplicationTestBuilder.shop(owner: String = OWNER, name: String = "Spice Route"): Shop {
        val signup = client.post("/v1/signup") { bearer(login(owner)); jsonBody("""{"businessName":"$name","city":"Pune","ownerName":"Asha"}""") }.obj()
        val biz = signup.s("id"); val o = signup["outlets"]!!.jsonArray[0].jsonObject.s("id")
        val k = web("/v1/outlets/$o/kitchens", """{"name":"Main Kitchen"}""", owner).s("id")
        val cat = web("/v1/outlets/$o/categories", """{"name":"Mains","kitchenId":"$k"}""", owner).s("id")
        val item = web("/v1/outlets/$o/items", """{"code":"D1","name":"Dal Tadka","categoryId":"$cat","prices":{"dineIn":18000},"taxBps":500}""", owner).s("id")
        suspend fun device(n: String): String {
            val code = web("/v1/outlets/$o/device-codes", """{"kind":"COUNTER","name":"$n"}""", owner).s("code")
            return client.post("/v1/devices/register") { jsonBody("""{"code":"$code","platform":"android","appVersion":"3.0.0"}""") }.obj().s("token")
        }
        suspend fun signIn(d: String, n: String, role: String, pin: String): String {
            val id = web("/v1/businesses/$biz/staff", """{"name":"$n","role":"$role","pin":"$pin"}""", owner).s("id")
            return client.post("/v1/device/login") { dev(d); jsonBody("""{"staffId":"$id","pin":"$pin"}""") }.obj().s("token")
        }
        val counter = device("Front"); val desk = device("Desk")
        val cashier = signIn(counter, "Ravi", "CASHIER", "2580")
        val boss = signIn(desk, "Meena", "OWNER", "735146")
        assertEquals(HttpStatusCode.OK, client.post("/v1/pos/day/open") { dev(counter, cashier); jsonBody("""{"openingCash":100000}""") }.status)
        return Shop(biz, o, counter, cashier, desk, boss, item)
    }

    private val smsProfile = """{"method":"GET","url":"https://sms.example.test/send?key={key}&to={to}&sender={sender}&tid={template}&text={msg}","messageIdField":"data.id"}"""
    private val waProfile = """{"method":"POST","url":"https://wa.example.test/messages","headers":[{"name":"Authorization","value":"Bearer {key}"}],"bodyType":"JSON",
        "body":"{\"to\":\"{to}\",\"template\":\"{template}\",\"p1\":\"{var1}\",\"p2\":\"{var2}\"}","phoneFormat":"WITH_91","messageIdField":"id"}"""

    /** SMS (checked) for bill messages; [extra] more set-up. */
    private suspend fun ApplicationTestBuilder.setUpSms(s: Shop, phone: String = OWNER) {
        web("/v1/outlets/${s.outlet}/messages/connection", """{"channel":"SMS","enabled":true,"profile":$smsProfile,"newKey":"FAKEKEY","senderId":"SPICER","entityId":"1101"}""", phone)
        web("/v1/outlets/${s.outlet}/messages/template", """{"event":"BILL_PAID","channel":"SMS","templateId":"T100","text":"Dear {customer}, bill {bill} for Rs {amount} at {restaurant} is paid. https://api.example.in/b/{link_id}"}""", phone)
        web("/v1/outlets/${s.outlet}/messages/event", """{"event":"BILL_PAID","enabled":true,"channels":["SMS"]}""", phone)
        val chk = web("/v1/outlets/${s.outlet}/messages/check", """{"channel":"SMS","testTo":"$CUSTOMER","event":"BILL_PAID"}""", phone)
        assertEquals(chk.toString(), "true", chk.s("ok"))
        sent.clear()
    }

    /** A takeaway for [phone], paid cash. Returns the bill id. */
    private suspend fun ApplicationTestBuilder.paidBill(s: Shop, rid: String, phone: String = CUSTOMER, name: String = "Asha"): String {
        val order = client.post("/v1/pos/orders/submit") { dev(s.counter, s.cashier); jsonBody("""{"type":"TAKEAWAY","lines":[{"itemId":"${s.item}","qty":1}],"requestId":"$rid-ord"}""") }.obj().s("orderId")
        if (phone.isNotEmpty()) assertEquals(HttpStatusCode.OK, client.post("/v1/pos/orders/$order/info") { dev(s.counter, s.cashier); jsonBody("""{"customerName":"$name","customerPhone":"$phone"}""") }.status)
        val total = client.post("/v1/pos/bills/preview") { dev(s.counter, s.cashier); jsonBody("""{"orderIds":["$order"]}""") }.obj().s("total")
        val r = client.post("/v1/pos/bills/quick") { dev(s.counter, s.cashier); jsonBody("""{"orderIds":["$order"],"payments":[{"mode":"CASH","amount":$total}],"requestId":"$rid-pay"}""") }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        return r.obj().s("id")
    }

    private suspend fun outbox(app: CloudApp, where: String = "true", vararg a: Any?): List<Map<String, String>> = app.db.tx(Scope.SYSTEM) {
        query("SELECT * FROM msg_outbox WHERE $where ORDER BY id", *a) { r ->
            (1..r.metaData.columnCount).associate { r.metaData.getColumnName(it) to (r.getString(it) ?: "") }
        }
    }

    // ------------------------------------------------------------------ set-up and the happy path

    @Test fun billPaidMessageIsQueuedOnceAndSent() = run { app ->
        val s = shop()
        // the test message used the real template with sample values and the masked number is shown
        setUpSms(s)
        val bill = paidBill(s, "r-msg-0001")
        val q = outbox(app)
        assertEquals(1, q.size)
        assertEquals("PENDING", q[0]["status"]); assertEquals(CUSTOMER, q[0]["to_phone"]); assertEquals("BILL_PAID:$bill", q[0]["dedupe_key"])
        // retrying the same payment does not queue again
        app.db.tx(Scope.SYSTEM) { with(app.messages) { queue(UUID.fromString(s.outlet), MsgEvent.BILL_PAID, CUSTOMER, emptyMap(), "BILL_PAID:$bill", "bill", UUID.fromString(bill)) } }
        assertEquals(1, outbox(app).size)

        assertEquals(1, app.messages.drain())
        val line = sent.single()
        assertTrue(line, line.startsWith("GET https://sms.example.test/send?key=FAKEKEY&to=$CUSTOMER&sender=SPICER&tid=T100&text=Dear%20Asha%2C%20bill%20"))
        assertTrue(line, line.endsWith("%2Fb%2F${BillLinks.code(UUID.fromString(bill))} "))   // the bill link, whole
        assertEquals(UUID.fromString(bill), BillLinks.parse(BillLinks.code(UUID.fromString(bill))))
        assertEquals(22, BillLinks.code(UUID(0, 1)).length); assertEquals(UUID(0, 1), BillLinks.parse(BillLinks.code(UUID(0, 1))))
        assertEquals(null, BillLinks.parse("zzzzzzzzzzzzzzzzzzzzzz"))   // over 128 bits
        val after = outbox(app).single()
        assertEquals("SENT", after["status"]); assertEquals("SMS", after["channel"]); assertEquals("P-1", after["provider_msg_id"])
        // the log shows the message text and a masked number; nothing left to send
        val log = client.get("/v1/outlets/${s.outlet}/messages/log") { bearer(login(OWNER)) }.arr().single().jsonObject
        assertEquals("98••••••78", log.s("to")); assertTrue(log.s("text").contains("Dear Asha"))
        assertEquals(0, app.messages.drain())
        // the key is never sent back to the website
        val setup = client.get("/v1/outlets/${s.outlet}/messages/setup") { bearer(login(OWNER)) }.bodyAsText()
        assertFalse(setup.contains("sk-live")); assertTrue(setup.contains("\"hasKey\":true"))

        // the link opens the bill: paid, the outlet's details, never the customer's number; the long form works too
        val page = client.get("/b/${BillLinks.code(UUID.fromString(bill))}")
        assertEquals(HttpStatusCode.OK, page.status)
        val html = page.bodyAsText()
        assertTrue(html, html.contains("Spice Route") && html.contains(">Paid<") && html.contains("Dal Tadka") && html.contains("Paid by Cash"))
        assertFalse(html.contains(CUSTOMER))
        assertEquals(HttpStatusCode.OK, client.get("/b/$bill").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/b/${BillLinks.code(UUID.randomUUID())}").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/b/<script>").status)
    }

    @Test fun aRolledBackEventSendsNothing() = run { app ->
        val s = shop(); setUpSms(s)
        val outlet = UUID.fromString(s.outlet)
        runCatching {
            app.db.tx(Scope.SYSTEM) {
                with(app.messages) { queue(outlet, MsgEvent.BILL_PAID, CUSTOMER, mapOf("bill" to "X1"), "BILL_PAID:rollback", "bill", null) }
                error("the bill failed after the message was queued")
            }
        }
        assertEquals(0, outbox(app).size)
        // a broken message setting never fails the business transaction
        app.db.tx(Scope.SYSTEM) {
            with(app.messages) { queue(outlet, MsgEvent.BILL_PAID, "12345", emptyMap(), "BILL_PAID:badphone", "bill", null) }   // not a mobile: ignored
            with(app.messages) { queue(outlet, MsgEvent.BILL_PAID, CUSTOMER, emptyMap(), "x".repeat(300), "bill", null) }   // too long a key: cut, still fine
            update("INSERT INTO cloud_audit(account_id, outlet_id, action, details, ip) VALUES (NULL, ?, 'TEST', 'still in the transaction', '')", outlet)
        }
        assertEquals(1, outbox(app).size)
        assertEquals(1L, app.db.tx(Scope.SYSTEM) { long("SELECT COUNT(*) FROM cloud_audit WHERE action = 'TEST'") })
    }

    @Test fun messageTypeOffOrNoPhoneQueuesNothingAndVoidDropsUnsent() = run { app ->
        val s = shop(); setUpSms(s)
        paidBill(s, "r-msg-0101", phone = "")
        assertEquals(0, outbox(app).size)
        // a delay keeps the message waiting; voiding the bill drops it
        web("/v1/outlets/${s.outlet}/messages/event", """{"event":"BILL_PAID","enabled":true,"channels":["SMS"],"delayMinutes":30}""")
        val bill = paidBill(s, "r-msg-0102")
        assertEquals("PENDING", outbox(app).single()["status"])
        assertEquals(0, app.messages.drain())
        val v = client.post("/v1/pos/bills/$bill/void") { dev(s.desk, s.boss); jsonBody("""{"reason":"Wrong table"}""") }
        assertEquals(v.bodyAsText(), HttpStatusCode.OK, v.status)
        val m = outbox(app).single()
        assertEquals("SKIPPED", m["status"]); assertEquals("Bill was voided", m["last_error"])
        // switched off: nothing is queued
        web("/v1/outlets/${s.outlet}/messages/event", """{"event":"BILL_PAID","enabled":false,"channels":["SMS"]}""")
        paidBill(s, "r-msg-0103")
        assertEquals(1, outbox(app).size)
    }

    // ------------------------------------------------------------------ retry, fallback, health, consent

    @Test fun whatsappFirstFallsBackToSmsAndRetriesBusyProvider() = run { app ->
        val s = shop(); setUpSms(s)
        web("/v1/outlets/${s.outlet}/messages/connection", """{"channel":"WHATSAPP","enabled":true,"profile":$waProfile,"newKey":"wa-token-999","requireOptIn":true}""")
        web("/v1/outlets/${s.outlet}/messages/template", """{"event":"BILL_PAID","channel":"WHATSAPP","templateId":"bill_paid","params":"customer,amount"}""")
        web("/v1/outlets/${s.outlet}/messages/event", """{"event":"BILL_PAID","enabled":true,"channels":["WHATSAPP","SMS"]}""")
        // an unknown name in a template is refused when saved, not when a customer is waiting
        assertEquals(HttpStatusCode.BadRequest, post("/v1/outlets/${s.outlet}/messages/template", """{"event":"BILL_PAID","channel":"SMS","text":"Hi {custmer}"}""").status)
        // WhatsApp not checked yet: the next channel is used meanwhile
        web("/v1/outlets/${s.outlet}/customers", """{"name":"Asha","phone":"$CUSTOMER","consent":true}""")
        paidBill(s, "r-msg-0200")
        app.messages.drain()
        assertEquals("SENT", outbox(app).single()["status"]); assertEquals("SMS", outbox(app).single()["channel"])
        app.db.tx(Scope.SYSTEM) { update("UPDATE msg_connections SET status = 'OK' WHERE channel = 'WHATSAPP'") }
        sent.clear()
        paidBill(s, "r-msg-0201")

        // busy: retried later on the same channel
        reply = { l -> if (l.contains("wa.example.test")) PResponse(503, "busy") else PResponse(200, """{"data":{"id":"S-1"}}""") }
        app.messages.drain()
        var m = outbox(app).last()
        assertEquals("PENDING", m["status"]); assertEquals("1", m["attempts"]); assertTrue(m["last_error"]!!.startsWith("WhatsApp: Provider busy"))
        assertTrue(sent.single().contains("\"to\":\"91$CUSTOMER\"") && sent.single().contains("\"p1\":\"Asha\""))
        // refused: the next channel at once
        reply = { l -> if (l.contains("wa.example.test")) PResponse(400, "template not approved") else PResponse(200, """{"data":{"id":"S-1"}}""") }
        app.db.tx(Scope.SYSTEM) { update("UPDATE msg_outbox SET next_at = now()") }
        app.messages.drain()
        m = outbox(app).last()
        assertEquals("SENT", m["status"]); assertEquals("SMS", m["channel"]); assertEquals("WHATSAPP", m["channels_tried"])

        // a customer without consent never gets an opt-in channel: straight to SMS
        sent.clear()
        paidBill(s, "r-msg-0202", phone = "9898989898", name = "Walk-in")
        app.messages.drain()
        assertTrue(sent.single().startsWith("GET https://sms.example.test"))

        // three refusals mark WhatsApp as not working (owner alerted); it is probed again only after a while
        repeat(2) { i ->
            paidBill(s, "r-msg-03$i"); app.messages.drain()
        }
        val wa = app.db.tx(Scope.SYSTEM) { one("SELECT status, fail_streak FROM msg_connections WHERE channel = 'WHATSAPP'") { it.getString(1) to it.getInt(2) } }!!
        assertEquals("FAILED" to 3, wa)
        sent.clear(); paidBill(s, "r-msg-0399"); app.messages.drain()
        assertTrue(sent.toString(), sent.single().startsWith("GET https://sms.example.test"))   // WhatsApp skipped while unhealthy
        assertEquals(1L, app.db.tx(Scope.SYSTEM) { long("SELECT COUNT(*) FROM cloud_audit WHERE action = 'ALERT_MSG_FAILED'") })
    }

    @Test fun expiredAndFailedMessagesCanBeResent() = run { app ->
        val s = shop(); setUpSms(s)
        reply = { PResponse(401, "bad key") }
        paidBill(s, "r-msg-0401")
        app.messages.drain()
        val m = outbox(app).single()
        assertEquals("FAILED", m["status"]); assertTrue(m["last_error"]!!.contains("API key"))
        reply = { PResponse(200, "{}") }
        // only owner / manager; then it goes again
        assertEquals(HttpStatusCode.OK, post("/v1/outlets/${s.outlet}/messages/${m["id"]}/resend", "{}").status)
        assertEquals(HttpStatusCode.BadRequest, post("/v1/outlets/${s.outlet}/messages/${m["id"]}/resend", "{}").status)   // already queued
        app.messages.drain()
        assertEquals("SENT", outbox(app).single()["status"])
    }

    // ------------------------------------------------------------------ provider → us

    @Test fun deliveryReportsAndStopReplies() = run { app ->
        val s = shop(); setUpSms(s)
        val tok = web("/v1/outlets/${s.outlet}/messages/inbound-token", "{}").s("token")
        paidBill(s, "r-msg-0501"); app.messages.drain()
        assertEquals("P-1", outbox(app).single()["provider_msg_id"])

        // bad token: refused
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/hooks/msg/${s.outlet}/delivery?t=${"x".repeat(32)}&msgid=P-1&status=DELIVRD").status)
        // a GET report, as many SMS gateways send it
        var r = client.get("/v1/hooks/msg/${s.outlet}/delivery?t=$tok&msgid=P-1&status=DELIVRD")
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        assertEquals("DELIVERED", outbox(app).single()["delivery"])
        // a JSON report nested like WhatsApp sends it; READ beats DELIVERED, a late "failed" does not undo it
        r = client.post("/v1/hooks/msg/${s.outlet}/delivery?t=$tok") { jsonBody("""{"entry":[{"id":"WABA","changes":[{"value":{"statuses":[{"id":"P-1","status":"read"}]}}]}]}""") }
        assertEquals(HttpStatusCode.OK, r.status)
        client.post("/v1/hooks/msg/${s.outlet}/delivery?t=$tok") { jsonBody("""{"id":"P-1","status":"failed"}""") }
        assertEquals("READ", outbox(app).single()["delivery"])

        // STOP, WhatsApp style: the number is blocked for the whole business, pending messages are dropped
        web("/v1/outlets/${s.outlet}/messages/event", """{"event":"BILL_PAID","enabled":true,"channels":["SMS"],"delayMinutes":30}""")
        paidBill(s, "r-msg-0502")
        r = client.post("/v1/hooks/msg/${s.outlet}/stop") { header("X-Tellex-Token", tok); jsonBody("""{"messages":[{"from":"91$CUSTOMER","text":{"body":" stop "}}]}""") }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        assertEquals("SKIPPED", outbox(app).last()["status"])
        paidBill(s, "r-msg-0503")
        assertEquals("SKIPPED", outbox(app).last()["status"]); assertEquals("Customer said stop to messages", outbox(app).last()["last_error"])
        // and resending is refused
        assertEquals(HttpStatusCode.BadRequest, post("/v1/outlets/${s.outlet}/messages/${outbox(app).last()["id"]}/resend", "{}").status)
        // START (form post, like an SMS gateway) lets messages through again
        r = client.post("/v1/hooks/msg/${s.outlet}/stop?t=$tok") { contentType(ContentType.Application.FormUrlEncoded); setBody("mobile=$CUSTOMER&message=START") }
        assertEquals(HttpStatusCode.OK, r.status)
        paidBill(s, "r-msg-0504")
        assertEquals("PENDING", outbox(app).last()["status"])
        // an ordinary reply is not a STOP
        client.post("/v1/hooks/msg/${s.outlet}/stop?t=$tok") { jsonBody("""{"from":"$CUSTOMER","text":"please stop by tomorrow"}""") }
        assertEquals(0L, app.db.tx(Scope.SYSTEM) { long("SELECT COUNT(*) FROM msg_blocked") })
    }

    @Test fun staffOptOutBlocksAndDayEndGoesToOwner() = run { app ->
        val s = shop(); setUpSms(s)
        val c = web("/v1/outlets/${s.outlet}/customers", """{"name":"Asha","phone":"$CUSTOMER","optOut":true}""").s("id")
        paidBill(s, "r-msg-0601")
        assertEquals("SKIPPED", outbox(app).single()["status"])
        // the customer agrees again at the counter: allowed again
        web("/v1/outlets/${s.outlet}/customers", """{"id":"$c","name":"Asha","phone":"$CUSTOMER","consent":true,"optOut":false}""")
        paidBill(s, "r-msg-0602")
        assertEquals("PENDING", outbox(app).last()["status"])

        // the owner's day-end summary, with the Z report's numbers
        assertEquals(HttpStatusCode.BadRequest, post("/v1/outlets/${s.outlet}/messages/event", """{"event":"DAY_CLOSED","enabled":true,"channels":["SMS"]}""").status)   // no message yet
        web("/v1/outlets/${s.outlet}/messages/template", """{"event":"DAY_CLOSED","channel":"SMS","text":"{restaurant} closed {date}: Rs {sales}, {bills} bills, cash Rs {cash}"}""")
        assertEquals(HttpStatusCode.BadRequest, post("/v1/outlets/${s.outlet}/messages/event", """{"event":"DAY_CLOSED","enabled":true,"channels":["SMS"]}""").status)   // no owner number
        web("/v1/outlets/${s.outlet}/messages/event", """{"event":"DAY_CLOSED","enabled":true,"channels":["SMS"],"toPhone":"+91 98000 11111"}""")
        val close = client.post("/v1/pos/day/close") { dev(s.desk, s.boss); jsonBody("""{"countedCash":0}""") }
        assertEquals(close.bodyAsText(), HttpStatusCode.OK, close.status)
        val day = outbox(app, "event = 'DAY_CLOSED'").single()
        assertEquals("9800011111", day["to_phone"]); assertEquals("true", day["consent"].let { if (it == "t") "true" else it })
        assertTrue(day["vars"], day["vars"]!!.contains("\"bills\":\"2\"") && day["vars"]!!.contains("\"restaurant\":\"Spice Route\""))
    }

    @Test fun onlyOwnersAndManagersAndOutletsStayApart() = run { app ->
        val s = shop(); setUpSms(s)
        val other = shop(OTHER, "Other Place")
        // another restaurant's owner is not told the outlet exists
        assertEquals(HttpStatusCode.NotFound, post("/v1/outlets/${s.outlet}/messages/connection", """{"channel":"SMS","enabled":false,"profile":$smsProfile}""", OTHER).status)
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/outlets/${s.outlet}/messages/log") { bearer(login(OTHER)) }.status)
        // a cashier on a device cannot reach the set-up at all
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/outlets/${s.outlet}/messages/setup") { dev(s.counter, s.cashier) }.status)
        // http and a host placeholder are refused (a message can never go to a host chosen by data)
        assertEquals(HttpStatusCode.BadRequest, post("/v1/outlets/${s.outlet}/messages/connection", """{"channel":"SMS","enabled":false,"profile":{"url":"http://sms.example.test/?to={to}&m={msg}"}}""").status)
        assertEquals(HttpStatusCode.BadRequest, post("/v1/outlets/${s.outlet}/messages/connection", """{"channel":"SMS","enabled":false,"profile":{"url":"https://{key}.example.test/?to={to}&m={msg}"}}""").status)
        // the other outlet's token cannot report on this outlet's messages
        val tokOther = web("/v1/outlets/${other.outlet}/messages/inbound-token", "{}", OTHER).s("token")
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/hooks/msg/${s.outlet}/delivery?t=$tokOther&msgid=P-1&status=DELIVRD").status)
        // row-level security: the other owner's session sees none of these rows
        paidBill(s, "r-msg-0701")
        assertEquals(0, client.get("/v1/outlets/${other.outlet}/messages/log") { bearer(login(OTHER)) }.arr().size)
    }
}
