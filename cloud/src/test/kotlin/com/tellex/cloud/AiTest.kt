package com.tellex.cloud

import com.sun.net.httpserver.HttpServer
import com.tellex.cloud.ai.AgentLimits
import com.tellex.cloud.ai.Agent
import com.tellex.cloud.ai.AiConfig
import com.tellex.cloud.ai.AiCtx
import com.tellex.cloud.ai.AiOutlet
import com.tellex.cloud.ai.AiTools
import com.tellex.cloud.ai.Analyze
import com.tellex.cloud.ai.ChatMessage
import com.tellex.cloud.ai.FakeMove
import com.tellex.cloud.ai.FakeProvider
import com.tellex.cloud.ai.FakeSessionView
import com.tellex.cloud.ai.GeminiProvider
import com.tellex.cloud.ai.HelpIndex
import com.tellex.cloud.ai.Tier
import com.tellex.cloud.ai.ToolCall
import com.tellex.cloud.ai.ToolError
import com.tellex.cloud.ai.ToolSpec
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import java.net.InetSocketAddress
import java.sql.DriverManager
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The AI Assistant end to end with a scripted model on a day seeded through the real POS API: who may ask (from the
 * server's own session), the add-on and allowance, every tool against the dashboard and reports, row-level security,
 * and the Gemini wire format against a local fake server.
 */
class AiTest {
    companion object {
        var available = false
        @BeforeClass @JvmStatic fun db() { available = runCatching { DriverManager.getConnection(PosTest.url, PosTest.user, PosTest.pass).use { true } }.getOrDefault(false) }
        const val ADMIN = "9000000001"
        const val OWNER = "9822222222"
        const val CUSTOMER = "9876512345"
    }

    private val zone = ZoneId.of("Asia/Kolkata")
    private val today = LocalDate.now(zone).toString()
    private fun cfg() = CloudConfig(PosTest.url, PosTest.user, PosTest.pass, env = "test", adminPhones = setOf(ADMIN), pepper = PosTest.PEPPER,
        publicUrl = "https://api.example.in", webUrl = "https://app.example.in")

    private fun run(provider: FakeProvider?, aiCfg: AiConfig? = null, block: suspend ApplicationTestBuilder.(CloudApp) -> Unit) {
        assumeDb(available, "PostgreSQL not available")
        tokens.clear()
        DriverManager.getConnection(PosTest.url, PosTest.user, PosTest.pass).use { c -> c.createStatement().use { it.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;") } }
        val app = if (provider != null) CloudApp(cfg(), provider, aiCfg) else CloudApp(cfg(), aiConfig = aiCfg ?: AiConfig(enabled = false))
        app.db.migrate()
        try { testApplication { application { tellex(app) }; block(app) } } finally { app.db.close() }
    }

    private fun HttpRequestBuilder.jsonBody(s: String) { contentType(ContentType.Application.Json); setBody(s) }
    private suspend fun HttpResponse.obj(): JsonObject = json.parseToJsonElement(bodyAsText()).jsonObject
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content
    private fun HttpRequestBuilder.bearer(t: String) = header("Authorization", "Bearer $t")
    private fun HttpRequestBuilder.dev(t: String, staff: String? = null) { header("Authorization", "Device $t"); staff?.let { header("X-Staff-Session", it) } }

    private val tokens = HashMap<String, String>()
    /** One login per phone per test: the OTP cooldown would refuse a second code within a minute. */
    private suspend fun ApplicationTestBuilder.login(phone: String): String = tokens.getOrPut(phone) {
        val otp = client.post("/v1/auth/otp") { jsonBody("""{"phone":"$phone"}""") }.obj().s("testCode")
        client.post("/v1/auth/verify") { jsonBody("""{"phone":"$phone","code":"$otp","name":"Owner $phone"}""") }.obj().s("token")
    }
    private suspend fun ApplicationTestBuilder.web(path: String, body: String, phone: String = OWNER): JsonObject {
        val r = client.post(path) { bearer(login(phone)); jsonBody(body) }
        assertEquals("$path ${r.bodyAsText()}", HttpStatusCode.OK, r.status)
        return r.obj()
    }
    private suspend fun ApplicationTestBuilder.plan(outlet: String, addons: String, cap: Int? = null) =
        web("/v1/admin/outlets/$outlet/plan", """{"addons":"$addons"${cap?.let { ",\"aiMonthlyCap\":$it" } ?: ""}}""", ADMIN)

    private class Device(val token: String)
    private suspend fun ApplicationTestBuilder.device(outlet: String, kind: String, owner: String = OWNER): Device {
        val code = web("/v1/outlets/$outlet/device-codes", """{"kind":"$kind","name":"$kind"}""", owner).s("code")
        return Device(client.post("/v1/devices/register") { jsonBody("""{"code":"$code","platform":"android","appVersion":"3.0.0"}""") }.obj().s("token"))
    }
    private suspend fun ApplicationTestBuilder.signIn(d: Device, business: String, name: String, role: String, pin: String, owner: String = OWNER): String {
        val id = web("/v1/businesses/$business/staff", """{"name":"$name","role":"$role","pin":"$pin"}""", owner).s("id")
        val r = client.post("/v1/device/login") { dev(d.token); jsonBody("""{"staffId":"$id","pin":"$pin"}""") }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        return r.obj().s("token")
    }

    /** A business with one outlet and an open day: a dine-in bill (cash), a credit takeaway for a customer, an open order. */
    private class Shop(val biz: String, val outlet: String, val counter: Device, val cashier: String, val desk: Device, val owner: String, val phone: Device, val waiter: String,
                       val cash: Long, val credit: Long)
    private suspend fun ApplicationTestBuilder.submit(d: Device, s: String, body: String): String {
        val r = client.post("/v1/pos/orders/submit") { dev(d.token, s); jsonBody(body) }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        return r.obj().s("orderId")
    }
    private suspend fun ApplicationTestBuilder.pay(d: Device, s: String, order: String, pay: String, rid: String): Long {
        val t = client.post("/v1/pos/bills/preview") { dev(d.token, s); jsonBody("""{"orderIds":["$order"]}""") }.obj().s("total").toLong()
        val r = client.post("/v1/pos/bills/quick") { dev(d.token, s); jsonBody("""{"orderIds":["$order"],"payments":[${pay.replace("AMOUNT", "$t")}],"requestId":"$rid"}""") }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        return t
    }
    private suspend fun ApplicationTestBuilder.shop(name: String = "Spice Route", owner: String = OWNER): Shop {
        val signup = client.post("/v1/signup") { bearer(login(owner)); jsonBody("""{"businessName":"$name","city":"Pune","ownerName":"Asha"}""") }.obj()
        val biz = signup.s("id"); val o = signup["outlets"]!!.jsonArray[0].jsonObject.s("id")
        val k = web("/v1/outlets/$o/kitchens", """{"name":"Main Kitchen"}""", owner).s("id")
        val cat = web("/v1/outlets/$o/categories", """{"name":"Mains","kitchenId":"$k"}""", owner).s("id")
        val dal = web("/v1/outlets/$o/items", """{"code":"D1","name":"Dal Tadka","categoryId":"$cat","prices":{"dineIn":18000,"swiggy":21000},"taxBps":500,"trackStock":true}""", owner).s("id")
        val naan = web("/v1/outlets/$o/items", """{"code":"N1","name":"Butter Naan","categoryId":"$cat","prices":{"dineIn":5000},"taxBps":500}""", owner).s("id")
        val area = web("/v1/outlets/$o/areas", """{"name":"Hall"}""", owner).s("id")
        val t1 = web("/v1/outlets/$o/tables", """{"areaId":"$area","name":"T1"}""", owner).s("id")
        val t2 = web("/v1/outlets/$o/tables", """{"areaId":"$area","name":"T2"}""", owner).s("id")
        val counter = device(o, "COUNTER", owner); val phone = device(o, "WAITER", owner); val desk = device(o, "COUNTER", owner)
        val cashier = signIn(counter, biz, "Ravi", "CASHIER", "2580", owner)
        val boss = signIn(desk, biz, "Meena", "OWNER", "735146", owner)
        val waiter = signIn(phone, biz, "Raju", "WAITER", "1470", owner)
        assertEquals(HttpStatusCode.OK, client.post("/v1/pos/day/open") { dev(counter.token, cashier); jsonBody("""{"openingCash":100000}""") }.status)
        val cust = web("/v1/outlets/$o/customers", """{"name":"Rahul","phone":"$CUSTOMER","isCredit":true}""", owner).s("id")

        val a = submit(phone, waiter, """{"type":"DINE_IN","tableId":"$t1","lines":[{"itemId":"$dal","qty":2},{"itemId":"$naan","qty":3}],"requestId":"r-ai-00001"}""")
        val cash = pay(counter, cashier, a, """{"mode":"CASH","amount":AMOUNT}""", "r-ai-pay01")
        val b = submit(desk, boss, """{"type":"TAKEAWAY","lines":[{"itemId":"$dal","qty":1}],"requestId":"r-ai-00002"}""")
        val credit = pay(desk, boss, b, """{"mode":"CREDIT","amount":AMOUNT,"customerId":"$cust"}""", "r-ai-pay02")
        submit(phone, waiter, """{"type":"DINE_IN","tableId":"$t2","lines":[{"itemId":"$naan","qty":2}],"requestId":"r-ai-00003"}""")   // still running
        return Shop(biz, o, counter, cashier, desk, boss, phone, waiter, cash, credit)
    }

    /** Parses a text/event-stream body into (event, data) pairs, skipping pings. */
    private fun events(body: String): List<Pair<String, JsonObject>> = body.split("\n\n").mapNotNull { chunk ->
        var ev = "message"; var data = ""
        chunk.lines().forEach { l -> if (l.startsWith("event:")) ev = l.removePrefix("event:").trim() else if (l.startsWith("data:")) data += l.removePrefix("data:").trim() }
        if (data.isEmpty() || ev == "ping") null else ev to json.parseToJsonElement(data).jsonObject
    }

    private suspend fun ApplicationTestBuilder.ask(biz: String, msg: String, extra: String = "", phone: String = OWNER): HttpResponse =
        client.post("/v1/businesses/$biz/ai/chat") { bearer(login(phone)); jsonBody("""{"message":"$msg"$extra}""") }
    private suspend fun ApplicationTestBuilder.askApp(d: Device, staff: String, msg: String): HttpResponse =
        client.post("/v1/pos/ai/chat") { dev(d.token, staff); jsonBody("""{"message":"$msg","context":{"surface":"counter app"}}""") }

    // ------------------------------------------------------------------ access

    @Test fun addOnGatesTheAssistantAndAnswersStream() {
        val fake = FakeProvider { v ->
            when (v.steps) {
                1 -> FakeMove("Let me check.", listOf("sales_summary" to buildJsonObject { put("from", today); put("to", today) }))
                else -> FakeMove("Today's net sales are in.")
            }
        }
        run(fake) { app ->
            val s = shop()
            val off = ask(s.biz, "sales today?")
            assertEquals(HttpStatusCode.PaymentRequired, off.status); assertEquals("ADDON_REQUIRED", off.obj().s("code"))

            plan(s.outlet, "RECON,AI")
            val r = ask(s.biz, "sales today?", ""","focus":"${s.outlet}"""")
            assertEquals(HttpStatusCode.OK, r.status)
            assertTrue(r.headers["Content-Type"]!!.startsWith("text/event-stream"))
            assertEquals("no", r.headers["X-Accel-Buffering"])
            val ev = events(r.bodyAsText())
            assertEquals("start", ev.first().first); assertEquals("done", ev.last().first)
            assertEquals(listOf("run", "done"), ev.filter { it.first == "tool" }.map { it.second.s("state") })
            // the tool read the real bills: the same net as the website's dashboard
            val result = fake.sessions.single().results.single()
            assertEquals("sales_summary", result.first)
            assertEquals(com.tellex.pos.core.Money.format(s.cash + s.credit), result.second.s("net_sales")); assertEquals("2", result.second.s("bills"))
            assertEquals("1", result.second.s("running_orders_now"))
            assertTrue(fake.sessions.single().system.contains("IST")); assertFalse(fake.sessions.single().system.contains("tablet"))

            // feedback with a comment is kept; the conversation continues with history
            val conv = ev.first().second.s("conversationId"); val msgId = ev.last().second.s("messageId")
            assertEquals(HttpStatusCode.OK, client.post("/v1/businesses/${s.biz}/ai/feedback") { bearer(login(OWNER)); jsonBody("""{"messageId":"$msgId","rating":-1,"comment":"Missed\nthe Swiggy orders"}""") }.status)
            assertEquals("Missed the Swiggy orders", app.db.tx(Scope.SYSTEM) { one("SELECT feedback FROM ai_messages WHERE id = ?::uuid", msgId) { it.getString(1) } })
            assertEquals(HttpStatusCode.BadRequest, client.post("/v1/businesses/${s.biz}/ai/feedback") { bearer(login(OWNER)); jsonBody("""{"messageId":"$msgId","rating":5}""") }.status)
            assertEquals(HttpStatusCode.OK, ask(s.biz, "and yesterday?", ""","conversationId":"$conv"""").status)
            val hist = fake.sessions.last().history
            assertEquals(listOf(ChatMessage.Role.USER, ChatMessage.Role.ASSISTANT), hist.map { it.role }); assertEquals("sales today?", hist[0].text)

            // another restaurant can neither ask about this business nor continue or rate this conversation
            val other = shop("Other Dhaba", "9811111111"); plan(other.outlet, "AI")
            assertEquals(HttpStatusCode.NotFound, ask(s.biz, "hi", phone = "9811111111").status)
            assertEquals(HttpStatusCode.NotFound, client.post("/v1/businesses/${other.biz}/ai/feedback") { bearer(login("9811111111")); jsonBody("""{"messageId":"$msgId","rating":-1}""") }.status)
            ask(other.biz, "hi", ""","conversationId":"$conv"""", phone = "9811111111")
            assertTrue(fake.sessions.last().history.isEmpty())
            assertEquals(3L, app.db.tx(Scope.SYSTEM) { long("SELECT COALESCE(SUM(messages), 0) FROM ai_usage") })   // refused questions are not counted
            assertEquals(2L, app.db.tx(Scope.SYSTEM) { long("SELECT COUNT(*) FROM ai_conversations") })
        }
    }

    @Test fun offWithoutAModelAndCookieNeedsTheSafetyHeader() = run(null) {
        val s = shop(); plan(s.outlet, "AI")
        val r = ask(s.biz, "hello")
        assertEquals(HttpStatusCode.ServiceUnavailable, r.status); assertEquals("AI_OFF", r.obj().s("code"))
        val otp = client.post("/v1/auth/otp") { jsonBody("""{"phone":"9876543210"}""") }.obj().s("testCode")
        val cookie = client.post("/v1/auth/verify") { header("X-Tellex-Portal", "1"); jsonBody("""{"phone":"9876543210","code":"$otp","name":"Owner"}""") }.headers["Set-Cookie"]!!.substringBefore(';')
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/businesses/${s.biz}/ai/chat") { header("Cookie", cookie); jsonBody("""{"message":"hi"}""") }.status)
    }

    /** Bug fix: with "all outlets", the question used the first outlet's allowance. Now: the outlet in focus, else the one with most left. */
    @Test fun allowanceIsChargedToTheOutletInFocus() = run(FakeProvider { FakeMove("ok") }) { app ->
        val s = shop()
        val second = web("/v1/businesses/${s.biz}/outlets", """{"name":"Spice Route Baner"}""").s("id")
        plan(s.outlet, "AI", cap = 1); plan(second, "AI", cap = 5)
        suspend fun used(o: String) = app.db.tx(Scope.SYSTEM) { one("SELECT messages FROM ai_usage WHERE outlet_id = ?::uuid", o) { it.getInt(1) } ?: 0 }
        assertEquals(HttpStatusCode.OK, ask(s.biz, "one", ""","outlet":"all","focus":"$second"""").status)
        assertEquals(0, used(s.outlet)); assertEquals(1, used(second))
        assertEquals(HttpStatusCode.OK, ask(s.biz, "two", ""","outlet":"all","focus":"${s.outlet}"""").status)
        assertEquals(1, used(s.outlet))
        // the focus outlet has none left: another readable outlet with allowance is used instead of refusing
        assertEquals(HttpStatusCode.OK, ask(s.biz, "three", ""","outlet":"all","focus":"${s.outlet}"""").status)
        assertEquals(1, used(s.outlet)); assertEquals(2, used(second))
        // asking about the first outlet only, with its allowance gone, is refused
        val r = ask(s.biz, "four", ""","outlet":"${s.outlet}","focus":"${s.outlet}"""")
        assertEquals(HttpStatusCode.TooManyRequests, r.status); assertEquals("AI_LIMIT", r.obj().s("code"))
    }

    @Test fun appStaffAreKnownFromTheirSession() {
        val fake = FakeProvider { v -> if (v.steps == 1) FakeMove("", listOf("sales_summary" to buildJsonObject { put("from", today); put("to", today) }, "search_help" to buildJsonObject { put("query", "register kitchen screen") })) else FakeMove("See Devices.") }
        run(fake) {
            val s = shop()
            assertEquals(HttpStatusCode.PaymentRequired, askApp(s.phone, s.waiter, "hi").status)
            plan(s.outlet, "AI")
            // a waiter: help only, whatever the app says
            val r = askApp(s.phone, s.waiter, "How do I add the kitchen screen?")
            assertEquals(HttpStatusCode.OK, r.status)
            val w = fake.sessions.single()
            assertEquals(setOf("get_context", "search_help", "write_todos"), w.tools.map(ToolSpec::name).toSet())
            assertTrue(w.system.contains("help articles only")); assertTrue(w.system.contains("Raju"))
            assertTrue(w.results[0].second.s("error").contains("only get help"))
            assertTrue(w.results[1].second["articles"]!!.jsonArray.isNotEmpty())
            assertEquals("done", events(r.bodyAsText()).last().first)
            // no staff session: refused
            assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/pos/ai/chat") { dev(s.phone.token); jsonBody("""{"message":"hi"}""") }.status)
            // the owner on the counter app gets the data tools (never write tools)
            askApp(s.desk, s.owner, "sales?")
            val names = fake.sessions.last().tools.map(ToolSpec::name).toSet()
            assertTrue(names.toString(), names.containsAll(listOf("sales_summary", "analyze", "report", "find_bills", "bill_detail", "menu_lookup", "day_status", "kot_status",
                "customer_lookup", "staff_sales", "stock_status", "delegate")))
            assertFalse("add-on tools only with their add-on", names.contains("online_orders") || names.contains("payout_issues"))
            assertTrue(names.none { it.startsWith("set") || it.startsWith("update") || it.startsWith("delete") })
        }
    }

    @Test fun slowAnswersTimeOutAndAreNotKeptInHistory() = run(FakeProvider { FakeMove("late", delayMs = 3_000) }, AiConfig(enabled = true, provider = "fake", timeoutMs = 300)) { app ->
        val s = shop(); plan(s.outlet, "AI")
        val ev = events(ask(s.biz, "slow?").bodyAsText())
        assertEquals("error", ev.last().first); assertEquals("AI_TIMEOUT", ev.last().second.s("code"))
        assertEquals(1L, app.db.tx(Scope.SYSTEM) { long("SELECT COUNT(*) FROM ai_messages WHERE error = 'AI_TIMEOUT'") })
        assertEquals(0L, app.db.tx(Scope.SYSTEM) { long("SELECT COUNT(*) FROM ai_messages WHERE role = 'assistant'") })
    }

    @Test fun questionsSentTogetherNeverGoPastTheAllowance() = run(FakeProvider { FakeMove("ok") }) { app ->
        val s = shop(); plan(s.outlet, "AI", cap = 3)
        val codes = coroutineScope { (1..8).map { i -> async { ask(s.biz, "together $i").status } }.awaitAll() }
        assertEquals(codes.toString(), 3, codes.count { it == HttpStatusCode.OK })
        assertEquals(5, codes.count { it == HttpStatusCode.TooManyRequests })
        assertEquals(3, app.db.tx(Scope.SYSTEM) { one("SELECT messages FROM ai_usage WHERE outlet_id = ?::uuid", s.outlet) { it.getInt(1) } })
    }

    @Test fun questionsPerMinuteAreLimitedAcrossServers() = run(FakeProvider { FakeMove("ok") }) { app ->
        val s = shop(); plan(s.outlet, "AI", cap = 100)
        repeat(com.tellex.cloud.ai.Ai.PER_MINUTE) { assertEquals(HttpStatusCode.OK, ask(s.biz, "q$it").status) }
        // the count lives in the database, so a second server sees it too
        assertFalse(runBlocking { app.db.allow("ai:acct:" + app.db.tx(Scope.SYSTEM) { one("SELECT id FROM accounts WHERE phone = ?", OWNER) { it.getObject(1).toString() } }, com.tellex.cloud.ai.Ai.PER_MINUTE, 60) })
        val r = ask(s.biz, "one more")
        assertEquals(HttpStatusCode.TooManyRequests, r.status); assertEquals("TOO_MANY", r.obj().s("code"))
        // and only one server takes a background job's lease
        assertTrue(runBlocking { app.db.lease("test-job", 60) })
        app.db.tx(Scope.SYSTEM) { update("UPDATE job_leases SET holder = 'other-server' WHERE name = 'test-job'") }
        assertFalse(runBlocking { app.db.lease("test-job", 60) })
        app.db.tx(Scope.SYSTEM) { update("UPDATE job_leases SET until = now() - interval '1 second' WHERE name = 'test-job'") }
        assertTrue("an expired lease is taken over", runBlocking { app.db.lease("test-job", 60) })
    }

    // ------------------------------------------------------------------ tools

    private suspend fun ApplicationTestBuilder.ownerCtx(app: CloudApp, s: Shop, phone: String = OWNER): AiCtx {
        val acc = UUID.fromString(app.db.tx(Scope.SYSTEM) { one("SELECT id FROM accounts WHERE phone = ?", phone) { it.getObject(1).toString() } }!!)
        return AiCtx(Scope(accountId = acc), UUID.fromString(s.biz), listOf(AiOutlet(UUID.fromString(s.outlet), "Spice Route", zone, setOf("AI"))), "Asha", "owner", false, "test")
    }

    @Test fun everyToolReadsTheRealDayAndAgreesWithTheWebsite() = run(FakeProvider { FakeMove("x") }) { app ->
        val s = shop()
        val ctx = ownerCtx(app, s)
        val tools = AiTools(app.db, app.pos, HelpIndex.load())
        suspend fun t(name: String, vararg kv: Pair<String, String>) = tools.run(ctx, ToolCall("1", name, buildJsonObject { kv.forEach { (k, v) -> put(k, v) } }))
        val day = arrayOf("from" to today, "to" to today)

        // the summary equals the website dashboard
        val now = System.currentTimeMillis()
        val dash = client.get("/v1/outlets/${s.outlet}/dashboard") { bearer(login(OWNER)) }.obj()
        val sum = t("sales_summary", *day)
        assertEquals(com.tellex.pos.core.Money.format(dash.s("net").toLong()), sum.s("net_sales"))
        assertEquals(com.tellex.pos.core.Money.format(100000L + s.cash), sum["cash_drawer_now"]!!.jsonObject.s("expected_cash"))

        // analyze: items, payment modes, waiter
        val items = t("analyze", *day, "measure" to "item_qty", "group_by" to "item")["rows"]!!.jsonArray.map { it.jsonObject.s("key") to it.jsonObject.s("value") }
        assertEquals(listOf("Butter Naan" to "3", "Dal Tadka" to "3"), items)
        val modes = t("analyze", *day, "measure" to "payments", "group_by" to "payment_mode")
        assertEquals(setOf("CASH", "CREDIT"), modes["rows"]!!.jsonArray.map { it.jsonObject.s("key") }.toSet())
        assertEquals(com.tellex.pos.core.Money.format(s.cash + s.credit), modes.s("total"))
        val byWeekday = t("analyze", *day, "measure" to "bills", "group_by" to "weekday")["rows"]!!.jsonArray.single().jsonObject
        assertEquals("2", byWeekday.s("value"))
        val byWaiter = t("analyze", *day, "measure" to "item_sales", "group_by" to "staff")["rows"]!!.jsonArray.map { it.jsonObject.s("key") }
        assertEquals(setOf("Raju", "Meena"), byWaiter.toSet())

        // the report tool is the website's report
        val pm = t("report", "type" to "PAYMENT_MODES", *day)
        val web = client.get("/v1/businesses/${s.biz}/reports/PAYMENT_MODES?from=${now - 3_600_000}&to=${now + 60_000}") { bearer(login(OWNER)) }.obj()
        assertEquals("₹" + web["totals"]!!.jsonArray.last().jsonPrimitive.content, pm["totals"]!!.jsonObject.s("Amount"))

        // bills: masked phones, details, the credit customer
        val found = t("find_bills", *day, "text" to CUSTOMER.takeLast(4))["bills"]!!.jsonArray
        assertEquals(1, found.size); assertEquals("xxxxxx2345", found[0].jsonObject.s("phone"))
        assertFalse(found.toString().contains(CUSTOMER))
        val label = found[0].jsonObject.s("bill")
        val detail = t("bill_detail", "bill" to label)
        assertEquals(com.tellex.pos.core.Money.format(s.credit), detail.s("total")); assertEquals("CREDIT", detail["payments"]!!.jsonArray.single().jsonObject.s("mode"))
        assertEquals("Meena", detail.s("made_by")); assertFalse(detail.toString().contains(CUSTOMER))
        try { t("bill_detail", "bill" to "999999"); fail() } catch (_: ToolError) {}

        // menu with the outlet's selling prices (Swiggy falls back as billing does)
        val dal = t("menu_lookup", "query" to "dal")["outlets"]!!.jsonArray.single().jsonObject["items"]!!.jsonArray.single().jsonObject
        assertEquals("₹180.00", dal["price"]!!.jsonObject.s("dine_in")); assertEquals("₹210.00", dal["price"]!!.jsonObject.s("swiggy")); assertEquals("₹180.00", dal["price"]!!.jsonObject.s("zomato"))

        // day status, kitchen, customers, staff, stock
        val st = t("day_status")["outlets"]!!.jsonArray.single().jsonObject
        assertEquals("true", st.s("day_open")); assertEquals("Ravi", st.s("opened_by")); assertEquals("1", st.s("running_orders"))
        assertTrue(st["devices"]!!.jsonArray.any { it.jsonObject.s("kind") == "counter" && it.jsonObject.s("online_now") == "2" })
        val k = t("kot_status")
        assertEquals("3", k.s("new")); assertEquals(3, k["oldest_waiting"]!!.jsonArray.size)
        assertTrue(k["oldest_waiting"]!!.jsonArray.any { it.jsonObject.s("for") == "T2" && it.jsonObject.s("items") == "2× Butter Naan" })
        val c = t("customer_lookup")["customers"]!!.jsonArray.single().jsonObject
        assertEquals("Rahul", c.s("name")); assertEquals(com.tellex.pos.core.Money.format(s.credit), c.s("dues_outstanding")); assertEquals("xxxxxx2345", c.s("phone"))
        assertEquals("Rahul", t("customer_lookup", "query" to "2345")["customers"]!!.jsonArray.single().jsonObject.s("name"))
        try { t("customer_lookup", "query" to "45"); fail() } catch (_: ToolError) {}
        val staff = t("staff_sales", *day)
        assertEquals(setOf("Ravi", "Meena"), staff["by_cashier"]!!.jsonArray.map { it.jsonObject.s("cashier") }.toSet())
        assertEquals(setOf("Raju", "Meena"), staff["by_waiter"]!!.jsonObject["rows"]!!.jsonArray.map { it.jsonObject.s("Staff") }.toSet())
        assertEquals("Dal Tadka", t("stock_status")["rows"]!!.jsonArray.single().jsonObject.s("Item"))

        // add-on tools refuse outlets without the add-on
        try { t("online_orders", *day); fail() } catch (e: ToolError) { assertTrue(e.message!!.contains("add-on")) }
        val withOnline = AiCtx(ctx.scope, ctx.businessId, listOf(AiOutlet(UUID.fromString(s.outlet), "Spice Route", zone, setOf("AI", "ONLINE", "RECON"))), "Asha", "owner", false, "test")
        assertEquals("No online orders in these dates.", tools.run(withOnline, ToolCall("2", "online_orders", buildJsonObject { put("from", today); put("to", today) })).s("note"))
        assertEquals("No open payout problems.", tools.run(withOnline, ToolCall("3", "payout_issues", JsonObject(emptyMap()))).s("note"))
    }

    @Test fun toolsStayInsideTheAskersOutlets() = run(FakeProvider { FakeMove("x") }) { app ->
        val a = shop()
        val b = shop("Other Dhaba", "9811111111")
        val tools = AiTools(app.db, app.pos, HelpIndex.load())
        val args = buildJsonObject { put("from", today); put("to", today) }
        val ctxB = ownerCtx(app, b, "9811111111")
        // naming another restaurant's outlet is refused by the tool…
        try { runBlocking { tools.run(ctxB, ToolCall("1", "find_bills", buildJsonObject { put("from", today); put("to", today); put("outlet", a.outlet) })) }; fail() } catch (_: ToolError) {}
        // …and even if the outlet list were forged, row-level security returns nothing
        val forged = AiCtx(ctxB.scope, UUID.fromString(a.biz), listOf(AiOutlet(UUID.fromString(a.outlet), "Spice Route", zone, setOf("AI"))), "B", "owner", false, "test")
        assertEquals(0, tools.run(forged, ToolCall("2", "find_bills", args))["bills"]!!.jsonArray.size)
        try { tools.run(forged, ToolCall("3", "sales_summary", args)); fail() } catch (e: ToolError) { assertEquals("Outlet not found.", e.message) }
        assertTrue(tools.run(forged, ToolCall("4", "customer_lookup", JsonObject(emptyMap())))["customers"]!!.jsonArray.isEmpty())
        assertEquals("false", tools.run(forged, ToolCall("5", "day_status", JsonObject(emptyMap())))["outlets"]!!.jsonArray.single().jsonObject.s("day_open"))
    }

    @Test fun analyzeOnlyBuildsWhitelistedSql() {
        val ids = listOf(UUID.randomUUID()); val now = Instant.now()
        fun plan(vararg kv: Pair<String, String>) = Analyze.plan(buildJsonObject { kv.forEach { (k, v) -> put(k, v) } }, ids, now, now, "Asia/Kolkata")
        val evil = "x'; DROP TABLE accounts; --"
        val p = plan("measure" to "item_sales", "group_by" to "item", "item" to evil)
        assertFalse(p.sql.contains("DROP")); assertEquals(evil, p.args.last())
        for (bad in listOf(arrayOf("measure" to "passwords"), arrayOf("measure" to "sales", "group_by" to "item"), arrayOf("measure" to "expenses", "group_by" to "order_type"),
            arrayOf("measure" to "sales", "payment_mode" to "CASH"), arrayOf("measure" to "sales", "order_type" to "ALL; --"), arrayOf("measure" to "sales", "sort" to "1; DROP"),
            arrayOf("measure" to "sales", "group_by" to "expense_head"))) {
            try { plan(*bad); fail("accepted ${bad.toList()}") } catch (_: ToolError) {}
        }
        assertTrue(plan("measure" to "payments", "group_by" to "payment_mode", "order_type" to "SWIGGY").sql.contains("LIMIT 201"))
        // the time zone is bound once per use, never written into the SQL
        val wk = plan("measure" to "sales", "group_by" to "weekday")
        assertEquals(wk.sql.count { it == '?' }, wk.args.size); assertFalse(wk.sql.contains("Asia/Kolkata"))
    }

    @Test fun helpSearchFindsTheRightArticle() {
        val h = HelpIndex.load()
        fun top(q: String) = h.search(q).first().article.lowercase()
        assertTrue(top("printer kaise lagaye").contains("printers"))
        assertTrue(top("close the day z report").contains("closing the day"))
        assertTrue(top("दिन बंद").contains("closing the day"))
        assertTrue(top("swiggy payout short").contains("payout"))
        assertTrue(top("customer udhaar limit").contains("credit"))
        assertTrue(top("whatsapp message template DLT").contains("messages"))
        assertTrue(top("register a device code").contains("devices"))
        assertTrue(top("usb printer windows helper").contains("print helper"))
        assertTrue(top("internet gaya offline bill").contains("offline"))
        assertTrue(h.search("").isEmpty())
    }

    // ------------------------------------------------------------------ agent mechanics (no database needed beyond tools)

    private fun agentCtx() = AiCtx(Scope(admin = false), UUID.randomUUID(), emptyList(), "Test", "owner", helpOnly = false, surface = "test", context = mapOf("screen" to "dashboard"))

    @Test fun budgetScratchAndSubAgents() = runBlocking {
        assumeDb(available)
        val app = CloudApp(cfg()).also { it.db.migrate() }
        try { agentMechanics(AiTools(app.db, app.pos, HelpIndex.load())) } finally { app.db.close() }
    }

    private suspend fun agentMechanics(tools: AiTools) {
        val events = CopyOnWriteArrayList<Pair<String, JsonObject>>()

        // 1) the model keeps asking: after the budget it must answer without tools
        val greedy = FakeProvider { v -> if (v.allowTools.last()) FakeMove("", listOf("get_context" to JsonObject(emptyMap()))) else FakeMove("Here is what I found.") }
        val r1 = Agent(greedy, tools, agentCtx(), { e, d -> events += e to d }, "en", AgentLimits(maxToolCalls = 3)).run(emptyList(), "loop")
        assertEquals("Here is what I found.", r1.text); assertEquals(3, r1.toolCalls)
        assertEquals(listOf(true, true, true, false), greedy.sessions.single().allowTools)

        // 2) a big result goes to scratch and can be read back
        val big = FakeProvider { v ->
            when (v.steps) {
                1 -> FakeMove("", listOf("search_help" to buildJsonObject { put("query", "printer bill GST charges messages backup") }))
                2 -> FakeMove("", listOf("read_scratch" to buildJsonObject { put("id", v.results.last().second.s("scratch_id")); put("offset", 0) }))
                else -> FakeMove("done")
            }
        }
        Agent(big, tools, agentCtx(), { _, _ -> }, "en", AgentLimits(scratchAbove = 400)).run(emptyList(), "help")
        val res = big.sessions.single().results
        assertTrue(res[0].second.containsKey("preview") && res[0].second.s("scratch_id") == "s1")
        assertEquals(400, res[1].second.s("text").length); assertEquals("400", res[1].second.s("next_offset"))

        // 3) delegate runs a fast sub-agent once, which cannot delegate again
        val deleg = FakeProvider { v ->
            if (v.tier == Tier.FAST) FakeMove("Sub-answer: ₹1,000.00")
            else if (v.steps == 1) FakeMove("", listOf("delegate" to buildJsonObject { put("task", "compare") }, "write_todos" to buildJsonObject { put("todos", kotlinx.serialization.json.buildJsonArray { add(buildJsonObject { put("text", "Compare"); put("done", true) }) }) }))
            else FakeMove("Final")
        }
        events.clear()
        val r3 = Agent(deleg, tools, agentCtx(), { e, d -> events += e to d }, "en").run(listOf(ChatMessage(ChatMessage.Role.USER, "earlier")), "compare weeks")
        assertEquals("Final", r3.text)
        val sub = deleg.sessions.first { it.tier == Tier.FAST }
        assertFalse(sub.tools.any { it.name == "delegate" }); assertTrue(sub.system.startsWith("You are a helper"))
        assertEquals("Sub-answer: ₹1,000.00", deleg.sessions.first { it.tier == Tier.MAIN }.results[0].second.s("summary"))
        assertTrue(events.any { it.first == "plan" && it.second["todos"]!!.jsonArray.size == 1 })
        assertTrue(events.none { it.first == "delta" && it.second.s("text").contains("Sub-answer") })   // sub-agent text is not streamed
    }

    // ------------------------------------------------------------------ Gemini wire format

    @Test fun geminiKeepsThoughtSignaturesAndSendsResultsBack() = runBlocking {
        val bodies = CopyOnWriteArrayList<String>(); val keys = CopyOnWriteArrayList<String>(); val paths = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            bodies += ex.requestBody.readBytes().decodeToString(); keys += ex.requestHeaders.getFirst("x-goog-api-key").orEmpty(); paths += ex.requestURI.toString()
            val sse = if (bodies.size == 1) listOf(
                """{"candidates":[{"content":{"role":"model","parts":[{"text":"Let me "}]}}]}""",
                """{"candidates":[{"content":{"role":"model","parts":[{"text":"check."},{"functionCall":{"id":"call-1","name":"sales_summary","args":{"from":"2026-12-07","to":"2026-12-07"}},"thoughtSignature":"SIG-ABC"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":50,"candidatesTokenCount":7,"thoughtsTokenCount":3}}""",
            ) else listOf(
                """{"candidates":[{"content":{"role":"model","parts":[{"text":"Sales were ₹1,200.00."}]}}]}""",
                """{"candidates":[{"content":{"role":"model","parts":[{"text":"","thoughtSignature":"SIG-2"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":80,"candidatesTokenCount":9}}""",
            )
            val out = sse.joinToString("") { "data: $it\r\n\r\n" }.toByteArray()
            ex.responseHeaders.add("Content-Type", "text/event-stream"); ex.sendResponseHeaders(200, out.size.toLong()); ex.responseBody.use { it.write(out) }
        }
        server.start()
        try {
            val p = GeminiProvider("test-key-123", "gemini-main", "gemini-fast", baseUrl = "http://127.0.0.1:${server.address.port}/v1beta")
            val s = p.open(Tier.MAIN, "SYSTEM", listOf(ChatMessage(ChatMessage.Role.USER, "hi"), ChatMessage(ChatMessage.Role.ASSISTANT, "hello")), listOf(ToolSpec("sales_summary", "d", AiTools.obj())))
            s.user("sales yesterday?")
            val streamed = StringBuilder()
            val t1 = s.step { streamed.append(it) }
            assertEquals("Let me check.", t1.text); assertEquals("call-1", t1.calls.single().id); assertEquals(50L, t1.usage.input); assertEquals(10L, t1.usage.output)
            s.toolResults(listOf(t1.calls.single() to buildJsonObject { put("net_sales", "₹1,200.00") }))
            val t2 = s.step { streamed.append(it) }
            assertEquals("Sales were ₹1,200.00.", t2.text); assertTrue(t2.calls.isEmpty())
            assertEquals("Let me check.Sales were ₹1,200.00.", streamed.toString())

            assertEquals(listOf("test-key-123", "test-key-123"), keys)
            assertTrue(paths.all { it == "/v1beta/models/gemini-main:streamGenerateContent?alt=sse" && !it.contains("key") })
            val second = json.parseToJsonElement(bodies[1]).jsonObject
            val contents = second["contents"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf("user", "model", "user", "model", "user"), contents.map { it.s("role") })
            val modelParts = contents[3]["parts"]!!.jsonArray.map { it.jsonObject }
            assertEquals("Let me check.", modelParts[0].s("text"))
            assertEquals("SIG-ABC", modelParts[1].s("thoughtSignature"))                        // signature kept in its own part
            assertEquals("call-1", modelParts[1]["functionCall"]!!.jsonObject.s("id"))
            val fr = contents[4]["parts"]!!.jsonArray.single().jsonObject["functionResponse"]!!.jsonObject
            assertEquals("call-1", fr.s("id")); assertEquals("sales_summary", fr.s("name")); assertEquals("₹1,200.00", fr["response"]!!.jsonObject.s("net_sales"))
            assertEquals("SYSTEM", second["systemInstruction"]!!.jsonObject["parts"]!!.jsonArray[0].jsonObject.s("text"))
            assertEquals("AUTO", second["toolConfig"]!!.jsonObject["functionCallingConfig"]!!.jsonObject.s("mode"))
        } finally { server.stop(0) }
    }

    @Test fun geminiErrorsAreSafeToShow() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var calls = 0
        server.createContext("/") { ex ->
            calls++
            val b = """{"error":{"code":403,"message":"API key test-key-123 not valid"}}""".toByteArray()
            ex.sendResponseHeaders(403, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        server.start()
        try {
            val s = GeminiProvider("test-key-123", "m", "f", baseUrl = "http://127.0.0.1:${server.address.port}/v1beta").open(Tier.MAIN, "s", emptyList(), emptyList())
            s.user("hi")
            try { s.step { }; fail() } catch (e: com.tellex.cloud.ai.LlmException) {
                assertEquals("AI_CONFIG", e.code); assertFalse(e.message!!.contains("test-key")); assertFalse(e.retryable)
            }
            assertEquals(1, calls)   // configuration errors are not retried
        } finally { server.stop(0) }
    }

}
