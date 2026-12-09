package com.tellex.pos.core

enum class TaxMode { GST_REGULAR, COMPOSITION, NO_TAX }

sealed interface Discount {
    data class Flat(val paise: Long) : Discount
    data class Percent(val bps: Int) : Discount
}

/** One priced line. [grossPaise] = unit price x qty, at the price shown on the menu. */
data class TaxLine(
    val key: String,
    val grossPaise: Long,
    val taxBps: Int,
    val discountable: Boolean = true,
)

data class TaxInput(
    val items: List<TaxLine>,
    val charges: List<TaxLine> = emptyList(),
    val mode: TaxMode,
    val priceInclusive: Boolean,
    val interState: Boolean,
    val discount: Discount? = null,
    val roundOff: Boolean = true,
)

data class RateRow(val taxBps: Int, val taxable: Long, val cgst: Long, val sgst: Long, val igst: Long) {
    val tax get() = cgst + sgst + igst
}

data class TaxResult(
    val itemsGross: Long,
    val chargesGross: Long,
    val discount: Long,
    val taxable: Long,
    val cgst: Long,
    val sgst: Long,
    val igst: Long,
    val roundOff: Long,
    val grandTotal: Long,
    val rows: List<RateRow>,
) {
    val totalTax get() = cgst + sgst + igst
}

/**
 * GST computation for Indian restaurant bills.
 *  - Exclusive: tax added on top of (price - discount), per rate group.
 *  - Inclusive: menu price contains tax; taxable value is backed out per rate group.
 *  - Discount is applied before tax and allocated across discountable lines proportionally
 *    (largest-remainder so the paise always add up exactly).
 *  - Intra-state => equal CGST + SGST; inter-state => IGST.
 *  - Composition / no-tax => no tax lines.
 */
object TaxEngine {

    fun discountAmount(itemsGross: Long, discount: Discount?): Long = when (discount) {
        null -> 0
        is Discount.Flat -> discount.paise.coerceIn(0, itemsGross)
        is Discount.Percent -> Money.divRound(itemsGross * discount.bps.coerceIn(0, 10000), 10000).coerceIn(0, itemsGross)
    }

    /** Proportional allocation with largest remainder; result sums exactly to [total]. */
    fun allocate(total: Long, weights: List<Long>): List<Long> {
        val sum = weights.sum()
        if (total == 0L || sum == 0L) return weights.map { 0L }
        val base = weights.map { it * total / sum }
        var remaining = total - base.sum()
        val order = weights.indices.sortedByDescending { (weights[it] * total) % sum }
        val out = base.toMutableList()
        var i = 0
        while (remaining > 0 && order.isNotEmpty()) {
            out[order[i % order.size]] += 1
            remaining--
            i++
        }
        return out
    }

    fun compute(input: TaxInput): TaxResult {
        require(input.items.all { it.grossPaise >= 0 } && input.charges.all { it.grossPaise >= 0 }) { "Negative line" }
        val itemsGross = input.items.sumOf { it.grossPaise }
        val chargesGross = input.charges.sumOf { it.grossPaise }
        val discIdx = input.items.indices.filter { input.items[it].discountable }
        val discount = discountAmount(discIdx.sumOf { input.items[it].grossPaise }, input.discount)
        val shares = allocate(discount, discIdx.map { input.items[it].grossPaise })
        val lineDisc = LongArray(input.items.size)
        discIdx.forEachIndexed { j, i -> lineDisc[i] = shares[j] }

        // Net amount per tax rate (after discount)
        val netByRate = sortedMapOf<Int, Long>()
        fun rateOf(l: TaxLine) = if (input.mode == TaxMode.GST_REGULAR) l.taxBps else 0
        input.items.forEachIndexed { i, l -> netByRate[rateOf(l)] = (netByRate[rateOf(l)] ?: 0) + l.grossPaise - lineDisc[i] }
        input.charges.forEach { l -> netByRate[rateOf(l)] = (netByRate[rateOf(l)] ?: 0) + l.grossPaise }

        val rows = ArrayList<RateRow>()
        var preRound = 0L
        for ((bps, net) in netByRate) {
            if (input.mode != TaxMode.GST_REGULAR || bps == 0) {
                rows.add(RateRow(0, net, 0, 0, 0))
                preRound += net
                continue
            }
            if (input.priceInclusive) {
                val taxable = Money.divRound(net * 10000, 10000L + bps)
                val tax = net - taxable
                if (input.interState) rows.add(RateRow(bps, taxable, 0, 0, tax))
                else {
                    val c = Money.divRound(tax, 2)
                    rows.add(RateRow(bps, taxable, c, tax - c, 0))
                }
                preRound += net
            } else {
                if (input.interState) {
                    val igst = Money.divRound(net * bps, 10000)
                    rows.add(RateRow(bps, net, 0, 0, igst))
                    preRound += net + igst
                } else {
                    val half = Money.divRound(net * bps, 20000)
                    rows.add(RateRow(bps, net, half, half, 0))
                    preRound += net + half * 2
                }
            }
        }
        // merge zero rows into one
        val merged = rows.groupBy { it.taxBps }.map { (bps, rs) ->
            RateRow(bps, rs.sumOf { it.taxable }, rs.sumOf { it.cgst }, rs.sumOf { it.sgst }, rs.sumOf { it.igst })
        }.sortedBy { it.taxBps }

        val rounded = if (input.roundOff) Money.divRound(preRound, 100) * 100 else preRound
        return TaxResult(
            itemsGross = itemsGross,
            chargesGross = chargesGross,
            discount = discount,
            taxable = merged.sumOf { it.taxable },
            cgst = merged.sumOf { it.cgst },
            sgst = merged.sumOf { it.sgst },
            igst = merged.sumOf { it.igst },
            roundOff = rounded - preRound,
            grandTotal = rounded,
            rows = merged,
        )
    }
}
