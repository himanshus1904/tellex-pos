package com.tellex.pos.core

object Validators {
    private val GSTIN_REGEX = Regex("^[0-9]{2}[A-Z]{5}[0-9]{4}[A-Z][1-9A-Z]Z[0-9A-Z]$")
    private const val GST_CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"

    /** Validates GSTIN format and its mod-36 check digit. */
    fun isValidGstin(raw: String): Boolean {
        val g = raw.trim().uppercase()
        if (!GSTIN_REGEX.matches(g)) return false
        var sum = 0
        for (i in 0 until 14) {
            val v = GST_CHARS.indexOf(g[i])
            val prod = v * (if (i % 2 == 0) 1 else 2)
            sum += prod / 36 + prod % 36
        }
        val check = (36 - sum % 36) % 36
        return GST_CHARS[check] == g[14]
    }

    fun isValidIndianMobile(raw: String): Boolean = Regex("^[6-9][0-9]{9}$").matches(raw.trim())

    fun isValidFssai(raw: String): Boolean = Regex("^[0-9]{14}$").matches(raw.trim())

    fun isValidUpiId(raw: String): Boolean = Regex("^[a-zA-Z0-9._-]{2,256}@[a-zA-Z][a-zA-Z0-9.]{1,64}$").matches(raw.trim())

    fun isValidIpv4(raw: String): Boolean {
        val p = raw.trim().split(".")
        return p.size == 4 && p.all { s -> s.isNotEmpty() && s.length <= 3 && s.all { it.isDigit() } && s.toInt() in 0..255 }
    }

    fun cleanName(raw: String, max: Int = 60): String = raw.trim().replace(Regex("\\s+"), " ").take(max)
}
