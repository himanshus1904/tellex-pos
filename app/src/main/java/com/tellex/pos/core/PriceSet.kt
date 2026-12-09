package com.tellex.pos.core

/**
 * An item's (or size's) prices per order type, paise. Missing prices fall back exactly as the restaurant expects:
 * takeaway → dine-in; delivery → takeaway → dine-in; Swiggy / Zomato → delivery → dine-in. Shared by device and cloud.
 */
data class PriceSet(val dineIn: Long, val takeaway: Long? = null, val delivery: Long? = null, val swiggy: Long? = null, val zomato: Long? = null) {
    fun forType(type: String): Long = when (type) {
        "TAKEAWAY" -> takeaway ?: dineIn
        "DELIVERY" -> delivery ?: takeaway ?: dineIn
        "SWIGGY" -> swiggy ?: delivery ?: dineIn
        "ZOMATO" -> zomato ?: delivery ?: dineIn
        else -> dineIn                                   // DINE_IN, EXPRESS
    }
}
