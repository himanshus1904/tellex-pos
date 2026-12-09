package com.tellex.pos.core

/**
 * All money in the app is stored as Long paise (1 rupee = 100 paise). Never use Float/Double for money.
 */
object Money {
    const val MAX_PAISE: Long = 99_99_99_999_00L // ₹99,99,99,999 hard ceiling to stop fat-finger entries

    /** Indian grouping: 1,25,000.00 */
    fun format(paise: Long, symbol: String = "₹", showDecimals: Boolean = true): String {
        val negative = paise < 0
        val abs = kotlin.math.abs(paise)
        val rupees = abs / 100
        val p = (abs % 100).toInt()
        val grouped = groupIndian(rupees)
        val body = if (showDecimals) "$grouped.${p.toString().padStart(2, '0')}" else grouped
        return (if (negative) "-" else "") + symbol + body
    }

    /** Compact for tiles: ₹1,250 (drops .00 but keeps paise when present). */
    fun short(paise: Long, symbol: String = "₹"): String =
        format(paise, symbol, showDecimals = paise % 100 != 0L)

    /** Plain number for printing / CSV: 1250.50 */
    fun plain(paise: Long): String {
        val negative = paise < 0
        val abs = kotlin.math.abs(paise)
        return (if (negative) "-" else "") + "${abs / 100}.${(abs % 100).toString().padStart(2, '0')}"
    }

    fun groupIndian(n: Long): String {
        val s = n.toString()
        if (s.length <= 3) return s
        val last3 = s.takeLast(3)
        var rest = s.dropLast(3)
        val parts = ArrayList<String>()
        while (rest.length > 2) {
            parts.add(0, rest.takeLast(2))
            rest = rest.dropLast(2)
        }
        if (rest.isNotEmpty()) parts.add(0, rest)
        return parts.joinToString(",") + "," + last3
    }

    /**
     * Parse user input like "120", "120.5", "1,20,000.75" into paise.
     * Returns null for anything invalid (negative, >2 decimals, letters, too large).
     */
    fun parse(input: String): Long? {
        val t = input.trim().replace(",", "").replace("₹", "")
        if (t.isEmpty()) return null
        if (!Regex("^\\d{1,10}(\\.\\d{0,2})?$").matches(t)) return null
        val parts = t.split(".")
        val rupees = parts[0].toLongOrNull() ?: return null
        val paise = if (parts.size > 1 && parts[1].isNotEmpty()) parts[1].padEnd(2, '0').toLong() else 0L
        val v = rupees * 100 + paise
        return if (v > MAX_PAISE) null else v
    }

    /** For pre-filling text fields: 12050 -> "120.50", 12000 -> "120" */
    fun toInput(paise: Long?): String {
        if (paise == null) return ""
        return if (paise % 100 == 0L) (paise / 100).toString() else plain(paise)
    }

    /** num/den rounded half-up, for non-negative values. */
    fun divRound(num: Long, den: Long): Long {
        require(den > 0)
        return if (num >= 0) (num * 2 + den) / (den * 2) else -((-num * 2 + den) / (den * 2))
    }
}

/** Percent stored as basis points: 5% = 500 bps. */
object Bps {
    fun format(bps: Int): String = if (bps % 100 == 0) "${bps / 100}%" else "${bps / 100}.${(bps % 100).toString().padStart(2, '0').trimEnd('0')}%"
    fun parse(input: String): Int? {
        val t = input.trim().removeSuffix("%").trim()
        if (!Regex("^\\d{1,3}(\\.\\d{0,2})?$").matches(t)) return null
        val parts = t.split(".")
        val whole = parts[0].toInt()
        val frac = if (parts.size > 1 && parts[1].isNotEmpty()) parts[1].padEnd(2, '0').toInt() else 0
        val v = whole * 100 + frac
        return if (v in 0..10000) v else null
    }
}
