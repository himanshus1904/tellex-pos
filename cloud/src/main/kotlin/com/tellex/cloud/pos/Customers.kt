@file:UseSerializers(com.tellex.cloud.UuidSerializer::class, com.tellex.cloud.InstantMillisSerializer::class)

package com.tellex.cloud.pos

import com.tellex.pos.cloudproto.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

import com.tellex.cloud.Db
import com.tellex.cloud.Devices
import com.tellex.cloud.Tx
import com.tellex.cloud.uuid
import com.tellex.pos.core.Accounts
import com.tellex.pos.core.Csv
import com.tellex.pos.core.JournalLines
import com.tellex.pos.core.Money
import com.tellex.pos.core.Perm
import com.tellex.pos.core.Validators
import java.time.Instant
import java.util.UUID

/** The modes money can come in or go out by at the counter (credit and wallet are not money). */
val MONEY_MODES = setOf("CASH", "CARD", "UPI")

internal fun moneyAccount(mode: String) = when (mode) {
    "CASH" -> Accounts.CASH
    "CARD" -> Accounts.CARD
    "UPI" -> Accounts.UPI
    else -> rule("Choose Cash, UPI or Card.", "कैश, UPI या कार्ड चुनें।")
}



@Serializable data class LedgerRow(val at: Long, val narration: String, val debit: Long, val credit: Long, val balance: Long)
@Serializable data class ImportRes(val added: Int, val errors: List<String>)

/**
 * Customers, credit dues, dues receipts, wallet top-ups and the customer ledger (ported from CustomerRepository).
 * Customers belong to the business; outstanding and wallet balance are kept per outlet so each outlet's books balance.
 */
class Customers(private val db: Db, private val devices: Devices, private val events: PosEvents = PosEvents.None) {

    companion object {
        const val MAX_IMPORT_ROWS = 5000
        private const val COLS = """c.id, c.name, c.phone, c.address, c.gstin, c.active, c.msg_consent_at IS NOT NULL AS consent, c.msg_opt_out,
            COALESCE(a.is_credit, false) AS is_credit, COALESCE(a.credit_limit, 0) AS credit_limit,
            COALESCE(a.outstanding, 0) AS outstanding, COALESCE(a.wallet_balance, 0) AS wallet"""
        private const val FROM = "customers c LEFT JOIN customer_accounts a ON a.customer_id = c.id AND a.outlet_id = ?"

        private fun row(r: java.sql.ResultSet) = CustomerRow(
            r.uuid("id")!!, r.getString("name"), r.getString("phone"), r.getString("address"), r.getString("gstin"), r.getBoolean("active"),
            r.getBoolean("is_credit"), r.getLong("credit_limit"), r.getLong("outstanding"), r.getLong("wallet"), r.getBoolean("consent"), r.getBoolean("msg_opt_out"),
        )

        /** Cleans and checks one customer; the same rules for the form, the order screen and the CSV import. */
        fun clean(c: CustomerIn): CustomerIn {
            val x = c.copy(name = Validators.cleanName(c.name), phone = c.phone.trim(), gstin = c.gstin.trim().uppercase(), address = c.address.trim().take(200))
            if (x.name.isEmpty()) rule("Enter customer name.", "ग्राहक का नाम लिखें।")
            if (!Validators.isValidIndianMobile(x.phone)) rule("Enter a valid 10-digit mobile number.", "सही 10 अंकों का मोबाइल नंबर लिखें।")
            if (x.gstin.isNotEmpty() && !Validators.isValidGstin(x.gstin)) rule("GSTIN is not valid. Please check it.", "GSTIN सही नहीं है। कृपया जाँचें।")
            if (x.creditLimit !in 0..Money.MAX_PAISE) rule("Credit limit cannot be negative.", "उधार सीमा नेगेटिव नहीं हो सकती।")
            return x
        }

        private fun likeEscape(s: String) = s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    }

    /** Customer data is personal: the counter (billing) and people who manage customers may see it. */
    private fun canSee(who: Who) {
        if (who is Who.OnWeb && who.role == com.tellex.cloud.Roles.SUPPORT) return
        if (!who.has(Perm.CUSTOMERS) && !who.has(Perm.BILL_AND_PAY)) throw com.tellex.cloud.denied("Your role cannot see customers.")
    }

    // ---------------------------------------------------------------- reading

    /** By mobile digits or name; at most [limit] rows. Blank [q] lists recent customers. */
    suspend fun search(who: Who, q: String, limit: Int = 50): List<CustomerRow> {
        canSee(who)
        val t = q.trim().take(60)
        val digits = t.filter { it.isDigit() }
        val n = limit.coerceIn(1, 200)
        return db.tx(who.scope) {
            when {
                t.isEmpty() -> query("SELECT $COLS FROM $FROM WHERE c.business_id = ? AND c.active ORDER BY c.created_at DESC LIMIT ?", who.outletId, who.businessId, n, map = ::row)
                digits.length >= 3 && digits.length == t.length ->
                    query("SELECT $COLS FROM $FROM WHERE c.business_id = ? AND c.phone LIKE ? ORDER BY c.name LIMIT ?", who.outletId, who.businessId, "%$digits%", n, map = ::row)
                else -> query("SELECT $COLS FROM $FROM WHERE c.business_id = ? AND lower(c.name) LIKE ? ESCAPE '\\' ORDER BY c.name LIMIT ?",
                    who.outletId, who.businessId, "%" + likeEscape(t.lowercase()) + "%", n, map = ::row)
            }
        }
    }

    suspend fun get(who: Who, id: UUID): CustomerRow {
        canSee(who)
        return db.tx(who.scope) { getIn(who, id) }
    }

    private fun Tx.getIn(who: Who, id: UUID): CustomerRow =
        one("SELECT $COLS FROM $FROM WHERE c.id = ? AND c.business_id = ?", who.outletId, id, who.businessId, map = ::row)
            ?: rule("Customer not found.", "ग्राहक नहीं मिला।")

    suspend fun byPhone(who: Who, phone: String): CustomerRow? {
        canSee(who)
        return db.tx(who.scope) { one("SELECT $COLS FROM $FROM WHERE c.business_id = ? AND c.phone = ?", who.outletId, who.businessId, phone.trim(), map = ::row) }
    }

    /** Credit customers of this outlet who owe money, largest due first. */
    suspend fun withDues(who: Who): List<CustomerRow> {
        canSee(who)
        return db.tx(who.scope) {
            query("SELECT $COLS FROM $FROM WHERE c.business_id = ? AND a.outstanding > 0 ORDER BY a.outstanding DESC, c.name", who.outletId, who.businessId, map = ::row)
        }
    }

    /** The customer's dues account at this outlet between [from] and [to], with the balance carried in. */
    suspend fun ledger(who: Who, id: UUID, from: Instant, to: Instant): Pair<Long, List<LedgerRow>> {
        canSee(who)
        if (!to.isAfter(from)) rule("Choose a valid date range.", "सही तारीख चुनें।")
        return db.tx(who.scope) {
            getIn(who, id)
            val acc = Accounts.customer(id)
            val opening = long("SELECT COALESCE(SUM(debit - credit), 0) FROM ledger_entries WHERE outlet_id = ? AND account = ? AND at < ?", who.outletId, acc, from)
            var bal = opening
            val rows = query("""SELECT at, narration, debit, credit FROM ledger_entries WHERE outlet_id = ? AND account = ? AND at >= ? AND at < ?
                                ORDER BY at, id LIMIT 5000""", who.outletId, acc, from, to) {
                val d = it.getLong("debit"); val c = it.getLong("credit")
                bal += d - c
                LedgerRow(it.getTimestamp("at").time, it.getString("narration"), d, c, bal)
            }
            opening to rows
        }
    }

    // ---------------------------------------------------------------- create / edit

    private fun Tx.lockAccount(outlet: UUID, customer: UUID): Pair<Long, Long> {
        update("INSERT INTO customer_accounts(outlet_id, customer_id) VALUES (?, ?) ON CONFLICT DO NOTHING", outlet, customer)
        return one("SELECT outstanding, wallet_balance FROM customer_accounts WHERE outlet_id = ? AND customer_id = ? FOR UPDATE", outlet, customer) {
            it.getLong(1) to it.getLong(2)
        }!!
    }

    private fun Tx.phoneOwner(business: UUID, phone: String): Pair<UUID, String>? =
        one("SELECT id, name FROM customers WHERE business_id = ? AND phone = ?", business, phone) { it.uuid("id")!! to it.getString("name") }

    /**
     * Giving credit, or changing a credit limit, is a manager's decision: a cashier could otherwise lift a limit (0 = no
     * limit) and let food go on unlimited credit. The cashier can still pick a credit customer and bill within the limit.
     */
    private fun mayGiveCredit(who: Who) {
        if (!who.has(Perm.CREDIT_OVER_LIMIT))
            rule("Only an owner or manager can give credit or change a credit limit.", "उधार देना या उधार सीमा बदलना सिर्फ़ मालिक या मैनेजर कर सकते हैं।")
    }

    private fun Tx.insert(who: Who, c: CustomerIn): UUID {
        phoneOwner(who.businessId, c.phone)?.let { rule("This mobile number already belongs to ${it.second}.", "यह मोबाइल नंबर पहले से ${it.second} का है।") }
        val id = one("""INSERT INTO customers(business_id, name, phone, address, gstin, msg_consent_at, msg_opt_out)
                        VALUES (?, ?, ?, ?, ?, CASE WHEN ? THEN now() END, ?) RETURNING id""",
            who.businessId, c.name, c.phone, c.address, c.gstin, c.consent && !c.optOut, c.optOut) { it.uuid("id")!! }!!
        if (c.isCredit || c.creditLimit > 0) {
            mayGiveCredit(who)
            update("INSERT INTO customer_accounts(outlet_id, customer_id, is_credit, credit_limit) VALUES (?, ?, ?, ?)", who.outletId, id, c.isCredit, c.creditLimit)
        }
        posAudit(who, "CUSTOMER_CREATE", "customer", id, "${c.name} ${c.phone.take(2)}xxxxxx${c.phone.takeLast(2)} credit=${c.isCredit} consent=${c.consent} optOut=${c.optOut}")
        return id
    }

    /** Create or edit. Balances (outstanding, wallet) are never edited here; they move only through bills, receipts and top-ups. */
    suspend fun save(who: Who, input: CustomerIn): UUID {
        val c = clean(input)
        return db.tx(who.scope) {
            authorize(devices, who, Perm.CUSTOMERS)
            val id = if (c.id == null) insert(who, c) else {
                val old = one("SELECT name, phone, msg_consent_at IS NOT NULL AS consent, msg_opt_out FROM customers WHERE id = ? AND business_id = ? FOR UPDATE", c.id, who.businessId) {
                    Triple(it.getString("phone"), it.getBoolean("consent"), it.getBoolean("msg_opt_out"))
                } ?: rule("Customer not found.", "ग्राहक नहीं मिला।")
                phoneOwner(who.businessId, c.phone)?.takeIf { it.first != c.id }
                    ?.let { rule("This mobile number already belongs to ${it.second}.", "यह मोबाइल नंबर पहले से ${it.second} का है।") }
                val consent = c.consent && !c.optOut
                // consent keeps the time it was first given; it is cleared when withdrawn
                update("""UPDATE customers SET name = ?, phone = ?, address = ?, gstin = ?, active = ?, msg_opt_out = ?,
                          msg_consent_at = CASE WHEN ? THEN COALESCE(msg_consent_at, now()) END, updated_at = now() WHERE id = ?""",
                    c.name, c.phone, c.address, c.gstin, c.active, c.optOut, consent, c.id)
                val acc = one("SELECT is_credit, credit_limit FROM customer_accounts WHERE outlet_id = ? AND customer_id = ? FOR UPDATE", who.outletId, c.id) {
                    it.getBoolean(1) to it.getLong(2)
                }
                if (acc == null) {
                    if (c.isCredit || c.creditLimit > 0) {
                        mayGiveCredit(who)
                        update("INSERT INTO customer_accounts(outlet_id, customer_id, is_credit, credit_limit) VALUES (?, ?, ?, ?)", who.outletId, c.id, c.isCredit, c.creditLimit)
                    }
                } else if (acc != (c.isCredit to c.creditLimit)) {
                    mayGiveCredit(who)
                    update("UPDATE customer_accounts SET is_credit = ?, credit_limit = ?, updated_at = now() WHERE outlet_id = ? AND customer_id = ?", c.isCredit, c.creditLimit, who.outletId, c.id)
                }
                posAudit(who, "CUSTOMER_UPDATE", "customer", c.id,
                    "credit=${acc?.first ?: false}->${c.isCredit} limit=${Money.plain(acc?.second ?: 0)}->${Money.plain(c.creditLimit)}" +
                        (if (old.first != c.phone) " phone changed" else "") +
                        (if (old.second != consent) " consent=$consent" else "") +
                        (if (old.third != c.optOut) " optOut=${c.optOut}" else "") +
                        (if (!c.active) " inactive" else ""))
                c.id
            }
            // the business-wide STOP list follows what the customer told staff; a STOP reply earlier is kept unless they agree again
            if (c.optOut) update("INSERT INTO msg_blocked(business_id, phone, source) VALUES (?, ?, 'staff') ON CONFLICT DO NOTHING", who.businessId, c.phone)
            else if (c.consent) update("DELETE FROM msg_blocked WHERE business_id = ? AND phone = ?", who.businessId, c.phone)
            else update("UPDATE customers SET msg_opt_out = true WHERE id = ? AND EXISTS (SELECT 1 FROM msg_blocked b WHERE b.business_id = ? AND b.phone = ?)", id, who.businessId, c.phone)
            events.changed(this, who.outletId, "customers")
            id
        }
    }

    /**
     * Lookup-or-create from the order screen. [consent] = true records that the customer agreed to messages; it never
     * removes consent given earlier (that is done on the customer's own screen).
     */
    suspend fun findOrCreate(who: Who, name: String, phone: String, address: String = "", consent: Boolean = false): UUID {
        val p = phone.trim()
        return db.tx(who.scope) {
            authorize(devices, who, Perm.CUSTOMERS)
            val found = one("SELECT id, msg_consent_at IS NOT NULL AS consent, msg_opt_out FROM customers WHERE business_id = ? AND phone = ? FOR UPDATE", who.businessId, p) {
                Triple(it.uuid("id")!!, it.getBoolean("consent"), it.getBoolean("msg_opt_out"))
            }
            if (found != null) {
                if (consent && !found.second && !found.third) {
                    update("UPDATE customers SET msg_consent_at = now(), updated_at = now() WHERE id = ?", found.first)
                    posAudit(who, "CUSTOMER_UPDATE", "customer", found.first, "consent=true")
                }
                found.first
            } else {
                insert(who, clean(CustomerIn(name = name, phone = p, address = address, consent = consent))).also { events.changed(this, who.outletId, "customers") }
            }
        }
    }

    // ---------------------------------------------------------------- money

    private fun checkMoney(amount: Long, mode: String, requestId: String?) {
        if (amount !in 1..Money.MAX_PAISE) rule("Enter the amount.", "राशि लिखें।")
        if (mode !in MONEY_MODES) rule("Choose Cash, UPI or Card.", "कैश, UPI या कार्ड चुनें।")
        requestId?.let(::checkRequestId)
    }

    /** The customer pays against their credit dues at this outlet. Idempotent on [requestId]. */
    suspend fun receive(who: Who, customerId: UUID, amount: Long, mode: String, reference: String = "", note: String = "", requestId: String? = null): ReceiptRes {
        checkMoney(amount, mode, requestId)
        return db.tx(who.scope) {
            authorize(devices, who, Perm.CUSTOMERS)
            val out = who.outletId
            if (requestId != null) {
                lockRequest(out, requestId)
                one("SELECT id, receipt_no, customer_id, amount, due_after FROM customer_receipts WHERE outlet_id = ? AND request_id = ?", out, requestId) {
                    if (it.uuid("customer_id") != customerId || it.getLong("amount") != amount) rule("This request was already used. Please try again.", "यह अनुरोध पहले ही इस्तेमाल हो चुका है। फिर से कोशिश करें।")
                    ReceiptRes(it.uuid("id")!!, it.getLong("receipt_no"), it.getLong("amount"), it.getLong("due_after"))
                }?.let { return@tx it }
            }
            val day = one("SELECT id FROM work_periods WHERE outlet_id = ? AND closed_at IS NULL FOR SHARE", out) { it.uuid("id") }
            val name = one("SELECT name FROM customers WHERE id = ? AND business_id = ?", customerId, who.businessId) { it.getString(1) }
                ?: rule("Customer not found.", "ग्राहक नहीं मिला।")
            val due = lockAccount(out, customerId).first
            if (due <= 0) rule("$name has no dues at this outlet.", "$name का इस आउटलेट पर कोई बकाया नहीं है।")
            if (amount > due) rule("Amount is more than the due ${Money.format(due)}.", "राशि बकाया ${Money.format(due)} से ज़्यादा है।")
            val no = nextSeq(out, "RECEIPT")
            update("UPDATE customer_accounts SET outstanding = outstanding - ?, updated_at = now() WHERE outlet_id = ? AND customer_id = ?", amount, out, customerId)
            val id = one("""INSERT INTO customer_receipts(outlet_id, receipt_no, customer_id, amount, mode, reference, note, due_after, request_id, work_period_id, created_by, created_by_account)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
                out, no, customerId, amount, mode, reference.trim().take(60), note.trim().take(200), due - amount, requestId, day, who.staffId, who.accountId) { it.uuid("id")!! }!!
            postJournal(out, JournalLines("RECEIPT", id.toString(), "Receipt #$no from $name").dr(moneyAccount(mode), amount).cr(Accounts.customer(customerId), amount))
            posAudit(who, "RECEIPT", "customer", customerId, "#$no ${Money.plain(amount)} $mode ${note.take(80)}".trim())
            events.receiptCreated(this, out, id)
            events.changed(this, out, "customers")
            ReceiptRes(id, no, amount, due - amount)
        }
    }

    /** Money into the customer's wallet at this outlet, with the outlet's top-up bonus. Idempotent on [requestId]. */
    suspend fun topUp(who: Who, customerId: UUID, amount: Long, mode: String, requestId: String? = null, note: String = ""): TopUpRes {
        checkMoney(amount, mode, requestId)
        val saved = note.trim().take(200).let { if (it.isEmpty()) mode else "$mode · $it" }
        return db.tx(who.scope) {
            authorize(devices, who, Perm.CUSTOMERS)
            val out = who.outletId
            if (requestId != null) {
                lockRequest(out, requestId)
                one("""SELECT t.id, t.customer_id, t.amount, COALESCE((SELECT b.amount FROM wallet_txns b WHERE b.outlet_id = t.outlet_id AND b.type = 'BONUS' AND b.note = 'for ' || t.id), 0) AS bonus,
                              a.wallet_balance FROM wallet_txns t JOIN customer_accounts a ON a.outlet_id = t.outlet_id AND a.customer_id = t.customer_id
                       WHERE t.outlet_id = ? AND t.request_id = ?""", out, requestId) {
                    if (it.uuid("customer_id") != customerId || it.getLong("amount") != amount) rule("This request was already used. Please try again.", "यह अनुरोध पहले ही इस्तेमाल हो चुका है। फिर से कोशिश करें।")
                    TopUpRes(it.uuid("id")!!, it.getLong("amount"), it.getLong("bonus"), it.getLong("wallet_balance"))
                }?.let { return@tx it }
            }
            val bps = outletCfg(out).walletBonusBps.coerceIn(0, 10_000)
            val name = one("SELECT name FROM customers WHERE id = ? AND business_id = ? AND active", customerId, who.businessId) { it.getString(1) }
                ?: rule("Customer not found.", "ग्राहक नहीं मिला।")
            val bonus = Money.divRound(amount * bps, 10_000)
            val before = lockAccount(out, customerId).second
            update("UPDATE customer_accounts SET wallet_balance = wallet_balance + ?, updated_at = now() WHERE outlet_id = ? AND customer_id = ?", amount + bonus, out, customerId)
            val tid = one("""INSERT INTO wallet_txns(outlet_id, customer_id, type, amount, note, created_by, created_by_account, request_id)
                             VALUES (?, ?, 'TOPUP', ?, ?, ?, ?, ?) RETURNING id""", out, customerId, amount, saved, who.staffId, who.accountId, requestId) { it.uuid("id")!! }!!
            if (bonus > 0) update("INSERT INTO wallet_txns(outlet_id, customer_id, type, amount, note, created_by, created_by_account) VALUES (?, ?, 'BONUS', ?, ?, ?, ?)",
                out, customerId, bonus, "for $tid", who.staffId, who.accountId)
            postJournal(out, JournalLines("WALLET_TOPUP", tid.toString(), "Wallet top-up $name")
                .dr(moneyAccount(mode), amount).dr(Accounts.DISCOUNT, bonus).cr(Accounts.WALLET, amount + bonus))
            posAudit(who, "WALLET_TOPUP", "customer", customerId, "${Money.plain(amount)} bonus=${Money.plain(bonus)} $mode")
            events.walletToppedUp(this, out, tid)
            events.changed(this, out, "customers")
            TopUpRes(tid, amount, bonus, before + amount + bonus)
        }
    }

    // ---------------------------------------------------------------- CSV import

    /**
     * CSV columns: name, mobile, address, gstin, credit (Y/N), credit_limit. All rows are checked first; if any row is
     * wrong nothing is saved and every problem is listed. Credit settings apply to [who]'s outlet.
     */
    suspend fun importCsv(who: Who, text: String): ImportRes {
        val rows = Csv.lines(text)
        val data = if (rows.firstOrNull()?.lowercase()?.startsWith("name") == true) rows.drop(1) else rows
        if (data.isEmpty()) return ImportRes(0, listOf("The file has no customers."))
        if (data.size > MAX_IMPORT_ROWS) return ImportRes(0, listOf("At most $MAX_IMPORT_ROWS customers per file. Split the file and import again."))
        val errors = ArrayList<String>()
        val parsed = data.mapIndexedNotNull { i, line ->
            val c = Csv.split(line)
            val limitText = c.getOrElse(5) { "" }
            val limit = if (limitText.isBlank()) 0 else Money.parse(limitText) ?: -1
            try {
                clean(CustomerIn(name = c.getOrElse(0) { "" }, phone = c.getOrElse(1) { "" }, address = c.getOrElse(2) { "" }, gstin = c.getOrElse(3) { "" },
                    isCredit = c.getOrElse(4) { "" }.equals("Y", true), creditLimit = limit))
            } catch (e: com.tellex.pos.core.PosError) { errors += "Row ${i + 2}: ${e.msg.en}"; null }
        }
        if (errors.isNotEmpty()) return ImportRes(0, errors)
        val dupInFile = parsed.groupBy { it.phone }.filter { it.value.size > 1 }.keys
        if (dupInFile.isNotEmpty()) return ImportRes(0, dupInFile.map { "Mobile $it is in the file more than once." })
        return db.tx(who.scope) {
            authorize(devices, who, Perm.CUSTOMERS)
            val existing = query("SELECT phone FROM customers WHERE business_id = ? AND phone = ANY(?)", who.businessId, c.createArrayOf("text", parsed.map { it.phone }.toTypedArray())) { it.getString(1) }
            if (existing.isNotEmpty()) return@tx ImportRes(0, existing.sorted().map { "Mobile $it already exists." })
            val ids = parsed.map { UUID.randomUUID() }
            batch("INSERT INTO customers(id, business_id, name, phone, address, gstin) VALUES (?, ?, ?, ?, ?, ?)",
                parsed.mapIndexed { i, p -> arrayOf(ids[i], who.businessId, p.name, p.phone, p.address, p.gstin) })
            val credit = parsed.indices.filter { parsed[it].isCredit || parsed[it].creditLimit > 0 }
            if (credit.isNotEmpty()) batch("INSERT INTO customer_accounts(outlet_id, customer_id, is_credit, credit_limit) VALUES (?, ?, ?, ?)",
                credit.map { arrayOf(who.outletId, ids[it], parsed[it].isCredit, parsed[it].creditLimit) })
            posAudit(who, "CUSTOMER_IMPORT", "customer", "bulk", "${parsed.size} rows")
            events.changed(this, who.outletId, "customers")
            ImportRes(parsed.size, emptyList())
        }
    }
}
