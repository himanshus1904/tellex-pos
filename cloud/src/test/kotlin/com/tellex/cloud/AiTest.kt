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
import org.junit.Assume
import org.junit.BeforeClass
import org.junit.Test
import java.net.InetSocketAddress
import java.sql.DriverManager
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** The AI Assistant end to end with a scripted model, plus the Gemini wire format against a local fake server. */
class AiTest {
    companion object {
        var available = false
        @BeforeClass @JvmStatic fun db() { available = runCatching { DriverManager.getConnection(CloudTest.url, CloudTest.user, CloudTest.pass).use { true } }.getOrDefault(false) }
    }

    private val today = LocalDate.now(ZoneId.of("Asia/Kolkata")).toString()
    private fun cfg() = CloudConfig(CloudTest.url, CloudTest.user, CloudTest.pass, env = "test", adminPhones = setOf("9000000001"), pepper = "test-pepper-test-pepper-test-pepper-00")

    private fun run(provider: FakeProvider?, aiCfg: AiConfig? = null, block: suspend ApplicationTestBuilder.(CloudApp) -> Unit) {
        assumeDb(available, "PostgreSQL not available")
        tokens.clear()
        DriverManager.getConnection(CloudTest.url, CloudTest.user, CloudTest.pass).use { c -> c.createStatement().use { it.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;") } }
        val app = if (provider != null) CloudApp(cfg(), provider, aiCfg) else CloudApp(cfg(), aiConfig = aiCfg ?: AiConfig(enabled = false))
        app.db.migrate()
        try { testApplication { application { tellex(app) }; block(app) } } finally { app.db.close() }
    }

    private fun HttpRequestBuilder.jsonBody(s: String) { contentType(ContentType.Application.Json); setBody(s) }
    private suspend fun HttpResponse.obj(): JsonObject = json.parseToJsonElement(bodyAsText()).jsonObject
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content

    private val tokens = HashMap<String, String>()
    /** One login per phone per test: the OTP cooldown would refuse a second code within a minute. */
    private suspend fun ApplicationTestBuilder.login(phone: String): String = tokens.getOrPut(phone) {
        val otp = client.post("/v1/auth/otp") { jsonBody("""{"phone":"$phone"}""") }.obj().s("testCode")
        client.post("/v1/auth/verify") { jsonBody("""{"phone":"$phone","code":"$otp","name":"Test $phone"}""") }.obj().s("token")
    }
    private suspend fun ApplicationTestBuilder.outlet(token: String, name: String = "Dhaba"): String =
        client.post("/v1/outlets") { header("Authorization", "Bearer $token"); jsonBody("""{"name":"$name"}""") }.obj().s("id")
    private suspend fun ApplicationTestBuilder.device(token: String, outlet: String): String =
        client.post("/v1/outlets/$outlet/devices") { header("Authorization", "Bearer $token"); jsonBody("""{"name":"Tablet"}""") }.obj().s("token")
    private suspend fun ApplicationTestBuilder.addon(outlet: String, addons: String, cap: Int? = null) {
        val admin = login("9000000001")
        val r = client.post("/v1/admin/outlets/$outlet/license") { header("Authorization", "Bearer $admin"); jsonBody("""{"addons":"$addons"${cap?.let { ",\"aiMonthlyCap\":$it" } ?: ""}}""") }
        assertEquals(HttpStatusCode.OK, r.status)
    }
    private suspend fun ApplicationTestBuilder.pushBills(dev: String, vararg bills: JsonObject) {
        val rows = bills.mapIndexed { i, b -> buildJsonObject { put("t", "bills"); put("k", b.s("id")); put("op", "U"); put("s", i + 1L); put("d", b) } }
        val r = client.post("/v1/sync/push") { header("Authorization", "Device $dev"); jsonBody(buildJsonObject { put("epoch", 1); put("toSeq", rows.size.toLong()); put("rows", JsonArray(rows)) }.toString()) }
        assertEquals(HttpStatusCode.OK, r.status)
    }
    private fun bill(id: Int, total: Long, phone: String = "", at: Long = System.currentTimeMillis()) = buildJsonObject {
        put("id", id.toString()); put("billLabel", "B$id"); put("billNo", id.toString()); put("status", "PAID"); put("total", total); put("discount", 0); put("cgst", 0); put("sgst", 0); put("igst", 0)
        put("itemsGross", total); put("charges", 0); put("roundOff", 0)
        put("createdAt", at); put("orderType", "DINE_IN"); put("tableLabel", "T1"); put("customerName", "Rahul"); put("customerPhone", phone); put("platformRef", "")
        put("itemsJson", """[{"name":"Dal","qty":2,"rate":${total / 2},"amount":$total,"taxBps":0}]"""); put("taxRowsJson", "[]")
    }

    /** Parses a text/event-stream body into (event, data) pairs, skipping pings. */
    private fun events(body: String): List<Pair<String, JsonObject>> = body.split("\n\n").mapNotNull { chunk ->
        var ev = "message"; var data = ""
        chunk.lines().forEach { l -> if (l.startsWith("event:")) ev = l.removePrefix("event:").trim() else if (l.startsWith("data:")) data += l.removePrefix("data:").trim() }
        if (data.isEmpty() || ev == "ping") null else ev to json.parseToJsonElement(data).jsonObject
    }

    private suspend fun ApplicationTestBuilder.ask(token: String, msg: String, extra: String = ""): HttpResponse =
        client.post("/v1/ai/chat") { header("Authorization", "Bearer $token"); jsonBody("""{"message":"$msg"$extra}""") }

    // ------------------------------------------------------------------ access

    @Test fun addOnGatesTheAssistantAndAnswersStream() {
        val fake = FakeProvider { v ->
            when (v.steps) {
                1 -> FakeMove("Let me check.", listOf("sales_summary" to buildJsonObject { put("from", today); put("to", today) }))
                else -> FakeMove("Today's net sales are **₹350.00** from 2 bills.")
            }
        }
        run(fake) { app ->
            val t = login("9876543210"); val o = outlet(t)
            val dev = device(t, o)
            pushBills(dev, bill(1, 100_00), bill(2, 250_00))

            val off = ask(t, "sales today?")
            assertEquals(HttpStatusCode.PaymentRequired, off.status); assertEquals("ADDON_REQUIRED", off.obj().s("code"))

            addon(o, "RECON,AI")
            val r = ask(t, "sales today?")
            assertEquals(HttpStatusCode.OK, r.status)
            assertTrue(r.headers["Content-Type"]!!.startsWith("text/event-stream"))
            assertEquals("no", r.headers["X-Accel-Buffering"])
            val ev = events(r.bodyAsText())
            assertEquals("start", ev.first().first)
            assertEquals("done", ev.last().first)
            val tools = ev.filter { it.first == "tool" }.map { it.second.s("state") }
            assertEquals(listOf("run", "done"), tools)
            val text = ev.filter { it.first == "delta" }.joinToString("") { it.second.s("text") }
            assertTrue(text, text.endsWith("Today's net sales are **₹350.00** from 2 bills."))
            // the tool really read the synced bills
            val result = fake.sessions.single().results.single()
            assertEquals("sales_summary", result.first); assertEquals("₹350.00", result.second.s("net_sales")); assertEquals("2", result.second.s("bills"))

            // feedback, and the conversation continues with history
            val conv = ev.first().second.s("conversationId"); val msgId = ev.last().second.s("messageId")
            assertEquals(HttpStatusCode.OK, client.post("/v1/ai/feedback") { header("Authorization", "Bearer $t"); jsonBody("""{"messageId":"$msgId","rating":1}""") }.status)
            assertEquals(HttpStatusCode.BadRequest, client.post("/v1/ai/feedback") { header("Authorization", "Bearer $t"); jsonBody("""{"messageId":"$msgId","rating":5}""") }.status)
            val r2 = ask(t, "and yesterday?", ""","conversationId":"$conv"""")
            assertEquals(HttpStatusCode.OK, r2.status)
            val hist = fake.sessions.last().history
            assertEquals(listOf(ChatMessage.Role.USER, ChatMessage.Role.ASSISTANT), hist.map { it.role })
            assertEquals("sales today?", hist[0].text)

            // another account can neither continue nor rate this conversation
            val other = login("9811111111"); val o2 = outlet(other, "Other"); addon(o2, "AI")
            assertEquals(HttpStatusCode.NotFound, client.post("/v1/ai/feedback") { header("Authorization", "Bearer $other"); jsonBody("""{"messageId":"$msgId","rating":-1}""") }.status)
            ask(other, "hi", ""","conversationId":"$conv"""")
            assertTrue(fake.sessions.last().history.isEmpty())
            assertEquals(3L, app.db.tx(Scope.SYSTEM) { long("SELECT COALESCE(SUM(messages), 0) FROM ai_usage") })  // refused questions are not counted
            // the other account's question started its own conversation instead of joining this one
            assertEquals(2L, app.db.tx(Scope.SYSTEM) { long("SELECT COUNT(*) FROM ai_conversations") })
        }
    }

    @Test fun offWithoutAModelAndCookieNeedsTheSafetyHeader() = run(null) {
        val otp = client.post("/v1/auth/otp") { jsonBody("""{"phone":"9876543210"}""") }.obj().s("testCode")
        val cookie = client.post("/v1/auth/verify") { header("X-Tellex-Portal", "1"); jsonBody("""{"phone":"9876543210","code":"$otp","name":"Owner"}""") }.headers["Set-Cookie"]!!.substringBefore(';')
        val t = login("9811111111"); val o = outlet(t); addon(o, "AI")
        val r = ask(t, "hello")
        assertEquals(HttpStatusCode.ServiceUnavailable, r.status); assertEquals("AI_OFF", r.obj().s("code"))

        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/ai/chat") { header("Cookie", cookie); jsonBody("""{"message":"hi"}""") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.post("/v1/ai/chat") { header("Cookie", cookie); header("X-Tellex", "1"); jsonBody("""{"message":"   "}""") }.status)
    }

    @Test fun monthlyAllowanceIsEnforced() = run(FakeProvider { FakeMove("ok") }) {
        val t = login("9876543210"); val o = outlet(t); addon(o, "AI", cap = 2)
        assertEquals(HttpStatusCode.OK, ask(t, "one").status)
        assertEquals(HttpStatusCode.OK, ask(t, "two").status)
        val r = ask(t, "three")
        assertEquals(HttpStatusCode.TooManyRequests, r.status); assertEquals("AI_LIMIT", r.obj().s("code"))
    }

    @Test fun deviceStaffWithoutReportsGetHelpOnly() {
        val fake = FakeProvider { v -> if (v.steps == 1) FakeMove("", listOf("sales_summary" to buildJsonObject { put("from", today); put("to", today) }, "search_help" to buildJsonObject { put("query", "pair kitchen TV") })) else FakeMove("Use Devices & screens.") }
        run(fake) {
            val t = login("9876543210"); val o = outlet(t); val dev = device(t, o)
            val refused = client.post("/v1/device/ai/chat") { header("Authorization", "Device $dev"); jsonBody("""{"message":"hi","staff":"Ajay","perms":[]}""") }
            assertEquals(HttpStatusCode.PaymentRequired, refused.status)
            addon(o, "AI")
            val r = client.post("/v1/device/ai/chat") { header("Authorization", "Device $dev"); jsonBody("""{"message":"How do I add the kitchen TV?","staff":"Ajay<script>","perms":["BILL_AND_PAY"]}""") }
            assertEquals(HttpStatusCode.OK, r.status)
            val s = fake.sessions.single()
            assertEquals(setOf("get_context", "search_help", "write_todos"), s.tools.map(ToolSpec::name).toSet())
            assertTrue(s.system.contains("help articles only"))
            assertTrue(s.system.contains("Ajayscript") && !s.system.contains("<script>"))
            assertTrue(s.results[0].second.s("error").contains("only get help"))
            val help = s.results[1].second["articles"]!!.jsonArray
            assertTrue(help.isNotEmpty() && help[0].jsonObject.s("article").contains("Counter computer"))
            assertEquals("done", events(r.bodyAsText()).last().first)

            // a manager on the tablet gets the data tools (but never delegate-free sub-agents or write tools)
            client.post("/v1/device/ai/chat") { header("Authorization", "Device $dev"); jsonBody("""{"message":"sales?","staff":"Ravi","perms":["VIEW_REPORTS"]}""") }
            val names = fake.sessions.last().tools.map(ToolSpec::name).toSet()
            assertTrue(names.containsAll(listOf("sales_summary", "analyze", "find_bills", "bill_detail", "menu_lookup", "day_status", "delegate")))
            assertTrue(names.none { it.startsWith("set") || it.startsWith("update") || it.startsWith("delete") })
        }
    }

    @Test fun slowAnswersTimeOutAndAreNotKeptInHistory() = run(FakeProvider { FakeMove("late", delayMs = 3_000) }, AiConfig(enabled = true, provider = "fake", timeoutMs = 300)) { app ->
        val t = login("9876543210"); val o = outlet(t); addon(o, "AI")
        val ev = events(ask(t, "slow?").bodyAsText())
        assertEquals("error", ev.last().first); assertEquals("AI_TIMEOUT", ev.last().second.s("code"))
        assertEquals(1L, app.db.tx(Scope.SYSTEM) { long("SELECT COUNT(*) FROM ai_messages WHERE error = 'AI_TIMEOUT'") })
        assertEquals(0L, app.db.tx(Scope.SYSTEM) { long("SELECT COUNT(*) FROM ai_messages WHERE role = 'assistant'") })
    }

    // ------------------------------------------------------------------ tools

    @Test fun toolsStayInsideTheAskersOutletsAndMaskPhones() = run(FakeProvider { FakeMove("x") }) { app ->
        val a = login("9876543210"); val oa = outlet(a, "Alpha"); val devA = device(a, oa); addon(oa, "AI")
        pushBills(devA, bill(1, 500_00, phone = "9876512345"))
        val b = login("9811111111"); val ob = outlet(b, "Beta"); addon(ob, "AI")
        val accB = UUID.fromString(app.db.tx(Scope.SYSTEM) { one("SELECT id FROM accounts WHERE phone = '9811111111'") { it.getObject(1).toString() } }!!)
        val accA = UUID.fromString(app.db.tx(Scope.SYSTEM) { one("SELECT id FROM accounts WHERE phone = '9876543210'") { it.getObject(1).toString() } }!!)
        val tools = AiTools(app.db, app.reports, HelpIndex.load())
        val args = buildJsonObject { put("from", today); put("to", today) }

        // A sees its bill, with the phone masked
        val ctxA = AiCtx(Scope(accountId = accA), listOf(AiOutlet(UUID.fromString(oa), "Alpha")), "A", "owner", false, "test")
        val found = runBlocking { tools.run(ctxA, ToolCall("1", "find_bills", args)) }
        val one = found["bills"]!!.jsonArray.single().jsonObject
        assertEquals("xxxxxx2345", one.s("phone")); assertFalse(found.toString().contains("9876512345"))
        val detail = runBlocking { tools.run(ctxA, ToolCall("2", "bill_detail", buildJsonObject { put("bill", "B1") })) }
        assertEquals("₹500.00", detail.s("total")); assertFalse(detail.toString().contains("98765"))

        // B naming A's outlet is refused by the tool…
        val ctxB = AiCtx(Scope(accountId = accB), listOf(AiOutlet(UUID.fromString(ob), "Beta")), "B", "owner", false, "test")
        try { runBlocking { tools.run(ctxB, ToolCall("3", "find_bills", buildJsonObject { put("from", today); put("to", today); put("outlet", oa) })) }; fail() } catch (_: ToolError) {}
        // …and even if the outlet list were wrong, row-level security returns nothing
        val forged = AiCtx(Scope(accountId = accB), listOf(AiOutlet(UUID.fromString(oa), "Alpha")), "B", "owner", false, "test")
        assertEquals(0, runBlocking { tools.run(forged, ToolCall("4", "find_bills", args)) }["bills"]!!.jsonArray.size)
        assertEquals("₹0.00", runBlocking { tools.run(forged, ToolCall("5", "sales_summary", args)) }.s("net_sales"))

        // analyze over the same data
        val an = runBlocking { tools.run(ctxA, ToolCall("6", "analyze", buildJsonObject { put("from", today); put("to", today); put("measure", "item_qty"); put("group_by", "item") })) }
        assertEquals("Dal", an["rows"]!!.jsonArray.single().jsonObject.s("key")); assertEquals("2", an["rows"]!!.jsonArray.single().jsonObject.s("value"))
    }

    @Test fun analyzeOnlyBuildsWhitelistedSql() {
        fun plan(vararg kv: Pair<String, String>) = Analyze.plan(buildJsonObject { kv.forEach { (k, v) -> put(k, v) } })
        val evil = "x'; DROP TABLE accounts; --"
        val (sql, values) = plan("measure" to "item_sales", "group_by" to "item", "item" to evil)
        assertFalse(sql.contains("DROP")); assertEquals(listOf(evil), values)
        for (bad in listOf(arrayOf("measure" to "passwords"), arrayOf("measure" to "sales", "group_by" to "item"), arrayOf("measure" to "expenses", "group_by" to "order_type"),
            arrayOf("measure" to "sales", "payment_mode" to "CASH"), arrayOf("measure" to "sales", "order_type" to "ALL; --"), arrayOf("measure" to "sales", "sort" to "1; DROP"))) {
            try { plan(*bad); fail("accepted ${bad.toList()}") } catch (_: ToolError) {}
        }
        assertTrue(plan("measure" to "payments", "group_by" to "payment_mode", "order_type" to "SWIGGY").first.contains("LIMIT 201"))
    }

    @Test fun helpSearchFindsTheRightArticle() {
        val h = HelpIndex.load()
        assertTrue(h.search("printer kaise lagaye").first().article.contains("printers"))
        assertTrue(h.search("close the day z report").first().article.contains("closing the day"))
        assertTrue(h.search("दिन बंद").first().article.contains("closing the day"))
        assertTrue(h.search("swiggy payout short").first().article.contains("payout"))
        assertTrue(h.search("").isEmpty())
    }

    // ------------------------------------------------------------------ agent mechanics (no database needed beyond tools)

    private fun agentCtx() = AiCtx(Scope(admin = false), emptyList(), "Test", "owner", helpOnly = false, surface = "test", context = mapOf("screen" to "dashboard"))

    @Test fun budgetScratchAndSubAgents() = runBlocking {
        assumeDb(available)
        val app = CloudApp(cfg()).also { it.db.migrate() }
        try { agentMechanics(AiTools(app.db, app.reports, HelpIndex.load())) } finally { app.db.close() }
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
