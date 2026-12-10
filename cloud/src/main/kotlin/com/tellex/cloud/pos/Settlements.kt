@file:UseSerializers(com.tellex.cloud.UuidSerializer::class)

package com.tellex.cloud.pos

import com.tellex.cloud.Db
import com.tellex.cloud.Devices
import com.tellex.cloud.Tx
import com.tellex.cloud.uuid
import com.tellex.pos.core.Accounts
import com.tellex.pos.core.JournalLines
import com.tellex.pos.core.Money
import com.tellex.pos.core.Perm
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.recon.Base
import com.tellex.pos.recon.Cycle
import com.tellex.pos.recon.CycleRule
import com.tellex.pos.recon.CycleState
import com.tellex.pos.recon.Expected
import com.tellex.pos.recon.OrderAmounts
import com.tellex.pos.recon.PayoutMath
import com.tellex.pos.recon.Rates
import com.tellex.pos.recon.SettlementCalendar
import com.tellex.pos.recon.Window
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

@Serializable data class CycleCfg(
    val platform: String, val type: String = "WEEKLY", val windowStartDay: Int = 1, val payoutDay: Int = 4, val everyNDays: Int = 7,
    val anchor: String = "", val skipSunday: Boolean = true, val saved: Boolean = false,
)
@Serializable data class RateCardDto(
    val id: UUID? = null, val platform: String, val effectiveFrom: String, val commissionBps: Int = 0, val commissionBase: String = "AFTER_DISCOUNT_BEFORE_TAX",
    val commissionOnPackaging: Boolean = true, val paymentFeeBps: Int = 0, val fixedFeePerOrder: Long = 0, val gstOnFeesBps: Int = 1800,
    val tdsBps: Int = 10, val tcsBps: Int = 0, val platformPaysGst: Boolean = true, val tolerancePerOrder: Long = 100, val tolerancePerPayout: Long = 1000,
)
@Serializable class PayoutSetupDto(val cycles: List<CycleCfg>, val rateCards: List<RateCardDto>, val today: String)
@Serializable class ExpectedDto(
    val commission: Long, val paymentFee: Long, val fixedFee: Long, val gstOnFees: Long, val tds: Long, val tcs: Long, val gstByPlatform: Long, val net: Long,
)
@Serializable class PayoutReceiptDto(
    val id: UUID, val platform: String, val windowStart: String, val windowEnd: String, val receivedOn: String, val received: Long,
    val commission: Long, val fees: Long, val gstOnFees: Long, val tds: Long, val tcs: Long, val gstByPlatform: Long, val other: Long, val cleared: Long,
    val utr: String, val note: String, val expectedAtRecord: Long, val voided: Boolean, val voidReason: String, val by: String, val createdAt: Long,
)
@Serializable class SettlementCycleDto(
    val platform: String, val start: String, val end: String, val due: String, val status: String, val delivered: Int, val cancelled: Int,
    val gross: Long, val expected: ExpectedDto, val ratesMissing: Boolean, val received: Long, val cleared: Long, val tolerance: Long,
    val receipts: List<PayoutReceiptDto>,
)
@Serializable class CycleOrderDto(val billId: UUID, val label: String, val at: Long, val status: String, val platformRef: String, val total: Long, val expected: ExpectedDto?)
@Serializable data class PayoutIn(
    val platform: String, val windowStart: String, val windowEnd: String, val receivedOn: String, val received: Long,
    val commission: Long = 0, val fees: Long = 0, val gstOnFees: Long = 0, val tds: Long = 0, val tcs: Long = 0, val gstByPlatform: Long = 0, val other: Long = 0,
    val utr: String = "", val note: String = "", val expected: Long = 0, val requestId: String? = null,
)

/**
 * Zomato / Swiggy settlement (payouts level 1), ported from the tablet's PayoutRepository. The maths is the shared
 * `recon` code; the cloud adds the outlet's time zone, idempotent recording and the journal in the cloud ledger.
 * Set-up (cycles, rate cards) needs MANAGE_MASTERS; recording and cancelling payouts needs RECORD_PAYOUT.
 */
class Settlements(private val db: Db, private val devices: Devices) {
    companion object {
        val PLATFORMS = listOf("ZOMATO", "SWIGGY")
        fun label(p: String) = p.lowercase().replaceFirstChar(Char::uppercase)
        private val UTR = Regex("^[A-Za-z0-9/-]{6,40}$")
        private const val MAX_ORDERS = 20_000
    }

    private fun platformOf(p: String): String = p.trim().uppercase().takeIf { it in PLATFORMS } ?: rule("Choose Zomato or Swiggy.", "Zomato या Swiggy चुनें।")
    private fun day(s: String, what: String): LocalDate =
        runCatching { LocalDate.parse(s.trim()) }.getOrNull() ?: rule("Enter a valid $what date.", "सही तारीख लिखें।")
    private fun Tx.zone(outlet: UUID): ZoneId =
        one("SELECT timezone FROM outlets WHERE id = ?", outlet) { TimeUtil.zoneOf(it.getString(1)) } ?: ZoneId.of("Asia/Kolkata")

    // ---------------------------------------------------------------- set-up

    private fun Tx.cycleRule(outlet: UUID, platform: String): CycleRule =
        one("SELECT * FROM settlement_cycles WHERE outlet_id = ? AND platform = ?", outlet, platform) { r ->
            CycleRule(Cycle.valueOf(r.getString("cycle_type")), r.getInt("window_start_day"), r.getInt("payout_day"), r.getInt("every_n_days"),
                r.getDate("anchor").toLocalDate(), r.getBoolean("skip_sunday"))
        } ?: CycleRule()

    private fun card(r: ResultSet) = RateCardDto(
        r.uuid("id"), r.getString("platform"), r.getDate("effective_from").toLocalDate().toString(), r.getInt("commission_bps"), r.getString("commission_base"),
        r.getBoolean("commission_on_packaging"), r.getInt("payment_fee_bps"), r.getLong("fixed_fee_per_order"), r.getInt("gst_on_fees_bps"),
        r.getInt("tds_bps"), r.getInt("tcs_bps"), r.getBoolean("platform_pays_gst"), r.getLong("tolerance_per_order"), r.getLong("tolerance_per_payout"),
    )

    /** Rate cards of [platform], newest first ([platform] null = all). */
    internal fun Tx.cards(outlet: UUID, platform: String?): List<RateCardDto> =
        query("SELECT * FROM rate_cards WHERE outlet_id = ? AND (?::text IS NULL OR platform = ?) ORDER BY platform, effective_from DESC", outlet, platform, platform) { card(it) }

    internal fun rates(c: RateCardDto) = Rates(
        c.commissionBps, if (c.commissionBase == "GROSS_WITH_TAX") Base.GROSS_WITH_TAX else Base.AFTER_DISCOUNT_BEFORE_TAX, c.commissionOnPackaging,
        c.paymentFeeBps, c.fixedFeePerOrder, c.gstOnFeesBps, c.tdsBps, c.tcsBps, c.platformPaysGst,
    )

    suspend fun setup(who: Who): PayoutSetupDto = db.tx(who.scope) {
        who.requireRead(Perm.RECORD_PAYOUT)
        val saved = query("SELECT platform FROM settlement_cycles WHERE outlet_id = ?", who.outletId) { it.getString(1) }.toSet()
        PayoutSetupDto(
            PLATFORMS.map { p ->
                val r = cycleRule(who.outletId, p)
                CycleCfg(p, r.type.name, r.windowStartDay, r.payoutDay, r.everyNDays, r.anchor.toString(), r.skipSunday, p in saved)
            },
            cards(who.outletId, null),
            LocalDate.now(zone(who.outletId)).toString(),
        )
    }

    suspend fun saveCycle(who: Who, c: CycleCfg) {
        val platform = platformOf(c.platform)
        val type = runCatching { Cycle.valueOf(c.type) }.getOrNull() ?: rule("Choose how often the platform pays.", "भुगतान कितनी बार होता है चुनें।")
        if (c.windowStartDay !in 1..7) rule("Choose the day the order week starts.", "ऑर्डर-हफ़्ता किस दिन शुरू होता है चुनें।")
        if (type == Cycle.WEEKLY && c.payoutDay !in 1..7) rule("Choose the payout day.", "भुगतान का दिन चुनें।")
        if (type != Cycle.WEEKLY && c.payoutDay !in 0..60) rule("Payout delay must be 0–60 days.", "भुगतान में देरी 0–60 दिन हो।")
        if (type == Cycle.EVERY_N_DAYS && c.everyNDays !in 2..31) rule("Cycle length must be 2–31 days.", "साइकिल 2–31 दिन की हो।")
        db.tx(who.scope) {
            authorize(devices, who, Perm.MANAGE_MASTERS)
            val anchor = c.anchor.takeIf { it.isNotBlank() }?.let { day(it, "cycle start") } ?: LocalDate.now(zone(who.outletId))
            update("""INSERT INTO settlement_cycles(outlet_id, platform, cycle_type, window_start_day, payout_day, every_n_days, anchor, skip_sunday, updated_by)
                      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                      ON CONFLICT (outlet_id, platform) DO UPDATE SET cycle_type = EXCLUDED.cycle_type, window_start_day = EXCLUDED.window_start_day,
                        payout_day = EXCLUDED.payout_day, every_n_days = EXCLUDED.every_n_days, anchor = EXCLUDED.anchor, skip_sunday = EXCLUDED.skip_sunday,
                        updated_at = now(), updated_by = EXCLUDED.updated_by""",
                who.outletId, platform, type.name, c.windowStartDay, c.payoutDay, c.everyNDays.coerceIn(1, 31), anchor, c.skipSunday, who.accountId)
            posAudit(who, "PAYOUT_CYCLE_SAVE", "settlement_cycle", platform, "$type start=${c.windowStartDay} payout=${c.payoutDay} n=${c.everyNDays}")
        }
    }

    /** New card, or an edit; a card for a date that already has one replaces it. */
    suspend fun saveRateCard(who: Who, c: RateCardDto): UUID {
        val platform = platformOf(c.platform)
        val from = day(c.effectiveFrom, "start")
        fun bad(v: Int, max: Int) = v !in 0..max
        if (bad(c.commissionBps, 6000) || bad(c.paymentFeeBps, 1000) || bad(c.gstOnFeesBps, 2800) || bad(c.tdsBps, 1000) || bad(c.tcsBps, 1000))
            rule("A rate is out of range. Check the percentages.", "कोई दर सीमा से बाहर है। प्रतिशत जाँचें।")
        if (c.fixedFeePerOrder !in 0..100_000 || c.tolerancePerOrder !in 0..100_000 || c.tolerancePerPayout !in 0..10_000_000)
            rule("Check the fixed fee and tolerance amounts.", "फ़िक्स्ड फ़ीस और छूट-सीमा राशि जाँचें।")
        if (c.commissionBase !in setOf("AFTER_DISCOUNT_BEFORE_TAX", "GROSS_WITH_TAX")) rule("Choose what commission is charged on.", "कमीशन किस पर लगता है चुनें।")
        return db.tx(who.scope) {
            authorize(devices, who, Perm.MANAGE_MASTERS)
            if (from.isAfter(LocalDate.now(zone(who.outletId)).plusDays(366))) rule("The start date is too far ahead.", "शुरू की तारीख बहुत आगे की है।")
            // editing a card onto a date another card has: that card is replaced
            if (c.id != null) {
                one("SELECT 1 FROM rate_cards WHERE id = ? AND outlet_id = ?", c.id, who.outletId) { true } ?: rule("Rate card not found.", "रेट कार्ड नहीं मिला।")
                update("DELETE FROM rate_cards WHERE outlet_id = ? AND platform = ? AND effective_from = ? AND id <> ?", who.outletId, platform, from, c.id)
            }
            val args = arrayOf<Any?>(from, c.commissionBps, c.commissionBase, c.commissionOnPackaging, c.paymentFeeBps, c.fixedFeePerOrder, c.gstOnFeesBps,
                c.tdsBps, c.tcsBps, c.platformPaysGst, c.tolerancePerOrder, c.tolerancePerPayout, who.accountId)
            val id = if (c.id != null) {
                update("""UPDATE rate_cards SET platform = ?, effective_from = ?, commission_bps = ?, commission_base = ?, commission_on_packaging = ?, payment_fee_bps = ?,
                          fixed_fee_per_order = ?, gst_on_fees_bps = ?, tds_bps = ?, tcs_bps = ?, platform_pays_gst = ?, tolerance_per_order = ?,
                          tolerance_per_payout = ?, updated_by = ?, updated_at = now() WHERE id = ? AND outlet_id = ?""", platform, *args, c.id, who.outletId)
                c.id
            } else one("""INSERT INTO rate_cards(outlet_id, platform, effective_from, commission_bps, commission_base, commission_on_packaging, payment_fee_bps,
                           fixed_fee_per_order, gst_on_fees_bps, tds_bps, tcs_bps, platform_pays_gst, tolerance_per_order, tolerance_per_payout, updated_by)
                          VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                          ON CONFLICT (outlet_id, platform, effective_from) DO UPDATE SET commission_bps = EXCLUDED.commission_bps, commission_base = EXCLUDED.commission_base,
                            commission_on_packaging = EXCLUDED.commission_on_packaging, payment_fee_bps = EXCLUDED.payment_fee_bps,
                            fixed_fee_per_order = EXCLUDED.fixed_fee_per_order, gst_on_fees_bps = EXCLUDED.gst_on_fees_bps, tds_bps = EXCLUDED.tds_bps,
                            tcs_bps = EXCLUDED.tcs_bps, platform_pays_gst = EXCLUDED.platform_pays_gst, tolerance_per_order = EXCLUDED.tolerance_per_order,
                            tolerance_per_payout = EXCLUDED.tolerance_per_payout, updated_by = EXCLUDED.updated_by, updated_at = now()
                          RETURNING id""", who.outletId, platform, *args) { it.uuid("id")!! }!!
            posAudit(who, "RATE_CARD_SAVE", "rate_card", id,
                "$platform from=$from commission=${c.commissionBps}bps base=${c.commissionBase} pg=${c.paymentFeeBps}bps fixed=${Money.plain(c.fixedFeePerOrder)} " +
                    "tds=${c.tdsBps} tcs=${c.tcsBps} gst95=${c.platformPaysGst}")
            id
        }
    }

    suspend fun deleteRateCard(who: Who, id: UUID) = db.tx(who.scope) {
        authorize(devices, who, Perm.MANAGE_MASTERS)
        val c = one("DELETE FROM rate_cards WHERE id = ? AND outlet_id = ? RETURNING platform, effective_from", id, who.outletId) {
            "${it.getString(1)} from=${it.getDate(2)}"
        } ?: rule("Rate card not found.", "रेट कार्ड नहीं मिला।")
        posAudit(who, "RATE_CARD_DELETE", "rate_card", id, c)
    }

    // ---------------------------------------------------------------- cycles

    private class Bill(val id: UUID, val label: String, val at: Instant, val day: LocalDate, val status: String, val ref: String, val amounts: OrderAmounts)

    private fun Tx.bills(outlet: UUID, platform: String, from: LocalDate, to: LocalDate, zone: ZoneId): List<Bill> =
        query("""SELECT id, bill_label, created_at, status, platform_ref, items_gross, discount, charges, cgst + sgst + igst AS tax, total FROM bills
                 WHERE outlet_id = ? AND order_type = ? AND platform_ref NOT LIKE 'TEST-%' AND status IN ('PAID', 'VOID') AND created_at >= ? AND created_at < ?
                 ORDER BY created_at LIMIT $MAX_ORDERS""",
            outlet, platform, from.atStartOfDay(zone).toInstant(), to.plusDays(1).atStartOfDay(zone).toInstant()) { r ->
            val at = r.getTimestamp("created_at").toInstant()
            Bill(r.uuid("id")!!, r.getString("bill_label"), at, at.atZone(zone).toLocalDate(), r.getString("status"), r.getString("platform_ref"),
                OrderAmounts(r.getLong("items_gross"), r.getLong("discount"), r.getLong("charges"), r.getLong("tax"), r.getLong("total")))
        }

    private fun cardFor(cards: List<RateCardDto>, day: LocalDate) = cards.firstOrNull { LocalDate.parse(it.effectiveFrom) <= day }

    private fun Expected.dto() = ExpectedDto(commission, paymentFee, fixedFee, gstOnFees, tds, tcs, gstByPlatform, net)

    private fun receipt(r: ResultSet) = PayoutReceiptDto(
        r.uuid("id")!!, r.getString("platform"), r.getDate("window_start").toString(), r.getDate("window_end").toString(), r.getDate("received_on").toString(),
        r.getLong("received"), r.getLong("commission"), r.getLong("fees"), r.getLong("gst_on_fees"), r.getLong("tds"), r.getLong("tcs"),
        r.getLong("gst_by_platform"), r.getLong("other"), cleared(r), r.getString("utr"), r.getString("note"), r.getLong("expected_at_record"),
        r.getBoolean("voided"), r.getString("void_reason"), r.getString("by_name").orEmpty(), r.getTimestamp("created_at").time,
    )
    private fun cleared(r: ResultSet) = listOf("received", "commission", "fees", "gst_on_fees", "tds", "tcs", "gst_by_platform", "other").sumOf { r.getLong(it) }

    private fun Tx.receipts(outlet: UUID, platform: String, from: LocalDate, to: LocalDate): List<PayoutReceiptDto> =
        query("""SELECT p.*, COALESCE(s.name, a.name) AS by_name FROM payout_receipts p
                 LEFT JOIN staff s ON s.id = p.created_by LEFT JOIN accounts a ON a.id = p.created_by_account
                 WHERE p.outlet_id = ? AND p.platform = ? AND p.window_start BETWEEN ? AND ? ORDER BY p.received_on, p.created_at""",
            outlet, platform, from, to) { receipt(it) }

    /** The last [weeks] weeks of cycles of [platform], newest first, each with what was expected and what arrived. */
    suspend fun cycles(who: Who, platformIn: String, weeks: Int = 8): List<SettlementCycleDto> {
        val platform = platformOf(platformIn)
        return db.tx(who.scope) {
            who.requireRead(Perm.RECORD_PAYOUT)
            val zone = zone(who.outletId)
            val today = LocalDate.now(zone)
            val windows = SettlementCalendar.windows(cycleRule(who.outletId, platform), today.minusWeeks(weeks.coerceIn(1, 26).toLong()), today)
            if (windows.isEmpty()) return@tx emptyList()
            val from = windows.minOf { it.start }; val to = windows.maxOf { it.end }
            val bills = bills(who.outletId, platform, from, to, zone)
            val cancelledAt = query("""SELECT created_at FROM orders WHERE outlet_id = ? AND type = ? AND status = 'CANCELLED' AND bill_id IS NULL
                                       AND created_at >= ? AND created_at < ?""",
                who.outletId, platform, from.atStartOfDay(zone).toInstant(), to.plusDays(1).atStartOfDay(zone).toInstant()) {
                it.getTimestamp(1).toInstant().atZone(zone).toLocalDate()
            }
            val cards = cards(who.outletId, platform)
            val receipts = receipts(who.outletId, platform, from, to).filter { !it.voided }
            windows.map { w -> summary(platform, w, today, bills.filter { it.day in w.start..w.end }, cancelledAt.count { it in w.start..w.end },
                cards, receipts.filter { LocalDate.parse(it.windowStart) in w.start..w.end }) }
        }
    }

    private fun summary(platform: String, w: Window, today: LocalDate, bills: List<Bill>, cancelledUnbilled: Int, cards: List<RateCardDto>,
                        receipts: List<PayoutReceiptDto>): SettlementCycleDto {
        val paid = bills.filter { it.status == "PAID" }
        var missing = false
        val expected = paid.fold(Expected.ZERO) { acc, b ->
            val c = cardFor(cards, b.day)
            if (c == null) missing = true
            acc + (c?.let { PayoutMath.expected(b.amounts, rates(it)) } ?: Expected(0, 0, 0, 0, 0, 0, 0, b.amounts.total))
        }
        val gross = paid.sumOf { it.amounts.total }
        val cleared = receipts.sumOf { it.cleared }
        val tolerance = cardFor(cards, w.end)?.tolerancePerPayout ?: 1000
        return SettlementCycleDto(
            platform, w.start.toString(), w.end.toString(), w.due.toString(),
            CycleState.status(w, today, gross, cleared, receipts.isNotEmpty(), tolerance).name,
            paid.size, bills.count { it.status == "VOID" } + cancelledUnbilled, gross, expected.dto(), missing,
            receipts.sumOf { it.received }, cleared, tolerance, receipts,
        )
    }

    /** Every order of one cycle with what the platform should deduct from it. */
    suspend fun cycleOrders(who: Who, platformIn: String, startIn: String): List<CycleOrderDto> {
        val platform = platformOf(platformIn)
        val start = day(startIn, "cycle")
        return db.tx(who.scope) {
            who.requireRead(Perm.RECORD_PAYOUT)
            val zone = zone(who.outletId)
            val w = SettlementCalendar.window(cycleRule(who.outletId, platform), start)
            val cards = cards(who.outletId, platform)
            bills(who.outletId, platform, w.start, w.end, zone).map { b ->
                CycleOrderDto(b.id, b.label, b.at.toEpochMilli(), b.status, b.ref, b.amounts.total,
                    if (b.status == "PAID") cardFor(cards, b.day)?.let { PayoutMath.expected(b.amounts, rates(it)).dto() } else null)
            }
        }
    }

    // ---------------------------------------------------------------- payouts

    private class Stored(val platform: String, val start: LocalDate, val end: LocalDate, val receivedOn: LocalDate, val received: Long, val commission: Long,
                         val fees: Long, val gstOnFees: Long, val tds: Long, val tcs: Long, val gstByPlatform: Long, val other: Long) {
        val cleared get() = received + commission + fees + gstOnFees + tds + tcs + gstByPlatform + other
    }

    /**
     * One balanced journal: the bank receipt plus every deduction, against the platform's receivable (Online:ZOMATO /
     * Online:SWIGGY), which the bills' settlement debited. Whatever is not cleared stays owed by the platform.
     */
    private fun journal(id: UUID, p: Stored) =
        JournalLines("PAYOUT", id.toString(), "${label(p.platform)} payout ${p.start}–${p.end}")
            .dr(Accounts.BANK, p.received).dr(Accounts.AGG_FEES, p.commission + p.fees).dr(Accounts.GST_INPUT_FEES, p.gstOnFees)
            .dr(Accounts.TDS_RECEIVABLE, p.tds).dr(Accounts.TCS_RECEIVABLE, p.tcs).dr(Accounts.GST_BY_PLATFORM, p.gstByPlatform).dr(Accounts.AGG_OTHER, p.other)
            .cr(Accounts.online(p.platform), p.cleared)

    /** Records a payout that arrived in the bank. Idempotent on [PayoutIn.requestId]. */
    suspend fun record(who: Who, i: PayoutIn): UUID {
        val platform = platformOf(i.platform)
        val start = day(i.windowStart, "cycle start"); val end = day(i.windowEnd, "cycle end"); val on = day(i.receivedOn, "received")
        val parts = listOf(i.commission, i.fees, i.gstOnFees, i.tds, i.tcs, i.gstByPlatform, i.other)
        if (i.received <= 0) rule("Enter the amount received in the bank.", "बैंक में मिली राशि लिखें।")
        if (parts.any { it < 0 }) rule("Deductions cannot be negative.", "कटौती नेगेटिव नहीं हो सकती।")
        if (i.received > Money.MAX_PAISE || parts.any { it > Money.MAX_PAISE } || i.received + parts.sum() > Money.MAX_PAISE)
            rule("Amount looks too large.", "राशि बहुत बड़ी लगती है।")
        if (end.isBefore(start) || end.toEpochDay() - start.toEpochDay() > 62) rule("Check the cycle dates.", "साइकिल की तारीख़ें जाँचें।")
        val utr = i.utr.trim()
        if (utr.isNotEmpty() && !UTR.matches(utr)) rule("UTR should be 6–40 letters and numbers.", "UTR में 6–40 अक्षर और अंक हों।")
        i.requestId?.let(::checkRequestId)
        val p = Stored(platform, start, end, on, i.received, i.commission, i.fees, i.gstOnFees, i.tds, i.tcs, i.gstByPlatform, i.other)
        return db.tx(who.scope) {
            authorize(devices, who, Perm.RECORD_PAYOUT)
            val out = who.outletId
            val zone = zone(out)
            val today = LocalDate.now(zone)
            if (on.isAfter(today)) rule("The received date cannot be in the future.", "मिलने की तारीख़ आगे की नहीं हो सकती।")
            if (on.isBefore(today.minusDays(400))) rule("The received date is too old.", "मिलने की तारीख़ बहुत पुरानी है।")
            if (i.requestId != null) {
                lockRequest(out, i.requestId)
                one("SELECT id, received FROM payout_receipts WHERE outlet_id = ? AND request_id = ?", out, i.requestId) {
                    if (it.getLong("received") != i.received) rule("This request was already used. Please try again.", "यह अनुरोध पहले ही इस्तेमाल हो चुका है। फिर से कोशिश करें।")
                    it.uuid("id")!!
                }?.let { return@tx it }
            }
            // one payout at a time per platform, so the UTR check below cannot race
            one("SELECT pg_advisory_xact_lock(hashtext(?))", "payout:$out:$platform") { true }
            if (utr.isNotEmpty() && one("SELECT 1 FROM payout_receipts WHERE outlet_id = ? AND platform = ? AND upper(utr) = upper(?) AND NOT voided", out, platform, utr) { true } == true)
                rule("This UTR is already recorded.", "यह UTR पहले से दर्ज है।")
            val id = one("""INSERT INTO payout_receipts(outlet_id, platform, window_start, window_end, received_on, received, commission, fees, gst_on_fees, tds, tcs,
                              gst_by_platform, other, utr, note, expected_at_record, created_by, created_by_account, request_id)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
                out, platform, start, end, on, i.received, i.commission, i.fees, i.gstOnFees, i.tds, i.tcs, i.gstByPlatform, i.other, utr,
                i.note.trim().replace(Regex("\\s+"), " ").take(200), i.expected.coerceIn(-Money.MAX_PAISE, Money.MAX_PAISE), who.staffId, who.accountId, i.requestId) { it.uuid("id")!! }!!
            postJournal(out, journal(id, p), at = on.atStartOfDay(zone).toInstant())
            posAudit(who, "PAYOUT_RECORD", "payout", id,
                "$platform $start..$end received=${Money.plain(i.received)} cleared=${Money.plain(p.cleared)} expected=${Money.plain(i.expected)} utr=$utr")
            id
        }
    }

    /** Cancels a wrongly recorded payout: the record stays (marked) and its journal is reversed today. */
    suspend fun void(who: Who, id: UUID, reasonIn: String) {
        val reason = reasonIn.trim().replace(Regex("\\s+"), " ").take(200)
        if (reason.length < 3) rule("Please enter a reason.", "कृपया कारण लिखें।")
        db.tx(who.scope) {
            authorize(devices, who, Perm.RECORD_PAYOUT)
            val p = one("SELECT * FROM payout_receipts WHERE id = ? AND outlet_id = ? FOR UPDATE", id, who.outletId) { r ->
                if (r.getBoolean("voided")) rule("Already cancelled.", "पहले ही रद्द है।")
                Stored(r.getString("platform"), r.getDate("window_start").toLocalDate(), r.getDate("window_end").toLocalDate(), r.getDate("received_on").toLocalDate(),
                    r.getLong("received"), r.getLong("commission"), r.getLong("fees"), r.getLong("gst_on_fees"), r.getLong("tds"), r.getLong("tcs"),
                    r.getLong("gst_by_platform"), r.getLong("other"))
            } ?: rule("Payout not found.", "भुगतान नहीं मिला।")
            update("UPDATE payout_receipts SET voided = true, void_reason = ?, voided_at = now(), voided_by_account = ? WHERE id = ?", reason, who.accountId, id)
            postJournal(who.outletId, journal(id, p).reversed())
            posAudit(who, "PAYOUT_VOID", "payout", id, reason)
        }
    }

    /** Recorded payouts, newest first (cancelled ones included, marked). */
    suspend fun payouts(who: Who, platformIn: String?): List<PayoutReceiptDto> = db.tx(who.scope) {
        who.requireRead(Perm.RECORD_PAYOUT)
        val platform = platformIn?.takeIf { it.isNotBlank() }?.let(::platformOf)
        query("""SELECT p.*, COALESCE(s.name, a.name) AS by_name FROM payout_receipts p
                 LEFT JOIN staff s ON s.id = p.created_by LEFT JOIN accounts a ON a.id = p.created_by_account
                 WHERE p.outlet_id = ? AND (?::text IS NULL OR p.platform = ?) ORDER BY p.received_on DESC, p.created_at DESC LIMIT 500""",
            who.outletId, platform, platform) { receipt(it) }
    }
}
