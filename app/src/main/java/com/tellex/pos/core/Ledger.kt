package com.tellex.pos.core

// Shared by the Android app and the cloud: the chart of accounts and the double-entry rules.

object Accounts {
    const val SALES = "Sales"
    const val CGST = "Output CGST"
    const val SGST = "Output SGST"
    const val IGST = "Output IGST"
    const val ROUND_OFF = "Round Off"
    const val CASH = "Cash"
    const val CARD = "Card"
    const val UPI = "UPI"
    const val WALLET = "Customer Wallets"
    const val DISCOUNT = "Discount Allowed"
    const val BANK = "Bank"
    const val AGG_FEES = "Aggregator Commission & Fees"
    const val GST_INPUT_FEES = "GST Input on Aggregator Fees"
    const val TDS_RECEIVABLE = "TDS Receivable"
    const val TCS_RECEIVABLE = "TCS Receivable"
    /** GST on food the platform collected and deposited itself under s.9(5); offsets the output GST on those bills. */
    const val GST_BY_PLATFORM = "GST Paid by Aggregator (9(5))"
    const val AGG_OTHER = "Aggregator Other Deductions"
    fun online(platform: String) = "Online:$platform"
    /** [id] is the device's row id or the cloud's uuid. */
    fun customer(id: Any) = "Customer:$id"
    fun expense(headId: Any) = "Expense:$headId"
}

/** One side of one account in a journal; amounts are positive paise. */
data class JournalLine(val account: String, val debit: Long, val credit: Long)

/**
 * Builds a balanced double-entry transaction. A negative amount moves to the other side, so stored amounts are always
 * positive. [lines] throws if debits != credits, so an unbalanced journal can never be saved.
 */
class JournalLines(val refType: String, val refId: String, val narration: String) {
    private val rows = ArrayList<JournalLine>()

    fun dr(account: String, amount: Long) = apply { if (amount != 0L) add(account, amount, true) }
    fun cr(account: String, amount: Long) = apply { if (amount != 0L) add(account, amount, false) }

    private fun add(account: String, amount: Long, debit: Boolean) {
        val d = if (amount < 0) !debit else debit
        val a = kotlin.math.abs(amount)
        rows += JournalLine(account, if (d) a else 0, if (d) 0 else a)
    }

    /** Every row on the other side (used when a bill, receipt or payout is voided). */
    fun reversed(): JournalLines {
        val j = JournalLines(refType, refId, "Reversal: $narration")
        rows.forEach { j.rows += JournalLine(it.account, it.credit, it.debit) }
        return j
    }

    fun lines(): List<JournalLine> {
        val dr = rows.sumOf { it.debit }
        val cr = rows.sumOf { it.credit }
        check(dr == cr) { "Unbalanced journal ($refType#$refId): Dr=$dr Cr=$cr" }
        return rows.toList()
    }
}
