package com.tellex.pos.data.repo

import androidx.room.withTransaction
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.PosError
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.core.Validators
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.ExpenseHead
import com.tellex.pos.data.db.ExpenseVoucher
import com.tellex.pos.data.db.PayMode
import com.tellex.pos.data.db.StockTxn
import com.tellex.pos.data.db.StockTxnType
import com.tellex.pos.domain.Accounts
import com.tellex.pos.domain.AuditLogger
import com.tellex.pos.domain.Journal
import com.tellex.pos.core.Perm
import com.tellex.pos.domain.Sequences
import com.tellex.pos.print.DocBuilder
import com.tellex.pos.print.PrintManager
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ExpenseRepository @Inject constructor(
    private val db: AppDatabase,
    private val auth: AuthRepository,
    private val audit: AuditLogger,
    private val seq: Sequences,
    private val printer: PrintManager,
) {
    val heads = db.expenses().heads()
    fun vouchers(from: Long, to: Long) = db.expenses().vouchers(from, to)

    suspend fun saveHead(h: ExpenseHead) {
        val (actor, _) = auth.authorize(Perm.EXPENSES, null)
        val name = Validators.cleanName(h.name, 40)
        if (name.isEmpty()) throw PosError(L("Enter expense head name.", "खर्च का नाम लिखें।"))
        db.withTransaction { val id = db.expenses().upsertHead(h.copy(name = name, uuid = if (h.id == 0L) h.uuid else db.expenses().head(h.id)?.uuid?.takeIf { it.isNotEmpty() } ?: h.uuid)); audit.log(actor, "EXPENSE_HEAD_SAVE", "expense_head", if (h.id == 0L) id else h.id, name) }
    }

    private fun journal(v: ExpenseVoucher, date: Long) =
        Journal(date, "EXPENSE", v.id, "Expense #${v.voucherNo} ${v.paidTo}".trim()).dr(Accounts.expense(v.headId), v.amount).cr(CustomerRepository.modeAccount(v.mode), v.amount)

    private fun validate(amount: Long, mode: PayMode) {
        if (amount <= 0 || amount > Money.MAX_PAISE) throw PosError(L("Enter a valid amount.", "सही राशि लिखें।"))
        if (mode !in listOf(PayMode.CASH, PayMode.UPI, PayMode.CARD)) throw PosError(L("Choose Cash, UPI or Card.", "कैश, UPI या कार्ड चुनें।"))
    }

    suspend fun create(headId: Long, date: Long, amount: Long, mode: PayMode, paidTo: String, note: String): Long {
        val (actor, _) = auth.authorize(Perm.EXPENSES, null)
        validate(amount, mode)
        return db.withTransaction {
            db.expenses().head(headId) ?: throw PosError(L("Choose expense head.", "खर्च का प्रकार चुनें।"))
            val now = System.currentTimeMillis()
            val v = ExpenseVoucher(uuid = UUID.randomUUID().toString(), voucherNo = seq.next("VOUCHER"), headId = headId, date = date, amount = amount, mode = mode,
                paidTo = Validators.cleanName(paidTo, 60), note = note.trim().take(200), workPeriodId = db.workPeriods().current()?.id, createdBy = actor.id, createdAt = now, updatedAt = now)
            val id = db.expenses().insertVoucher(v)
            db.ledger().insertAll(journal(v.copy(id = id), now).build())
            audit.log(actor, "EXPENSE_CREATE", "expense", id, "#${v.voucherNo} ${Money.plain(amount)} $mode")
            id
        }
    }

    /** Edit = reverse the old ledger entry and post the new one, so books always reconcile. */
    suspend fun update(id: Long, headId: Long, date: Long, amount: Long, mode: PayMode, paidTo: String, note: String, approval: String?) {
        val (actor, approver) = auth.authorize(Perm.EDIT_EXPENSE, approval)
        validate(amount, mode)
        db.withTransaction {
            val old = db.expenses().voucher(id)?.takeIf { !it.deleted } ?: throw PosError(L("Voucher not found.", "वाउचर नहीं मिला।"))
            val now = System.currentTimeMillis()
            // corrections are booked on the voucher's original date so today's cash drawer is not disturbed
            db.ledger().insertAll(journal(old, old.createdAt).reversed().build())
            val nv = old.copy(headId = headId, date = date, amount = amount, mode = mode, paidTo = Validators.cleanName(paidTo, 60), note = note.trim().take(200), updatedAt = now)
            db.expenses().updateVoucher(nv)
            db.ledger().insertAll(journal(nv, old.createdAt).build())
            audit.log(actor, "EXPENSE_UPDATE", "expense", id, "${Money.plain(old.amount)}->${Money.plain(amount)} ${old.mode}->$mode", approver)
        }
    }

    suspend fun delete(id: Long, approval: String?) {
        val (actor, approver) = auth.authorize(Perm.EDIT_EXPENSE, approval)
        db.withTransaction {
            val old = db.expenses().voucher(id)?.takeIf { !it.deleted } ?: throw PosError(L("Voucher not found.", "वाउचर नहीं मिला।"))
            val now = System.currentTimeMillis()
            db.ledger().insertAll(journal(old, old.createdAt).reversed().build())
            db.expenses().updateVoucher(old.copy(deleted = true, updatedAt = now))
            audit.log(actor, "EXPENSE_DELETE", "expense", id, "#${old.voucherNo} ${Money.plain(old.amount)}", approver)
        }
    }

    suspend fun print(id: Long) {
        val v = db.expenses().voucher(id) ?: return
        val head = db.expenses().head(v.headId)?.name ?: ""
        val p = db.settings().profile()
        printer.enqueueDoc("Voucher #${v.voucherNo}", DocBuilder().center(p?.name ?: "", 1, true).center("PAYMENT VOUCHER", 1, true).hr()
            .lr("Voucher #${v.voucherNo}", TimeUtil.date(v.date)).lr("Head", head).lr("Paid to", v.paidTo).lr("Mode", v.mode.name)
            .apply { if (v.note.isNotBlank()) text("Note: ${v.note}") }.hr().lr("AMOUNT", Money.format(v.amount), 1, true)
            .feed(2).lr("Paid by ________", "Received ________").build())
    }
}

@Singleton
class StockRepository @Inject constructor(
    private val db: AppDatabase,
    private val auth: AuthRepository,
    private val audit: AuditLogger,
) {
    fun history(itemId: Long) = db.stock().forItem(itemId)

    /** [qty] positive = stock in; negative = stock out / wastage. */
    suspend fun adjust(itemId: Long, qty: Long, type: StockTxnType, reason: String) {
        val (actor, _) = auth.authorize(Perm.STOCK, null)
        if (qty == 0L || kotlin.math.abs(qty) > 1_000_000) throw PosError(L("Enter a valid quantity.", "सही मात्रा लिखें।"))
        if (type == StockTxnType.SALE || type == StockTxnType.SALE_REVERSAL) throw PosError(L("Invalid stock entry type.", "गलत स्टॉक एंट्री।"))
        db.withTransaction {
            val mi = db.masters().item(itemId) ?: throw PosError(L("Item not found.", "आइटम नहीं मिला।"))
            if (!mi.trackStock) throw PosError(L("Turn on stock tracking for this item first (Menu items).", "पहले इस आइटम का स्टॉक ट्रैकिंग चालू करें (मेनू आइटम)।"))
            val now = System.currentTimeMillis()
            db.masters().adjustStock(itemId, qty, now)
            db.stock().insert(StockTxn(menuItemId = itemId, type = type, qty = qty, reason = reason.trim().take(120), createdBy = actor.id, createdAt = now))
            audit.log(actor, "STOCK_${type.name}", "menu_item", itemId, "${mi.name} qty=$qty ${reason.take(80)}")
        }
    }
}
