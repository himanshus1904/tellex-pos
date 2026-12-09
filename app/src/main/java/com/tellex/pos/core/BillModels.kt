package com.tellex.pos.core

import kotlinx.serialization.Serializable

// Stored inside every bill (items / tax rows / charges) and read by printing, the bill link and reports.
// Shared by the device and the cloud so both write the same shape.

@Serializable
data class BillLine(
    val name: String,
    val nameHi: String = "",
    val qty: Int,
    val rate: Long,
    val amount: Long,
    val taxBps: Int,
    val isNc: Boolean = false,
    val isVeg: Boolean = true,
    /** Chosen add-ons, printed under the line ("+ Cheese, + Olives"). */
    val detail: String = "",
)

@Serializable
data class ChargeLine(val label: String, val amount: Long, val taxBps: Int)

@Serializable
data class TaxRowDto(val taxBps: Int, val taxable: Long, val cgst: Long, val sgst: Long, val igst: Long)

/** An add-on as chosen on an order line (frozen copy; prices per unit of the item). */
@Serializable
data class AddonPickDto(val id: String, val name: String, val price: Long, val nameHi: String = "")
