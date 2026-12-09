@file:UseSerializers(UuidSerializer::class, InstantMillisSerializer::class)

package com.tellex.cloud

import com.tellex.cloud.pos.AddonGroupIn
import com.tellex.cloud.pos.AddonIn
import com.tellex.cloud.pos.Choice
import com.tellex.cloud.pos.CustomerIn
import com.tellex.cloud.pos.ExpenseIn
import com.tellex.cloud.pos.ItemIn
import com.tellex.cloud.pos.ItemOverrideIn
import com.tellex.cloud.pos.Line
import com.tellex.cloud.pos.PayIn
import com.tellex.cloud.pos.PriceOverride
import com.tellex.cloud.pos.PrinterIn
import com.tellex.cloud.pos.TableIn
import com.tellex.cloud.pos.VariantIn
import com.tellex.cloud.pos.Who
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

// ---------------------------------------------------------------- requests

@Serializable data class DiscountIn(val kind: String, val value: Long) {
    fun toCore(): Discount = when (kind) {
        "PERCENT" -> Discount.Percent(value.toInt().also { if (value !in 0..10_000) throw bad("Enter a valid discount.") })
        "FLAT" -> Discount.Flat(value)
        else -> throw bad("Unknown discount.")
    }
}
@Serializable data class LineIn(val itemId: UUID, val qty: Int, val note: String = "", val variantId: UUID? = null, val addonIds: List<UUID> = emptyList())
@Serializable data class SubmitReq(
    val type: String, val tableId: UUID? = null, val orderId: UUID? = null, val lines: List<LineIn>, val requestId: String,
    val nc: Boolean = false, val ncReason: String = "", val approval: String? = null,
)
@Serializable data class SubmitRes(val orderId: UUID, val kotIds: List<UUID>, val repeated: Boolean)
@Serializable data class ReasonReq(val reason: String = "", val approval: String? = null, val version: Int? = null, val delete: Boolean = false, val qty: Int = 1)
@Serializable data class MoveReq(val tableId: UUID, val itemIds: List<UUID> = emptyList(), val approval: String? = null)
@Serializable data class InfoReq(
    val customerName: String = "", val customerPhone: String = "", val address: String = "", val riderId: UUID? = null, val platformRef: String = "",
    val guests: Int = 0, val customerId: UUID? = null, val version: Int? = null,
)
@Serializable data class KitchenStatusReq(val status: String)
@Serializable data class PreviewReq(val orderIds: List<UUID>, val discount: DiscountIn? = null)
@Serializable data class PreviewRes(
    val orderIds: List<UUID>, val lines: List<BillLine>, val charges: List<ChargeLine>, val itemsGross: Long, val chargesGross: Long, val discount: Long,
    val taxable: Long, val cgst: Long, val sgst: Long, val igst: Long, val roundOff: Long, val total: Long, val ncValue: Long, val unsentCount: Int,
)
@Serializable data class PayReq(val mode: String, val amount: Long, val reference: String = "", val customerId: UUID? = null)
@Serializable data class CreateBillReq(
    val orderIds: List<UUID>, val discount: DiscountIn? = null, val discountReason: String = "", val approval: String? = null, val print: Boolean = true,
    val versions: Map<String, Int> = emptyMap(),
)
@Serializable data class SettleReq(val payments: List<PayReq>, val requestId: String, val approval: String? = null)
@Serializable data class QuickBillReq(
    val orderIds: List<UUID>, val discount: DiscountIn? = null, val discountReason: String = "", val payments: List<PayReq>, val requestId: String,
    val discountApproval: String? = null, val creditApproval: String? = null, val versions: Map<String, Int> = emptyMap(),
)
@Serializable data class VoidReq(val reason: String, val reopen: Boolean = false, val approval: String? = null)
@Serializable data class IdRes(val id: UUID)
@Serializable data class DayOpenReq(val openingCash: Long)
@Serializable data class DayCloseReq(val countedCash: Long, val note: String = "")
@Serializable data class DayRes(val current: com.tellex.cloud.pos.WorkPeriod?, val summary: com.tellex.cloud.pos.DaySummary?)
@Serializable data class FindCustomerReq(val name: String, val phone: String, val address: String = "", val consent: Boolean = false)
@Serializable data class MoneyReq(val amount: Long, val mode: String, val reference: String = "", val note: String = "", val requestId: String? = null)
@Serializable data class ImportReq(val csv: String, val apply: Boolean = true)
@Serializable data class AvailableReq(val available: Boolean)
@Serializable data class StockReq(val itemId: UUID, val qty: Long, val type: String, val reason: String = "")
@Serializable data class DoneReq(val ok: Boolean, val error: String = "")
@Serializable data class NameReq(val id: UUID? = null, val name: String, val nameHi: String = "", val kitchenId: UUID? = null, val sortOrder: Int = 0, val active: Boolean = true)
@Serializable data class OutletKitchenReq(val kitchenId: UUID, val printerId: UUID? = null, val printKot: Boolean = true, val showOnScreen: Boolean = true)
@Serializable data class ItemGroupsReq(val groupIds: List<UUID>)
@Serializable data class VariantOverrideReq(val available: Boolean = true, val prices: PriceOverride = PriceOverride())
@Serializable data class TablesReq(val areaId: UUID, val prefix: String, val from: Int = 1, val count: Int)
@Serializable data class RiderReq(val id: UUID? = null, val name: String, val phone: String = "", val active: Boolean = true)
@Serializable data class SampleReq(val withMenu: Boolean = true, val tables: Int = 10)
@Serializable data class ExpenseReq(val expense: ExpenseIn, val requestId: String? = null, val approval: String? = null)
@Serializable data class CountRes(val count: Int)
@Serializable data class FloorSetup(val areas: List<com.tellex.cloud.pos.AreaRow>, val tables: List<com.tellex.cloud.pos.TableRow>)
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
            DayRes(cur, cur?.let { S.day.summary(w.scope, w.outletId, it.id) }).toJson()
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

    get("/v1/pos/print/problems") { call.limited { S.print.problems(call.staff()).toJson() } }
    post("/v1/pos/print/{jid}/retry") { call.limited { S.print.retry(call.staff(), call.uuid("jid")) } }
    post("/v1/pos/print/{jid}/cancel") { call.limited { S.print.cancel(call.staff(), call.uuid("jid")) } }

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
    post("/v1/print/{jid}/done") {
        call.limited { val r = call.receiveJson<DoneReq>(2048); S.print.done(app.devices.device(call, call.ip()), call.uuid("jid"), r.ok, r.error) }
    }

    // ================================================================ live pings (devices and website)

    webSocket("/v1/live") {
        val ip = call.ip(app.trustProxy)
        val origin = call.request.header("Origin")?.trimEnd('/')?.lowercase()
        if (origin != null && origin !in app.cfg.allowedOrigins && origin.substringAfter("://") != call.request.header("Host")?.lowercase()) {
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "origin")); return@webSocket
        }
        val session = runCatching {
            val outlet = call.request.queryParameters["outlet"]
            if (outlet != null) {
                val me = app.auth.me(call)
                val w = Who.webReader(app.db, app.tenancy, me, runCatching { UUID.fromString(outlet) }.getOrNull() ?: throw bad("Invalid id."), ip)
                LiveHub.Session(w.outletId, null, me.id)
            } else app.devices.device(call, ip).let { LiveHub.Session(it.outletId, it.id, null) }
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
            DayRes(cur, cur?.let { S.day.summary(w.scope, w.outletId, it.id) }).toJson()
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
}

/** The POS services, wired together: their follow-ups write print jobs and live pings. */
class PosServices(db: Db, devices: Devices) {
    val print = com.tellex.cloud.pos.PrintJobs(db)
    lateinit var day: com.tellex.cloud.pos.Day
        private set
    val events = com.tellex.cloud.pos.CloudEvents(print) { day }
    val orders = com.tellex.cloud.pos.Orders(db, devices, events)
    val billing = com.tellex.cloud.pos.Billing(db, devices, events)
    val customers = com.tellex.cloud.pos.Customers(db, devices, events)
    val expenses = com.tellex.cloud.pos.Expenses(db, devices, events)
    val stock = com.tellex.cloud.pos.Stock(db, devices, events)
    val setup = com.tellex.cloud.pos.Setup(db, devices, events)
    val screens = com.tellex.cloud.pos.Screens(db, print)
    init { day = com.tellex.cloud.pos.Day(db, events) }
}

