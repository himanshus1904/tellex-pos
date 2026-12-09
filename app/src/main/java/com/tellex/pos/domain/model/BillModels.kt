package com.tellex.pos.domain.model

import com.tellex.pos.core.TaxResult
import com.tellex.pos.data.db.PayMode
import com.tellex.pos.data.db.PosOrder

typealias BillLine = com.tellex.pos.core.BillLine
typealias ChargeLine = com.tellex.pos.core.ChargeLine
typealias TaxRowDto = com.tellex.pos.core.TaxRowDto

data class BillPreview(
    val orders: List<PosOrder>,
    val lines: List<BillLine>,
    val charges: List<ChargeLine>,
    val tax: TaxResult,
    val ncValue: Long,
    val unsentCount: Int,
)

data class PayInput(
    val mode: PayMode,
    val amount: Long,
    val reference: String = "",
    val customerId: Long? = null,
)
