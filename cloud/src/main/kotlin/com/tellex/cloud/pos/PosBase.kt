package com.tellex.cloud.pos

import com.tellex.cloud.Actor
import com.tellex.cloud.StaffCtx
import com.tellex.cloud.Tx
import com.tellex.cloud.uuid
import com.tellex.pos.core.BillingRules
import com.tellex.pos.core.JournalLines
import com.tellex.pos.core.L
import com.tellex.pos.core.PosError
import com.tellex.pos.core.TaxMode
import com.tellex.pos.core.TimeUtil
import java.time.ZoneId
import java.util.UUID

// The restaurant's own rules, ported from the device repositories (OrderRepository, BillingRepository, DayRepository).
// Every public operation is ONE database transaction: the business change, its audit row, its journal, its sequence
// numbers and its follow-ups (print jobs, messages, live pings through [PosEvents]) commit together or not at all.
//
// Lock order (never reversed, so two operations cannot deadlock each other):
//   work period → dining tables (by id) → orders (by id) → bills → customer accounts (by id) → stock rows (by id)

/** A rule the user broke, in English and Hindi (shown as-is on the counter). */
internal fun rule(en: String, hi: String): Nothing = throw PosError(L(en, hi))

internal val DAY_NOT_STARTED get() = PosError(L("Day is not started. Please tap 'Start Day' first.", "दिन शुरू नहीं हुआ। पहले 'दिन शुरू करें' दबाएँ।"))

/**
 * Follow-ups of a business event, called INSIDE its transaction. Implementations may only write rows (print jobs,
 * message outbox, live notifications), never call out to the network, so a rollback undoes them too.
 */
interface PosEvents {
    fun kotsSent(tx: Tx, outlet: UUID, kotIds: List<UUID>) {}
    fun kotReprint(tx: Tx, outlet: UUID, kotId: UUID) {}
    /** Items cancelled after the kitchen got them: print a "do not cook" slip. */
    fun itemsCancelled(tx: Tx, outlet: UUID, kotId: UUID, itemIds: List<UUID>, reason: String) {}
    fun billCreated(tx: Tx, outlet: UUID, billId: UUID, print: Boolean) {}
    fun billReprint(tx: Tx, outlet: UUID, billId: UUID, duplicate: Boolean) {}
    fun billPaid(tx: Tx, outlet: UUID, billId: UUID) {}
    fun billVoided(tx: Tx, outlet: UUID, billId: UUID) {}
    /** Every active KOT of a takeaway order with a phone number is ready. */
    fun orderReady(tx: Tx, outlet: UUID, orderId: UUID) {}
    fun riderAssigned(tx: Tx, outlet: UUID, orderId: UUID, riderId: UUID) {}
    /** Print the Z report and send the day-end message. */
    fun dayClosed(tx: Tx, outlet: UUID, workPeriodId: UUID) {}
    /** Print the running (X) report of an open day. */
    fun xReport(tx: Tx, outlet: UUID, workPeriodId: UUID) {}
    /** A dues receipt was saved: print it and tell the customer. */
    fun receiptCreated(tx: Tx, outlet: UUID, receiptId: UUID) {}
    /** A wallet top-up was saved: tell the customer. */
    fun walletToppedUp(tx: Tx, outlet: UUID, walletTxnId: UUID) {}
    fun voucherPrint(tx: Tx, outlet: UUID, voucherId: UUID) {}
    /** Screens showing these topics (floor, kitchen, bills, menu, online, day) should refresh. */
    fun changed(tx: Tx, outlet: UUID, vararg topics: String) {}

    object None : PosEvents
}

/** The outlet's profile and settings as the POS rules need them. */
data class OutletCfg(
    val id: UUID, val businessId: UUID, val name: String, val zone: ZoneId,
    val billPrefix: String, val billStartNo: Long,
    val taxMode: TaxMode, val priceInclusive: Boolean, val interState: Boolean, val defaultTaxBps: Int, val roundOff: Boolean,
    val parcelType: String, val parcelValue: Long, val deliveryType: String, val deliveryValue: Long,
    val cashierMaxDiscountBps: Int, val blockOutOfStock: Boolean, val autoPrintBill: Boolean, val walletBonusBps: Int,
    /** The same rules as sent to counters for offline billing. */
    val rules: BillingRules,
)

internal fun Tx.outletCfg(outlet: UUID): OutletCfg =
    one("""SELECT o.id, o.business_id, o.name, o.timezone, o.bill_prefix, o.bill_start_no, o.tax_mode, o.price_inclusive, o.inter_state,
                  o.default_tax_bps, o.round_off, s.parcel_charge_type, s.parcel_charge_value, s.delivery_charge_type, s.delivery_charge_value,
                  s.cashier_max_discount_bps, s.block_out_of_stock, s.auto_print_bill, s.wallet_bonus_bps,
                  s.auto_print_kot, s.bill_copies, s.kot_copies, s.owner_only_void
           FROM outlets o JOIN outlet_settings s ON s.outlet_id = o.id WHERE o.id = ?""", outlet) {
        OutletCfg(
            it.uuid("id")!!, it.uuid("business_id")!!, it.getString("name"), TimeUtil.zoneOf(it.getString("timezone")),
            it.getString("bill_prefix"), it.getLong("bill_start_no"),
            runCatching { TaxMode.valueOf(it.getString("tax_mode")) }.getOrDefault(TaxMode.GST_REGULAR), it.getBoolean("price_inclusive"),
            it.getBoolean("inter_state"), it.getInt("default_tax_bps"), it.getBoolean("round_off"),
            it.getString("parcel_charge_type"), it.getLong("parcel_charge_value"), it.getString("delivery_charge_type"), it.getLong("delivery_charge_value"),
            it.getInt("cashier_max_discount_bps"), it.getBoolean("block_out_of_stock"), it.getBoolean("auto_print_bill"), it.getInt("wallet_bonus_bps"),
            BillingRules(it.getString("tax_mode"), it.getBoolean("price_inclusive"), it.getBoolean("inter_state"), it.getInt("default_tax_bps"),
                it.getBoolean("round_off"), it.getString("parcel_charge_type"), it.getLong("parcel_charge_value"), it.getString("delivery_charge_type"),
                it.getLong("delivery_charge_value"), it.getInt("cashier_max_discount_bps"), it.getBoolean("block_out_of_stock"), it.getBoolean("auto_print_kot"),
                it.getBoolean("auto_print_bill"), it.getInt("bill_copies"), it.getInt("kot_copies"), it.getBoolean("owner_only_void")),
        )
    } ?: rule("Outlet not found.", "आउटलेट नहीं मिला।")

/** New sales are refused when the account is stopped, the outlet paused, or the plan has ended (finishing open bills is not). */
internal fun Tx.requireCanSell(outlet: UUID) {
    val r = one("""SELECT o.status, o.plan_expires, o.timezone, b.status AS bstatus FROM outlets o JOIN businesses b ON b.id = o.business_id WHERE o.id = ?""", outlet) {
        val expires = it.getDate("plan_expires")?.toLocalDate()
        when {
            it.getString("bstatus") == "STOPPED" -> L("This restaurant's DineX account is stopped. Contact your Account Manager.", "इस रेस्टोरेंट का डाइनएक्स खाता बंद है। अपने अकाउंट मैनेजर से संपर्क करें।")
            it.getString("status") == "SUSPENDED" -> L("This outlet is paused. Contact your Account Manager.", "यह आउटलेट रोका गया है। अपने अकाउंट मैनेजर से संपर्क करें।")
            expires != null && expires.isBefore(java.time.LocalDate.now(TimeUtil.zoneOf(it.getString("timezone")))) ->
                L("The plan has ended. Contact your Account Manager to renew.", "प्लान खत्म हो गया है। रिन्यू करने के लिए अपने अकाउंट मैनेजर से संपर्क करें।")
            else -> null
        }
    }
    r?.let { throw PosError(it) }
}

/** The open day, locked so the day cannot be closed while this transaction is still adding to it. */
internal fun Tx.openDay(outlet: UUID): UUID =
    one("SELECT id FROM work_periods WHERE outlet_id = ? AND closed_at IS NULL FOR SHARE", outlet) { it.uuid("id")!! } ?: throw DAY_NOT_STARTED

/**
 * Next number of a gapless counter. Taken inside the business transaction: if it rolls back, the number is returned.
 * [seed] is used only when the counter does not exist yet.
 */
internal fun Tx.nextSeq(outlet: UUID, name: String, seed: Long = 1): Long {
    update("INSERT INTO outlet_sequences(outlet_id, name, next) VALUES (?, ?, ?) ON CONFLICT DO NOTHING", outlet, name, seed.coerceAtLeast(1))
    return one("UPDATE outlet_sequences SET next = next + 1 WHERE outlet_id = ? AND name = ? RETURNING next - 1", outlet, name) { it.getLong(1) }!!
}

/** Audit row for a POS action, with the approving manager when there was one. */
internal fun Tx.posAudit(c: StaffCtx, action: String, entity: String, entityId: Any, details: String = "", approver: Pair<UUID, String>? = null) =
    posAudit(c.actor, action, entity, entityId, details, approver)

internal fun Tx.posAudit(a: Actor, action: String, entity: String, entityId: Any, details: String = "", approver: Pair<UUID, String>? = null) =
    update("""INSERT INTO cloud_audit(account_id, outlet_id, business_id, staff_id, device_id, action, details, ip, actor_name, approver_id, approver_name, entity, entity_id)
              VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        a.accountId, a.outletId, a.businessId, a.staffId, a.deviceId, action, details.take(2000), a.ip.take(60), a.name.take(60),
        approver?.first, approver?.second.orEmpty().take(60), entity, entityId.toString())

/** Saves a journal; [JournalLines.lines] refuses an unbalanced one, and so does the database at commit. */
internal fun Tx.postJournal(outlet: UUID, j: JournalLines, txn: UUID = UUID.randomUUID(), at: java.time.Instant? = null) {
    val lines = j.lines()
    if (lines.isEmpty()) return
    batch("INSERT INTO ledger_entries(outlet_id, txn_id, at, account, debit, credit, ref_type, ref_id, narration) VALUES (?, ?, COALESCE(?::timestamptz, now()), ?, ?, ?, ?, ?, ?)",
        lines.map { arrayOf(outlet, txn, at, it.account, it.debit, it.credit, j.refType, j.refId, j.narration.take(200)) })
}

internal fun checkRequestId(id: String) {
    if (id.length !in 8..80 || !id.all { it.isLetterOrDigit() || it == '-' || it == '_' }) rule("Invalid request.", "गलत अनुरोध।")
}

/** Waits for any other transaction working on the same request id, so a double tap is answered once. */
internal fun Tx.lockRequest(outlet: UUID, requestId: String) {
    one("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", "req:$outlet:$requestId") { }
}

internal fun uuidOrNull(s: String?): UUID? = s?.let { runCatching { UUID.fromString(it) }.getOrNull() }
