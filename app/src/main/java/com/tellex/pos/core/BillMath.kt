package com.tellex.pos.core

import kotlinx.serialization.Serializable

/**
 * The outlet's billing rules (website: Outlet settings). The cloud reads them from its tables; a counter keeps a copy
 * so it can bill offline with exactly the same numbers.
 */
@Serializable
data class BillingRules(
    val taxMode: String = TaxMode.GST_REGULAR.name,
    val priceInclusive: Boolean = false,
    val interState: Boolean = false,
    val defaultTaxBps: Int = 500,
    val roundOff: Boolean = true,
    /** FIXED (paise) or PERCENT (basis points of the items), or NONE. */
    val parcelType: String = "NONE",
    val parcelValue: Long = 0,
    val deliveryType: String = "NONE",
    val deliveryValue: Long = 0,
    val cashierMaxDiscountBps: Int = 1000,
    val blockOutOfStock: Boolean = false,
    val autoPrintKot: Boolean = true,
    val autoPrintBill: Boolean = true,
    val billCopies: Int = 1,
    val kotCopies: Int = 1,
    val ownerOnlyVoid: Boolean = true,
) {
    val mode: TaxMode get() = runCatching { TaxMode.valueOf(taxMode) }.getOrDefault(TaxMode.GST_REGULAR)
}

/** One running-order line as billing sees it. [addonsText] is the printed add-on detail ("+ Cheese, + Olives"). */
data class BillItem(
    val key: String, val itemId: String?, val variantId: String?, val name: String, val nameHi: String, val variantName: String, val isVeg: Boolean,
    val unitPrice: Long, val taxBps: Int, val qty: Int, val isNc: Boolean, val sent: Boolean, val addonsText: String,
) {
    val lineTotal get() = unitPrice * qty
    val fullName get() = if (variantName.isBlank()) name else "$name ($variantName)"
}

/** A bill before it is saved: its printed lines, charges and tax. */
data class BillCalc(val lines: List<BillLine>, val charges: List<ChargeLine>, val tax: TaxResult, val ncValue: Long, val unsentCount: Int)

/** Bill arithmetic shared by the cloud and offline counters: grouping of lines, packing / delivery charges, GST. */
object BillMath {
    val PARCEL_TYPES = setOf("TAKEAWAY", "DELIVERY", "SWIGGY", "ZOMATO")

    /** Charge of [type] FIXED (paise) / PERCENT (bps of [itemsGross]); anything else is no charge. */
    fun charge(type: String, value: Long, itemsGross: Long): Long = when (type) {
        "FIXED" -> value
        "PERCENT" -> Money.divRound(itemsGross * value, 10_000)
        else -> 0
    }

    /** [orderTypes] are the types of the orders billed together (packing applies if any is a parcel). */
    fun compute(rules: BillingRules, orderTypes: Collection<String>, items: List<BillItem>, discount: Discount?): BillCalc {
        val paid = items.filter { !it.isNc }
        val nc = items.filter { it.isNc }

        // one bill line per item + size + add-ons + price; the same item with different choices stays separate
        data class Key(val item: String?, val name: String, val variant: String?, val addons: String, val price: Long, val nc: Boolean)
        val lines = (paid + nc).groupBy { Key(it.itemId, if (it.itemId == null) it.fullName else "", it.variantId, it.addonsText, it.unitPrice, it.isNc) }
            .map { (k, its) ->
                val f = its.first(); val q = its.sumOf { it.qty }
                BillLine(f.fullName, f.nameHi, q, f.unitPrice, if (k.nc) 0 else f.unitPrice * q, f.taxBps, k.nc, f.isVeg, f.addonsText)
            }.sortedBy { it.isNc }

        val itemsGross = paid.sumOf { it.lineTotal }
        val charges = ArrayList<ChargeLine>()
        if (itemsGross > 0 && orderTypes.any { it in PARCEL_TYPES })
            charge(rules.parcelType, rules.parcelValue, itemsGross).takeIf { it > 0 }?.let { charges += ChargeLine("Packing Charge", it, rules.defaultTaxBps) }
        if (itemsGross > 0 && "DELIVERY" in orderTypes)
            charge(rules.deliveryType, rules.deliveryValue, itemsGross).takeIf { it > 0 }?.let { charges += ChargeLine("Delivery Charge", it, rules.defaultTaxBps) }
        val tax = TaxEngine.compute(TaxInput(
            items = paid.map { TaxLine(it.key, it.lineTotal, it.taxBps) },
            charges = charges.map { TaxLine(it.label, it.amount, it.taxBps, discountable = false) },
            mode = rules.mode, priceInclusive = rules.priceInclusive, interState = rules.interState, discount = discount, roundOff = rules.roundOff,
        ))
        return BillCalc(lines, charges, tax, nc.sumOf { it.lineTotal }, items.count { !it.sent })
    }

    /** Discount as a share of the items, in basis points (what the cashier's limit is checked against). */
    fun discountBps(tax: TaxResult): Long = if (tax.itemsGross == 0L) 0 else tax.discount * 10_000 / tax.itemsGross

    fun taxRows(tax: TaxResult): List<TaxRowDto> = tax.rows.map { TaxRowDto(it.taxBps, it.taxable, it.cgst, it.sgst, it.igst) }
}
