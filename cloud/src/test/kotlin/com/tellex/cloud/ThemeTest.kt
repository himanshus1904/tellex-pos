package com.tellex.cloud

import com.tellex.pos.cloudproto.ThemeTokens
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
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
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.sql.DriverManager
import java.util.Random
import java.util.UUID

/** The restaurant's colour: the derivation (readability is a rule, not a hope), the owner-only routes, and who gets told. */
class ThemeTest {
    companion object {
        val url = System.getenv("TELLEX_TEST_DB_URL") ?: "jdbc:postgresql://localhost:55432/tellex_test"
        val user = System.getenv("TELLEX_TEST_DB_USER") ?: "tellex"
        val pass = System.getenv("TELLEX_TEST_DB_PASSWORD") ?: "tellex"
        var available = false
        const val ADMIN = "9000000001"
        private val HEX = Regex("^#[0-9A-F]{6}$")

        @BeforeClass @JvmStatic fun db() { available = runCatching { DriverManager.getConnection(url, user, pass).use { true } }.getOrDefault(false) }

        fun all(t: ThemeTokens) = listOf(t.primary, t.onPrimary, t.primaryText, t.primaryDark, t.onPrimaryDark, t.primarySoft, t.primaryMid, t.primaryBright)
    }

    private fun c(h: String) = Colour.parse(h)
    private fun d(h: String) = Theme.derive(h)

    // ------------------------------------------------------------------------------------------ the derivation (no database)

    /** Frozen results: a change to the maths changes colours restaurants already picked, so it must be deliberate. */
    @Test fun goldenColours() {
        // pick -> primary, onPrimary, primaryText, primaryDark, primarySoft, primaryMid, primaryBright, adjust
        val golden = listOf(
            listOf("#8B55FF", "#8852FB", "#FFFFFF", "#8047F0", "#331767", "#F0EEFF", "#773CE6", "#9976FD", "DARKENED"),   // the DineX default
            listOf("#8852FB", "#8852FB", "#FFFFFF", "#8047F0", "#331767", "#F0EEFF", "#773CE6", "#9976FD", ""),
            listOf("#1E40AF", "#1E40AF", "#FFFFFF", "#1E40AF", "#0E246E", "#EAF0FF", "#112C9B", "#2F56C7", ""),
            listOf("#0A7D3E", "#0A7D3E", "#FFFFFF", "#0A7D3E", "#003918", "#E0F7E5", "#076933", "#2E9252", ""),
            listOf("#C2262E", "#C2262E", "#FFFFFF", "#C2262E", "#5C010B", "#FEEBE9", "#AA0F1F", "#DB4143", ""),
            listOf("#E8590C", "#CD4C02", "#FFFFFF", "#BC470A", "#511901", "#FFEBE4", "#B04206", "#E66329", "DARKENED"),
            listOf("#FFE600", "#FFE600", "#16151D", "#7B6E0C", "#352E00", "#F5F1D7", "#E9D212", "#FFE72B", "DARK_TEXT"),     // yellow: dark text instead
            listOf("#FFA500", "#FFA500", "#16151D", "#986109", "#412702", "#FFEDD9", "#E69403", "#FEC684", "DARK_TEXT"),
            listOf("#808080", "#767676", "#FFFFFF", "#6D6D6D", "#2E2E2E", "#F0F0F0", "#656565", "#8B8B8B", "DARKENED"),     // grey keeps no hue
        )
        for (g in golden) {
            val r = d(g[0]); val t = r.tokens
            assertEquals(g[0], g[1], t.primary); assertEquals(g[0], g[2], t.onPrimary); assertEquals(g[0], g[3], t.primaryText)
            assertEquals(g[0], g[4], t.primaryDark); assertEquals(g[0], g[5], t.primarySoft); assertEquals(g[0], g[6], t.primaryMid)
            assertEquals(g[0], g[7], t.primaryBright); assertEquals(g[0], g[8], r.adjust); assertEquals("#FFFFFF", t.onPrimaryDark)
        }
    }

    @Test fun extremesStayUsable() {
        val black = d("#000000"); assertEquals("#000000", black.tokens.primary); assertEquals(listOf("VERY_DARK"), black.warnings)
        assertNotEquals("hover on black must be visible", black.tokens.primary, black.tokens.primaryMid)
        assertNotEquals(black.tokens.primaryMid, black.tokens.primaryBright)
        val white = d("#FFFFFF"); assertEquals("#16151D", white.tokens.onPrimary); assertEquals("DARK_TEXT", white.adjust); assertEquals(listOf("VERY_LIGHT"), white.warnings)
        assertTrue("a pick that looks like the error red is allowed but warned about", "ERROR_LOOKALIKE" in d("#C2262E").warnings)
        assertTrue(d("#8B55FF").warnings.isEmpty())
        assertEquals("the default is the logo's purple, darkened only as far as white text needs", "DARKENED", Theme.default.adjust)
    }

    @Test fun onlyAnExactHexColourIsAccepted() {
        assertEquals("#8B55FF", Theme.valid("#8b55ff")); assertEquals("#8B55FF", Theme.valid(" #8B55FF "))
        for (bad in listOf(null, "", "8B55FF", "#FFF", "#8B55F", "#8B55FFF", "red", "rgb(1,2,3)", "#8B55FG", "#8B55FF;}body{display:none", "#8B55FF\n;", "url(x)", "javascript:alert(1)", "#８B55FF"))
            assertNull("$bad", Theme.valid(bad))
        val css = Theme.css(Theme.default.tokens)
        assertTrue(css, Regex("^:root\\{(--[a-z-]+:#[0-9A-F]{6};?){8}\\}\\n$").matches(css))
    }

    /** Readability and hue, over thousands of colours: the guarantees hold for every pick, not just the samples. */
    @Test fun everyPickIsReadable() {
        val rnd = Random(20261213)
        val picks = ArrayList<String>()
        repeat(4000) { picks += "#%02X%02X%02X".format(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256)) }
        for (v in listOf(0, 64, 128, 192, 255)) for (w in listOf(0, 90, 180, 255)) for (u in listOf(0, 120, 255)) picks += "#%02X%02X%02X".format(v, w, u)
        val ink = c(Theme.INK); val white = c(Theme.WHITE)
        val grounds = listOf(c(Theme.PAPER), white, c(Theme.SUNKEN))
        for (pick in picks) {
            val r = d(pick); val t = r.tokens
            all(t).forEach { assertTrue("$pick -> $it", HEX.matches(it)) }
            assertTrue("$pick text on the colour ${t.onPrimary} on ${t.primary}", c(t.primary).contrast(c(t.onPrimary)) >= 4.5)
            assertTrue("$pick onPrimary is white or ink", t.onPrimary == Theme.WHITE || t.onPrimary == Theme.INK)
            assertTrue("$pick white is used whenever it is readable", t.onPrimary == Theme.INK || c(t.primary).contrast(white) >= 4.5)
            for (g in grounds + c(t.primarySoft)) assertTrue("$pick the colour as text ${t.primaryText} on ${g.hex()}", c(t.primaryText).contrast(g) >= 4.5)
            assertTrue("$pick dark shade ${t.primaryDark}", c(t.primaryDark).contrast(white) >= 7.0)
            assertEquals(Theme.WHITE, t.onPrimaryDark)
            assertTrue("$pick ink on the soft tint", ink.contrast(c(t.primarySoft)) >= 4.5)
            when (r.adjust) {
                "" -> assertEquals("$pick unchanged", pick, t.primary)
                "DARKENED" -> { assertEquals(Theme.WHITE, t.onPrimary); assertTrue("$pick moved only a little: ${c(pick).lch().first} -> ${c(t.primary).lch().first}", c(pick).lch().first - c(t.primary).lch().first <= Theme.MAX_DARKEN + 0.01) }
                "DARK_TEXT" -> assertEquals(Theme.INK, t.onPrimary)
                else -> throw AssertionError(r.adjust)
            }
            // a pick keeps its hue (only lightness is moved); skip greys, where hue means nothing
            val (_, cp, hp) = c(pick).lch(); val (_, cq, hq) = c(t.primary).lch()
            if (cp >= 0.06 && cq >= 0.06) { val diff = Math.abs(hp - hq).let { if (it > 180) 360 - it else it }; assertTrue("$pick hue $hp -> $hq", diff <= 10) }
            // choosing the colour the screen showed gives the same colour back
            assertEquals("$pick is stable", t.primary, d(t.primary).tokens.primary)
        }
    }

    // ------------------------------------------------------------------------------------------ one token list everywhere

    @Test fun serverTokensAndWebsiteVariablesAreTheSameList() {
        val desc = ThemeTokens.serializer().descriptor
        val fields = (0 until desc.elementsCount).map { desc.getElementName(it) }
        assertEquals("every server field has a CSS variable, in the same order", fields, Theme.cssVariables.keys.toList())

        val css = listOf("../web/src/styles/tokens.css", "web/src/styles/tokens.css").map(::File).firstOrNull { it.exists() }
        if (css == null) { if (System.getenv("TELLEX_TEST_REQUIRE_DB") == "1") throw AssertionError("web/src/styles/tokens.css not found"); return }
        val src = css.readText().replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        val declared = Regex("(--[a-z0-9-]+)\\s*:\\s*([^;]+);").findAll(src).associate { it.groupValues[1] to it.groupValues[2].trim().uppercase() }
        // the brand family in the token file is exactly the server's list, with the default's values
        val plainBrand = declared.filter { (k, v) -> (k.startsWith("--brand") || k.startsWith("--on-brand")) && v.startsWith("#") }
        assertEquals(Theme.cssVariables.values.toSet(), plainBrand.keys)
        val def = Theme.default.tokens
        val values = mapOf("primary" to def.primary, "onPrimary" to def.onPrimary, "primaryText" to def.primaryText, "primaryDark" to def.primaryDark,
            "onPrimaryDark" to def.onPrimaryDark, "primarySoft" to def.primarySoft, "primaryMid" to def.primaryMid, "primaryBright" to def.primaryBright)
        for ((field, variable) in Theme.cssVariables) assertEquals("$variable in tokens.css must be the server's default for $field", values[field], declared[variable])
        // the neutrals the derivation checks against are the website's neutrals
        assertEquals(Theme.INK, declared["--ink"]); assertEquals(Theme.PAPER, declared["--paper"]); assertEquals(Theme.WHITE, declared["--surface"]); assertEquals(Theme.SUNKEN, declared["--sunken"])
    }

    // ------------------------------------------------------------------------------------------ the routes (real PostgreSQL)

    private fun cfg() = CloudConfig(url, user, pass, env = "test", adminPhones = setOf(ADMIN), pepper = "test-pepper-test-pepper-test-pepper-00",
        publicUrl = "https://api.example.in", webUrl = "https://app.example.in")

    private val tokens = HashMap<String, String>()

    private fun run(block: suspend ApplicationTestBuilder.(CloudApp) -> Unit) {
        assumeDb(available, "PostgreSQL not available at $url")
        DriverManager.getConnection(url, user, pass).use { c -> c.createStatement().use { it.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;") } }
        tokens.clear()
        val app = CloudApp(cfg())
        app.db.migrate()
        try { testApplication { application { tellex(app) }; block(app) } } finally { app.db.close() }
    }

    private fun HttpRequestBuilder.jsonBody(s: String) { contentType(ContentType.Application.Json); setBody(s) }
    private suspend fun HttpResponse.obj(): JsonObject = kotlinx.serialization.json.Json.parseToJsonElement(bodyAsText()).jsonObject
    private suspend fun HttpResponse.arr(): JsonArray = kotlinx.serialization.json.Json.parseToJsonElement(bodyAsText()).jsonArray
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content
    private suspend fun ApplicationTestBuilder.login(phone: String): String = tokens.getOrPut(phone) {
        val otp = client.post("/v1/auth/otp") { jsonBody("""{"phone":"$phone"}""") }.obj().s("testCode")
        client.post("/v1/auth/verify") { jsonBody("""{"phone":"$phone","code":"$otp","name":"P $phone"}""") }.obj().s("token")
    }
    private fun HttpRequestBuilder.bearer(t: String) = header("Authorization", "Bearer $t")
    private fun HttpRequestBuilder.dev(t: String) = header("Authorization", "Device $t")
    private suspend fun ApplicationTestBuilder.signup(phone: String, name: String = "Spice Route"): Pair<String, String> {
        val r = client.post("/v1/signup") { bearer(login(phone)); jsonBody("""{"businessName":"$name","city":"Pune","ownerName":"Asha"}""") }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        val b = r.obj(); return b.s("id") to b["outlets"]!!.jsonArray[0].jsonObject.s("id")
    }
    private suspend fun ApplicationTestBuilder.register(owner: String, outlet: String, kind: String = "COUNTER"): String {
        val code = client.post("/v1/outlets/$outlet/device-codes") { bearer(login(owner)); jsonBody("""{"kind":"$kind","name":"Counter 1"}""") }.obj().s("code")
        return client.post("/v1/devices/register") { jsonBody("""{"code":"$code","platform":"android","appVersion":"3.0.0"}""") }.obj().s("token")
    }

    @Test fun onlyTheOwnerChoosesAndEveryoneElseJustSees() = run { app ->
        val owner = "9811111111"
        val (b, o1) = signup(owner)
        val o2 = client.post("/v1/businesses/$b/outlets") { bearer(login(owner)); jsonBody("""{"name":"Vijay Nagar"}""") }.obj().s("id")
        client.post("/v1/businesses/$b/members") { bearer(login(owner)); jsonBody("""{"phone":"9855555555","name":"Manoj","role":"MANAGER"}""") }
        val manager = login("9855555555"); val stranger = login("9866666666"); signup("9866666666", "Other Cafe")

        // nothing chosen yet: the default, flagged as such; the business list carries no colour set
        val start = client.get("/v1/businesses/$b/theme") { bearer(login(owner)) }.obj()
        assertEquals("true", start.s("isDefault")); assertEquals(Theme.default.tokens.primary, start["tokens"]!!.jsonObject.s("primary"))
        assertNull(client.get("/v1/businesses") { bearer(login(owner)) }.arr().first { it.jsonObject.s("id") == b }.jsonObject["theme"]?.takeIf { it.toString() != "null" })

        // a preview computes without saving
        val preview = client.post("/v1/businesses/$b/theme/preview") { bearer(login(owner)); jsonBody("""{"primary":"#ffe600"}""") }.obj()
        assertEquals("DARK_TEXT", preview.s("adjust")); assertEquals("#FFE600", preview["tokens"]!!.jsonObject.s("primary"))
        assertEquals("true", client.get("/v1/businesses/$b/theme") { bearer(login(owner)) }.obj().s("isDefault"))

        // owner only; bad values refused with nothing stored
        assertEquals(HttpStatusCode.Forbidden, client.put("/v1/businesses/$b/theme") { bearer(manager); jsonBody("""{"primary":"#1E40AF"}""") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.delete("/v1/businesses/$b/theme") { bearer(manager) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/businesses/$b/theme/preview") { bearer(manager); jsonBody("""{"primary":"#1E40AF"}""") }.status)
        assertEquals("another business is invisible", HttpStatusCode.NotFound, client.put("/v1/businesses/$b/theme") { bearer(stranger); jsonBody("""{"primary":"#1E40AF"}""") }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/businesses/$b/theme") { bearer(stranger) }.status)
        for (bad in listOf("red", "#FFF", "#1E40AF;}", "", "rgb(0,0,0)", "#1E40AG"))
            assertEquals(bad, HttpStatusCode.BadRequest, client.put("/v1/businesses/$b/theme") { bearer(login(owner)); jsonBody("""{"primary":"$bad"}""") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.put("/v1/businesses/$b/theme") { bearer(login(owner)); jsonBody("""{"nope":1}""") }.status)
        assertEquals("true", client.get("/v1/businesses/$b/theme") { bearer(login(owner)) }.obj().s("isDefault"))

        // Tellex support may look but not change
        assertEquals(HttpStatusCode.Forbidden, client.put("/v1/businesses/$b/theme") { bearer(login(ADMIN)); jsonBody("""{"primary":"#1E40AF"}""") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/v1/businesses/$b/theme") { bearer(login(ADMIN)) }.status)

        // a screen of each outlet is listening; one save pings both
        val bg = CoroutineScope(SupervisorJob()); app.live.listen(bg, app.cfg)
        try {
            val ws = createClient { install(WebSockets) }
            val tok1 = register(owner, o1); val tok2 = register(owner, o2)
            ws.webSocket("/v1/live", request = { dev(tok1) }) {
                assertTrue((incoming.receive() as Frame.Text).readText().contains("hello"))
                ws.webSocket("/v1/live", request = { dev(tok2) }) {
                    assertTrue((incoming.receive() as Frame.Text).readText().contains("hello"))
                    delay(1500)   // let the LISTEN connection start
                    val saved = client.put("/v1/businesses/$b/theme") { bearer(login(owner)); jsonBody("""{"primary":"#1E40AF"}""") }
                    assertEquals(saved.bodyAsText(), HttpStatusCode.OK, saved.status)
                    assertEquals("false", saved.obj().s("isDefault")); assertEquals("#1E40AF", saved.obj().s("pick"))
                    val second = withTimeout(10_000) { var t: String; do { t = (incoming.receive() as Frame.Text).readText() } while (!t.contains("changed")); t }
                    assertTrue(second, second.contains("\"theme\""))
                    // the other outlet's screen (the outer socket) got the same ping
                }
                val first = withTimeout(10_000) { var t: String; do { t = (incoming.receive() as Frame.Text).readText() } while (!t.contains("changed")); t }
                assertTrue(first, first.contains("\"theme\""))
            }
        } finally { bg.cancel() }

        // it is carried to everyone who needs it: the business list, the device hello, the counter's copy; and the audit has a row
        val expect = Theme.derive("#1E40AF").tokens
        val biz = client.get("/v1/businesses") { bearer(manager) }.arr().first { it.jsonObject.s("id") == b }.jsonObject
        assertEquals(expect.primary, biz["theme"]!!.jsonObject.s("primary")); assertEquals(expect.primaryDark, biz["theme"]!!.jsonObject.s("primaryDark"))
        val tok = register(owner, o1)
        assertEquals(expect.primaryText, client.get("/v1/device/hello2") { dev(tok) }.obj()["theme"]!!.jsonObject.s("primaryText"))
        assertEquals(1L, app.db.tx(Scope.SYSTEM) { long("SELECT COUNT(*) FROM cloud_audit WHERE action = 'THEME_SET' AND details = '#1E40AF' AND business_id = ?", UUID.fromString(b)) })
        val stored = app.db.tx(Scope.SYSTEM) { one("SELECT theme_primary FROM businesses WHERE id = ?", UUID.fromString(b)) { it.getString(1) } }
        assertEquals("#1E40AF", stored)

        // back to the default
        val reset = client.delete("/v1/businesses/$b/theme") { bearer(login(owner)) }.obj()
        assertEquals("true", reset.s("isDefault"))
        assertEquals(1L, app.db.tx(Scope.SYSTEM) { long("SELECT COUNT(*) FROM cloud_audit WHERE action = 'THEME_RESET' AND business_id = ?", UUID.fromString(b)) })
        assertNull("the default is sent as no colour set", client.get("/v1/device/hello2") { dev(tok) }.obj()["theme"])
    }

    @Test fun theCountersCopyChangesWhenTheColourDoes() = run { app ->
        val owner = "9811111111"
        val (b, o) = signup(owner)
        val tok = register(owner, o)
        val before = client.get("/v1/device/pack") { dev(tok) }
        assertEquals(before.bodyAsText(), HttpStatusCode.OK, before.status)
        val v1 = before.obj().s("version")
        assertNull("the default needs no colour set in the copy", before.obj()["theme"])
        client.put("/v1/businesses/$b/theme") { bearer(login(owner)); jsonBody("""{"primary":"#0A7D3E"}""") }
        val after = client.get("/v1/device/pack") { dev(tok) }.obj()
        assertNotEquals("the pack version must move or counters never re-download the colour", v1, after.s("version"))
        assertEquals(Theme.derive("#0A7D3E").tokens.primary, after["theme"]!!.jsonObject.s("primary"))
    }

    @Test fun theBillStylesheetNeverRevealsWhetherABillExists() = run { _ ->
        // any code, known or not, gets a stylesheet (so it cannot be used to find out whether a bill exists)
        val css = client.get("/b/${UUID.randomUUID()}/theme.css")
        assertEquals(HttpStatusCode.OK, css.status)
        assertTrue(css.headers["Content-Type"]!!.startsWith("text/css"))
        assertTrue(css.bodyAsText().contains("--brand:" + Theme.default.tokens.primary))
        assertEquals(HttpStatusCode.OK, client.get("/b/not-a-uuid/theme.css").status)
        assertEquals("public, max-age=300", css.headers["Cache-Control"])
        assertEquals("public, max-age=3600", client.get("/bill.css").headers["Cache-Control"])
    }
}
