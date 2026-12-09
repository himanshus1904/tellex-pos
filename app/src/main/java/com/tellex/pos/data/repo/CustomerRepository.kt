package com.tellex.pos.data.repo

import androidx.room.withTransaction
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.PosError
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.core.Validators
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.Customer
import com.tellex.pos.data.db.LedgerEntry
import com.tellex.pos.data.db.PayMode
import com.tellex.pos.data.db.WalletTxn
import com.tellex.pos.data.db.WalletTxnType
import com.tellex.pos.domain.Accounts
import com.tellex.pos.domain.AuditLogger
import com.tellex.pos.domain.Journal
import com.tellex.pos.core.Perm
import com.tellex.pos.domain.Sequences
import com.tellex.pos.print.DocBuilder
import com.tellex.pos.print.PrintManager
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

data class LedgerLine(val date: Long, val narration: String, val debit: Long, val credit: Long, val balance: Long)

@Singleton
class CustomerRepository @Inject constructor(
    private val db: AppDatabase,
    private val auth: AuthRepository,
    private val audit: AuditLogger,
    private val seq: Sequences,
    private val printer: PrintManager,
    private val messaging: MessagingRepository,
) {
    fun search(q: String): Flow<List<Customer>> = db.customers().search(q.trim())
    fun flow(id: Long) = db.customers().flow(id)
    val outstanding = db.customers().withOutstanding()
    fun walletTxns(id: Long) = db.customers().walletTxns(id)
    suspend fun get(id: Long) = db.customers().get(id)
    suspend fun byPhone(phone: String) = db.customers().byPhone(phone.trim())

    private fun validate(c: Customer) {
        if (Validators.cleanName(c.name).isEmpty()) throw PosError(L("Enter customer name.", "ग्राहक का नाम लिखें।"))
        if (!Validators.isValidIndianMobile(c.phone)) throw PosError(L("Enter a valid 10-digit mobile number.", "सही 10 अंकों का मोबाइल नंबर लिखें।"))
        if (c.gstin.isNotBlank() && !Validators.isValidGstin(c.gstin)) throw PosError(L("GSTIN is not valid. Please check it.", "GSTIN सही नहीं है। कृपया जाँचें।"))
        if (c.creditLimit < 0) throw PosError(L("Credit limit cannot be negative.", "उधार सीमा नेगेटिव नहीं हो सकती।"))
    }

    /** Create or update. Balances (outstanding / wallet) are never editable directly. */
    suspend fun save(c: Customer): Long {
        val (actor, _) = auth.authorize(Perm.CUSTOMERS, null)
        val clean = c.copy(name = Validators.cleanName(c.name), phone = c.phone.trim(), gstin = c.gstin.trim().uppercase(), address = c.address.trim().take(200))
        validate(clean)
        return db.withTransaction {
            val dup = db.customers().byPhone(clean.phone)
            if (dup != null && dup.id != clean.id) throw PosError(L("This mobile number already belongs to ${dup.name}.", "यह मोबाइल नंबर पहले से ${dup.name} का है।"))
            if (clean.id == 0L) {
                val id = db.customers().insert(clean.copy(outstanding = 0, walletBalance = 0, createdAt = System.currentTimeMillis()))
                audit.log(actor, "CUSTOMER_CREATE", "customer", id, "${clean.name} ${clean.phone} credit=${clean.isCredit} consent=${clean.msgConsentAt != null} optOut=${clean.msgOptOut}")
                id
            } else {
                val old = db.customers().get(clean.id) ?: throw PosError(L("Customer not found.", "ग्राहक नहीं मिला।"))
                // consent keeps the time it was first given; it is cleared when withdrawn
                val consentAt = if (clean.msgConsentAt == null) null else old.msgConsentAt ?: clean.msgConsentAt
                db.customers().update(clean.copy(outstanding = old.outstanding, walletBalance = old.walletBalance, createdAt = old.createdAt, msgConsentAt = consentAt, uuid = old.uuid))
                audit.log(actor, "CUSTOMER_UPDATE", "customer", clean.id, "credit=${old.isCredit}->${clean.isCredit} limit=${Money.plain(old.creditLimit)}->${Money.plain(clean.creditLimit)}" +
                    (if ((old.msgConsentAt != null) != (consentAt != null)) " consent=${consentAt != null}" else "") +
                    (if (old.msgOptOut != clean.msgOptOut) " optOut=${clean.msgOptOut}" else ""))
                clean.id
            }
        }
    }

    /**
     * Quick lookup-or-create used from the order screen. [consent] = true records that the customer agreed to
     * messages; it never removes consent given earlier (that is done from the customer's own screen).
     */
    suspend fun findOrCreate(name: String, phone: String, address: String, consent: Boolean = false): Long {
        byPhone(phone)?.let { c ->
            if (consent && c.msgConsentAt == null && !c.msgOptOut) save(c.copy(msgConsentAt = System.currentTimeMillis()))
            return c.id
        }
        return save(Customer(name = name, phone = phone, address = address, createdAt = 0, msgConsentAt = if (consent) System.currentTimeMillis() else null))
    }

    /** Customer pays against credit outstanding. */
    suspend fun receivePayment(customerId: Long, amount: Long, mode: PayMode, note: String): Long {
        val (actor, _) = auth.authorize(Perm.CUSTOMERS, null)
        if (amount <= 0) throw PosError(L("Enter amount received.", "मिली हुई राशि लिखें।"))
        if (mode == PayMode.CREDIT || mode == PayMode.WALLET) throw PosError(L("Choose Cash, UPI or Card.", "कैश, UPI या कार्ड चुनें।"))
        val receiptNo = db.withTransaction {
            val c = db.customers().get(customerId) ?: throw PosError(L("Customer not found.", "ग्राहक नहीं मिला।"))
            if (amount > c.outstanding) throw PosError(L("Amount is more than the due ${Money.format(c.outstanding)}.", "राशि बकाया ${Money.format(c.outstanding)} से ज़्यादा है।"))
            val no = seq.next("RECEIPT")
            val now = System.currentTimeMillis()
            db.customers().addOutstanding(c.id, -amount)
            db.ledger().insertAll(Journal(now, "RECEIPT", no, "Receipt #$no from ${c.name}").dr(modeAccount(mode), amount).cr(Accounts.customer(c.id), amount).build())
            audit.log(actor, "RECEIPT", "customer", c.id, "#$no ${Money.plain(amount)} $mode $note")
            val p = db.settings().profile()
            printer.enqueueDoc(
                "Receipt #$no",
                DocBuilder().center(p?.name ?: "", 1, true).center("PAYMENT RECEIPT", 1, true).hr()
                    .lr("Receipt #$no", TimeUtil.dateTime(now)).lr("Customer", c.name).lr("Mobile", c.phone).hr()
                    .lr("Received ($mode)", Money.format(amount), 1, true).lr("Balance due", Money.format(c.outstanding - amount))
                    .apply { if (note.isNotBlank()) text("Note: $note") }.feed().center("Thank you").build(),
            )
            messaging.enqueue(
                com.tellex.pos.integrations.MsgEvent.DUES_RECEIVED, c.phone,
                mapOf("customer" to c.name, "restaurant" to p?.name.orEmpty(), "amount" to Money.plain(amount), "due" to Money.plain(c.outstanding - amount), "receipt" to "#$no"),
                "DUES_RECEIVED:$no", "RECEIPT", no,
            )
            no
        }
        return receiptNo
    }

    suspend fun topUpWallet(customerId: Long, amount: Long, mode: PayMode, bonusBps: Int): Long {
        val (actor, _) = auth.authorize(Perm.CUSTOMERS, null)
        if (amount <= 0) throw PosError(L("Enter top-up amount.", "टॉप-अप राशि लिखें।"))
        if (mode == PayMode.CREDIT || mode == PayMode.WALLET) throw PosError(L("Choose Cash, UPI or Card.", "कैश, UPI या कार्ड चुनें।"))
        return db.withTransaction {
            val c = db.customers().get(customerId) ?: throw PosError(L("Customer not found.", "ग्राहक नहीं मिला।"))
            val bonus = Money.divRound(amount * bonusBps.coerceIn(0, 10000), 10000)
            val now = System.currentTimeMillis()
            db.customers().addWallet(c.id, amount + bonus)
            val tid = db.customers().insertWalletTxn(WalletTxn(customerId = c.id, type = WalletTxnType.TOPUP, amount = amount, note = mode.name, createdBy = actor.id, createdAt = now))
            if (bonus > 0) db.customers().insertWalletTxn(WalletTxn(customerId = c.id, type = WalletTxnType.BONUS, amount = bonus, createdBy = actor.id, createdAt = now))
            db.ledger().insertAll(Journal(now, "WALLET_TOPUP", tid, "Wallet top-up ${c.name}").dr(modeAccount(mode), amount).dr(Accounts.DISCOUNT, bonus).cr(Accounts.WALLET, amount + bonus).build())
            audit.log(actor, "WALLET_TOPUP", "customer", c.id, "${Money.plain(amount)} bonus=${Money.plain(bonus)} $mode")
            messaging.enqueue(
                com.tellex.pos.integrations.MsgEvent.WALLET_TOPUP, c.phone,
                mapOf("customer" to c.name, "restaurant" to messaging.restaurantName(), "amount" to Money.plain(amount + bonus), "balance" to Money.plain(c.walletBalance + amount + bonus)),
                "WALLET_TOPUP:$tid", "WALLET", tid,
            )
            amount + bonus
        }
    }

    suspend fun ledger(customerId: Long, from: Long, to: Long): Pair<Long, List<LedgerLine>> {
        val acc = Accounts.customer(customerId)
        val opening = db.ledger().balanceBefore(acc, from)
        var bal = opening
        val lines = db.ledger().forAccount(acc, from, to).map { e: LedgerEntry ->
            bal += e.debit - e.credit
            LedgerLine(e.date, e.narration, e.debit, e.credit, bal)
        }
        return opening to lines
    }

    /** CSV: name,mobile,address,gstin,credit(Y/N),credit_limit */
    suspend fun importCsv(text: String): Pair<Int, List<String>> {
        val errors = ArrayList<String>()
        val rows = text.replace("﻿", "").lines().map { it.trimEnd('\r') }.filter { it.isNotBlank() }
        val data = if (rows.firstOrNull()?.lowercase()?.startsWith("name") == true) rows.drop(1) else rows
        val parsed = data.mapIndexedNotNull { i, line ->
            val c = MasterRepository.splitCsv(line)
            val cust = Customer(name = c.getOrElse(0) { "" }, phone = c.getOrElse(1) { "" }.trim(), address = c.getOrElse(2) { "" }, gstin = c.getOrElse(3) { "" },
                isCredit = c.getOrElse(4) { "" }.equals("Y", true), creditLimit = c.getOrElse(5) { "" }.let { if (it.isBlank()) 0 else Money.parse(it) ?: -1 }, createdAt = 0)
            try { validate(cust); if (db.customers().byPhone(cust.phone) != null) throw PosError(L("Mobile already exists", "")); cust }
            catch (e: PosError) { errors += "Row ${i + 2}: ${e.msg.en}"; null }
        }
        if (errors.isNotEmpty()) return 0 to errors
        val dupInFile = parsed.groupBy { it.phone }.filter { it.value.size > 1 }.keys
        if (dupInFile.isNotEmpty()) return 0 to dupInFile.map { "Duplicate mobile in file: $it" }
        val (actor, _) = auth.authorize(Perm.CUSTOMERS, null)
        db.withTransaction {
            parsed.forEach { db.customers().insert(it.copy(name = Validators.cleanName(it.name), gstin = it.gstin.uppercase(), createdAt = System.currentTimeMillis())) }
            audit.log(actor, "CUSTOMER_IMPORT", "customer", "bulk", "${parsed.size} rows")
        }
        return parsed.size to emptyList()
    }

    companion object {
        fun modeAccount(mode: PayMode) = when (mode) {
            PayMode.CASH -> Accounts.CASH; PayMode.CARD -> Accounts.CARD; PayMode.UPI -> Accounts.UPI
            else -> Accounts.online("OTHER")
        }
    }
}
