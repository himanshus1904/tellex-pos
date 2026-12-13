package com.tellex.pos.core

/**
 * The product name and the legal line, in one place for the app and the server (the website has the same strings in
 * web/src/brand.ts). The year is read from the clock when used, so it never goes stale.
 */
object Brand {
    const val PRODUCT = "DineX"
    /** The company that owns DineX. It appears only in the copyright line, never as the product name. */
    const val LEGAL = "Tellex Communications Private Limited"
    /** For narrow places such as a 58 mm receipt. */
    const val LEGAL_SHORT = "Tellex Communications Pvt Ltd"

    fun year(): Int = java.time.Year.now().value

    /** "© 2026 Tellex Communications Private Limited. All rights reserved." */
    fun copyright(year: Int = year()): String = "© $year $LEGAL. All rights reserved."

    /** Two short lines for the bottom of a receipt. */
    fun receiptLines(year: Int = year()): List<String> = listOf("Powered by $PRODUCT", "© $year $LEGAL_SHORT")

    /** One line for the public bill page and exports. */
    fun poweredBy(year: Int = year()): String = "Powered by $PRODUCT · © $year $LEGAL"
}
