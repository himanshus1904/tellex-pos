package com.tellex.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.sql.DriverManager
import java.time.Duration
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Load test: many restaurants in a very busy service at the same moment, against a running server; afterwards the
 * database is checked for anything lost or doubled. Skipped unless TELLEX_LOADTEST_URL is set.
 *
 * The server must run with TELLEX_ENV=test (sign-in codes come back in the answer) and TELLEX_TRUST_PROXY=1 (each
 * restaurant gets its own address through X-Forwarded-For, as in real life). Start from an empty database.
 *
 *   TELLEX_LOADTEST_URL=http://localhost:8080 TELLEX_LOADTEST_DB_URL=jdbc:postgresql://localhost:55432/tellex_load \
 *   TELLEX_LOADTEST_OUTLETS=50 TELLEX_LOADTEST_SECONDS=180 TELLEX_LOADTEST_PACE=1.0 \
 *   ./gradlew :cloud:test --tests 'com.tellex.cloud.LoadTest'
 *
 * Each restaurant: 16 tables, 2 waiters on phones, a counter (cashier + print station), a kitchen screen and the owner
 * watching the dashboard. PACE 1.0 is roughly five times a packed Friday dinner; 2.0 halves the think times.
 */
class LoadTest {
    private val env = System.getenv()
    private val base = env["TELLEX_LOADTEST_URL"]?.trimEnd('/')
    private val dbUrl = env["TELLEX_LOADTEST_DB_URL"]
    private val dbUser = env["TELLEX_LOADTEST_DB_USER"] ?: "tellex"
    private val dbPass = env["TELLEX_LOADTEST_DB_PASSWORD"] ?: "tellex"
    private val outlets = env["TELLEX_LOADTEST_OUTLETS"]?.toIntOrNull() ?: 50
    private val seconds = env["TELLEX_LOADTEST_SECONDS"]?.toLongOrNull() ?: 180
    private val pace = env["TELLEX_LOADTEST_PACE"]?.toDoubleOrNull() ?: 1.0

    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
        .executor(Executors.newFixedThreadPool(32)).version(HttpClient.Version.HTTP_1_1).build()

    // ---------------------------------------------------------------- measuring
    private val lat = ConcurrentHashMap<String, ConcurrentLinkedQueue<Long>>()
    private val codes = ConcurrentHashMap<String, AtomicInteger>()
    private val problems = ConcurrentLinkedQueue<String>()
    private val liveFrames = AtomicLong()

    private class Res(val status: Int, val text: String) {
        val ok get() = status in 200..299
        fun obj(): JsonObject = Json.parseToJsonElement(text).jsonObject
        fun arr(): JsonArray = Json.parseToJsonElement(text).jsonArray
    }

    private fun call(tag: String, method: String, path: String, body: String?, ip: String, auth: String?, staff: String? = null): Res {
        val b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(30))
            .header("X-Forwarded-For", ip).header("X-Tellex", "1")
        auth?.let { b.header("Authorization", it) }
        staff?.let { b.header("X-Staff-Session", it) }
        if (body != null) b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body))
        else b.method(method, HttpRequest.BodyPublishers.noBody())
        val t0 = System.nanoTime()
        val r = try { http.send(b.build(), HttpResponse.BodyHandlers.ofString()) } catch (e: Exception) {
            codes.computeIfAbsent("$tag EXC") { AtomicInteger() }.incrementAndGet()
            problems += "$tag $path: ${e.javaClass.simpleName} ${e.message}"
            return Res(0, "")
        }
        lat.computeIfAbsent(tag) { ConcurrentLinkedQueue() } += (System.nanoTime() - t0) / 1_000_000
        codes.computeIfAbsent("$tag ${r.statusCode()}") { AtomicInteger() }.incrementAndGet()
        if (r.statusCode() >= 500) problems += "$tag $path -> ${r.statusCode()} ${r.body().take(200)}"
        return Res(r.statusCode(), r.body())
    }

    private fun must(r: Res, what: String): Res { check(r.ok) { "$what failed: ${r.status} ${r.text.take(300)}" }; return r }
    private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.content
    private fun JsonElement?.o() = this as? JsonObject

    // ---------------------------------------------------------------- one restaurant
    private inner class Shop(val n: Int) {
        val ip = "100.64.${n / 200}.${n % 200 + 1}"
        val phone = "97%08d".format(n + 1)
        lateinit var owner: String; lateinit var biz: String; lateinit var outlet: String
        lateinit var counter: String; val waiterDevs = ArrayList<String>(); lateinit var kitchen: String
        lateinit var cashier: String; val waiters = ArrayList<String>()
        lateinit var items: List<String>; lateinit var tables: List<String>
        val submitted = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())   // request ids that made a KOT
        val bills = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        val printed = ConcurrentHashMap<String, AtomicInteger>()

        fun web(tag: String, method: String, path: String, body: String? = null) = call(tag, method, path, body, ip, "Bearer $owner")

        fun setUp() {
            val code = must(call("setup", "POST", "/v1/auth/otp", """{"phone":"$phone"}""", ip, null), "otp").obj().s("testCode")
            owner = must(call("setup", "POST", "/v1/auth/verify", """{"phone":"$phone","code":"$code","name":"Owner $n"}""", ip, null), "verify").obj().s("token")!!
            val su = must(web("setup", "POST", "/v1/signup", """{"businessName":"Load Dhaba $n","city":"Pune","ownerName":"Owner $n"}"""), "signup").obj()
            biz = su.s("id")!!; outlet = su["outlets"]!!.jsonArray[0].jsonObject.s("id")!!
            must(web("setup", "POST", "/v1/outlets/$outlet/sample", """{"withMenu":true,"tables":16}"""), "sample")
            fun device(kind: String): String {
                val c = must(web("setup", "POST", "/v1/outlets/$outlet/device-codes", """{"kind":"$kind","name":"$kind"}"""), "code").obj().s("code")
                return must(call("setup", "POST", "/v1/devices/register", """{"code":"$c","platform":"android","appVersion":"3.0.0"}""", ip, null), "register").obj().s("token")!!
            }
            counter = device("COUNTER"); repeat(2) { waiterDevs += device("WAITER") }; kitchen = device("KITCHEN")
            val counterId = must(call("setup", "GET", "/v1/device/hello2", null, ip, "Device $counter"), "hello").obj().let { it.s("deviceId") ?: it["device"].o()?.s("id") }
            must(web("setup", "POST", "/v1/outlets/$outlet/printers",
                """{"name":"Counter","connection":"NETWORK","address":"192.168.1.60","stationDeviceId":"$counterId","isBillPrinter":true}"""), "printer")
            fun staff(name: String, role: String, pin: String, dev: String): String {
                val id = must(web("setup", "POST", "/v1/businesses/$biz/staff", """{"name":"$name","role":"$role","pin":"$pin"}"""), "staff").obj().s("id")
                return must(call("setup", "POST", "/v1/device/login", """{"staffId":"$id","pin":"$pin"}""", ip, "Device $dev"), "pin login").obj().s("token")!!
            }
            cashier = staff("Cashier $n", "CASHIER", "2580", counter)
            waiters += staff("Waiter A$n", "WAITER", "1470", waiterDevs[0]); waiters += staff("Waiter B$n", "WAITER", "3691", waiterDevs[1])
            val menu = must(call("setup", "GET", "/v1/pos/menu", null, ip, "Device $counter"), "menu").obj()
            items = menu["items"]!!.jsonArray.map { it.jsonObject.s("id")!! }
            must(call("setup", "POST", "/v1/pos/day/open", """{"openingCash":200000}""", ip, "Device $counter", cashier), "day open")
            tables = floor(counter, cashier)!!["tables"]!!.jsonArray.map { it.jsonObject.s("id")!! }
        }

        fun floor(dev: String, s: String) = call("GET floor", "GET", "/v1/pos/floor", null, ip, "Device $dev", s).takeIf { it.ok }?.obj()

        fun lines() = (1..Random.nextInt(1, 5)).joinToString(",") { """{"itemId":"${items.random()}","qty":${Random.nextInt(1, 3)}}""" }

        fun submit(dev: String, s: String, body: (String) -> String): String? {
            val rid = "lt-" + UUID.randomUUID()
            val r = call("POST submit", "POST", "/v1/pos/orders/submit", body(rid), ip, "Device $dev", s)
            if (!r.ok) return null
            submitted += rid
            if (Random.nextInt(100) < 3) {   // a double tap / retry after a lost answer: must not make a second KOT
                val again = call("POST submit (repeat)", "POST", "/v1/pos/orders/submit", body(rid), ip, "Device $dev", s)
                if (again.ok && again.obj().s("repeated") != "true") problems += "shop $n: a repeated submit made a new KOT"
            }
            return r.obj().s("orderId")
        }

        fun bill(orderId: String): Boolean {
            val p = call("POST preview", "POST", "/v1/pos/bills/preview", """{"orderIds":["$orderId"]}""", ip, "Device $counter", cashier)
            if (!p.ok) return false
            val total = p.obj().s("total")!!.toLong()
            if (total <= 0) return false
            val cash = if (Random.nextBoolean()) total else total / 2
            val pays = listOfNotNull("""{"mode":"CASH","amount":$cash}""", (total - cash).takeIf { it > 0 }?.let { """{"mode":"UPI","amount":$it,"reference":"UTR$n${Random.nextInt(1_000_000)}"}""" })
            val r = call("POST bill+pay", "POST", "/v1/pos/bills/quick", """{"orderIds":["$orderId"],"payments":[${pays.joinToString(",")}],"requestId":"lt-pay-${UUID.randomUUID()}"}""",
                ip, "Device $counter", cashier)
            if (r.ok) bills += r.obj().s("id")!!
            return r.ok
        }

        fun printAll(): Int {
            val r = call("POST print claim", "POST", "/v1/print/claim", null, ip, "Device $counter")
            if (!r.ok) return 0
            val jobs = r.arr()
            for (j in jobs) {
                val id = j.jsonObject.s("id")!!
                if (printed.computeIfAbsent(id) { AtomicInteger() }.incrementAndGet() > 1) problems += "shop $n: print job $id handed out twice"
                call("POST print done", "POST", "/v1/print/$id/done", """{"ok":true}""", ip, "Device $counter")
            }
            return jobs.size
        }

        fun think(lo: Double, hi: Double) = Thread.sleep(((lo + Random.nextDouble() * (hi - lo)) * 1000 / pace).toLong())

        fun waiter(w: Int, until: Long) {
            val mine = tables.filterIndexed { i, _ -> i % 2 == w }
            while (System.currentTimeMillis() < until) {
                think(1.5, 4.5)
                val f = floor(waiterDevs[w], waiters[w]) ?: continue
                val t = mine.random()
                val order = f["tables"]!!.jsonArray.map { it.jsonObject }.first { it.s("id") == t }["order"].o()
                when {
                    order == null -> submit(waiterDevs[w], waiters[w]) { rid -> """{"type":"DINE_IN","tableId":"$t","lines":[${lines()}],"requestId":"$rid"}""" }
                    order.s("billRequested") == "true" || order.s("billId") != null -> {}
                    order.s("itemCount")!!.toInt() >= 8 ->
                        call("POST request bill", "POST", "/v1/pos/orders/${order.s("id")}/request-bill", null, ip, "Device ${waiterDevs[w]}", waiters[w])
                    else -> {
                        call("GET order", "GET", "/v1/pos/orders/${order.s("id")}", null, ip, "Device ${waiterDevs[w]}", waiters[w])
                        submit(waiterDevs[w], waiters[w]) { rid -> """{"type":"DINE_IN","tableId":"$t","orderId":"${order.s("id")}","lines":[${lines()}],"requestId":"$rid"}""" }
                    }
                }
            }
        }

        fun cashierLoop(until: Long) {
            while (System.currentTimeMillis() < until) {
                think(2.0, 5.0)
                val f = floor(counter, cashier) ?: continue
                f["tables"]!!.jsonArray.mapNotNull { it.jsonObject["order"].o() }
                    .filter { it.s("billId") == null && (it.s("billRequested") == "true" || it.s("itemCount")!!.toInt() >= 10) }
                    .take(2).forEach { bill(it.s("id")!!) }
                if (Random.nextInt(3) == 0)   // a parcel at the counter, billed on the spot
                    submit(counter, cashier) { rid -> """{"type":"TAKEAWAY","lines":[${lines()}],"requestId":"$rid"}""" }?.let { bill(it) }
            }
        }

        fun station(until: Long) { while (System.currentTimeMillis() < until) { printAll(); Thread.sleep((2000 / pace).toLong()) } }

        fun kitchenLoop(until: Long) {
            while (System.currentTimeMillis() < until) {
                think(2.0, 4.0)
                val q = call("GET kitchen queue", "GET", "/v1/kitchen/queue", null, ip, "Device $kitchen").takeIf { it.ok }?.obj() ?: continue
                q["tickets"]!!.jsonArray.map { it.jsonObject }.filter { it.s("kitchenStatus") != "READY" }.take(3).forEach { k ->
                    val next = if (k.s("kitchenStatus") == "NEW") "PREPARING" else "READY"
                    call("POST kitchen status", "POST", "/v1/kitchen/kots/${k.s("id")}/status", """{"status":"$next"}""", ip, "Device $kitchen")
                }
            }
        }

        fun ownerLoop(until: Long) {
            var i = 0
            while (System.currentTimeMillis() < until) {
                think(15.0, 25.0)
                web("GET dashboard", "GET", "/v1/outlets/$outlet/dashboard")
                if (i++ % 3 == 0) web("GET report", "GET", "/v1/businesses/$biz/reports/ITEM_SALES")
            }
        }

        /** After the rush: bill every open order, print everything, close the day. */
        fun finish() {
            repeat(3) {
                val f = floor(counter, cashier) ?: return@repeat
                (f["tables"]!!.jsonArray.mapNotNull { it.jsonObject["order"].o() } + f["others"]!!.jsonArray.map { it.jsonObject })
                    .filter { it.s("billId") == null }.forEach { bill(it.s("id")!!) }
            }
            while (printAll() > 0) Unit
            val day = must(call("GET day", "GET", "/v1/pos/day", null, ip, "Device $counter", cashier), "day").obj()
            val cash = day["summary"].o()?.s("expectedCash")?.toLongOrNull() ?: 0
            val close = call("POST day close", "POST", "/v1/pos/day/close", """{"countedCash":$cash}""", ip, "Device $counter", cashier)
            if (!close.ok) problems += "shop $n: day close ${close.status} ${close.text.take(200)}"
            while (printAll() > 0) Unit
        }

        fun live(token: String): WebSocket? = runCatching {
            http.newWebSocketBuilder().header("Authorization", "Device $token").header("X-Forwarded-For", ip)
                .buildAsync(URI.create(base!!.replaceFirst("http", "ws") + "/v1/live"), object : WebSocket.Listener {
                    override fun onText(ws: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                        liveFrames.incrementAndGet(); ws.request(1); return null
                    }
                }).get(10, TimeUnit.SECONDS)
        }.onFailure { problems += "shop $n: live socket ${it.message}" }.getOrNull()
    }

    @Test fun manyRestaurantsAtPeak() {
        Assume.assumeTrue("set TELLEX_LOADTEST_URL to run", base != null && dbUrl != null)
        val shops = (0 until outlets).map { Shop(it) }
        val setup = Executors.newFixedThreadPool(10)
        val t0 = System.currentTimeMillis()
        shops.map { s -> setup.submit { s.setUp() } }.forEach { it.get() }
        setup.shutdown()
        println("set up $outlets restaurants in ${(System.currentTimeMillis() - t0) / 1000}s")

        val sockets = shops.flatMap { s -> listOfNotNull(s.live(s.counter), s.live(s.kitchen)) + s.waiterDevs.mapNotNull { s.live(it) } }
        lat.clear(); codes.clear()
        val until = System.currentTimeMillis() + seconds * 1000
        val pool = Executors.newFixedThreadPool(outlets * 6 + 8)
        val runs = shops.flatMap { s ->
            listOf({ s.waiter(0, until) }, { s.waiter(1, until) }, { s.cashierLoop(until) }, { s.station(until) }, { s.kitchenLoop(until) }, { s.ownerLoop(until) })
        }.map { f -> pool.submit { runCatching(f).onFailure { problems += "actor crashed: $it" } } }
        runs.forEach { it.get() }
        val rushRequests = lat.values.sumOf { it.size }
        shops.map { s -> pool.submit { runCatching { s.finish() }.onFailure { problems += "shop ${s.n} finish: $it" } } }.forEach { it.get() }
        pool.shutdown()
        sockets.forEach { runCatching { it.abort() } }

        // ------------------------------------------------------------ what the database says
        val checks = ArrayList<String>()
        DriverManager.getConnection(dbUrl, dbUser, dbPass).use { c ->
            c.createStatement().use { it.execute("SELECT set_config('app.admin', 'on', false)") }
            fun rows(sql: String): List<List<String?>> = c.createStatement().use { st -> st.executeQuery(sql).use { r ->
                buildList { while (r.next()) add((1..r.metaData.columnCount).map { r.getString(it) }) } } }
            fun none(what: String, sql: String) { val r = rows(sql); if (r.isNotEmpty()) problems += "$what: ${r.take(5)}" else checks += "ok, none found: $what" }
            none("bill numbers have a gap or repeat (per outlet, series, year)",
                "SELECT outlet_id, series, fy FROM bills GROUP BY 1,2,3 HAVING count(*) <> max(bill_no) - min(bill_no) + 1 OR min(bill_no) <> 1")
            none("a paid bill whose payments differ from its total",
                "SELECT b.id FROM bills b LEFT JOIN payments p ON p.bill_id = b.id WHERE b.status = 'PAID' GROUP BY b.id, b.total HAVING coalesce(sum(p.amount), 0) <> b.total")
            none("a journal that does not balance", "SELECT txn_id FROM ledger_entries GROUP BY txn_id HAVING sum(debit) <> sum(credit)")
            none("a print job not printed, or printed more than once", "SELECT id, status, attempts FROM print_jobs WHERE status <> 'PRINTED' OR attempts > 1")
            none("an order left open or unpaid after the day closed", "SELECT id, status FROM orders WHERE status IN ('OPEN', 'BILLED')")
            none("a day still open", "SELECT outlet_id FROM work_periods WHERE closed_at IS NULL")
            val kotRows = rows("SELECT count(*) FROM kots")[0][0]!!.toLong()
            val sent = shops.sumOf { it.submitted.size }.toLong()
            if (kotRows < sent) problems += "KOTs lost: $sent sent, $kotRows in the database" else checks += "ok: $kotRows KOTs for $sent sends (an order can split across kitchens)"
            val billRows = rows("SELECT count(*) FROM bills WHERE status = 'PAID'")[0][0]!!.toLong()
            val made = shops.sumOf { it.bills.size }.toLong()
            if (billRows != made) problems += "bills: $made made, $billRows paid in the database" else checks += "ok: $billRows paid bills"
        }

        // ------------------------------------------------------------ report
        fun pct(l: List<Long>, p: Double) = l[((l.size - 1) * p).toInt()]
        val out = StringBuilder()
        out.appendLine("Load test: $outlets restaurants, ${seconds}s rush at pace $pace, $rushRequests requests in the rush (${rushRequests / seconds}/s), ${liveFrames.get()} live pings received")
        out.appendLine("%-22s %7s %6s %6s %6s %6s".format("call", "count", "p50", "p95", "p99", "max"))
        lat.entries.sortedBy { it.key }.forEach { (k, q) ->
            val l = q.sorted(); if (l.isEmpty()) return@forEach
            out.appendLine("%-22s %7d %6d %6d %6d %6d".format(k, l.size, pct(l, .5), pct(l, .95), pct(l, .99), l.last()))
        }
        out.appendLine("answers: " + codes.entries.sortedBy { it.key }.joinToString(", ") { "${it.key}=${it.value}" })
        checks.forEach { out.appendLine(it) }
        problems.take(40).forEach { out.appendLine("PROBLEM: $it") }
        if (problems.size > 40) out.appendLine("... ${problems.size - 40} more problems")
        println(out)
        env["TELLEX_LOADTEST_REPORT"]?.let { File(it).writeText(out.toString()) }

        assertTrue("no server errors", codes.keys.none { it.endsWith(" EXC") || it.split(' ').last().startsWith("5") })
        assertTrue("problems:\n" + problems.joinToString("\n"), problems.isEmpty())
        val writes = (lat["POST submit"].orEmpty() + lat["POST bill+pay"].orEmpty()).sorted()
        assertTrue("p95 of KOT and bill under 800 ms (was ${pct(writes, .95)})", pct(writes, .95) < 800)
    }
}
