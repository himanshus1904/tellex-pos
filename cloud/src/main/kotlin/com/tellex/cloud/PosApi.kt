@file:UseSerializers(UuidSerializer::class, InstantMillisSerializer::class)

package com.tellex.cloud

import com.tellex.pos.cloudproto.*
import com.tellex.cloud.pos.AddonGroupIn
import com.tellex.cloud.pos.AddonIn
import com.tellex.cloud.pos.Choice
import com.tellex.cloud.pos.ItemIn
import com.tellex.cloud.pos.ItemOverrideIn
import com.tellex.cloud.pos.Line
import com.tellex.cloud.pos.PayIn
import com.tellex.cloud.pos.PriceOverride
import com.tellex.cloud.pos.PrinterIn
import com.tellex.cloud.pos.TableIn
import com.tellex.cloud.pos.VariantIn
import com.tellex.cloud.pos.Who
import com.tellex.cloud.pos.requireRead
import io.ktor.http.withCharset
import com.tellex.pos.core.BillLine
import com.tellex.pos.core.ChargeLine
import com.tellex.pos.core.Discount
import com.tellex.pos.core.Perm
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import java.time.Duration
import java.time.Instant
import java.util.UUID

// ---------------------------------------------------------------- requests (the shared ones are in cloudproto/Pos.kt)

internal fun DiscountIn.toCore(): Discount = when (kind) {
    "PERCENT" -> Discount.Percent(value.toInt().also { if (value !in 0..10_000) throw bad("Enter a valid discount.") })
    "FLAT" -> Discount.Flat(value)
    else -> throw bad("Unknown discount.")
}

@Serializable data class ImportReq(val csv: String, val apply: Boolean = true)
@Serializable data class StockReq(val itemId: UUID, val qty: Long, val type: String, val reason: String = "")
@Serializable data class NameReq(val id: UUID? = null, val name: String, val nameHi: String = "", val kitchenId: UUID? = null, val sortOrder: Int = 0, val active: Boolean = true)
@Serializable data class OutletKitchenReq(val kitchenId: UUID, val printerId: UUID? = null, val printKot: Boolean = true, val showOnScreen: Boolean = true)
@Serializable data class ItemGroupsReq(val groupIds: List<UUID>)
@Serializable data class VariantOverrideReq(val available: Boolean = true, val prices: PriceOverride = PriceOverride())
@Serializable data class TablesReq(val areaId: UUID, val prefix: String, val from: Int = 1, val count: Int)
@Serializable data class RiderReq(val id: UUID? = null, val name: String, val phone: String = "", val active: Boolean = true)
@Serializable data class SampleReq(val withMenu: Boolean = true, val tables: Int = 10)
@Serializable data class FloorSetup(val areas: List<com.tellex.cloud.pos.AreaRow>, val tables: List<com.tellex.cloud.pos.TableRow>)
@Serializable data class IdCount(val items: Int)
@Serializable data class LedgerRes(val opening: Long, val rows: List<com.tellex.cloud.pos.LedgerRow>)

private fun List<PayReq>.toPays() = map { PayIn(it.mode, it.amount, it.reference.trim().take(60), it.customerId) }
private fun Map<String, Int>.toVersions(): Map<UUID, Int> = entries.associate { (k, v) -> (runCatching { UUID.fromString(k) }.getOrNull() ?: throw bad("Invalid id.")) to v }
private fun LineIn.toLine() = Line(itemId, qty, note.trim().take(100), Choice(variantId, addonIds))

/**
 * The POS API. Devices: /v1/pos/... (staff signed in with their PIN on a registered device), /v1/print/... (print
 * stations), /v1/kitchen/... (kitchen screens), /v1/live (live pings). Website: /v1/outlets/{id}/... (owner, manager,
 * accountant). Every rule lives in the services; these routes only read requests and shape answers.
 */
fun Route.posApi(app: CloudApp, limited: suspend ApplicationCall.(suspend () -> Any) -> Unit) {
    val S = app.pos

    fun ApplicationCall.ip() = ip(app.trustProxy)
    suspend fun ApplicationCall.staff(): Who.OnDevice = Who.OnDevice(app.devices.staff(this, ip()))
    suspend fun ApplicationCall.web(): Who.OnWeb = Who.web(app.db, app.tenancy, app.auth.me(this), uuidParam("id"), ip())
    suspend fun ApplicationCall.webRead(): Who.OnWeb = Who.webReader(app.db, app.tenancy, app.auth.me(this), uuidParam("id"), ip())
    fun ApplicationCall.uuid(name: String): UUID = uuidParam(name)
    fun ApplicationCall.fileId(): Long = parameters["fid"]?.toLongOrNull()?.takeIf { it > 0 } ?: throw notFound()
    fun ApplicationCall.aggId(): Long = parameters["aid"]?.toLongOrNull()?.takeIf { it > 0 } ?: throw notFound()
    fun ApplicationCall.range(): Pair<Instant, Instant> {
        val to = request.queryParameters["to"]?.toLongOrNull()?.let { Instant.ofEpochMilli(it) } ?: Instant.now()
        val from = request.queryParameters["from"]?.toLongOrNull()?.let { Instant.ofEpochMilli(it) } ?: to.minus(Duration.ofDays(1))
        if (Duration.between(from, to).toDays() > 400) throw bad("Choose at most 400 days.")
        return from to to
    }

    // ================================================================ counter / waiter (staff on a device)

    get("/v1/pos/menu") {
        call.limited { val d = app.devices.device(call, call.ip()); S.screens.sellMenu(d.scope, d.outletId, d.businessId).toJson() }
    }
    get("/v1/pos/floor") { call.limited { S.screens.floor(call.staff()).toJson() } }
    get("/v1/pos/orders/{oid}") { call.limited { S.screens.order(call.staff(), call.uuid("oid")).toJson() } }
    post("/v1/pos/orders/submit") {
        call.limited {
            val c = call.staff().c
            val r = call.receiveJson<SubmitReq>(256 * 1024)
            if (r.lines.size > 200) throw bad("Too many items in one KOT.")
            val res = S.orders.submit(c, r.type, r.tableId, r.orderId, r.lines.map { it.toLine() }, r.requestId, r.nc, r.ncReason, r.approval)
            SubmitRes(res.orderId, res.kotIds, res.repeated).toJson()
        }
    }
    post("/v1/pos/orders/{oid}/request-bill") { call.limited { S.orders.requestBill(call.staff().c, call.uuid("oid")) } }
    post("/v1/pos/orders/{oid}/info") {
        call.limited {
            val r = call.receiveJson<InfoReq>(8192)
            S.orders.updateInfo(call.staff().c, call.uuid("oid"), r.customerName, r.customerPhone, r.address, r.riderId, r.platformRef, r.guests, r.customerId, r.version)
        }
    }
    post("/v1/pos/orders/{oid}/cancel") {
        call.limited { val r = call.receiveJson<ReasonReq>(4096); S.orders.cancelOrder(call.staff().c, call.uuid("oid"), r.reason, r.approval, r.version) }
    }
    post("/v1/pos/orders/{oid}/move") {
        call.limited {
            val r = call.receiveJson<MoveReq>(65_536)
            if (r.itemIds.isEmpty()) S.orders.moveToTable(call.staff().c, call.uuid("oid"), r.tableId, r.approval)
            else S.orders.moveItems(call.staff().c, call.uuid("oid"), r.itemIds, r.tableId, r.approval)
        }
    }
    post("/v1/pos/items/{iid}/cancel") {
        call.limited { val r = call.receiveJson<ReasonReq>(4096); S.orders.cancelItem(call.staff().c, call.uuid("iid"), r.qty, r.reason, r.approval) }
    }
    post("/v1/pos/kots/{kid}/cancel") {
        call.limited { val r = call.receiveJson<ReasonReq>(4096); S.orders.cancelKot(call.staff().c, call.uuid("kid"), r.reason, r.approval, r.delete) }
    }
    post("/v1/pos/kots/{kid}/reprint") { call.limited { S.orders.reprintKot(call.staff().c, call.uuid("kid")) } }
    post("/v1/pos/kots/{kid}/status") {
        call.limited {
            val c = call.staff().c
            S.orders.setKitchenStatus(c.dev, c.actor, call.uuid("kid"), call.receiveJson<KitchenStatusReq>(1024).status)
        }
    }

    post("/v1/pos/bills/preview") {
        call.limited {
            val r = call.receiveJson<PreviewReq>(65_536)
            val p = S.billing.preview(call.staff().c, r.orderIds, r.discount?.toCore())
            val t = p.tax
            PreviewRes(p.orderIds, p.lines, p.charges, t.itemsGross, t.chargesGross, t.discount, t.taxable, t.cgst, t.sgst, t.igst, t.roundOff, t.grandTotal,
                p.ncValue, p.unsentCount).toJson()
        }
    }
    post("/v1/pos/bills") {
        call.limited {
            val r = call.receiveJson<CreateBillReq>(65_536)
            IdRes(S.billing.createBill(call.staff().c, r.orderIds, r.discount?.toCore(), r.discountReason, r.approval, r.print, r.versions.toVersions())).toJson()
        }
    }
    post("/v1/pos/bills/quick") {
        call.limited {
            val r = call.receiveJson<QuickBillReq>(65_536)
            IdRes(S.billing.billAndSettle(call.staff().c, r.orderIds, r.discount?.toCore(), r.discountReason, r.payments.toPays(), r.requestId,
                r.discountApproval, r.creditApproval, r.versions.toVersions())).toJson()
        }
    }
    post("/v1/pos/bills/{bid}/settle") {
        call.limited { val r = call.receiveJson<SettleReq>(16_384); S.billing.settle(call.staff().c, call.uuid("bid"), r.payments.toPays(), r.requestId, r.approval) }
    }
    post("/v1/pos/bills/{bid}/void") {
        call.limited { val r = call.receiveJson<VoidReq>(4096); S.billing.voidBill(call.staff().c, call.uuid("bid"), r.reason, r.reopen, r.approval) }
    }
    post("/v1/pos/bills/{bid}/reprint") { call.limited { S.billing.reprint(call.staff().c, call.uuid("bid")) } }
    get("/v1/pos/bills") {
        call.limited {
            val (from, to) = call.range()
            S.screens.bills(call.staff(), from, to, call.request.queryParameters["status"], call.request.queryParameters["q"]).toJson()
        }
    }
    get("/v1/pos/bills/{bid}") { call.limited { S.screens.bill(call.staff(), call.uuid("bid")).toJson() } }

    get("/v1/pos/day") {
        call.limited {
            val w = call.staff()
            val cur = S.day.current(w.scope, w.outletId)
            val last = if (cur == null) S.day.lastClosed(w.scope, w.outletId)?.let { S.day.summary(w.scope, w.outletId, it.id) } else null
            DayRes(cur, cur?.let { S.day.summary(w.scope, w.outletId, it.id) }, S.day.pendingDevices(w.scope, w.outletId), last).toJson()
        }
    }
    post("/v1/pos/day/open") { call.limited { S.day.open(call.staff().c, call.receiveJson<DayOpenReq>(1024).openingCash) } }
    post("/v1/pos/day/close") {
        call.limited { val r = call.receiveJson<DayCloseReq>(4096); S.day.close(call.staff().c, r.countedCash, r.note).toJson() }
    }
    post("/v1/pos/day/x-report") { call.limited { S.day.printX(call.staff().c) } }

    get("/v1/pos/customers") { call.limited { S.customers.search(call.staff(), call.request.queryParameters["q"].orEmpty()).toJson() } }
    get("/v1/pos/customers/dues") { call.limited { S.customers.withDues(call.staff()).toJson() } }
    get("/v1/pos/customers/{cid}") { call.limited { S.customers.get(call.staff(), call.uuid("cid")).toJson() } }
    post("/v1/pos/customers") { call.limited { IdRes(S.customers.save(call.staff(), call.receiveJson<CustomerIn>(8192))).toJson() } }
    post("/v1/pos/customers/find-or-create") {
        call.limited { val r = call.receiveJson<FindCustomerReq>(4096); IdRes(S.customers.findOrCreate(call.staff(), r.name, r.phone, r.address, r.consent)).toJson() }
    }
    post("/v1/pos/customers/{cid}/receive") {
        call.limited { val r = call.receiveJson<MoneyReq>(4096); S.customers.receive(call.staff(), call.uuid("cid"), r.amount, r.mode, r.reference, r.note, r.requestId).toJson() }
    }
    post("/v1/pos/customers/{cid}/topup") {
        call.limited { val r = call.receiveJson<MoneyReq>(4096); S.customers.topUp(call.staff(), call.uuid("cid"), r.amount, r.mode, r.requestId, r.note).toJson() }
    }

    get("/v1/pos/expense-heads") { call.limited { S.expenses.heads(call.staff()).toJson() } }
    post("/v1/pos/expenses") {
        call.limited { val r = call.receiveJson<ExpenseReq>(8192); val (id, _) = S.expenses.create(call.staff(), r.expense, r.requestId); IdRes(id).toJson() }
    }
    post("/v1/pos/items/{iid}/available") { call.limited { S.setup.setAvailable(call.staff(), call.uuid("iid"), call.receiveJson<AvailableReq>(1024).available) } }
    get("/v1/pos/stock") { call.limited { S.stock.current(call.staff()).toJson() } }

    // ---- Zomato / Swiggy at the counter
    get("/v1/device/online-waiting") {
        call.limited { app.online.waiting(app.devices.device(call, call.ip(), "COUNTER", "POS_WEB").outletId).toJson() }
    }
    get("/v1/pos/online") { call.limited { app.online.board(call.staff()).toJson() } }
    get("/v1/pos/online/{aid}") { call.limited { app.online.detail(call.staff(), call.aggId()).toJson() } }
    post("/v1/pos/online/{aid}/action") {
        call.limited { val w = call.staff(); app.online.act(w, w.outletId, call.aggId(), call.receiveJson<AggActionReq>(8192)).toJson() }
    }
    post("/v1/pos/online/store") { call.limited { app.online.toggleStore(call.staff(), call.receiveJson<StoreToggleReq>(4096)) } }

    get("/v1/pos/print/problems") { call.limited { S.print.problems(call.staff()).toJson() } }
    post("/v1/pos/print/{jid}/retry") { call.limited { S.print.retry(call.staff(), call.uuid("jid")) } }
    post("/v1/pos/print/{jid}/cancel") { call.limited { S.print.cancel(call.staff(), call.uuid("jid")) } }

    // ================================================================ counter's offline copy and offline bills (device token, no PIN)

    get("/v1/device/pack") {
        call.limited {
            val d = app.devices.device(call, call.ip(), com.tellex.cloud.pos.OfflineBills.KIND)
            val pack = S.offline.pack(d, app.devices.hello(d, null))
            // unchanged since the counter's copy: nothing to download
            if (call.request.queryParameters["have"] == pack.version) "{\"same\":true}" else pack.toJson()
        }
    }
    get("/v1/device/running") { call.limited { S.offline.running(app.devices.device(call, call.ip(), com.tellex.cloud.pos.OfflineBills.KIND)).toJson() } }
    post("/v1/device/offline-bills") {
        call.limited {
            val ip = call.ip()
            val d = app.devices.device(call, ip, com.tellex.cloud.pos.OfflineBills.KIND)
            S.offline.upload(d, call.receiveJson<OfflineUploadReq>(4L * 1024 * 1024), ip).toJson()
        }
    }

    // ================================================================ kitchen screen (device, no PIN) and print stations

    get("/v1/kitchen/queue") {
        call.limited {
            val d = app.devices.device(call, call.ip(), "KITCHEN", "DISPLAY", "COUNTER", "MAIN", "POS_WEB")
            val k = call.request.queryParameters["kitchen"]?.let { runCatching { UUID.fromString(it) }.getOrNull() ?: throw bad("Invalid id.") }
            S.screens.kitchen(d.scope, d.outletId, k).toJson()
        }
    }
    post("/v1/kitchen/kots/{kid}/status") {
        call.limited {
            val ip = call.ip()
            val d = app.devices.device(call, ip, "KITCHEN")
            S.orders.setKitchenStatus(d, Actor(deviceId = d.id, businessId = d.businessId, outletId = d.outletId, name = d.name, ip = ip), call.uuid("kid"),
                call.receiveJson<KitchenStatusReq>(1024).status)
        }
    }

    post("/v1/print/claim") { call.limited { S.print.claim(app.devices.device(call, call.ip(), *com.tellex.cloud.pos.PrintJobs.STATION_KINDS.toTypedArray())).toJson() } }
    post("/v1/print/printers") { call.limited { S.print.reportPrinters(app.devices.device(call, call.ip(), "PRINTER"), call.receiveJson<StationPrintersReq>(16_384).names) } }
    post("/v1/print/{jid}/done") {
        call.limited { val r = call.receiveJson<DoneReq>(2048); S.print.done(app.devices.device(call, call.ip()), call.uuid("jid"), r.ok, r.error) }
    }

    // ================================================================ live pings (devices and website)

    /** Who may listen: a website member for ?outlet=<id> (sign-in cookie), else a registered device. */
    suspend fun ApplicationCall.liveListener(ip: String): LiveHub.Session {
        val outlet = request.queryParameters["outlet"]
        return if (outlet != null) {
            val me = app.auth.me(this)
            val w = Who.webReader(app.db, app.tenancy, me, runCatching { UUID.fromString(outlet) }.getOrNull() ?: throw bad("Invalid id."), ip)
            LiveHub.Session(w.outletId, null, me.id)
        } else app.devices.device(this, ip).let { LiveHub.Session(it.outletId, it.id, null) }
    }

    // A website on another address than the API (no shared domain yet) cannot send its cookie on the live connection:
    // it gets a one-use, 30-second pass here, through its own address, and opens the connection with ?ticket=.
    post("/v1/live/ticket") {
        call.limited {
            val l = call.liveListener(call.ip())
            val ticket = Secrets.token(24)
            app.db.tx(Scope.SYSTEM) {
                update("INSERT INTO live_tickets(hash, outlet_id, device_id, account_id, expires_at) VALUES (?, ?, ?, ?, now() + interval '30 seconds')",
                    Secrets.sha256("live:$ticket"), l.outletId, l.deviceId, l.accountId)
            }
            LiveTicketRes(ticket).toJson()
        }
    }

    webSocket("/v1/live") {
        val ip = call.ip(app.trustProxy)
        val origin = call.request.header("Origin")?.trimEnd('/')?.lowercase()
        if (origin != null && !app.cfg.isOurWebsite(origin, call.request.header("Host"))) {
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "origin")); return@webSocket
        }
        val session = runCatching {
            val ticket = call.request.queryParameters["ticket"]
            if (ticket != null) {
                if (ticket.length !in 20..64) throw unauth("Bad pass.")
                // used once; the device or the sign-in must still be valid when the pass is used
                app.db.tx(Scope.SYSTEM) {
                    one("""DELETE FROM live_tickets t WHERE hash = ? AND expires_at > now()
                             AND (t.device_id IS NULL OR EXISTS (SELECT 1 FROM devices d WHERE d.id = t.device_id AND d.revoked_at IS NULL))
                             AND (t.account_id IS NULL OR EXISTS (SELECT 1 FROM sessions s WHERE s.account_id = t.account_id AND NOT s.revoked AND s.expires_at > now()))
                           RETURNING outlet_id, device_id, account_id""", Secrets.sha256("live:$ticket")) {
                        LiveHub.Session(it.getObject(1) as UUID, it.getObject(2) as UUID?, it.getObject(3) as UUID?)
                    }
                } ?: throw unauth("Bad pass.")
            } else call.liveListener(ip)
        }.getOrElse { close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "unauthorized")); return@webSocket }
        app.live.add(session)
        try {
            send(Frame.Text("""{"t":"hello","now":${System.currentTimeMillis()}}"""))
            val pump = launch { for (m in session.out) send(Frame.Text(m)) }
            for (f in incoming) if (f is Frame.Text && f.readText() == "ping") send(Frame.Text("""{"t":"pong","now":${System.currentTimeMillis()}}"""))
            pump.cancel()
        } finally {
            app.live.remove(session)
        }
    }

    // ================================================================ website: setup

    get("/v1/outlets/{id}/menu") { call.limited { S.setup.menu(call.webRead()).toJson() } }
    post("/v1/outlets/{id}/kitchens") { call.limited { val r = call.receiveJson<NameReq>(4096); IdRes(S.setup.saveKitchen(call.web(), r.id, r.name, r.sortOrder, r.active)).toJson() } }
    post("/v1/outlets/{id}/outlet-kitchens") {
        call.limited { val r = call.receiveJson<OutletKitchenReq>(4096); S.setup.setOutletKitchen(call.web(), r.kitchenId, r.printerId, r.printKot, r.showOnScreen) }
    }
    post("/v1/outlets/{id}/categories") {
        call.limited { val r = call.receiveJson<NameReq>(4096); IdRes(S.setup.saveCategory(call.web(), r.id, r.name, r.nameHi, r.kitchenId, r.sortOrder, r.active)).toJson() }
    }
    post("/v1/outlets/{id}/items") { call.limited { IdRes(S.setup.saveItem(call.web(), call.receiveJson<ItemIn>(8192))).toJson() } }
    post("/v1/outlets/{id}/items/{iid}/groups") { call.limited { S.setup.setItemGroups(call.web(), call.uuid("iid"), call.receiveJson<ItemGroupsReq>(8192).groupIds) } }
    post("/v1/outlets/{id}/items/{iid}/override") {
        call.limited {
            val r = call.receiveJson<ItemOverrideIn>(4096)
            if (r.itemId != call.uuid("iid")) throw bad("Item does not match.")
            S.setup.setOutletItem(call.web(), r)
        }
    }
    post("/v1/outlets/{id}/items/{iid}/available") { call.limited { S.setup.setAvailable(call.web(), call.uuid("iid"), call.receiveJson<AvailableReq>(1024).available) } }
    post("/v1/outlets/{id}/variants") { call.limited { IdRes(S.setup.saveVariant(call.web(), call.receiveJson<VariantIn>(4096))).toJson() } }
    post("/v1/outlets/{id}/variants/{vid}/override") {
        call.limited { val r = call.receiveJson<VariantOverrideReq>(4096); S.setup.setOutletVariant(call.web(), call.uuid("vid"), r.available, r.prices) }
    }
    post("/v1/outlets/{id}/addon-groups") { call.limited { IdRes(S.setup.saveAddonGroup(call.web(), call.receiveJson<AddonGroupIn>(4096))).toJson() } }
    post("/v1/outlets/{id}/addons") { call.limited { IdRes(S.setup.saveAddon(call.web(), call.receiveJson<AddonIn>(4096))).toJson() } }
    post("/v1/outlets/{id}/menu-import") {
        call.limited { val r = call.receiveJson<ImportReq>(2L * 1024 * 1024); S.setup.importMenu(call.web(), r.csv, r.apply).toJson() }
    }
    post("/v1/outlets/{id}/sample") { call.limited { val r = call.receiveJson<SampleReq>(1024); S.setup.seedSample(call.web(), r.withMenu, r.tables) } }

    get("/v1/outlets/{id}/printers") { call.limited { S.setup.printers(call.webRead()).toJson() } }
    post("/v1/outlets/{id}/printers") { call.limited { IdRes(S.setup.savePrinter(call.web(), call.receiveJson<PrinterIn>(4096))).toJson() } }
    post("/v1/outlets/{id}/printers/{pid}/test") { call.limited { IdRes(S.print.testPrint(call.web(), call.uuid("pid"))).toJson() } }
    get("/v1/outlets/{id}/print-problems") { call.limited { S.print.problems(call.webRead()).toJson() } }
    post("/v1/outlets/{id}/print/{jid}/retry") { call.limited { S.print.retry(call.web(), call.uuid("jid")) } }

    get("/v1/outlets/{id}/floor-setup") { call.limited { S.setup.floor(call.webRead()).let { FloorSetup(it.first, it.second) }.toJson() } }
    post("/v1/outlets/{id}/areas") { call.limited { val r = call.receiveJson<NameReq>(4096); IdRes(S.setup.saveArea(call.web(), r.id, r.name, r.sortOrder, r.active)).toJson() } }
    post("/v1/outlets/{id}/tables") { call.limited { IdRes(S.setup.saveTable(call.web(), call.receiveJson<TableIn>(4096))).toJson() } }
    post("/v1/outlets/{id}/tables/bulk") {
        call.limited { val r = call.receiveJson<TablesReq>(4096); CountRes(S.setup.addTables(call.web(), r.areaId, r.prefix, r.from, r.count)).toJson() }
    }
    get("/v1/outlets/{id}/riders") { call.limited { S.setup.riders(call.webRead()).toJson() } }
    post("/v1/outlets/{id}/riders") { call.limited { val r = call.receiveJson<RiderReq>(4096); IdRes(S.setup.saveRider(call.web(), r.id, r.name, r.phone, r.active)).toJson() } }

    // ================================================================ website: live views, customers, money

    // ---- Zomato / Swiggy (Integrations on the website)
    // ---- SMS / WhatsApp messages (owner, manager)
    get("/v1/outlets/{id}/messages/setup") { call.limited { app.messages.setup(call.webRead()).toJson() } }
    post("/v1/outlets/{id}/messages/connection") { call.limited { app.messages.saveConnection(call.web(), call.receiveJson<MsgConnectionReq>(32 * 1024)) } }
    post("/v1/outlets/{id}/messages/check") { call.limited { app.messages.check(call.web(), call.receiveJson<MsgCheckReq>(1024)).toJson() } }
    post("/v1/outlets/{id}/messages/event") { call.limited { app.messages.saveEvent(call.web(), call.receiveJson<MsgEventReq>(2048)) } }
    post("/v1/outlets/{id}/messages/template") { call.limited { app.messages.saveTemplate(call.web(), call.receiveJson<MsgTemplateDto>(8192)) } }
    get("/v1/outlets/{id}/messages/log") {
        call.limited { app.messages.messageLog(call.webRead(), call.request.queryParameters["status"], call.request.queryParameters["before"]?.toLongOrNull()).toJson() }
    }
    post("/v1/outlets/{id}/messages/{mid}/resend") { call.limited { app.messages.resend(call.web(), call.parameters["mid"]?.toLongOrNull() ?: throw notFound()) } }
    post("/v1/outlets/{id}/messages/inbound-token") { call.limited { app.messages.newInboundToken(call.web()).toJson() } }

    // ---- Zomato / Swiggy payouts: cycles, rate cards, recorded payouts (level 1) and the payout file check (level 2, add-on)
    get("/v1/outlets/{id}/payouts/setup") { call.limited { S.settlements.setup(call.webRead()).toJson() } }
    post("/v1/outlets/{id}/payouts/cycle") { call.limited { S.settlements.saveCycle(call.web(), call.receiveJson(4096)) } }
    post("/v1/outlets/{id}/payouts/rate-cards") { call.limited { IdRes(S.settlements.saveRateCard(call.web(), call.receiveJson(4096))).toJson() } }
    delete("/v1/outlets/{id}/payouts/rate-cards/{rid}") { call.limited { S.settlements.deleteRateCard(call.web(), call.uuid("rid")) } }
    get("/v1/outlets/{id}/payouts/cycles") {
        call.limited { S.settlements.cycles(call.webRead(), call.request.queryParameters["platform"].orEmpty(), call.request.queryParameters["weeks"]?.toIntOrNull() ?: 8).toJson() }
    }
    get("/v1/outlets/{id}/payouts/cycle-orders") {
        call.limited { S.settlements.cycleOrders(call.webRead(), call.request.queryParameters["platform"].orEmpty(), call.request.queryParameters["start"].orEmpty()).toJson() }
    }
    get("/v1/outlets/{id}/payouts") { call.limited { S.settlements.payouts(call.webRead(), call.request.queryParameters["platform"]).toJson() } }
    post("/v1/outlets/{id}/payouts") { call.limited { IdRes(S.settlements.record(call.web(), call.receiveJson(8192))).toJson() } }
    post("/v1/outlets/{id}/payouts/{pid}/void") { call.limited { S.settlements.void(call.web(), call.uuid("pid"), call.receiveJson<ReasonReq>(4096).reason) } }
    // the payout file is the raw request body
    post("/v1/outlets/{id}/payout-files") {
        call.limited {
            app.recon.upload(call.web(), call.request.queryParameters["platform"].orEmpty(), call.request.queryParameters["name"].orEmpty(), call.bodyBytes(Recon.MAX_BYTES)).toJson()
        }
    }
    get("/v1/outlets/{id}/payout-files") { call.limited { app.recon.files(call.webRead()).toJson() } }
    get("/v1/outlets/{id}/payout-files/{fid}") { call.limited { app.recon.detail(call.webRead(), call.fileId()).toJson() } }
    get("/v1/outlets/{id}/payout-files/{fid}/export") { call.limited { app.recon.export(call.webRead(), call.fileId()) } }
    post("/v1/outlets/{id}/payout-files/{fid}/rerun") { call.limited { app.recon.rerun(call.web(), call.fileId()).toJson() } }
    delete("/v1/outlets/{id}/payout-files/{fid}") { call.limited { app.recon.delete(call.web(), call.fileId()) } }
    post("/v1/outlets/{id}/recon-issues/{iid}") {
        call.limited { app.recon.updateIssue(call.web(), call.parameters["iid"]?.toLongOrNull() ?: throw notFound(), call.receiveJson(4096)) }
    }

    get("/v1/outlets/{id}/online") { call.limited { app.online.board(call.webRead()).toJson() } }
    get("/v1/outlets/{id}/online/orders") { call.limited { val (f, t) = call.range(); app.online.history(call.webRead(), f, t).toJson() } }
    get("/v1/outlets/{id}/online/orders/{aid}") { call.limited { app.online.detail(call.webRead(), call.aggId()).toJson() } }
    post("/v1/outlets/{id}/online/orders/{aid}/action") {
        call.limited { val w = call.web(); app.online.act(w, w.outletId, call.aggId(), call.receiveJson<AggActionReq>(8192)).toJson() }
    }
    get("/v1/outlets/{id}/online/channel") { call.limited { app.online.channel(call.webRead())?.toJson() ?: "null" } }
    post("/v1/outlets/{id}/online/channel") { call.limited { app.online.saveChannel(call.web(), call.receiveJson<ChannelReq>(8192)).toJson() } }
    post("/v1/outlets/{id}/online/check") { call.limited { app.online.check(call.web()).toJson() } }
    post("/v1/outlets/{id}/online/store") { call.limited { app.online.toggleStore(call.web(), call.receiveJson<StoreToggleReq>(4096)) } }
    post("/v1/outlets/{id}/online/menu-push") { call.limited { IdCount(app.online.pushMenu(call.web())).toJson() } }
    // test servers only (404 in production): pretend orders from the Test integrator
    post("/v1/outlets/{id}/online/test-order") { call.limited { TestOrderRes(app.online.testOrder(call.web(), call.receiveJson<TestOrderReq>(1024).platform)).toJson() } }
    post("/v1/outlets/{id}/online/orders/{aid}/test-update") { call.limited { app.online.testUpdate(call.web(), call.aggId(), call.receiveJson<TestUpdateReq>(1024).state) } }
    get("/v1/outlets/{id}/online/calls") { call.limited { app.online.calls(call.webRead()).toJson() } }
    post("/v1/outlets/{id}/online/calls/{cid}/retry") {
        call.limited { app.online.retryCall(call.web(), call.parameters["cid"]?.toLongOrNull() ?: throw notFound()) }
    }

    get("/v1/outlets/{id}/floor") { call.limited { S.screens.floor(call.webRead()).toJson() } }
    get("/v1/outlets/{id}/orders/{oid}") { call.limited { S.screens.order(call.webRead(), call.uuid("oid")).toJson() } }
    get("/v1/outlets/{id}/bills") {
        call.limited {
            val (from, to) = call.range()
            S.screens.bills(call.webRead(), from, to, call.request.queryParameters["status"], call.request.queryParameters["q"]).toJson()
        }
    }
    get("/v1/outlets/{id}/bills/{bid}") { call.limited { S.screens.bill(call.webRead(), call.uuid("bid")).toJson() } }
    get("/v1/outlets/{id}/day") {
        call.limited {
            val w = call.webRead()
            val cur = S.day.current(w.scope, w.outletId)
            DayRes(cur, cur?.let { S.day.summary(w.scope, w.outletId, it.id) }, S.day.pendingDevices(w.scope, w.outletId)).toJson()
        }
    }

    get("/v1/outlets/{id}/customers") { call.limited { S.customers.search(call.webRead(), call.request.queryParameters["q"].orEmpty(), 200).toJson() } }
    get("/v1/outlets/{id}/customers/dues") { call.limited { S.customers.withDues(call.webRead()).toJson() } }
    get("/v1/outlets/{id}/customers/{cid}") { call.limited { S.customers.get(call.webRead(), call.uuid("cid")).toJson() } }
    get("/v1/outlets/{id}/customers/{cid}/ledger") {
        call.limited { val (from, to) = call.range(); S.customers.ledger(call.webRead(), call.uuid("cid"), from, to).let { LedgerRes(it.first, it.second) }.toJson() }
    }
    post("/v1/outlets/{id}/customers") { call.limited { IdRes(S.customers.save(call.web(), call.receiveJson<CustomerIn>(8192))).toJson() } }
    post("/v1/outlets/{id}/customers/import") { call.limited { S.customers.importCsv(call.web(), call.receiveJson<ImportReq>(2L * 1024 * 1024).csv).toJson() } }
    post("/v1/outlets/{id}/customers/{cid}/receive") {
        call.limited { val r = call.receiveJson<MoneyReq>(4096); S.customers.receive(call.web(), call.uuid("cid"), r.amount, r.mode, r.reference, r.note, r.requestId).toJson() }
    }
    post("/v1/outlets/{id}/customers/{cid}/topup") {
        call.limited { val r = call.receiveJson<MoneyReq>(4096); S.customers.topUp(call.web(), call.uuid("cid"), r.amount, r.mode, r.requestId, r.note).toJson() }
    }

    get("/v1/outlets/{id}/expense-heads") { call.limited { S.expenses.heads(call.webRead(), includeInactive = true).toJson() } }
    post("/v1/outlets/{id}/expense-heads") { call.limited { val r = call.receiveJson<NameReq>(4096); IdRes(S.expenses.saveHead(call.web(), r.id, r.name, r.active)).toJson() } }
    get("/v1/outlets/{id}/expenses") {
        call.limited { val (from, to) = call.range(); S.expenses.list(call.webRead(), from, to, call.request.queryParameters["deleted"] == "1").toJson() }
    }
    post("/v1/outlets/{id}/expenses") {
        call.limited { val r = call.receiveJson<ExpenseReq>(8192); IdRes(S.expenses.create(call.web(), r.expense, r.requestId).first).toJson() }
    }
    put("/v1/outlets/{id}/expenses/{vid}") { call.limited { val r = call.receiveJson<ExpenseReq>(8192); S.expenses.update(call.web(), call.uuid("vid"), r.expense) } }
    delete("/v1/outlets/{id}/expenses/{vid}") { call.limited { S.expenses.delete(call.web(), call.uuid("vid")) } }
    post("/v1/outlets/{id}/expenses/{vid}/print") { call.limited { S.expenses.print(call.web(), call.uuid("vid")) } }

    get("/v1/outlets/{id}/stock") { call.limited { S.stock.current(call.webRead()).toJson() } }
    get("/v1/outlets/{id}/stock/{iid}") { call.limited { S.stock.history(call.webRead(), call.uuid("iid")).toJson() } }
    post("/v1/outlets/{id}/stock") { call.limited { val r = call.receiveJson<StockReq>(4096); S.stock.adjust(call.web(), r.itemId, r.qty, r.type, r.reason) } }

    // ================================================================ dashboard and reports

    fun ApplicationCall.reportType(): ReportType =
        runCatching { ReportType.valueOf(parameters["type"].orEmpty()) }.getOrNull() ?: throw notFound("Unknown report.")

    /** The outlets a website report covers: `outlets=all` (default) or a list, each one the caller may read. */
    suspend fun ApplicationCall.reportOutlets(): Pair<Me, List<UUID>> {
        val me = app.auth.me(this)
        val (role, ids) = app.db.tx(me.webScope) { with(app.tenancy) { visibleOutlets(me, uuid("bid")) } }
        if (role != Roles.SUPPORT && !Who.webHas(role, Perm.VIEW_REPORTS)) throw denied("Your role cannot see reports.")
        val want = request.queryParameters["outlets"].orEmpty().trim()
        val chosen = if (want.isEmpty() || want == "all") ids
            else want.split(',').map { runCatching { UUID.fromString(it.trim()) }.getOrNull() ?: throw bad("Unknown outlet.") }.distinct()
                .onEach { if (it !in ids) throw notFound("Outlet not found.") }
        if (chosen.isEmpty()) throw notFound("No outlets yet.")
        if (chosen.size > 100) throw bad("Choose at most 100 outlets.")
        return me to chosen
    }

    suspend fun ApplicationCall.respondReport(t: ReportTable): Any = when (request.queryParameters["format"]) {
        null, "", "json" -> t.toJson()
        "csv" -> Raw("\uFEFF" + S.reports.csv(t), io.ktor.http.ContentType.Text.CSV.withCharset(Charsets.UTF_8), "${t.type.lowercase()}.csv")
        "xlsx" -> RawBytes(Xlsx.report(t), io.ktor.http.ContentType("application", "vnd.openxmlformats-officedocument.spreadsheetml.sheet"), "${t.type.lowercase()}.xlsx")
        else -> throw bad("Unknown format.")
    }

    get("/v1/reports/catalog") { call.limited { ReportCatalog.all().toJson() } }

    // the counter: the day's dashboard (managers) and the cashier's few reports for this outlet
    get("/v1/pos/dashboard") {
        call.limited {
            val w = call.staff(); w.requireRead(Perm.VIEW_REPORTS)
            S.dashboards.forDay(w.scope, w.outletId, call.request.queryParameters["period"]).toJson()
        }
    }
    get("/v1/pos/reports/{type}") {
        call.limited {
            val w = call.staff(); val type = call.reportType()
            if (!w.has(Perm.VIEW_REPORTS) && !(type.cashier && (w.has(Perm.BILL_AND_PAY) || w.has(Perm.MANAGE_DAY))))
                throw denied("${Perm.VIEW_REPORTS.label.en}: your role cannot see this report.")
            val (from, to) = call.range()
            S.reports.run(w.scope, type, listOf(w.outletId), from.toEpochMilli(), to.toEpochMilli()).toJson()
        }
    }

    // the website: one outlet's day, or a date range over the business's outlets
    get("/v1/outlets/{id}/dashboard") {
        call.limited {
            val w = call.webRead(); w.requireRead(Perm.VIEW_REPORTS)
            S.dashboards.forDay(w.scope, w.outletId, call.request.queryParameters["period"]).toJson()
        }
    }
    get("/v1/businesses/{bid}/dashboard") {
        call.limited {
            val (me, outlets) = call.reportOutlets(); val (from, to) = call.range()
            S.dashboards.forRange(me.webScope, outlets, from.toEpochMilli(), to.toEpochMilli()).toJson()
        }
    }
    get("/v1/businesses/{bid}/reports/{type}") {
        call.limited {
            val type = call.reportType(); val (me, outlets) = call.reportOutlets(); val (from, to) = call.range()
            call.respondReport(S.reports.run(me.webScope, type, outlets, from.toEpochMilli(), to.toEpochMilli()))
        }
    }
}

/** The POS services, wired together: their follow-ups write print jobs and live pings. */
class PosServices(db: Db, devices: Devices, messages: Messages? = null, publicUrl: String = "") {
    val print = com.tellex.cloud.pos.PrintJobs(db)
    lateinit var day: com.tellex.cloud.pos.Day
        private set
    val events: com.tellex.cloud.pos.PosEvents = com.tellex.cloud.pos.CloudEvents(print) { day }.let { printing ->
        if (messages == null) printing else AllEvents(printing, MessageEvents(messages, publicUrl) { day })
    }
    val orders = com.tellex.cloud.pos.Orders(db, devices, events)
    val billing = com.tellex.cloud.pos.Billing(db, devices, events)
    val customers = com.tellex.cloud.pos.Customers(db, devices, events)
    val expenses = com.tellex.cloud.pos.Expenses(db, devices, events)
    val stock = com.tellex.cloud.pos.Stock(db, devices, events)
    val setup = com.tellex.cloud.pos.Setup(db, devices, events)
    val screens = com.tellex.cloud.pos.Screens(db, print)
    val offline = com.tellex.cloud.pos.OfflineBills(db, screens, events)
    init { day = com.tellex.cloud.pos.Day(db, events) }
    val dashboards = com.tellex.cloud.pos.Dashboards(db, day)
    val reports = com.tellex.cloud.pos.ReportBuilder(db)
    val settlements = com.tellex.cloud.pos.Settlements(db, devices)
}


@Serializable class LiveTicketRes(val ticket: String)
@Serializable class TestOrderReq(val platform: String)
@Serializable class TestUpdateReq(val state: String)
@Serializable class TestOrderRes(val id: Long)
