@file:UseSerializers(com.tellex.cloud.UuidSerializer::class, com.tellex.cloud.InstantMillisSerializer::class)

package com.tellex.cloud.pos

import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

import com.tellex.cloud.Db
import com.tellex.cloud.Devices
import com.tellex.cloud.Tx
import com.tellex.cloud.uuid
import com.tellex.pos.core.Accounts
import com.tellex.pos.core.JournalLines
import com.tellex.pos.core.Money
import com.tellex.pos.core.Perm
import com.tellex.pos.core.Validators
import java.time.Duration
import java.time.Instant
import java.util.UUID

@Serializable data class ExpenseHeadRow(val id: UUID, val name: String, val active: Boolean)

@Serializable data class ExpenseIn(
    val headId: UUID, val spentAt: Instant, val amount: Long, val mode: String, val paidTo: String = "", val note: String = "",
)

@Serializable data class VoucherRow(
    val id: UUID, val no: Long, val headId: UUID, val head: String, val spentAt: Long, val amount: Long, val mode: String,
    val paidTo: String, val note: String, val deleted: Boolean, val by: String, val createdAt: Long,
)

/** Expense heads (shared by the business) and payment vouchers (per outlet), ported from ExpenseRepository. */
class Expenses(private val db: Db, private val devices: Devices, private val events: PosEvents = PosEvents.None) {

    // ---------------------------------------------------------------- heads

    suspend fun heads(who: Who, includeInactive: Boolean = false): List<ExpenseHeadRow> = db.tx(who.scope) {
        who.requireRead(Perm.EXPENSES)
        query("SELECT id, name, active FROM expense_heads WHERE business_id = ? AND (active OR ?) ORDER BY lower(name)", who.businessId, includeInactive) {
            ExpenseHeadRow(it.uuid("id")!!, it.getString("name"), it.getBoolean("active"))
        }
    }

    /** Create ([id] null) or rename / switch off a head. Old vouchers keep pointing at it. */
    suspend fun saveHead(who: Who, id: UUID?, name: String, active: Boolean = true): UUID {
        val n = Validators.cleanName(name, 40)
        if (n.isEmpty()) rule("Enter expense head name.", "खर्च का नाम लिखें।")
        return db.tx(who.scope) {
            authorize(devices, who, Perm.EXPENSES)
            val dup = one("SELECT id FROM expense_heads WHERE business_id = ? AND lower(name) = lower(?) AND active", who.businessId, n) { it.uuid("id") }
            if (active && dup != null && dup != id) rule("An expense head with this name already exists.", "इस नाम का खर्च पहले से है।")
            val hid = if (id == null) {
                one("INSERT INTO expense_heads(business_id, name, active) VALUES (?, ?, ?) RETURNING id", who.businessId, n, active) { it.uuid("id")!! }!!
            } else {
                if (update("UPDATE expense_heads SET name = ?, active = ? WHERE id = ? AND business_id = ?", n, active, id, who.businessId) == 0)
                    rule("Expense head not found.", "खर्च का प्रकार नहीं मिला।")
                id
            }
            posAudit(who, "EXPENSE_HEAD_SAVE", "expense_head", hid, "$n active=$active")
            hid
        }
    }

    // ---------------------------------------------------------------- vouchers

    private class Old(val no: Long, val headId: UUID, val amount: Long, val mode: String, val paidTo: String, val createdAt: Instant)

    private fun journal(voucherId: UUID, no: Long, headId: UUID, amount: Long, mode: String, paidTo: String) =
        JournalLines("EXPENSE", voucherId.toString(), "Expense #$no $paidTo".trim())
            .dr(Accounts.expense(headId), amount).cr(moneyAccount(mode), amount)

    private fun clean(e: ExpenseIn): ExpenseIn {
        if (e.amount !in 1..Money.MAX_PAISE) rule("Enter a valid amount.", "सही राशि लिखें।")
        if (e.mode !in MONEY_MODES) rule("Choose Cash, UPI or Card.", "कैश, UPI या कार्ड चुनें।")
        val now = Instant.now()
        if (e.spentAt.isAfter(now.plus(Duration.ofDays(1)))) rule("The expense date cannot be in the future.", "खर्च की तारीख आगे की नहीं हो सकती।")
        if (e.spentAt.isBefore(now.minus(Duration.ofDays(400)))) rule("The expense date is too old.", "खर्च की तारीख बहुत पुरानी है।")
        return e.copy(paidTo = Validators.cleanName(e.paidTo, 60), note = e.note.trim().take(200))
    }

    private fun Tx.requireHead(who: Who, headId: UUID) {
        one("SELECT 1 FROM expense_heads WHERE id = ? AND business_id = ? AND active", headId, who.businessId) { true }
            ?: rule("Choose expense head.", "खर्च का प्रकार चुनें।")
    }

    /** A new voucher at [who]'s outlet. Idempotent on [requestId]. */
    suspend fun create(who: Who, input: ExpenseIn, requestId: String? = null): Pair<UUID, Long> {
        val e = clean(input)
        requestId?.let(::checkRequestId)
        return db.tx(who.scope) {
            authorize(devices, who, Perm.EXPENSES)
            val out = who.outletId
            if (requestId != null) {
                lockRequest(out, requestId)
                one("SELECT id, voucher_no, amount FROM expense_vouchers WHERE outlet_id = ? AND request_id = ?", out, requestId) {
                    if (it.getLong("amount") != e.amount) rule("This request was already used. Please try again.", "यह अनुरोध पहले ही इस्तेमाल हो चुका है। फिर से कोशिश करें।")
                    it.uuid("id")!! to it.getLong("voucher_no")
                }?.let { return@tx it }
            }
            val day = one("SELECT id FROM work_periods WHERE outlet_id = ? AND closed_at IS NULL FOR SHARE", out) { it.uuid("id") }
            requireHead(who, e.headId)
            val no = nextSeq(out, "VOUCHER")
            val id = one("""INSERT INTO expense_vouchers(outlet_id, voucher_no, head_id, spent_at, amount, mode, paid_to, note, work_period_id, created_by, created_by_account, request_id)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
                out, no, e.headId, e.spentAt, e.amount, e.mode, e.paidTo, e.note, day, who.staffId, who.accountId, requestId) { it.uuid("id")!! }!!
            postJournal(out, journal(id, no, e.headId, e.amount, e.mode, e.paidTo))
            posAudit(who, "EXPENSE_CREATE", "expense", id, "#$no ${Money.plain(e.amount)} ${e.mode}")
            events.changed(this, out, "expenses")
            id to no
        }
    }

    private fun Tx.lockVoucher(who: Who, id: UUID): Old =
        one("SELECT voucher_no, head_id, amount, mode, paid_to, created_at FROM expense_vouchers WHERE id = ? AND outlet_id = ? AND NOT deleted FOR UPDATE", id, who.outletId) {
            Old(it.getLong("voucher_no"), it.uuid("head_id")!!, it.getLong("amount"), it.getString("mode"), it.getString("paid_to"), it.getTimestamp("created_at").toInstant())
        } ?: rule("Voucher not found.", "वाउचर नहीं मिला।")

    /**
     * Edit = reverse the old journal and post the new one. Both are dated when the voucher was first made, so a later
     * correction does not disturb today's cash drawer.
     */
    suspend fun update(who: Who, id: UUID, input: ExpenseIn, approval: String? = null) {
        val e = clean(input)
        db.tx(who.scope) {
            val approver = authorize(devices, who, Perm.EDIT_EXPENSE, approval)
            val old = lockVoucher(who, id)
            requireHead(who, e.headId)
            postJournal(who.outletId, journal(id, old.no, old.headId, old.amount, old.mode, old.paidTo).reversed(), at = old.createdAt)
            update("""UPDATE expense_vouchers SET head_id = ?, spent_at = ?, amount = ?, mode = ?, paid_to = ?, note = ?, updated_at = now() WHERE id = ?""",
                e.headId, e.spentAt, e.amount, e.mode, e.paidTo, e.note, id)
            postJournal(who.outletId, journal(id, old.no, e.headId, e.amount, e.mode, e.paidTo), at = old.createdAt)
            posAudit(who, "EXPENSE_UPDATE", "expense", id, "#${old.no} ${Money.plain(old.amount)}->${Money.plain(e.amount)} ${old.mode}->${e.mode}", approver)
            events.changed(this, who.outletId, "expenses")
        }
    }

    suspend fun delete(who: Who, id: UUID, approval: String? = null) {
        db.tx(who.scope) {
            val approver = authorize(devices, who, Perm.EDIT_EXPENSE, approval)
            val old = lockVoucher(who, id)
            postJournal(who.outletId, journal(id, old.no, old.headId, old.amount, old.mode, old.paidTo).reversed(), at = old.createdAt)
            update("UPDATE expense_vouchers SET deleted = true, updated_at = now() WHERE id = ?", id)
            posAudit(who, "EXPENSE_DELETE", "expense", id, "#${old.no} ${Money.plain(old.amount)}", approver)
            events.changed(this, who.outletId, "expenses")
        }
    }

    /** Vouchers spent in [from, to), newest first. */
    suspend fun list(who: Who, from: Instant, to: Instant, includeDeleted: Boolean = false): List<VoucherRow> {
        if (!to.isAfter(from)) rule("Choose a valid date range.", "सही तारीख चुनें।")
        who.requireRead(Perm.EXPENSES)
        return db.tx(who.scope) {
            query("""SELECT v.id, v.voucher_no, v.head_id, h.name AS head, v.spent_at, v.amount, v.mode, v.paid_to, v.note, v.deleted, v.created_at,
                            COALESCE(s.name, a.name, '') AS by
                     FROM expense_vouchers v JOIN expense_heads h ON h.id = v.head_id
                     LEFT JOIN staff s ON s.id = v.created_by LEFT JOIN accounts a ON a.id = v.created_by_account
                     WHERE v.outlet_id = ? AND v.spent_at >= ? AND v.spent_at < ? AND (NOT v.deleted OR ?)
                     ORDER BY v.spent_at DESC, v.voucher_no DESC LIMIT 5000""", who.outletId, from, to, includeDeleted) {
                VoucherRow(it.uuid("id")!!, it.getLong("voucher_no"), it.uuid("head_id")!!, it.getString("head"), it.getTimestamp("spent_at").time,
                    it.getLong("amount"), it.getString("mode"), it.getString("paid_to"), it.getString("note"), it.getBoolean("deleted"),
                    it.getString("by"), it.getTimestamp("created_at").time)
            }
        }
    }

    suspend fun print(who: Who, id: UUID) = db.tx(who.scope) {
        who.requireRead(Perm.EXPENSES)
        one("SELECT 1 FROM expense_vouchers WHERE id = ? AND outlet_id = ?", id, who.outletId) { true } ?: rule("Voucher not found.", "वाउचर नहीं मिला।")
        events.voucherPrint(this, who.outletId, id)
    }
}

@Serializable data class StockRow(val itemId: UUID, val code: String, val name: String, val category: String, val qty: Long, val lowAlert: Long, val available: Boolean) {
    val low get() = qty <= lowAlert
}
@Serializable data class StockTxnRow(val at: Long, val type: String, val qty: Long, val reason: String, val by: String)

/** Stock entries for items with stock tracking on (ported from StockRepository). Sales move stock in [Billing]. */
class Stock(private val db: Db, private val devices: Devices, private val events: PosEvents = PosEvents.None) {
    companion object {
        val ENTRY_TYPES = setOf("IN", "OUT", "ADJUST")
        const val MAX_QTY = 1_000_000L
    }

    /** [qty] > 0 adds stock, < 0 removes it (wastage, staff meal, count correction). */
    suspend fun adjust(who: Who, itemId: UUID, qty: Long, type: String, reason: String) {
        if (qty == 0L || kotlin.math.abs(qty) > MAX_QTY) rule("Enter a valid quantity.", "सही मात्रा लिखें।")
        if (type !in ENTRY_TYPES) rule("Invalid stock entry type.", "गलत स्टॉक एंट्री।")
        if (type == "IN" && qty < 0 || type == "OUT" && qty > 0) rule("Stock in must add and stock out must remove.", "स्टॉक इन जोड़ता है और स्टॉक आउट घटाता है।")
        val why = reason.trim().take(120)
        if (type != "IN" && why.isEmpty()) rule("Enter the reason.", "कारण लिखें।")
        db.tx(who.scope) {
            authorize(devices, who, Perm.STOCK)
            val (name, track) = one("SELECT name, track_stock FROM menu_items WHERE id = ? AND business_id = ?", itemId, who.businessId) {
                it.getString(1) to it.getBoolean(2)
            } ?: rule("Item not found.", "आइटम नहीं मिला।")
            if (!track) rule("Turn on stock tracking for this item first (Menu items).", "पहले इस आइटम का स्टॉक ट्रैकिंग चालू करें (मेनू आइटम)।")
            update("""INSERT INTO outlet_item_settings(outlet_id, item_id, stock_qty) VALUES (?, ?, ?)
                      ON CONFLICT (outlet_id, item_id) DO UPDATE SET stock_qty = outlet_item_settings.stock_qty + EXCLUDED.stock_qty, updated_at = now()""",
                who.outletId, itemId, qty)
            update("INSERT INTO stock_txns(outlet_id, item_id, type, qty, reason, created_by, created_by_account) VALUES (?, ?, ?, ?, ?, ?, ?)",
                who.outletId, itemId, type, qty, why, who.staffId, who.accountId)
            posAudit(who, "STOCK_$type", "menu_item", itemId, "$name qty=$qty ${why.take(80)}".trim())
            events.changed(this, who.outletId, "menu", "stock")
        }
    }

    /** Current stock of every tracked item sold at this outlet. */
    suspend fun current(who: Who): List<StockRow> = db.tx(who.scope) {
        query("""SELECT m.id, m.code, m.name, c.name AS category, COALESCE(s.stock_qty, 0) AS qty, m.low_stock_alert, COALESCE(s.available, true) AS available
                 FROM menu_items m JOIN menu_categories c ON c.id = m.category_id
                 LEFT JOIN outlet_item_settings s ON s.item_id = m.id AND s.outlet_id = ?
                 WHERE m.business_id = ? AND m.track_stock AND m.active AND NOT COALESCE(s.hidden, false)
                 ORDER BY c.sort_order, lower(m.name)""", who.outletId, who.businessId) {
            StockRow(it.uuid("id")!!, it.getString("code"), it.getString("name"), it.getString("category"), it.getLong("qty"), it.getLong("low_stock_alert"), it.getBoolean("available"))
        }
    }

    suspend fun history(who: Who, itemId: UUID, limit: Int = 200): List<StockTxnRow> = db.tx(who.scope) {
        who.requireRead(Perm.STOCK)
        query("""SELECT t.created_at, t.type, t.qty, t.reason, COALESCE(s.name, a.name, '') AS by FROM stock_txns t
                 LEFT JOIN staff s ON s.id = t.created_by LEFT JOIN accounts a ON a.id = t.created_by_account
                 WHERE t.outlet_id = ? AND t.item_id = ? ORDER BY t.created_at DESC LIMIT ?""", who.outletId, itemId, limit.coerceIn(1, 1000)) {
            StockTxnRow(it.getTimestamp("created_at").time, it.getString("type"), it.getLong("qty"), it.getString("reason"), it.getString("by"))
        }
    }
}
