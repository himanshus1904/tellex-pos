package com.tellex.pos.sync.server

import android.util.Log
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.tellex.pos.BuildConfig
import com.tellex.pos.core.Discount
import com.tellex.pos.core.L
import com.tellex.pos.core.PosError
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.BillStatus
import com.tellex.pos.data.db.ItemStatus
import com.tellex.pos.data.db.KitchenStatus
import com.tellex.pos.data.db.OrderStatus
import com.tellex.pos.data.db.OrderType
import com.tellex.pos.data.db.addonsText
import com.tellex.pos.data.db.fullName
import com.tellex.pos.data.db.PairedDevice
import com.tellex.pos.data.db.PayMode
import com.tellex.pos.data.db.PosOrder
import com.tellex.pos.data.db.User
import com.tellex.pos.data.repo.AuthRepository
import com.tellex.pos.data.repo.BillingRepository
import com.tellex.pos.data.repo.DayRepository
import com.tellex.pos.data.repo.LicenseRepository
import com.tellex.pos.data.repo.OrderRepository
import com.tellex.pos.domain.ActorElement
import com.tellex.pos.core.Perm
import com.tellex.pos.core.Permissions
import com.tellex.pos.domain.Session
import com.tellex.pos.core.label
import com.tellex.pos.domain.model.PayInput
import com.tellex.pos.print.DocFactory
import com.tellex.pos.ui.license.licenseHeadline
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

class ApiRequest(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val body: String,
    val ip: String,
    val device: PairedDevice?,
    val staff: User?,
    val sessionToken: String?,
)

/** [sessionToken] is set by login so the waiter envelope can give it to the phone (browsers get the cookie). */
class ApiResponse(val status: Int, val body: String, val cookies: List<String> = emptyList(), val sessionToken: String? = null)

private class ApiFail(val status: Int, val msg: L, val code: String) : Exception(msg.en)

/**
 * The whole LAN API in one place, independent of the HTTP library: the browser glue (LanServer) and the
 * encrypted waiter envelope both call [handle]. Every call runs as an [ActorElement], so repositories
 * see the remote staff member (or nobody) — never whoever happens to be logged in on the main device.
 */
@Singleton
class ApiRouter @Inject constructor(
    private val db: AppDatabase,
    private val deviceAuth: DeviceAuth,
    private val auth: AuthRepository,
    private val orders: OrderRepository,
    private val billing: BillingRepository,
    private val day: DayRepository,
    private val license: LicenseRepository,
    private val session: Session,
    private val online: com.tellex.pos.data.repo.OnlineOrderRepository,
    private val lanPrefs: com.tellex.pos.sync.LanPrefs,
    private val dashboards: com.tellex.pos.data.repo.DashboardRepository,
) {
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    private inline fun <reified T> ok(v: T) = ApiResponse(200, json.encodeToString(v))
    private inline fun <reified T> body(r: ApiRequest): T = json.decodeFromString(r.body.ifBlank { "{}" })
    private fun err(status: Int, msg: L, code: String = "", extra: (ErrorBody) -> ErrorBody = { it }) =
        ApiResponse(status, json.encodeToString(extra(ErrorBody(Msg(msg.en, msg.hi), code))))

    private val needPair = L("This device is not connected to the main device yet.", "यह डिवाइस अभी मुख्य डिवाइस से नहीं जुड़ा है।")
    private val needLogin = L("Please log in with your PIN.", "कृपया अपने PIN से लॉग इन करें।")

    suspend fun handle(r: ApiRequest): ApiResponse = try {
        withContext(Dispatchers.IO + ActorElement(r.staff, r.device?.name ?: "LAN ${r.ip}")) { route(r) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: ApiFail) {
        err(e.status, e.msg, e.code)
    } catch (e: PosError) {
        err(400, e.msg)
    } catch (e: SerializationException) {
        err(400, L("Bad request.", "गलत अनुरोध।"))
    } catch (e: IllegalArgumentException) {
        err(400, L("Bad request.", "गलत अनुरोध।"))
    } catch (e: Exception) {
        Log.e("Tellex", "LAN ${r.method} ${r.path}", e)
        err(500, L("Something went wrong on the main device. Please try again.", "मुख्य डिवाइस पर कुछ गड़बड़ हुई। दोबारा कोशिश करें।"))
    }

    private fun device(r: ApiRequest) = r.device ?: throw ApiFail(401, needPair, "PAIR")
    private fun staff(r: ApiRequest): User { device(r); return r.staff ?: throw ApiFail(401, needLogin, "LOGIN") }
    private fun staff(r: ApiRequest, perm: Perm): User {
        val u = staff(r)
        if (!Permissions.has(u.role, perm, session.ownerOnlyVoid))
            throw ApiFail(403, L("You are not allowed to: ${perm.label.en}", "आपको इसकी अनुमति नहीं है: ${perm.label.hi}"), "FORBIDDEN")
        return u
    }
    private fun idParam(r: ApiRequest, name: String = "id") = r.query[name]?.toLongOrNull() ?: throw IllegalArgumentException(name)

    private suspend fun route(r: ApiRequest): ApiResponse = when ("${r.method} ${r.path}") {
        "GET /api/hello" -> ok(hello(r.device, r.staff))
        "POST /api/pair" -> {
            val req = body<PairReq>(r)
            val (d, token) = deviceAuth.pairBrowser(req.code, req.name, r.ip)
            ApiResponse(200, json.encodeToString(hello(d, null)), listOf(LanServer.cookie(LanServer.DEVICE_COOKIE, token, 400L * 86_400)))
        }
        "POST /api/w/pair" -> {
            val req = body<WaiterPairReq>(r)
            val res = deviceAuth.pairWaiter(req.name, req.pub, req.proof, r.ip)
            ok(WaiterPairRes(res.deviceId, res.serverPublic, res.proof, db.settings().profile()?.name.orEmpty()))
        }
        "GET /api/staff" -> { device(r); ok(db.users().activeFlow().first().map { userDto(it) }) }
        "POST /api/login" -> login(r)
        "POST /api/logout" -> { deviceAuth.logout(r.sessionToken); ApiResponse(200, json.encodeToString(OkDto()), listOf(LanServer.cookie(LanServer.SESSION_COOKIE, "", 0))) }

        // ----- read-only views for any paired screen -----
        "GET /api/menu" -> { device(r); ok(menu()) }
        "GET /api/floor" -> { device(r); ok(floor()) }
        "GET /api/kitchen" -> { device(r); ok(kitchen()) }
        "POST /api/kitchen/status" -> {
            device(r)
            val req = body<KitchenStatusReq>(r)
            orders.setKitchenStatus(req.kotId, KitchenStatus.valueOf(req.status))
            ok(OkDto())
        }

        // ----- staff actions -----
        "GET /api/order" -> { staff(r); ok(order(idParam(r))) }
        "POST /api/order/submit" -> {
            staff(r)
            val req = body<SubmitReq>(r)
            val type = OrderType.valueOf(req.type)
            val res = orders.submitOrderItems(type, req.tableId, req.orderId, req.lines.map { OrderRepository.SubmitLine(it.menuItemId, it.qty, it.note, OrderRepository.Choice(it.variantId, it.addonIds)) }, req.requestId)
            if (!res.repeated && (req.customerName.isNotBlank() || req.customerPhone.isNotBlank() || req.platformRef.isNotBlank())) {
                orders.order(res.orderId)?.let { o ->
                    orders.updateInfo(o.id, req.customerName.ifBlank { o.customerName }, req.customerPhone.ifBlank { o.customerPhone }, o.deliveryAddress, o.deliveryPersonId,
                        req.platformRef.ifBlank { o.platformRef }, o.guests, o.customerId)
                }
            }
            ok(SubmitRes(res.orderId, res.kotIds, res.repeated))
        }
        "POST /api/order/request-bill" -> { staff(r); orders.requestBill(body<IdReq>(r).id); ok(OkDto()) }
        "POST /api/order/cancel-item" -> {
            staff(r)
            val req = body<CancelItemReq>(r)
            orders.cancelSentItem(req.orderItemId, req.qty, req.reason, req.approval)
            ok(OkDto())
        }
        "GET /api/approvers" -> { staff(r); ok(auth.approvers(Perm.valueOf(r.query["perm"].orEmpty())).map { userDto(it) }) }
        "POST /api/approve" -> {
            staff(r)
            val req = body<ApproveReq>(r)
            deviceAuth.checkIp(r.ip)
            ok(TokenRes(auth.approve(req.userId, req.pin, Perm.valueOf(req.perm))))
        }
        "POST /api/bill/preview" -> { staff(r, Perm.BILL_AND_PAY); val req = body<PreviewReq>(r); ok(preview(req.orderIds, discount(req.discount))) }
        "POST /api/bill/pay" -> {
            staff(r, Perm.BILL_AND_PAY)
            val req = body<PayReq>(r)
            val id = billing.billAndSettle(req.orderIds, discount(req.discount), req.reason, payments(req.payments), req.requestId, req.discountApproval, null)
            val b = billing.bill(id)!!
            ok(PayRes(b.id, b.billLabel, b.total))
        }
        "POST /api/bill/settle" -> {
            staff(r, Perm.BILL_AND_PAY)
            val req = body<SettleReq>(r)
            billing.settle(req.billId, payments(req.payments), req.requestId)
            ok(OkDto())
        }
        "POST /api/bill/reprint" -> { staff(r, Perm.BILL_AND_PAY); billing.reprint(body<IdReq>(r).id); ok(OkDto()) }
        "GET /api/bills" -> { staff(r, Perm.BILL_AND_PAY); ok(bills(r.query["day"] ?: "today", r.query["q"].orEmpty())) }
        "GET /api/bill" -> { staff(r, Perm.BILL_AND_PAY); ok(bill(idParam(r))) }
        "GET /api/dashboard" -> { staff(r, Perm.VIEW_REPORTS); ok(dashboards.build(r.query["period"]?.take(40))) }
        "POST /api/dashboard/print" -> {
            staff(r, Perm.VIEW_REPORTS)
            val wp = db.workPeriods().current() ?: throw PosError(L("No day is open.", "कोई दिन खुला नहीं है।"))
            day.printX(wp); ok(OkDto())
        }
        // Zomato / Swiggy orders: every screen rings and can act (same permissions as on the tablet)
        "GET /api/online" -> {
            device(r)  // read-only: the counter display rings too; acting needs a staff login
            ok(online.recentNow().map { o -> val d = online.dto(o)
                OnlineDto(o.id, o.platform, o.externalId, o.state, o.total, o.receivedAt, o.acceptBy, o.actedBy, o.issue, d.customerName, d.note,
                    d.items.map { i -> "${i.qty} × ${i.name}" + if (i.options.isNotEmpty()) " (" + i.options.joinToString { it.name } + ")" else "" }) })
        }
        "POST /api/online/accept" -> { staff(r, Perm.ACCEPT_ONLINE_ORDER); val q = body<OnlineActReq>(r); online.accept(q.id, q.prepMinutes); ok(OkDto()) }
        "POST /api/online/reject" -> { staff(r); val q = body<OnlineActReq>(r); online.reject(q.id, q.reason, q.approval); ok(OkDto()) }
        "POST /api/online/ready" -> { staff(r, Perm.ACCEPT_ONLINE_ORDER); online.ready(body<OnlineActReq>(r).id); ok(OkDto()) }
        else -> err(404, L("Not found.", "नहीं मिला।"), "NOT_FOUND")
    }

    // ------------------------------------------------------------------

    private fun userDto(u: User) = UserDto(u.id, u.name, u.role.name, u.role.label().let { Msg(it.en, it.hi) })

    private suspend fun hello(d: PairedDevice?, u: User?): HelloDto {
        val st = license.current()
        val head = licenseHeadline(st)
        val pos = db.settings().pos()
        val profile = db.settings().profile()
        return HelloDto(
            version = BuildConfig.VERSION_NAME, restaurant = profile?.name.orEmpty(), paired = d != null, deviceName = d?.name.orEmpty(),
            user = u?.let { userDto(it) }, perms = u?.let { usr -> Perm.entries.filter { Permissions.has(usr.role, it, session.ownerOnlyVoid) }.map { it.name } }.orEmpty(),
            dayOpen = db.workPeriods().current() != null,
            license = LicenseDto(st.canSell, Msg(head.en, head.hi), st.needsAttention, st.urgent),
            idleMinutes = pos?.idleLockMinutes ?: 10, maxDiscountBps = pos?.cashierMaxDiscountBps ?: 0, upi = profile?.upiId?.isNotBlank() == true,
            box = lanPrefs.boxId,
            ai = db.sync().state()?.let { it.enabled && "AI" in it.addons.split(',') } == true,
        )
    }

    private suspend fun login(r: ApiRequest): ApiResponse {
        val d = device(r)
        val req = body<LoginReq>(r)
        if (req.pin.length !in 4..8 || !req.pin.all(Char::isDigit)) return err(400, L("Enter your PIN.", "अपना PIN डालें।"))
        return when (val out = deviceAuth.login(d, req.userId, req.pin)) {
            is DeviceAuth.LoginOutcome.Ok -> ApiResponse(200, json.encodeToString(hello(d, out.user)), listOf(LanServer.cookie(LanServer.SESSION_COOKIE, out.session.token, null)), out.session.token)
            is DeviceAuth.LoginOutcome.Wrong -> err(401, L("Wrong PIN. ${out.attemptsLeft} tries left.", "गलत PIN। ${out.attemptsLeft} कोशिश बाकी।"), "WRONG_PIN") { ErrorBody(it.error, it.code, attemptsLeft = out.attemptsLeft) }
            is DeviceAuth.LoginOutcome.Locked -> err(423, L("Too many wrong PINs. Try again after ${TimeUtil.time(out.until)}.", "बहुत बार गलत PIN। ${TimeUtil.time(out.until)} के बाद कोशिश करें।"), "LOCKED") { ErrorBody(it.error, it.code, lockedUntil = out.until) }
        }
    }

    private suspend fun menu(): MenuDto {
        val cats = db.masters().activeCategories().first()
        val pos = db.settings().pos()
        val items = db.masters().activeItems().first().filter { i -> cats.any { it.id == i.categoryId } }
        val ids = items.map { it.id }.toSet()
        val opt = db.options()
        val groups = opt.activeGroups()
        val addons = opt.activeAddons().groupBy { it.groupId }
        val links = opt.allLinks().filter { it.menuItemId in ids && groups.any { g -> g.id == it.groupId } }
        return MenuDto(
            cats.map { CatDto(it.id, it.name, it.nameHi) },
            items.map { i ->
                ItemDto(i.id, i.code, i.name, i.nameHi, i.categoryId, i.isVeg, OrderType.entries.associate { it.name to i.priceFor(it) },
                    out = i.trackStock && pos?.blockOutOfStock == true && i.stockQty <= 0)
            },
            opt.activeVariants().filter { it.menuItemId in ids }.map { v -> VariantDto(v.id, v.menuItemId, v.name, v.nameHi, OrderType.entries.associate { it.name to v.priceFor(it) }) },
            groups.filter { g -> links.any { it.groupId == g.id } }.map { g ->
                AddonGroupDto(g.id, g.name, g.nameHi, g.minSelect, g.maxSelect, addons[g.id].orEmpty().map { AddonDto(it.id, it.name, it.nameHi, it.price, it.isVeg) })
            },
            links.groupBy { it.menuItemId }.mapKeys { it.key.toString() }.mapValues { e -> e.value.sortedBy { it.sortOrder }.map { it.groupId } },
        )
    }

    private fun orderLabel(o: PosOrder, tableName: String?): String = when (o.type) {
        OrderType.DINE_IN -> tableName ?: "Table"
        else -> listOf(o.type.name.lowercase().replaceFirstChar { it.uppercase() }.replace("_", " "), "#${o.orderNo}", o.customerName).filter { it.isNotBlank() }.joinToString(" ")
    }

    private suspend fun floor(): FloorDto {
        val wp = db.workPeriods().current()
        val areas = db.masters().areas().first().filter { it.active }
        val tables = db.masters().tablesNow().filter { it.active }
        val active = db.orders().activeOrdersNow()
        val totals = db.orders().runningTotals().first().associateBy { it.orderId }
        val byTable = active.filter { it.type == OrderType.DINE_IN && it.tableId != null }.associateBy { it.tableId!! }
        val tableNames = tables.associate { it.id to it.name }
        return FloorDto(
            dayOpen = wp != null,
            areas = areas.map { a ->
                AreaDto(a.id, a.name, tables.filter { it.areaId == a.id }.map { t ->
                    val o = byTable[t.id]; val tot = o?.let { totals[it.id] }
                    TableDto(t.id, t.name, when { o == null -> "FREE"; o.status == OrderStatus.BILLED -> "BILLED"; else -> "RUNNING" },
                        o?.id, tot?.amount ?: 0, o?.createdAt, tot?.unsentCount ?: 0, o?.billRequestedAt != null && o.status == OrderStatus.OPEN)
                })
            }.filter { it.tables.isNotEmpty() },
            orders = active.map { o ->
                val tot = totals[o.id]
                OrderCardDto(o.id, o.orderNo, o.type.name, orderLabel(o, o.tableId?.let { tableNames[it] }), o.status.name, tot?.amount ?: 0, tot?.itemCount ?: 0, o.createdAt, o.billRequestedAt != null && o.status == OrderStatus.OPEN, o.tableId)
            },
            now = System.currentTimeMillis(),
        )
    }

    private suspend fun order(id: Long): OrderDto {
        val o = orders.order(id) ?: throw PosError(L("Order not found.", "ऑर्डर नहीं मिला।"))
        val items = db.orders().items(id)
        val kots = db.orders().kotsFor(listOf(id)).associateBy { it.id }
        val tableName = o.tableId?.let { db.masters().table(it)?.name }
        return OrderDto(
            o.id, o.orderNo, o.type.name, o.tableId, orderLabel(o, tableName), o.status.name, o.customerName, o.customerPhone,
            items.map { LineDto(it.id, it.menuItemId, it.fullName, it.nameHi, it.isVeg, it.qty, it.unitPrice, it.note, it.kotId != null, it.kotId?.let { k -> kots[k]?.kotNo }, it.status == ItemStatus.CANCELLED, it.isNc, it.addonsText) },
            items.filter { it.status == ItemStatus.ACTIVE && !it.isNc }.sumOf { it.lineTotal }, o.billId, o.billRequestedAt != null, o.createdAt, o.platformRef,
        )
    }

    private suspend fun kitchen(): KitchenDto {
        val t = orders.kitchenQueue()
        return KitchenDto(
            t.map { k ->
                TicketDto(k.kot.id, k.kot.kotNo, k.kot.kitchenId, k.kitchenName, k.order.orderNo, k.order.type.name, orderLabel(k.order, k.tableName.ifBlank { null }),
                    k.kot.kitchenStatus.name, k.kot.createdAt, k.kot.startedAt, k.kot.readyAt, k.kot.isNc,
                    k.items.map { TicketItemDto(it.fullName, it.nameHi, it.qty, listOf(it.addonsText, it.note).filter { s -> s.isNotBlank() }.joinToString(" • "), it.status == ItemStatus.CANCELLED, it.isVeg) })
            },
            db.masters().kitchensNow().filter { it.active && it.showOnScreen }.map { CatDto(it.id, it.name) },
            System.currentTimeMillis(),
        )
    }

    private fun discount(d: DiscountDto?): Discount? = when (d?.kind) {
        null -> null
        "FLAT" -> if (d.value > 0) Discount.Flat(d.value) else null
        "PCT" -> if (d.value > 0) Discount.Percent(d.value.toInt().coerceIn(0, 10_000)) else null
        else -> throw IllegalArgumentException("discount")
    }

    private val allowedModes = setOf(PayMode.CASH, PayMode.CARD, PayMode.UPI, PayMode.ONLINE)
    private fun payments(p: List<PayDto>): List<PayInput> = p.map {
        val mode = PayMode.valueOf(it.mode)
        if (mode !in allowedModes) throw PosError(L("Credit and wallet payments can be taken on the main device.", "उधार और वॉलेट भुगतान मुख्य डिवाइस पर लें।"))
        PayInput(mode, it.amount, it.reference.take(60))
    }

    private suspend fun preview(orderIds: List<Long>, discount: Discount?): PreviewDto {
        if (orderIds.isEmpty()) throw IllegalArgumentException("orders")
        val p = billing.preview(orderIds, discount)
        val profile = db.settings().profile()
        val upi = profile?.upiId?.takeIf { it.isNotBlank() && p.tax.grandTotal > 0 }?.let {
            qrSvg(DocFactory.upiUri(it, profile.upiName.ifBlank { profile.name }, p.tax.grandTotal, "Table bill"))
        }
        val t = p.tax
        return PreviewDto(p.lines, p.charges, t.itemsGross, t.discount, t.taxable, t.cgst, t.sgst, t.igst, t.roundOff, t.grandTotal, p.unsentCount, p.ncValue, upi)
    }

    private suspend fun bills(dayKey: String, q: String): List<BillRowDto> {
        val d = if (dayKey == "yesterday") TimeUtil.today().minusDays(1) else TimeUtil.today()
        val list = billing.search(TimeUtil.startOfDay(d), TimeUtil.endOfDay(d), null, q.take(40)).first()
        return list.map { BillRowDto(it.id, it.billLabel, it.createdAt, it.tableLabel, it.orderType.name, it.total, it.status.name) }
    }

    private suspend fun bill(id: Long): BillDto {
        val b = billing.bill(id) ?: throw PosError(L("Bill not found.", "बिल नहीं मिला।"))
        return BillDto(
            b.id, b.billLabel, b.createdAt, b.tableLabel, b.orderType.name, b.status.name, b.customerName, billing.lines(b), billing.charges(b),
            b.itemsGross, b.discount, b.cgst, b.sgst, b.igst, b.roundOff, b.total,
            billing.payments(id).map { PaymentDto(it.mode.name, it.amount, it.reference) }, b.voidReason,
        )
    }

    companion object {
        /** UPI QR as a small inline SVG (no images, no network). */
        fun qrSvg(data: String): String {
            val m = QRCodeWriter().encode(data, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 2, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.CHARACTER_SET to "UTF-8"))
            val sb = StringBuilder("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 ${m.width} ${m.height}\" shape-rendering=\"crispEdges\"><rect width=\"100%\" height=\"100%\" fill=\"#fff\"/><path fill=\"#000\" d=\"")
            for (y in 0 until m.height) for (x in 0 until m.width) if (m.get(x, y)) sb.append("M$x ${y}h1v1h-1z")
            return sb.append("\"/></svg>").toString()
        }
    }
}

