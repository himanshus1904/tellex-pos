@file:UseSerializers(UuidText::class)

package com.tellex.pos.cloudproto

import com.tellex.pos.core.AddonPickDto
import com.tellex.pos.core.BillLine
import com.tellex.pos.core.BillingRules
import com.tellex.pos.core.ChargeLine
import com.tellex.pos.core.ShopProfile
import com.tellex.pos.core.TaxRowDto
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import java.util.UUID

/*
 * Offline billing on a counter device. The counter keeps a [CounterPack] (menu, tables, rules, staff PINs) and, while
 * the internet is down, bills in its own series (its label: C1, C2 …) so its numbers can never clash with the cloud's.
 * When back online it uploads each bill once ([OfflineBillUp.id] is the key); the cloud saves it exactly as printed.
 * Add fields only with defaults; never rename or remove.
 */

/** A staff member who may sign in on this counter, with their PIN hash (PinHasher) for signing in offline. */
@Serializable class OfflineStaff(val id: UUID, val name: String, val role: String, val pinHash: String, val pinSalt: String, val pinVersion: Int)

/** A printer this counter prints for. Kitchen sections map to printers through [CounterPack.kitchens]. */
@Serializable class StationPrinter(val id: UUID, val name: String, val connection: String, val address: String, val port: Int, val paperMm: Int, val isBill: Boolean)

/** A kitchen section at this outlet: its printer (null = the bill printer) and whether KOTs print at all. */
@Serializable class KitchenRoute(val id: UUID, val name: String, val printerId: UUID? = null, val printKot: Boolean = true)

@Serializable class TableLite(val id: UUID, val name: String, val areaId: UUID)

/** Everything a counter needs to keep billing without the internet. [version] changes when any of it changes. */
@Serializable class CounterPack(
    val version: String,
    val serverTime: Long,
    val profile: ShopProfile,
    val rules: BillingRules,
    val menu: SellMenu,
    val areas: List<FloorArea>,
    val tables: List<TableLite>,
    val staff: List<OfflineStaff>,
    val printers: List<StationPrinter>,
    val kitchens: List<KitchenRoute>,
    /** The open day when the pack was made (null = none). */
    val day: WorkPeriod? = null,
    /** This device's bill series (its label) and the highest number the cloud has for it in [fy]. */
    val series: String,
    val fy: String,
    val lastNo: Long,
    val offlineLimitHours: Int = 72,
    val entitlement: Entitlement,
    /** The restaurant's colour set, kept so a counter that starts without internet still shows it; null = the DineX default. */
    val theme: ThemeTokens? = null,
)

/**
 * One line of an offline bill as it was sold (prices frozen from the counter's copy). [orderItemId] is set when the
 * line came from a running order the counter had cached; null for items added at the counter while offline.
 */
@Serializable class OfflineLine(
    val orderItemId: UUID? = null, val itemId: UUID? = null, val variantId: UUID? = null, val name: String, val nameHi: String = "", val variantName: String = "",
    val isVeg: Boolean = true, val unitPrice: Long, val taxBps: Int, val qty: Int, val note: String = "", val addons: List<AddonPickDto> = emptyList(),
    val kitchenId: UUID? = null, val isNc: Boolean = false,
)

/** A payment taken offline. Only CASH, CARD and UPI: credit and wallet need the customer's live balance. */
@Serializable class OfflinePay(val mode: String, val amount: Long, val reference: String = "")

/**
 * A bill made while offline, exactly as printed. [orderId] is set when it billed a running order the counter had
 * cached; the cloud bills the lines that came from it and leaves anything added online since on a new running order.
 */
@Serializable class OfflineBillUp(
    val id: UUID,
    val series: String, val fy: String, val billNo: Long, val label: String,
    val createdAt: Long, val settledAt: Long,
    val staffId: UUID, val approverId: UUID? = null,
    val workPeriodId: UUID? = null,
    val type: String, val tableId: UUID? = null, val tableLabel: String = "",
    val orderId: UUID? = null,
    val customerName: String = "", val customerPhone: String = "",
    val lines: List<OfflineLine> = emptyList(),
    val discountKind: String = "", val discountValue: Long = 0, val discountLabel: String = "", val discountReason: String = "",
    // the totals as printed
    val itemsGross: Long, val discount: Long, val charges: List<ChargeLine>, val taxable: Long, val cgst: Long, val sgst: Long, val igst: Long,
    val roundOff: Long, val total: Long, val ncValue: Long, val billLines: List<BillLine>, val taxRows: List<TaxRowDto>,
    val payments: List<OfflinePay>,
    /**
     * The request id of the cart these new lines came from, when the counter tried to send it to the kitchen before
     * the internet dropped. If that send did reach the cloud, its lines are billed instead of being added again.
     */
    val submitRequestId: String = "",
)

/** [pending] = bills still waiting on the device after this batch (shown in the website and at day close). */
@Serializable class OfflineUploadReq(val bills: List<OfflineBillUp>, val pending: Int = 0)

/**
 * SAVED / ALREADY (uploaded before) mean the device can forget the bill. FAILED keeps it for another try and shows
 * [message]. [review] is set when the cloud saved it but someone should check it (e.g. the table was also billed online).
 */
@Serializable class OfflineResult(val id: UUID, val status: String, val billId: UUID? = null, val message: String = "", val review: String = "")
@Serializable class OfflineUploadRes(val results: List<OfflineResult>)

object OfflineSeries {
    const val MAX_BATCH = 50
    val PAY_MODES = setOf("CASH", "CARD", "UPI")

    /** "C1/24-25/0001": the label printed on an offline bill (GST invoice numbers: ≤ 16 characters, letters, digits, / and -). */
    fun label(series: String, fy: String, no: Long): String {
        val shortFy = if (Regex("^[0-9]{4}-[0-9]{2}$").matches(fy)) fy.substring(2) else fy   // 2024-25 → 24-25
        return "$series/$shortFy/${no.toString().padStart(4, '0')}"
    }
}
