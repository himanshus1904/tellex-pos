package com.tellex.pos.domain

import com.tellex.pos.data.db.LedgerEntry
import java.util.UUID

/** The chart of accounts now lives in shared core (also used by the cloud). */
typealias Accounts = com.tellex.pos.core.Accounts

/** Builds a balanced double-entry transaction. [build] throws if debits != credits. */
class Journal(private val date: Long, private val refType: String, private val refId: Long, private val narration: String) {
    private val txnId = UUID.randomUUID().toString()
    private val rows = ArrayList<LedgerEntry>()

    fun dr(account: String, amount: Long) = apply { if (amount != 0L) add(account, amount, true) }
    fun cr(account: String, amount: Long) = apply { if (amount != 0L) add(account, amount, false) }

    private fun add(account: String, amount: Long, debit: Boolean) {
        // negative amount flips side so the journal always stores positives
        val d = if (amount < 0) !debit else debit
        val a = kotlin.math.abs(amount)
        rows += LedgerEntry(txnId = txnId, date = date, account = account, debit = if (d) a else 0, credit = if (d) 0 else a, refType = refType, refId = refId, narration = narration)
    }

    /** Reverse every row (used when a bill / receipt is voided). */
    fun reversed(): Journal {
        val j = Journal(date, refType, refId, "Reversal: $narration")
        rows.forEach { j.rows += it.copy(txnId = j.txnId, debit = it.credit, credit = it.debit, narration = j.narration) }
        return j
    }

    fun build(): List<LedgerEntry> {
        val dr = rows.sumOf { it.debit }
        val cr = rows.sumOf { it.credit }
        check(dr == cr) { "Unbalanced journal ($refType#$refId): Dr=$dr Cr=$cr" }
        return rows.toList()
    }
}
