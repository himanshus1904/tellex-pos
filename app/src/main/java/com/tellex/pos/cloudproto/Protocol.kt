package com.tellex.pos.cloudproto

import kotlinx.serialization.Serializable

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

// ---------------------------------------------------------------- online orders (Zomato / Swiggy through an integrator)

@Serializable class AggOption(val ref: String = "", val name: String, val price: Long = 0)
@Serializable class AggItem(val ref: String = "", val name: String, val qty: Int, val unitPrice: Long, val options: List<AggOption> = emptyList(), val note: String = "")
/** One online order. Amounts in paise, as the platform charged the customer. [orderId] is the POS order once accepted. */
@Serializable class AggOrderDto(
    val id: Long, val platform: String, val externalId: String, val state: String,
    val customerName: String = "", val customerPhone: String = "", val address: String = "", val note: String = "",
    val items: List<AggItem> = emptyList(), val subtotal: Long = 0, val discount: Long = 0, val platformDiscount: Long = 0,
    val packaging: Long = 0, val delivery: Long = 0, val taxes: Long = 0, val total: Long = 0, val paymentMode: String = "PREPAID",
    val receivedAt: Long = 0, val acceptBy: Long? = null, val prepMinutes: Int = 20, val actedBy: String = "",
    val riderName: String = "", val riderPhone: String = "", val riderStatus: String = "", val cancelReason: String = "", val updatedAt: Long = 0,
    /** Something staff must look at: items not on the menu, a cancellation after billing, a bill that could not be made. */
    val issue: String = "",
    val orderId: String = "", val orderNo: Long = 0, val billId: String = "", val billLabel: String = "",
)
/** [requestId] makes a repeated tap harmless. [approval]: a manager's approval to reject on a device. */
@Serializable class AggActionReq(val action: String, val prepMinutes: Int = 0, val reason: String = "", val requestId: String = "", val approval: String? = null)
@Serializable class AggActionRes(val state: String)
@Serializable class StoreToggleReq(val platform: String = "ALL", val open: Boolean, val approval: String? = null)
@Serializable class ChannelReq(
    val provider: String, val apiBase: String = "", val username: String = "", val secret: String? = null, val storeRef: String = "",
    val autoAccept: Boolean = false, val autoAcceptSecs: Int = 90, val escalateSecs: Int = 45, val prepMinutes: Int = 20, val enabled: Boolean = true,
    val rotateWebhookToken: Boolean = false,
)
@Serializable class ChannelRes(
    val provider: String, val apiBase: String, val username: String, val hasSecret: Boolean, val storeRef: String, val autoAccept: Boolean,
    val autoAcceptSecs: Int, val escalateSecs: Int, val prepMinutes: Int, val enabled: Boolean, val status: String, val statusMsg: String,
    val webhookUrl: String, val webhookToken: String? = null,
    val storeOpen: Map<String, Boolean> = emptyMap(), val menuPushedAt: Long? = null, val checkedAt: Long? = null,
)
/** What a counter shows: the connection and the orders to act on (new first) plus the last few hours' finished ones. */
@Serializable class OnlineBoard(
    val connected: Boolean, val enabled: Boolean = false, val autoAccept: Boolean = false, val prepMinutes: Int = 20,
    val storeOpen: Map<String, Boolean> = emptyMap(), val status: String = "", val statusMsg: String = "", val orders: List<AggOrderDto> = emptyList(),
    /** The integrator in use ("TEST" on a test server sends pretend orders). */
    val provider: String = "",
)
@Serializable class AggEventDto(val at: Long, val kind: String, val actor: String = "", val details: String = "")
/** A call to the integrator (accept, ready, store on/off, menu…) and how it went. */
@Serializable class AggCallDto(val id: Long, val orderId: Long? = null, val action: String, val status: String, val attempts: Int, val lastError: String = "",
                               val createdAt: Long, val doneAt: Long? = null, val actor: String = "")
@Serializable class OnlineDetail(val order: AggOrderDto, val events: List<AggEventDto>, val calls: List<AggCallDto>, val raw: String)
@Serializable class CheckRes(val ok: Boolean, val message: String)
/** For a counter's alarm, even while nobody is signed in on it: online orders nobody has answered yet. */
@Serializable class OnlineWaiting(val waiting: Int = 0, val oldest: Long? = null, val acceptBy: Long? = null)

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
    /** Website: the outlets to read, "all" or one id. Ignored in the apps (their outlet). */
    val outlet: String = "",
    /** Website: the outlet chosen at the top of the page; its monthly allowance is used first. */
    val focus: String = "",
)
@Serializable class AiFeedbackReq(val messageId: String, val rating: Int, val comment: String = "")

