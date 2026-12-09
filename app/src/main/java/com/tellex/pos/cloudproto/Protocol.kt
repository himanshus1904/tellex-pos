package com.tellex.pos.cloudproto

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/*
 * Device <-> cloud protocol. Compiled into both the Android app and the cloud server (cloud/build.gradle.kts),
 * so the two sides can never disagree on a field. Add fields only with defaults; never rename or remove.
 */

@Serializable class OtpReq(val phone: String)
@Serializable class OtpRes(val ok: Boolean, val resendAfter: Int, val testCode: String? = null)
@Serializable class VerifyReq(val phone: String, val code: String, val name: String = "")
@Serializable class SessionRes(val token: String, val account: AccountDto)
@Serializable class AccountDto(val id: String, val phone: String, val name: String, val admin: Boolean)
@Serializable class OutletDto(val id: String, val name: String, val role: String, val mainDevice: String? = null, val lastSeen: Long? = null,
    val plan: String = "", val planExpires: String? = null, val ai: Boolean = false)
@Serializable class MeRes(val account: AccountDto, val outlets: List<OutletDto>)
@Serializable class NewOutletReq(val name: String)
@Serializable class RegisterReq(val name: String, val deviceCode: String = "", val appVersion: String = "", val takeover: Boolean = false)
@Serializable class RegisterRes(val deviceId: String, val token: String, val epoch: Int, val outletId: String, val outletName: String)
@Serializable class RowDto(val t: String, val k: String, val op: String, val s: Long, val d: JsonObject? = null)
@Serializable class PushReq(val epoch: Int, val toSeq: Long, val snapshot: String = "", val pending: Long = 0, val rows: List<RowDto>)
@Serializable class PushRes(val confirmedSeq: Long, val stored: Int)
@Serializable class SnapshotStartReq(val epoch: Int, val seq: Long)
@Serializable class SnapshotRes(val snapshot: String)
@Serializable class SnapshotFinishReq(val epoch: Int, val snapshot: String)
@Serializable class SnapshotFinishRes(val removed: Int)
@Serializable class HelloRes(val outletId: String, val outletName: String, val epoch: Int, val current: Boolean, val plan: String, val planExpires: String?,
    val licenseKey: String, val addons: List<String>, val serverTime: Long)
@Serializable class ChangeDto(val id: Long, val kind: String, val payload: JsonObject, val createdAt: Long)
@Serializable class AckReq(val id: Long, val result: String)
@Serializable class RowsPage(val rows: List<RowDto>, val next: String? = null)
@Serializable class MemberReq(val phone: String, val role: String)
@Serializable class MemberDto(val phone: String, val name: String, val role: String)
@Serializable class DeviceInfoDto(val id: String, val name: String, val appVersion: String, val registeredAt: Long, val lastSeen: Long?, val active: Boolean)

// ---------------------------------------------------------------- online orders (Zomato / Swiggy through an integrator)

@Serializable class AggOption(val ref: String = "", val name: String, val price: Long = 0)
@Serializable class AggItem(val ref: String = "", val name: String, val qty: Int, val unitPrice: Long, val options: List<AggOption> = emptyList(), val note: String = "")
/** One online order as the device sees it. Amounts in paise, as the platform charged the customer. */
@Serializable class AggOrderDto(
    val id: Long, val platform: String, val externalId: String, val state: String,
    val customerName: String = "", val customerPhone: String = "", val address: String = "", val note: String = "",
    val items: List<AggItem> = emptyList(), val subtotal: Long = 0, val discount: Long = 0, val platformDiscount: Long = 0,
    val packaging: Long = 0, val delivery: Long = 0, val taxes: Long = 0, val total: Long = 0, val paymentMode: String = "PREPAID",
    val receivedAt: Long = 0, val acceptBy: Long? = null, val prepMinutes: Int = 20, val actedBy: String = "",
    val riderName: String = "", val riderPhone: String = "", val riderStatus: String = "", val cancelReason: String = "", val updatedAt: Long = 0,
)
@Serializable class AggFeed(val orders: List<AggOrderDto>, val cursor: String)
@Serializable class AggAckReq(val ids: List<Long>)
@Serializable class AggActionReq(val action: String, val prepMinutes: Int = 0, val reason: String = "", val actor: String = "", val requestId: String = "")
@Serializable class AggActionRes(val state: String)
@Serializable class StoreToggleReq(val platform: String = "ALL", val open: Boolean, val actor: String = "")
@Serializable class ItemToggleReq(val refs: List<String>, val available: Boolean, val actor: String = "")
@Serializable class ChannelReq(
    val provider: String, val apiBase: String = "", val username: String = "", val secret: String? = null, val storeRef: String = "",
    val autoAccept: Boolean = false, val autoAcceptSecs: Int = 90, val escalateSecs: Int = 45, val prepMinutes: Int = 20, val enabled: Boolean = true,
    val rotateWebhookToken: Boolean = false,
)
@Serializable class ChannelRes(
    val provider: String, val apiBase: String, val username: String, val hasSecret: Boolean, val storeRef: String, val autoAccept: Boolean,
    val autoAcceptSecs: Int, val escalateSecs: Int, val prepMinutes: Int, val enabled: Boolean, val status: String, val statusMsg: String,
    val webhookUrl: String, val webhookToken: String? = null,
)

// ---------------------------------------------------------------- sales dashboard v2 (v2.3)
// One shape for the tablet app, the LAN/PC dashboard and the owner portal, so all three show the same numbers.
// Money is paise. Times are epoch millis. Add fields only with defaults.

/** A labelled amount: a payment mode, an order channel. [key] is stable (CASH, UPI, DINE_IN...), [label] is for display. */
@Serializable class DashSlice(val key: String, val label: String = "", val amount: Long, val count: Long = 0)
@Serializable class DashHour(val hour: Int, val sales: Long, val bills: Long, val peak: Boolean = false)
@Serializable class DashItem(val name: String, val qty: Long, val amount: Long)
@Serializable class DashCancel(val at: Long, val item: String, val qty: Long, val value: Long, val reason: String = "", val by: String = "", val table: String = "")
/** A choosable period: a work period on the device ("wp:12"), a date range in the portal. */
@Serializable class DashPeriod(val id: String, val label: String, val from: Long, val to: Long? = null)

@Serializable class DashboardV2(
    val outlet: String = "",
    val periodId: String = "",
    val periodLabel: String = "",
    val from: Long = 0,
    val to: Long = 0,
    val updatedAt: Long = 0,
    val dayOpen: Boolean = false,
    val openedAt: Long? = null,
    val openedBy: String = "",
    // net sales = bill totals incl. tax; netAfterTax = net - tax
    val net: Long = 0,
    val gross: Long = 0,
    val bills: Long = 0,
    /** Same period one week earlier (up to the same time of day while a day is still open); null when there is no data to compare. */
    val compareNet: Long? = null,
    val compareLabel: String = "",
    val avg: Long = 0,
    val avgTarget: Long = 0,
    val runningOrders: Int = 0,
    val runningValue: Long = 0,
    val tablesBusy: Int = 0,
    val tablesTotal: Int = 0,
    val discount: Long = 0,
    val discountPctBps: Int = 0,
    val discountCapBps: Int = 0,
    val cancelledItems: Long = 0,
    val cancelledValue: Long = 0,
    val voids: Long = 0,
    val voidValue: Long = 0,
    val tax: Long = 0,
    val netAfterTax: Long = 0,
    val gstSlabLabel: String = "",
    val byMode: List<DashSlice> = emptyList(),
    /** Cash drawer: only meaningful for one day; [cashKnown] is false for multi-day or multi-outlet views. */
    val cashKnown: Boolean = false,
    val openingCash: Long = 0,
    val cashSales: Long = 0,
    val cashOut: Long = 0,
    /** Other cash in/out recorded in the books (credit collected, wallet top-ups...). */
    val otherCash: Long = 0,
    val expectedCash: Long = 0,
    val hourly: List<DashHour> = emptyList(),
    val topItems: List<DashItem> = emptyList(),
    val cancelLog: List<DashCancel> = emptyList(),
    val channelMix: List<DashSlice> = emptyList(),
    val periods: List<DashPeriod> = emptyList(),
)

/** Derived dashboard values, shared by the device and the cloud so both compute them identically. */
object DashMath {
    val AGGREGATORS = setOf("SWIGGY", "ZOMATO")
    private val TYPE_LABELS = mapOf("DINE_IN" to "Dine-in", "TAKEAWAY" to "Takeaway", "DELIVERY" to "Delivery", "SWIGGY" to "Swiggy", "ZOMATO" to "Zomato", "EXPRESS" to "Express")
    private val MODE_LABELS = mapOf("CASH" to "Cash", "CARD" to "Card", "UPI" to "UPI", "ONLINE" to "Online", "CREDIT" to "Credit", "WALLET" to "Wallet")
    /** Fixed display order: colour follows the entity, never its rank. */
    val MODE_ORDER = listOf("CASH", "CARD", "UPI", "ONLINE", "CREDIT", "WALLET")

    fun typeLabel(k: String) = TYPE_LABELS[k] ?: k.lowercase().replaceFirstChar { it.uppercase() }
    fun modeLabel(k: String) = MODE_LABELS[k] ?: k

    /** Payment slices in the fixed mode order, unknown modes last. */
    fun modes(raw: Map<String, Pair<Long, Long>>): List<DashSlice> =
        raw.entries.filter { it.value.first != 0L }
            .sortedWith(compareBy({ MODE_ORDER.indexOf(it.key).let { i -> if (i < 0) 99 else i } }, { it.key }))
            .map { DashSlice(it.key, modeLabel(it.key), it.value.first, it.value.second) }

    /** Order channels: each type, Direct ones first, then aggregators. */
    fun channels(raw: Map<String, Pair<Long, Long>>): List<DashSlice> =
        raw.entries.filter { it.value.first != 0L || it.value.second != 0L }
            .sortedWith(compareBy({ if (it.key in AGGREGATORS) 1 else 0 }, { -it.value.first }))
            .map { DashSlice(it.key, typeLabel(it.key), it.value.first, it.value.second) }

    /** 24 hours with the top two selling hours flagged as peaks (only hours with sales). */
    fun hours(raw: Map<Int, Pair<Long, Long>>): List<DashHour> {
        if (raw.isEmpty()) return emptyList()
        val peaks = raw.entries.filter { it.value.first > 0 }.sortedByDescending { it.value.first }.take(2).map { it.key }.toSet()
        val lo = raw.keys.min(); val hi = raw.keys.max()
        return (lo..hi).map { h -> val v = raw[h]; DashHour(h, v?.first ?: 0, v?.second ?: 0, h in peaks) }
    }

    fun pctBps(part: Long, whole: Long): Int = if (whole <= 0) 0 else ((part * 10_000.0) / whole).let { kotlin.math.round(it).toInt() }

    /** "5% slab" when every taxed line used one rate, otherwise "Mixed slabs". */
    fun slabLabel(rates: Set<Int>): String = when {
        rates.isEmpty() -> "No GST"
        rates.size == 1 -> rates.first().let { r -> (if (r % 100 == 0) "${r / 100}" else String.format(java.util.Locale.ROOT, "%.2f", r / 100.0).trimEnd('0').trimEnd('.')) + "% slab" }
        else -> "Mixed slabs"
    }

    fun avg(net: Long, bills: Long) = if (bills > 0) net / bills else 0L
}

// ---- AI assistant (v2.3). The answer streams back as text/event-stream: start, plan, tool, delta, done, error (+ ping).

/** [context] is what the screen shows (e.g. the dashboard period); only short string values are used. */
@Serializable class AiChatReq(
    val conversationId: String? = null,
    val message: String,
    val lang: String = "en",
    val context: Map<String, String> = emptyMap(),
    /** Portal: the outlet picked in the filter ("all" or an id). Ignored for devices. */
    val outlet: String = "",
    /** Device only: the staff member signed in on the tablet and their permissions, trusted within that outlet. */
    val staff: String = "",
    val perms: List<String> = emptyList(),
)
@Serializable class AiFeedbackReq(val messageId: String, val rating: Int, val comment: String = "")

