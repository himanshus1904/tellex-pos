package com.tellex.pos.sync.server

import com.tellex.pos.domain.model.BillLine
import com.tellex.pos.domain.model.ChargeLine
import kotlinx.serialization.Serializable

/* JSON shapes shared by the browser screens (assets/web) and the waiter app. Money is always in paise. */

@Serializable class Msg(val en: String, val hi: String)
@Serializable class ErrorBody(val error: Msg, val code: String = "", val attemptsLeft: Int? = null, val lockedUntil: Long? = null)
@Serializable class OkDto(val ok: Boolean = true)

@Serializable class UserDto(val id: Long, val name: String, val role: String, val roleLabel: Msg)
@Serializable class LicenseDto(val canSell: Boolean, val headline: Msg, val attention: Boolean, val urgent: Boolean)
@Serializable class HelloDto(
    val app: String = "Tellex POS", val version: String, val restaurant: String, val paired: Boolean,
    val deviceName: String = "", val user: UserDto? = null, val perms: List<String> = emptyList(), val dayOpen: Boolean = false,
    val license: LicenseDto? = null, val idleMinutes: Int = 10, val maxDiscountBps: Int = 0, val upi: Boolean = false,
    /** Stable id of this main device (also in its network advert), so the Windows app finds the same tablet after an IP change. */
    val box: String = "",
    /** The Tellex AI assistant is switched on for this outlet (cloud on + AI add-on). */
    val ai: Boolean = false,
)

@Serializable class PairReq(val code: String, val name: String)
@Serializable class WaiterPairReq(val name: String, val pub: String, val proof: String)
@Serializable class WaiterPairRes(val deviceId: Long, val pub: String, val proof: String, val restaurant: String)
@Serializable class LoginReq(val userId: Long, val pin: String)
@Serializable class ApproveReq(val userId: Long, val pin: String, val perm: String)
@Serializable class TokenRes(val token: String)

@Serializable class CatDto(val id: Long, val name: String, val nameHi: String = "")
@Serializable class ItemDto(val id: Long, val code: String, val name: String, val nameHi: String, val categoryId: Long, val veg: Boolean, val prices: Map<String, Long>, val out: Boolean)
@Serializable class VariantDto(val id: Long, val itemId: Long, val name: String, val nameHi: String, val prices: Map<String, Long>)
@Serializable class AddonDto(val id: Long, val name: String, val nameHi: String, val price: Long, val veg: Boolean)
@Serializable class AddonGroupDto(val id: Long, val name: String, val nameHi: String, val min: Int, val max: Int, val addons: List<AddonDto>)
/** [variants] / [groups] / [itemGroups] are empty for menus without sizes and add-ons, so older waiter apps keep working. */
@Serializable class MenuDto(val categories: List<CatDto>, val items: List<ItemDto>, val variants: List<VariantDto> = emptyList(),
    val groups: List<AddonGroupDto> = emptyList(), val itemGroups: Map<String, List<Long>> = emptyMap())

@Serializable class TableDto(val id: Long, val name: String, val state: String, val orderId: Long? = null, val amount: Long = 0, val since: Long? = null, val unsent: Int = 0, val billRequested: Boolean = false)
@Serializable class AreaDto(val id: Long, val name: String, val tables: List<TableDto>)
@Serializable class OrderCardDto(val id: Long, val no: Long, val type: String, val label: String, val status: String, val amount: Long, val items: Int, val since: Long, val billRequested: Boolean, val tableId: Long? = null)
@Serializable class FloorDto(val dayOpen: Boolean, val areas: List<AreaDto>, val orders: List<OrderCardDto>, val now: Long)

@Serializable class LineDto(val id: Long, val menuItemId: Long, val name: String, val nameHi: String, val veg: Boolean, val qty: Int, val price: Long, val note: String, val sent: Boolean, val kotNo: Long? = null, val cancelled: Boolean, val nc: Boolean, val addons: String = "")
@Serializable class OrderDto(val id: Long, val no: Long, val type: String, val tableId: Long?, val label: String, val status: String, val customerName: String, val customerPhone: String, val lines: List<LineDto>, val amount: Long, val billId: Long?, val billRequested: Boolean, val since: Long, val platformRef: String = "")

@Serializable data class SubmitLineDto(val menuItemId: Long, val qty: Int, val note: String = "", val variantId: Long? = null, val addonIds: List<Long> = emptyList())
@Serializable class SubmitReq(val requestId: String, val type: String = "DINE_IN", val tableId: Long? = null, val orderId: Long? = null, val lines: List<SubmitLineDto>, val customerName: String = "", val customerPhone: String = "", val platformRef: String = "")
@Serializable class SubmitRes(val orderId: Long, val kotIds: List<Long>, val repeated: Boolean)
@Serializable class IdReq(val id: Long)
@Serializable class CancelItemReq(val orderItemId: Long, val qty: Int, val reason: String, val approval: String? = null)

@Serializable class DiscountDto(val kind: String, val value: Long)
@Serializable class PreviewReq(val orderIds: List<Long>, val discount: DiscountDto? = null)
@Serializable class PreviewDto(
    val lines: List<BillLine>, val charges: List<ChargeLine>, val itemsGross: Long, val discount: Long, val taxable: Long,
    val cgst: Long, val sgst: Long, val igst: Long, val roundOff: Long, val total: Long, val unsent: Int, val ncValue: Long,
    val upiSvg: String? = null,
)
@Serializable class PayDto(val mode: String, val amount: Long, val reference: String = "")
@Serializable class PayReq(val requestId: String, val orderIds: List<Long>, val discount: DiscountDto? = null, val reason: String = "", val payments: List<PayDto>, val discountApproval: String? = null)
@Serializable class PayRes(val billId: Long, val label: String, val total: Long)
@Serializable class SettleReq(val billId: Long, val requestId: String, val payments: List<PayDto>)

@Serializable class BillRowDto(val id: Long, val label: String, val at: Long, val table: String, val type: String, val total: Long, val status: String)
@Serializable class PaymentDto(val mode: String, val amount: Long, val reference: String)
@Serializable class BillDto(
    val id: Long, val label: String, val at: Long, val table: String, val type: String, val status: String, val customerName: String,
    val lines: List<BillLine>, val charges: List<ChargeLine>, val itemsGross: Long, val discount: Long, val cgst: Long, val sgst: Long,
    val igst: Long, val roundOff: Long, val total: Long, val payments: List<PaymentDto>, val voidReason: String,
)

@Serializable class TicketItemDto(val name: String, val nameHi: String, val qty: Int, val note: String, val cancelled: Boolean, val veg: Boolean)
@Serializable class TicketDto(
    val kotId: Long, val kotNo: Long, val kitchenId: Long?, val kitchen: String, val orderNo: Long, val type: String, val table: String,
    val status: String, val createdAt: Long, val startedAt: Long?, val readyAt: Long?, val nc: Boolean, val items: List<TicketItemDto>,
)
@Serializable class KitchenDto(val tickets: List<TicketDto>, val kitchens: List<CatDto>, val now: Long)
@Serializable class KitchenStatusReq(val kotId: Long, val status: String)


@Serializable class OnlineDto(val id: Long, val platform: String, val externalId: String, val state: String, val total: Long, val receivedAt: Long, val acceptBy: Long?,
    val actedBy: String, val issue: String, val customer: String, val note: String, val lines: List<String>)
@Serializable class OnlineActReq(val id: Long, val prepMinutes: Int = 20, val reason: String = "", val approval: String? = null)
