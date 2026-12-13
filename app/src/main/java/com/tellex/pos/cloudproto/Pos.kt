@file:UseSerializers(UuidText::class, InstantMillis::class)

package com.tellex.pos.cloudproto

import com.tellex.pos.core.AddonPickDto
import com.tellex.pos.core.BillLine
import com.tellex.pos.core.ChargeLine
import com.tellex.pos.core.ReceiptDoc
import com.tellex.pos.core.TaxRowDto
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.UseSerializers
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.time.Instant
import java.util.UUID

/*
 * v3.0 POS API: what the counter, waiter and kitchen devices send and receive. Shared by the Android app and the cloud
 * (the cloud compiles this file), so both always agree. Amounts are paise, times epoch milliseconds.
 * Add fields only with defaults; never rename or remove (older apps keep working).
 */

/** Ids travel as text. A malformed id is a bad request (400), never a server error. */
object UuidText : KSerializer<UUID> {
    override val descriptor = PrimitiveSerialDescriptor("com.tellex.Uuid", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: UUID) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): UUID =
        runCatching { UUID.fromString(decoder.decodeString()) }.getOrElse { throw SerializationException("Invalid id.") }
}

/** Times travel as epoch milliseconds. */
object InstantMillis : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("com.tellex.InstantMillis", PrimitiveKind.LONG)
    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeLong(value.toEpochMilli())
    override fun deserialize(decoder: Decoder): Instant = Instant.ofEpochMilli(decoder.decodeLong())
}

// ---------------------------------------------------------------- menu, floor, orders, kitchen, bills (screens)
@Serializable data class PricesDto(val dineIn: Long, val takeaway: Long? = null, val delivery: Long? = null, val swiggy: Long? = null, val zomato: Long? = null) {
    fun toPriceSet() = com.tellex.pos.core.PriceSet(dineIn, takeaway, delivery, swiggy, zomato)
}
@Serializable data class SellCategory(val id: UUID, val name: String, val nameHi: String, val sortOrder: Int)
@Serializable data class SellItemDto(
    val id: UUID, val code: String, val name: String, val nameHi: String, val categoryId: UUID, val isVeg: Boolean, val prices: PricesDto,
    val taxBps: Int?, val available: Boolean, val trackStock: Boolean, val stockQty: Long, val sortOrder: Int, val addonGroupIds: List<UUID>,
    /** Kitchen section its KOT goes to (outlet override, item, then category). */
    val kitchenId: UUID? = null,
)
@Serializable data class SellVariantDto(val id: UUID, val itemId: UUID, val name: String, val nameHi: String, val prices: PricesDto, val available: Boolean)
@Serializable data class SellAddonGroup(val id: UUID, val name: String, val nameHi: String, val minSelect: Int, val maxSelect: Int)
@Serializable data class SellAddon(val id: UUID, val groupId: UUID, val name: String, val nameHi: String, val price: Long, val isVeg: Boolean)
/** Everything the order screen needs to sell; [version] changes whenever any of it changes. */
@Serializable data class SellMenu(
    val version: Long, val categories: List<SellCategory>, val items: List<SellItemDto>, val variants: List<SellVariantDto>,
    val addonGroups: List<SellAddonGroup>, val addons: List<SellAddon>,
)
@Serializable data class OrderBrief(
    val id: UUID, val no: Long, val type: String, val tableId: UUID?, val status: String, val version: Int, val amount: Long, val itemCount: Int,
    val since: Long, val waiter: String, val customerName: String, val customerPhone: String, val platformRef: String, val billRequested: Boolean,
    val billId: UUID?, val billLabel: String?, val billTotal: Long?, val readyKots: Int, val openKots: Int,
)
@Serializable data class FloorTable(val id: UUID, val name: String, val areaId: UUID, val capacity: Int, val order: OrderBrief?)
@Serializable data class FloorArea(val id: UUID, val name: String)
@Serializable data class Floor(val serverTime: Long, val dayOpen: Boolean, val areas: List<FloorArea>, val tables: List<FloorTable>, val others: List<OrderBrief>)
@Serializable data class OrderItemDto(
    val id: UUID, val itemId: UUID?, val name: String, val nameHi: String, val variant: String, val addons: List<AddonPickDto>, val qty: Int,
    val unitPrice: Long, val isNc: Boolean, val note: String, val status: String, val cancelReason: String, val kotId: UUID?, val kotNo: Long?,
    /** Needed to bill the line on a counter without the internet. */
    val variantId: UUID? = null, val taxBps: Int = 0, val isVeg: Boolean = true,
)
@Serializable data class KotDto(
    val id: UUID, val no: Long, val kitchen: String, val status: String, val kitchenStatus: String, val isNc: Boolean, val createdAt: Long,
    val by: String, val print: String?, val printLate: Boolean,
)
@Serializable data class OrderDto(
    val order: OrderBrief, val tableName: String?, val guests: Int, val note: String, val address: String, val riderId: UUID?, val customerId: UUID?,
    val items: List<OrderItemDto>, val kots: List<KotDto>,
)
@Serializable data class KitchenItem(val qty: Int, val name: String, val nameHi: String, val variant: String, val addons: List<String>, val note: String, val cancelled: Boolean)
@Serializable data class KitchenTicket(
    val id: UUID, val no: Long, val kitchenId: UUID?, val kitchen: String, val orderNo: Long, val type: String, val table: String?, val platformRef: String,
    val kitchenStatus: String, val isNc: Boolean, val createdAt: Long, val startedAt: Long?, val readyAt: Long?, val items: List<KitchenItem>,
)
@Serializable data class KitchenQueue(val serverTime: Long, val tickets: List<KitchenTicket>)
@Serializable data class BillBrief(
    val id: UUID, val label: String, val type: String, val table: String, val customer: String, val total: Long, val status: String, val offline: Boolean,
    val createdAt: Long, val paidModes: String,
)
@Serializable data class PaymentDto(val mode: String, val amount: Long, val reference: String, val at: Long)
@Serializable data class BillDto(
    val brief: BillBrief, val customerPhone: String, val customerGstin: String, val itemsGross: Long, val discount: Long, val discountLabel: String,
    val charges: List<ChargeLine>, val taxable: Long, val cgst: Long, val sgst: Long, val igst: Long, val roundOff: Long, val ncValue: Long,
    val lines: List<BillLine>, val taxRows: List<TaxRowDto>, val payments: List<PaymentDto>, val voidReason: String, val orderIds: List<UUID>,
    val print: List<JobStatus>,
)

// ---------------------------------------------------------------- print stations
/** A job handed to a print station. [escpos] is ready to send as-is; [doc] lets an Android station render it itself. */
@Serializable
data class StationJob(
    val id: String, val kind: String, val title: String, val printerId: String, val printerName: String, val connection: String,
    val address: String, val port: Int, val paperMm: Int, val copies: Int, val openDrawer: Boolean, val again: Boolean,
    val escpos: String, val doc: ReceiptDoc,
)
@Serializable
data class JobStatus(val id: String, val kind: String, val title: String, val refId: String?, val printer: String, val status: String,
                     val error: String, val late: Boolean, val createdAt: Long)

// ---------------------------------------------------------------- day
@Serializable data class WorkPeriod(val id: UUID, val openedAt: Long, val openedBy: String, val openingCash: Long, val closedAt: Long?, val closedBy: String?,
                      val expectedCash: Long?, val countedCash: Long?, val note: String)
/** The day's totals: the X report while open, the Z report when closed. Same numbers the dashboard uses. */
@Serializable data class DaySummary(
    val wp: WorkPeriod, val billCount: Int, val grossSales: Long, val discount: Long, val tax: Long, val netTotal: Long,
    val byMode: List<Pair<String, Long>>, val voidCount: Int, val voidAmount: Long, val unpaidCount: Int,
    val cancelledItems: Int, val cancelledValue: Long, val ncValue: Long, val cashIn: Long, val expectedCash: Long, val runningOrders: Int,
    /** Bills made offline on counters, and those of them uploaded after this day was closed (already in the totals above). */
    val offlineBills: Int = 0, val lateBills: Int = 0, val lateAmount: Long = 0,
)

// ---------------------------------------------------------------- customers, expenses, stock
/** A customer as entered. Name, mobile, address and GSTIN are shared by all outlets; credit is per outlet. */
@Serializable data class CustomerIn(
    val id: UUID? = null, val name: String, val phone: String, val address: String = "", val gstin: String = "",
    val isCredit: Boolean = false, val creditLimit: Long = 0, val consent: Boolean = false, val optOut: Boolean = false,
    val active: Boolean = true,
)
/** A customer with this outlet's credit and wallet. */
@Serializable data class CustomerRow(
    val id: UUID, val name: String, val phone: String, val address: String, val gstin: String, val active: Boolean,
    val isCredit: Boolean, val creditLimit: Long, val outstanding: Long, val wallet: Long, val consent: Boolean, val optOut: Boolean,
)
@Serializable data class ReceiptRes(val id: UUID, val no: Long, val amount: Long, val dueAfter: Long)
@Serializable data class TopUpRes(val txnId: UUID, val paid: Long, val bonus: Long, val balance: Long)
@Serializable data class ExpenseHeadRow(val id: UUID, val name: String, val active: Boolean)
@Serializable data class ExpenseIn(
    val headId: UUID, val spentAt: Instant, val amount: Long, val mode: String, val paidTo: String = "", val note: String = "",
)
@Serializable data class StockRow(val itemId: UUID, val code: String, val name: String, val category: String, val qty: Long, val lowAlert: Long, val available: Boolean) {
    val low get() = qty <= lowAlert
}

// ---------------------------------------------------------------- requests and answers
/** [kind] PERCENT ([value] in basis points, 1000 = 10%) or FLAT ([value] in paise). */
@Serializable data class DiscountIn(val kind: String, val value: Long)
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
/** [pendingDevices]: counters still holding offline bills ("C1 Front counter: 3"); closing the day warns about them. */
@Serializable data class DayRes(val current: WorkPeriod?, val summary: DaySummary?, val pendingDevices: List<String> = emptyList(), val last: DaySummary? = null)
@Serializable data class FindCustomerReq(val name: String, val phone: String, val address: String = "", val consent: Boolean = false)
@Serializable data class MoneyReq(val amount: Long, val mode: String, val reference: String = "", val note: String = "", val requestId: String? = null)
@Serializable data class AvailableReq(val available: Boolean)
@Serializable data class DoneReq(val ok: Boolean, val error: String = "")
@Serializable data class ExpenseReq(val expense: ExpenseIn, val requestId: String? = null, val approval: String? = null)
@Serializable data class CountRes(val count: Int)
