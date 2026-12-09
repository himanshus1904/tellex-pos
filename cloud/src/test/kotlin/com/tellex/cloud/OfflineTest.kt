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
 * Offline billing: the counter's copy, bills uploaded once (and only once), a cached table billed while a waiter added
 * items, a table billed twice, a bill that arrives after its day closed, and the device's prices matching the cloud's.
 * Bills are built with the same shared code (MenuPricer, BillMath) the app uses.
 */
class OfflineTest {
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

    private class Shop(val biz: String, val outlet: String, val item: UUID, val table: UUID, val counter: Device, val waiterPhone: Device,
                       val cashierId: String, val cashier: String, val waiter: String)

    /** A small restaurant: one tracked item, one table, a counter that prints, a waiter phone, the day open. */
    private suspend fun ApplicationTestBuilder.shop(): Shop {
        val signup = client.post("/v1/signup") { bearer(login(owner)); jsonBody("""{"businessName":"Spice Route","city":"Pune","ownerName":"Asha"}""") }.obj()
        val biz = signup.s("id"); val o = signup["outlets"]!!.jsonArray[0].jsonObject.s("id")
        val k = web("/v1/outlets/$o/kitchens", """{"name":"Main Kitchen"}""").s("id")
        val cat = web("/v1/outlets/$o/categories", """{"name":"Starters","kitchenId":"$k"}""").s("id")
        val item = web("/v1/outlets/$o/items", """{"code":"P1","name":"Paneer Tikka","categoryId":"$cat","prices":{"dineIn":20000,"takeaway":21000},"taxBps":500,"trackStock":true}""").s("id")
        val area = web("/v1/outlets/$o/areas", """{"name":"Hall"}""").s("id")
        val table = web("/v1/outlets/$o/tables", """{"areaId":"$area","name":"T1"}""").s("id")
        val counter = device(o, "COUNTER"); val phone = device(o, "WAITER")
        web("/v1/outlets/$o/printers", """{"name":"Counter","connection":"NETWORK","address":"192.168.1.60","stationDeviceId":"${counter.id}","isBillPrinter":true}""")
        val cashierId = staff(biz, "Ravi", "CASHIER", "2580")
        val cashier = signIn(counter, cashierId, "2580")
        val waiter = signIn(phone, staff(biz, "Raju", "WAITER", "1470"), "1470")
        assertEquals(HttpStatusCode.OK, client.post("/v1/pos/day/open") { dev(counter.token, cashier); jsonBody("""{"openingCash":100000}""") }.status)
        return Shop(biz, o, UUID.fromString(item), UUID.fromString(table), counter, phone, cashierId, cashier, waiter)
    }

    private suspend fun ApplicationTestBuilder.pack(d: Device): CounterPack {
        val r = client.get("/v1/device/pack") { dev(d.token) }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        return json.decodeFromString(CounterPack.serializer(), r.bodyAsText())
    }

    private suspend fun ApplicationTestBuilder.upload(d: Device, bills: List<OfflineBillUp>, pending: Int = 0): OfflineUploadRes {
        val r = client.post("/v1/device/offline-bills") { dev(d.token); jsonBody(json.encodeToString(OfflineUploadReq.serializer(), OfflineUploadReq(bills, pending))) }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        return json.decodeFromString(OfflineUploadRes.serializer(), r.bodyAsText())
    }

    /** What the counter does offline: price from its menu copy, sum with BillMath, number in its own series. */
    private fun offlineBill(p: CounterPack, no: Long, staffId: String, type: String, lines: List<OfflineLine>, payMode: String = "CASH",
                            orderId: UUID? = null, tableId: UUID? = null, workPeriodId: UUID? = p.day?.id, payAdjust: Long = 0,
                            submitRequestId: String = "", approverId: UUID? = null): OfflineBillUp {
        val c = BillMath.compute(p.rules, listOf(type), lines.mapIndexed { i, l ->
            BillItem("$i", l.itemId?.toString(), l.variantId?.toString(), l.name, l.nameHi, l.variantName, l.isVeg, l.unitPrice, l.taxBps, l.qty, l.isNc, true,
                l.addons.joinToString(", ") { "+ ${it.name}" })
        }, null)
        val t = c.tax
        val now = System.currentTimeMillis()
        return OfflineBillUp(UUID.randomUUID(), p.series, p.fy, no, OfflineSeries.label(p.series, p.fy, no), now - 60_000, now - 30_000, UUID.fromString(staffId), approverId = approverId,
            workPeriodId = workPeriodId, type = type, tableId = tableId, tableLabel = if (tableId != null) "T1" else "", orderId = orderId, lines = lines,
            itemsGross = t.itemsGross, discount = t.discount, charges = c.charges, taxable = t.taxable, cgst = t.cgst, sgst = t.sgst, igst = t.igst,
            roundOff = t.roundOff, total = t.grandTotal, ncValue = c.ncValue, billLines = c.lines, taxRows = BillMath.taxRows(t),
            payments = listOf(OfflinePay(payMode, t.grandTotal + payAdjust)), submitRequestId = submitRequestId)
    }

    private fun line(p: CounterPack, item: UUID, qty: Int, type: String, orderItemId: UUID? = null): OfflineLine {
        val pr = MenuPricer(p.menu).price(type, item, null, emptyList())
        val i = p.menu.items.single { it.id == item }
        return OfflineLine(orderItemId, item, null, i.name, i.nameHi, "", i.isVeg, pr.unitPrice, i.taxBps ?: p.rules.defaultTaxBps, qty, kitchenId = i.kitchenId)
    }

    @Test fun theCountersCopyHasWhatOfflineBillingNeeds() = run { _ ->
        val s = shop()
        val p = pack(s.counter)
        assertEquals("Spice Route", p.profile.name)
        assertEquals("C1", p.series); assertEquals(0L, p.lastNo)
        assertNotNull("the open day", p.day)
        assertNotNull("the KOT's kitchen", p.menu.items.single().kitchenId)
        assertEquals(1, p.tables.size); assertEquals(1, p.printers.size); assertTrue(p.printers.single().isBill)
        // staff can sign in offline with the same PIN
        val ravi = p.staff.single { it.name == "Ravi" }
        assertTrue(PinHasher.verify("2580", ravi.pinHash, ravi.pinSalt)); assertFalse(PinHasher.verify("1111", ravi.pinHash, ravi.pinSalt))
        // an unchanged copy is not sent again
        assertEquals("""{"same":true}""", client.get("/v1/device/pack?have=${p.version}") { dev(s.counter.token) }.bodyAsText())
        // never the owner's PIN (it can do everything); a manager's is there for approvals while offline
        val ownerStaff = client.get("/v1/businesses/${s.biz}/staff") { bearer(login(owner)) }.arr().map { it.jsonObject }.single { it.s("role") == "OWNER" }.s("id")
        web("/v1/businesses/${s.biz}/staff", """{"id":"$ownerStaff","name":"Asha","role":"OWNER","pin":"258036"}""")
        staff(s.biz, "Manju", "ADMIN", "3691")
        val names = pack(s.counter).staff.map { it.name }
        assertTrue("$names", "Manju" in names && "Asha" !in names)
        // PIN hashes go to counters only
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/device/pack") { dev(s.waiterPhone.token) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/device/offline-bills") { dev(s.waiterPhone.token); jsonBody("""{"bills":[]}""") }.status)
    }

    @Test fun offlineBillsAreCheckedAgainstTheMenuAndTheApprover() = run { _ ->
        val s = shop()
        val p = pack(s.counter)
        // the counter's copy was changed: Paneer at Rs 1 instead of Rs 210 for a parcel
        val real = line(p, s.item, 1, "TAKEAWAY")
        val cheap = OfflineLine(null, real.itemId, null, real.name, real.nameHi, "", real.isVeg, 100, real.taxBps, 1, kitchenId = real.kitchenId)
        val waiterId = staff(s.biz, "Sonu", "WAITER", "4826")
        val r = upload(s.counter, listOf(offlineBill(p, 1, s.cashierId, "TAKEAWAY", listOf(cheap), approverId = UUID.fromString(waiterId)))).results.single()
        assertEquals("kept: the customer paid what was printed", "SAVED", r.status)
        assertTrue(r.review, r.review.contains("the menu price is") && r.review.contains("cannot approve"))
        // an honest bill has nothing to review
        val ok = upload(s.counter, listOf(offlineBill(p, 2, s.cashierId, "TAKEAWAY", listOf(real)))).results.single()
        assertEquals("SAVED", ok.status); assertEquals("", ok.review)
    }

    @Test fun anOfflineBillIsSavedOnceAndCountsInItsDay() = run { app ->
        val s = shop()
        val p = pack(s.counter)
        val bill = offlineBill(p, 1, s.cashierId, "TAKEAWAY", listOf(line(p, s.item, 2, "TAKEAWAY")))
        assertEquals("takeaway price from the copy", 2 * 21000L, bill.itemsGross)

        val first = upload(s.counter, listOf(bill), pending = 3).results.single()
        assertEquals(first.message, "SAVED", first.status); assertEquals("", first.review)
        // the answer was lost and the counter sends it again: still one bill
        assertEquals("ALREADY", upload(s.counter, listOf(bill)).results.single().status)

        val bills = client.get("/v1/outlets/${s.outlet}/bills") { bearer(login(owner)) }.arr()
        assertEquals(1, bills.size)
        val b = bills.single().jsonObject
        assertEquals(OfflineSeries.label("C1", p.fy, 1), b.s("label")); assertEquals("true", b.s("offline")); assertEquals("PAID", b.s("status"))

        val day = client.get("/v1/pos/day") { dev(s.counter.token, s.cashier) }.obj()
        val sum = day["summary"]!!.jsonObject
        assertEquals("1", sum.s("billCount")); assertEquals("1", sum.s("offlineBills")); assertEquals(bill.total.toString(), sum.s("netTotal"))
        assertEquals("stock went out", -2L, app.db.tx(Scope.SYSTEM) { long("SELECT stock_qty FROM outlet_item_settings WHERE item_id = ?", s.item) })
        // the next copy continues the series after the saved number
        assertEquals(1L, pack(s.counter).lastNo)

        // broken bills are refused and stay on the device
        val wrongPay = offlineBill(p, 2, s.cashierId, "TAKEAWAY", listOf(line(p, s.item, 1, "TAKEAWAY")), payAdjust = -100)
        val credit = offlineBill(p, 3, s.cashierId, "TAKEAWAY", listOf(line(p, s.item, 1, "TAKEAWAY")), payMode = "CREDIT")
        val otherSeries = offlineBill(p, 4, s.cashierId, "TAKEAWAY", listOf(line(p, s.item, 1, "TAKEAWAY"))).let {
            OfflineBillUp(it.id, "C9", it.fy, it.billNo, OfflineSeries.label("C9", it.fy, it.billNo), it.createdAt, it.settledAt, it.staffId, type = it.type,
                lines = it.lines, itemsGross = it.itemsGross, discount = it.discount, charges = it.charges, taxable = it.taxable, cgst = it.cgst, sgst = it.sgst,
                igst = it.igst, roundOff = it.roundOff, total = it.total, ncValue = it.ncValue, billLines = it.billLines, taxRows = it.taxRows, payments = it.payments)
        }
        val sameNumber = offlineBill(p, 1, s.cashierId, "TAKEAWAY", listOf(line(p, s.item, 1, "TAKEAWAY")))
        val res = upload(s.counter, listOf(wrongPay, credit, otherSeries, sameNumber), pending = 0).results
        assertEquals(listOf("FAILED", "FAILED", "FAILED", "FAILED"), res.map { it.status })
        assertTrue(res[0].message, res[0].message.contains("does not match"))
        assertTrue(res[1].message, res[1].message.contains("cash, card or UPI"))
        assertTrue(res[3].message, res[3].message.contains("already saved"))
        // the website and the day close can see the counter still holds bills
        assertEquals(4, app.db.tx(Scope.SYSTEM) { long("SELECT pending_offline FROM devices WHERE id = ?", UUID.fromString(s.counter.id)) }.toInt())
        val again = client.get("/v1/pos/day") { dev(s.counter.token, s.cashier) }.obj()
        assertEquals(1, again["pendingDevices"]!!.jsonArray.size)
    }

    @Test fun aCachedTableBilledOfflineWhileTheWaiterAddedMore() = run { app ->
        val s = shop()
        val kot = """{"type":"DINE_IN","tableId":"${s.table}","lines":[{"itemId":"${s.item}","qty":1}],"requestId":"r-kot-a001"}"""
        val orderId = UUID.fromString(client.post("/v1/pos/orders/submit") { dev(s.waiterPhone.token, s.waiter); jsonBody(kot) }.obj().s("orderId"))
        // the counter's copy of running orders, then its internet drops
        val p = pack(s.counter)
        val running = json.decodeFromString(ListSerializer(OrderDto.serializer()), client.get("/v1/device/running") { dev(s.counter.token) }.bodyAsText())
        val cached = running.single { it.order.id == orderId }
        // the waiter (on mobile data) adds a dessert
        val more = """{"type":"DINE_IN","tableId":"${s.table}","orderId":"$orderId","lines":[{"itemId":"${s.item}","qty":3}],"requestId":"r-kot-a002"}"""
        assertEquals(HttpStatusCode.OK, client.post("/v1/pos/orders/submit") { dev(s.waiterPhone.token, s.waiter); jsonBody(more) }.status)

        // the counter bills what it had, plus one item added at the counter
        val lines = cached.items.map { OfflineLine(it.id, it.itemId, null, it.name, it.nameHi, "", true, it.unitPrice, 500, it.qty) } + line(p, s.item, 1, "DINE_IN")
        val bill = offlineBill(p, 1, s.cashierId, "DINE_IN", lines, orderId = orderId, tableId = s.table)
        val r = upload(s.counter, listOf(bill)).results.single()
        assertEquals(r.message, "SAVED", r.status)
        assertTrue(r.review, r.review.contains("new running order"))

        val (status, billed) = app.db.tx(Scope.SYSTEM) { one("SELECT status, (SELECT SUM(qty) FROM order_items WHERE order_id = o.id) FROM orders o WHERE id = ?", orderId) { it.getString(1) to it.getLong(2) }!! }
        assertEquals("SETTLED", status); assertEquals("the cached item and the counter's item", 2L, billed)
        val floor = client.get("/v1/pos/floor") { dev(s.counter.token, s.cashier) }.obj()
        val open = floor["tables"]!!.jsonArray.single().jsonObject["order"]!!.jsonObject
        assertEquals("the waiter's 3 are still running on T1", "3", open.s("itemCount"))
        assertEquals("their KOT moved with them", "1", open.s("openKots"))
    }

    @Test fun aTableBilledOnlineAndOfflineIsKeptAndFlagged() = run { _ ->
        val s = shop()
        val kot = """{"type":"DINE_IN","tableId":"${s.table}","lines":[{"itemId":"${s.item}","qty":1}],"requestId":"r-kot-b001"}"""
        val orderId = UUID.fromString(client.post("/v1/pos/orders/submit") { dev(s.waiterPhone.token, s.waiter); jsonBody(kot) }.obj().s("orderId"))
        val p = pack(s.counter)
        val cached = json.decodeFromString(ListSerializer(OrderDto.serializer()), client.get("/v1/device/running") { dev(s.counter.token) }.bodyAsText()).single()
        // meanwhile the owner bills the table on the website POS (another counter)
        val other = device(s.outlet, "COUNTER")
        val owner2 = signIn(other, staff(s.biz, "Meena", "OWNER", "735146"), "735146")
        val quick = """{"orderIds":["$orderId"],"payments":[{"mode":"UPI","amount":21000}],"requestId":"r-pay-b001"}"""
        val online = client.post("/v1/pos/bills/quick") { dev(other.token, owner2); jsonBody(quick) }
        assertEquals(online.bodyAsText(), HttpStatusCode.OK, online.status)

        val bill = offlineBill(p, 1, s.cashierId, "DINE_IN", cached.items.map { OfflineLine(it.id, it.itemId, null, it.name, it.nameHi, "", true, it.unitPrice, 500, it.qty) },
            orderId = orderId, tableId = s.table)
        val r = upload(s.counter, listOf(bill)).results.single()
        assertEquals(r.message, "SAVED", r.status)
        assertTrue(r.review, r.review.contains("double bill"))
        assertEquals("both bills are kept: money was taken twice and someone must check", 2, client.get("/v1/outlets/${s.outlet}/bills") { bearer(login(owner)) }.arr().size)
    }

    @Test fun aBillUploadedAfterItsDayClosedIsALateBillOfThatDay() = run { app ->
        val s = shop()
        val p = pack(s.counter)
        val dayId = p.day!!.id
        assertEquals(HttpStatusCode.OK, client.post("/v1/pos/day/close") { dev(s.counter.token, s.cashier); jsonBody("""{"countedCash":100000}""") }.status)

        val bill = offlineBill(p, 1, s.cashierId, "TAKEAWAY", listOf(line(p, s.item, 1, "TAKEAWAY")))
        val r = upload(s.counter, listOf(bill)).results.single()
        assertEquals(r.message, "SAVED", r.status)
        assertTrue(r.review, r.review.contains("late bill"))
        val biz = UUID.fromString(s.biz); val out = UUID.fromString(s.outlet)
        val sum = app.pos.day.summary(Scope(outletId = out, businessId = biz), out, dayId)
        assertEquals(1, sum.lateBills); assertEquals(bill.total, sum.lateAmount); assertEquals(1, sum.billCount)
        assertNull("no day is open now", app.pos.day.current(Scope(outletId = out, businessId = biz), out))
    }

    @Test fun theDevicePricesSizesAndAddonsLikeTheCloud() = run { _ ->
        val s = shop()
        val o = s.outlet
        val cat = web("/v1/outlets/$o/categories", """{"name":"Pizza"}""").s("id")
        val pizza = web("/v1/outlets/$o/items", """{"code":"Z1","name":"Margherita","categoryId":"$cat","prices":{"dineIn":30000}}""").s("id")
        val large = web("/v1/outlets/$o/variants", """{"itemId":"$pizza","name":"Large","prices":{"dineIn":45000,"delivery":48000}}""").s("id")
        web("/v1/outlets/$o/variants", """{"itemId":"$pizza","name":"Small","prices":{"dineIn":25000}}""")
        val g = web("/v1/outlets/$o/addon-groups", """{"name":"Toppings","minSelect":1,"maxSelect":2}""").s("id")
        val olive = web("/v1/outlets/$o/addons", """{"groupId":"$g","name":"Olives","price":3000}""").s("id")
        val cheese = web("/v1/outlets/$o/addons", """{"groupId":"$g","name":"Cheese","price":4000}""").s("id")
        web("/v1/outlets/$o/items/$pizza/groups", """{"groupIds":["$g"]}""")

        val pricer = MenuPricer(pack(s.counter).menu)
        val dev = pricer.price("DELIVERY", UUID.fromString(pizza), UUID.fromString(large), listOf(UUID.fromString(cheese), UUID.fromString(olive)))
        val kot = """{"type":"DELIVERY","lines":[{"itemId":"$pizza","qty":1,"variantId":"$large","addonIds":["$cheese","$olive"]}],"requestId":"r-kot-c001"}"""
        val orderId = client.post("/v1/pos/orders/submit") { dev(s.counter.token, s.cashier); jsonBody(kot) }.obj().s("orderId")
        val item = client.get("/v1/pos/orders/$orderId") { dev(s.counter.token, s.cashier) }.obj()["items"]!!.jsonArray.single().jsonObject
        assertEquals(item.s("unitPrice"), dev.unitPrice.toString())
        assertEquals(48000L + 3000 + 4000, dev.unitPrice)
        assertEquals("add-ons in the same order", item["addons"]!!.jsonArray.map { it.jsonObject.s("name") }, dev.addons.map { it.name })
        // the same refusals
        val noTopping = runCatching { pricer.price("DINE_IN", UUID.fromString(pizza), UUID.fromString(large), emptyList()) }.exceptionOrNull()
        assertTrue(noTopping?.message.orEmpty(), noTopping?.message.orEmpty().contains("choose at least 1 from Toppings"))
        val noSize = runCatching { pricer.price("DINE_IN", UUID.fromString(pizza), null, listOf(UUID.fromString(olive))) }.exceptionOrNull()
        assertTrue(noSize?.message.orEmpty(), noSize?.message.orEmpty().contains("Choose a size"))
    }

    @Test fun aCartWhoseSendGotNoAnswerIsNotAddedTwice() = run { app ->
        val s = shop()
        val p = pack(s.counter)
        suspend fun qtyOn(order: UUID) = app.db.tx(Scope.SYSTEM) { long("SELECT COALESCE(SUM(qty), 0) FROM order_items WHERE order_id = ?", order) }
        suspend fun kotsOf(rid: String) = app.db.tx(Scope.SYSTEM) { long("SELECT COUNT(*) FROM kots WHERE request_id = ?", rid) }

        // a takeaway cart reached the cloud, but the answer was lost and the counter billed it offline
        val sent = client.post("/v1/pos/orders/submit") { dev(s.counter.token, s.cashier)
            jsonBody("""{"type":"TAKEAWAY","lines":[{"itemId":"${s.item}","qty":2}],"requestId":"r-cart-c001"}""") }
        assertEquals(sent.bodyAsText(), HttpStatusCode.OK, sent.status)
        val takeaway = UUID.fromString(sent.obj().s("orderId"))
        val bill = offlineBill(p, 1, s.cashierId, "TAKEAWAY", listOf(line(p, s.item, 2, "TAKEAWAY")), submitRequestId = "r-cart-c001")
        val r = upload(s.counter, listOf(bill)).results.single()
        assertEquals(r.message, "SAVED", r.status); assertEquals("", r.review)
        assertEquals("the sent order is the one billed", takeaway, r.billId?.let { b -> app.db.tx(Scope.SYSTEM) { one("SELECT order_id FROM bill_orders WHERE bill_id = ?", b) { it.getObject(1) as UUID } } })
        assertEquals("2 items, not 4", 2L, qtyOn(takeaway))
        assertEquals("one KOT", 1L, kotsOf("r-cart-c001")); assertEquals(0L, kotsOf("off-${bill.id}"))
        assertEquals("stock went out once", -2L, app.db.tx(Scope.SYSTEM) { long("SELECT stock_qty FROM outlet_item_settings WHERE item_id = ?", s.item) })

        // a table: the waiter's KOT was cached, then the counter's added items reached the cloud with no answer
        val kot = """{"type":"DINE_IN","tableId":"${s.table}","lines":[{"itemId":"${s.item}","qty":1}],"requestId":"r-kot-c002"}"""
        val orderId = UUID.fromString(client.post("/v1/pos/orders/submit") { dev(s.waiterPhone.token, s.waiter); jsonBody(kot) }.obj().s("orderId"))
        val cached = json.decodeFromString(ListSerializer(OrderDto.serializer()), client.get("/v1/device/running") { dev(s.counter.token) }.bodyAsText()).single { it.order.id == orderId }
        val add = """{"type":"DINE_IN","tableId":"${s.table}","orderId":"$orderId","lines":[{"itemId":"${s.item}","qty":3}],"requestId":"r-cart-c003"}"""
        assertEquals(HttpStatusCode.OK, client.post("/v1/pos/orders/submit") { dev(s.counter.token, s.cashier); jsonBody(add) }.status)
        val lines = cached.items.map { OfflineLine(it.id, it.itemId, null, it.name, it.nameHi, "", true, it.unitPrice, 500, it.qty) } + line(p, s.item, 3, "DINE_IN")
        val tableBill = offlineBill(p, 2, s.cashierId, "DINE_IN", lines, orderId = orderId, tableId = s.table, submitRequestId = "r-cart-c003")
        val t = upload(s.counter, listOf(tableBill)).results.single()
        assertEquals(t.message, "SAVED", t.status); assertEquals("", t.review)
        assertEquals("1 + 3, nothing added twice", 4L, qtyOn(orderId))
        val floor = client.get("/v1/pos/floor") { dev(s.counter.token, s.cashier) }.obj()
        assertTrue("T1 is free: no new running order was made", floor["tables"]!!.jsonArray.single().jsonObject["order"].let { it == null || it is JsonNull })

        // the cart never arrived: its lines are added as usual
        val never = offlineBill(p, 3, s.cashierId, "TAKEAWAY", listOf(line(p, s.item, 1, "TAKEAWAY")), submitRequestId = "r-cart-c004")
        assertEquals("SAVED", upload(s.counter, listOf(never)).results.single().status)
        assertEquals(1L, kotsOf("off-${never.id}"))
    }

    @Test fun aRemovedCounterAddedAgainStillSendsItsOldBills() = run { _ ->
        val s = shop()
        val p = pack(s.counter)
        val made = offlineBill(p, 1, s.cashierId, "TAKEAWAY", listOf(line(p, s.item, 1, "TAKEAWAY")))
        // the admin removed the counter while it held this bill; it is added again and gets a new label
        val del = client.delete("/v1/outlets/${s.outlet}/registered-devices/${s.counter.id}") { bearer(login(owner)) }
        assertEquals(del.bodyAsText(), HttpStatusCode.OK, del.status)
        val again = device(s.outlet, "COUNTER")
        assertEquals("C2", again.label)
        assertEquals("SAVED", upload(again, listOf(made)).results.single().status)
        // a series of a counter that is still in use is not this device's to send
        val other = device(s.outlet, "COUNTER")
        val p2 = pack(again)
        val notMine = offlineBill(p2, 1, s.cashierId, "TAKEAWAY", listOf(line(p2, s.item, 1, "TAKEAWAY")))
        assertEquals("FAILED", upload(other, listOf(notMine)).results.single().status)
    }

    @Test fun runningOrdersCarryWhatOfflineBillingNeeds() = run { _ ->
        val s = shop()
        val r = client.post("/v1/pos/orders/submit") { dev(s.waiterPhone.token, s.waiter)
            jsonBody("""{"type":"DINE_IN","tableId":"${s.table}","lines":[{"itemId":"${s.item}","qty":2}],"requestId":"req-running-1"}""") }
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        val running = json.decodeFromString(ListSerializer(OrderDto.serializer()), client.get("/v1/device/running") { dev(s.counter.token) }.bodyAsText())
        val item = running.single().items.single()
        assertEquals(500, item.taxBps); assertTrue(item.isVeg); assertNull(item.variantId)
    }
}
