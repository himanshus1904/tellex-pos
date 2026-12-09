package com.tellex.pos.data.repo

import androidx.room.withTransaction
import com.tellex.pos.core.L
import com.tellex.pos.core.Money
import com.tellex.pos.core.PosError
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.data.db.AggBillRow
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.data.db.BillStatus
import com.tellex.pos.data.db.CommissionBase
import com.tellex.pos.data.db.CycleType
import com.tellex.pos.data.db.PayoutReceipt
import com.tellex.pos.data.db.RateCard
import com.tellex.pos.data.db.SettlementCycle
import com.tellex.pos.domain.Accounts
import com.tellex.pos.domain.AuditLogger
import com.tellex.pos.domain.Journal
import com.tellex.pos.core.Perm
import com.tellex.pos.recon.Base
import com.tellex.pos.recon.Cycle
import com.tellex.pos.recon.CycleRule
import com.tellex.pos.recon.CycleState
import com.tellex.pos.recon.CycleStatus
import com.tellex.pos.recon.Expected
import com.tellex.pos.recon.OrderAmounts
import com.tellex.pos.recon.PayoutMath
import com.tellex.pos.recon.Rates
import com.tellex.pos.recon.SettlementCalendar
import com.tellex.pos.recon.Window
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

/** Swiggy / Zomato settlement cycles, rate cards and recorded payouts (reconciliation level 1, on the device). */
@Singleton
class PayoutRepository @Inject constructor(
    private val db: AppDatabase,
    private val auth: AuthRepository,
    private val audit: AuditLogger,
) {
    private val dao get() = db.payouts()
    val cycles = db.payouts().cyclesFlow()
    fun rateCards(platform: String) = dao.rateCardsFlow(platform)
    fun receipts(platform: String) = dao.receiptsFlow(platform)

    companion object {
        val PLATFORMS = listOf("ZOMATO", "SWIGGY")
        fun label(p: String) = p.lowercase().replaceFirstChar(Char::uppercase)
        fun rule(c: SettlementCycle?): CycleRule = if (c == null) CycleRule() else CycleRule(
            type = Cycle.valueOf(c.type.name), windowStartDay = c.windowStartDay, payoutDay = c.payoutDay, everyNDays = c.everyNDays,
            anchor = LocalDate.ofEpochDay(c.anchorEpochDay), skipSunday = c.skipSunday,
        )
        fun rates(r: RateCard) = Rates(r.commissionBps, Base.valueOf(r.commissionBase.name), r.commissionOnPackaging, r.paymentFeeBps,
            r.fixedFeePerOrder, r.gstOnFeesBps, r.tdsBps, r.tcsBps, r.platformPaysGst)
    }

    private fun checkPlatform(p: String) { if (p !in PLATFORMS) throw PosError(L("Unknown platform.", "अज्ञात प्लेटफ़ॉर्म।")) }

    // ---------------- Set-up ----------------

    suspend fun saveCycle(c: SettlementCycle) {
        val (actor, _) = auth.authorize(Perm.MANAGE_MASTERS, null)
        checkPlatform(c.platform)
        if (c.windowStartDay !in 1..7) throw PosError(L("Choose the day the order week starts.", "ऑर्डर-हफ़्ता किस दिन शुरू होता है चुनें।"))
        if (c.type == CycleType.WEEKLY && c.payoutDay !in 1..7) throw PosError(L("Choose the payout day.", "भुगतान का दिन चुनें।"))
        if (c.type != CycleType.WEEKLY && c.payoutDay !in 0..60) throw PosError(L("Payout delay must be 0–60 days.", "भुगतान में देरी 0–60 दिन हो।"))
        if (c.type == CycleType.EVERY_N_DAYS && c.everyNDays !in 2..31) throw PosError(L("Cycle length must be 2–31 days.", "साइकिल 2–31 दिन की हो।"))
        db.withTransaction {
            dao.upsertCycle(c.copy(anchorEpochDay = if (c.anchorEpochDay == 0L) TimeUtil.today().toEpochDay() else c.anchorEpochDay, updatedAt = System.currentTimeMillis()))
            audit.log(actor, "PAYOUT_CYCLE_SAVE", "settlement_cycle", c.platform, "${c.type} start=${c.windowStartDay} payout=${c.payoutDay} n=${c.everyNDays}")
        }
    }

    suspend fun saveRateCard(r: RateCard) {
        val (actor, _) = auth.authorize(Perm.MANAGE_MASTERS, null)
        checkPlatform(r.platform)
        fun bad(v: Int, max: Int) = v !in 0..max
        if (bad(r.commissionBps, 6000) || bad(r.paymentFeeBps, 1000) || bad(r.gstOnFeesBps, 2800) || bad(r.tdsBps, 1000) || bad(r.tcsBps, 1000))
            throw PosError(L("A rate is out of range. Check the percentages.", "कोई दर सीमा से बाहर है। प्रतिशत जाँचें।"))
        if (r.fixedFeePerOrder !in 0..100_000 || r.tolerancePerOrder !in 0..100_000 || r.tolerancePerPayout !in 0..10_000_000)
            throw PosError(L("Check the fixed fee and tolerance amounts.", "फ़िक्स्ड फ़ीस और छूट-सीमा राशि जाँचें।"))
        db.withTransaction {
            val same = dao.rateCards(r.platform).firstOrNull { it.effectiveFrom == r.effectiveFrom && it.id != r.id }
            dao.upsertRateCard(r.copy(id = same?.id ?: r.id, updatedAt = System.currentTimeMillis()))
            audit.log(actor, "RATE_CARD_SAVE", "rate_card", r.platform, "from=${LocalDate.ofEpochDay(r.effectiveFrom)} commission=${r.commissionBps}bps base=${r.commissionBase} pg=${r.paymentFeeBps}bps fixed=${Money.plain(r.fixedFeePerOrder)} tds=${r.tdsBps} tcs=${r.tcsBps} gst95=${r.platformPaysGst}")
        }
    }

    suspend fun deleteRateCard(r: RateCard) {
        val (actor, _) = auth.authorize(Perm.MANAGE_MASTERS, null)
        db.withTransaction { dao.deleteRateCard(r.id); audit.log(actor, "RATE_CARD_DELETE", "rate_card", r.platform, "from=${LocalDate.ofEpochDay(r.effectiveFrom)}") }
    }

    // ---------------- Cycles ----------------

    data class OrderLine(val bill: AggBillRow, val expected: Expected?)

    data class CycleSummary(
        val platform: String, val window: Window, val status: CycleStatus,
        val delivered: Int, val cancelled: Int, val gross: Long, val expected: Expected, val ratesMissing: Boolean,
        val received: Long, val cleared: Long, val receipts: List<PayoutReceipt>, val tolerance: Long,
    ) {
        /** Received minus what we expected to receive (negative = paid less). Only meaningful once something was received. */
        val difference: Long get() = received - expected.net
    }

    private fun cardFor(cards: List<RateCard>, day: LocalDate): RateCard? = cards.firstOrNull { it.effectiveFrom <= day.toEpochDay() }

    private fun bounds(w: Window): Pair<Long, Long> = TimeUtil.startOfDay(w.start) to TimeUtil.endOfDay(w.end)

    suspend fun lines(platform: String, w: Window): List<OrderLine> {
        val cards = dao.rateCards(platform)
        val (from, to) = bounds(w)
        return dao.aggregatorBills(platform, from, to).map { b ->
            val card = cardFor(cards, TimeUtil.localDate(b.createdAt))
            OrderLine(b, if (b.status == BillStatus.PAID) card?.let { PayoutMath.expected(OrderAmounts(b.itemsGross, b.discount, b.charges, b.tax, b.total), rates(it)) } else null)
        }
    }

    suspend fun summary(platform: String, w: Window, today: LocalDate = TimeUtil.today()): CycleSummary {
        val ls = lines(platform, w)
        val paid = ls.filter { it.bill.status == BillStatus.PAID }
        val (from, to) = bounds(w)
        val cancelled = ls.count { it.bill.status == BillStatus.VOID } + dao.cancelledUnbilled(platform, from, to)
        val expected = paid.fold(Expected.ZERO) { acc, l -> acc + (l.expected ?: Expected(0, 0, 0, 0, 0, 0, 0, l.bill.total)) }
        val receipts = dao.receiptsFor(platform, w.start.toEpochDay())
        val cards = dao.rateCards(platform)
        val tolerance = cardFor(cards, w.end)?.tolerancePerPayout ?: 1000
        val gross = paid.sumOf { it.bill.total }
        val cleared = receipts.sumOf { it.cleared }
        return CycleSummary(
            platform, w, CycleState.status(w, today, gross, cleared, receipts.isNotEmpty(), tolerance),
            paid.size, cancelled, gross, expected, paid.any { it.expected == null }, receipts.sumOf { it.received }, cleared, receipts, tolerance,
        )
    }

    /** Recent cycles for one platform, newest first. Runs off the main thread. */
    suspend fun recent(platform: String, weeks: Int = 8): List<CycleSummary> = withContext(Dispatchers.IO) {
        val rule = rule(dao.cycle(platform))
        val today = TimeUtil.today()
        SettlementCalendar.windows(rule, today.minusWeeks(weeks.toLong()), today).map { summary(platform, it, today) }
    }

    // ---------------- Payouts ----------------

    data class PayoutInput(
        val platform: String, val windowStart: LocalDate, val windowEnd: LocalDate, val receivedOn: LocalDate, val received: Long,
        val commission: Long, val fees: Long, val gstOnFees: Long, val tds: Long, val tcs: Long, val gstByPlatform: Long, val other: Long,
        val utr: String, val note: String, val expected: Long,
    )

    /**
     * Records a payout. Posts one balanced journal: the bank receipt plus every deduction, against the
     * platform's receivable (Online:ZOMATO / Online:SWIGGY). Whatever is not cleared stays owed.
     */
    suspend fun recordPayout(i: PayoutInput): Long {
        val (actor, _) = auth.authorize(Perm.RECORD_PAYOUT, null)
        checkPlatform(i.platform)
        val parts = listOf(i.commission, i.fees, i.gstOnFees, i.tds, i.tcs, i.gstByPlatform, i.other)
        if (i.received <= 0) throw PosError(L("Enter the amount received in the bank.", "बैंक में मिली राशि लिखें।"))
        if (parts.any { it < 0 }) throw PosError(L("Deductions cannot be negative.", "कटौती नेगेटिव नहीं हो सकती।"))
        if (i.received + parts.sum() > 1_000_000_000_00L) throw PosError(L("Amount looks too large.", "राशि बहुत बड़ी लगती है।"))
        if (i.receivedOn.isAfter(TimeUtil.today())) throw PosError(L("The received date cannot be in the future.", "मिलने की तारीख़ आगे की नहीं हो सकती।"))
        if (i.windowEnd.isBefore(i.windowStart)) throw PosError(L("Check the cycle dates.", "साइकिल की तारीख़ें जाँचें।"))
        val utr = i.utr.trim().take(40)
        if (utr.isNotEmpty() && !Regex("^[A-Za-z0-9/-]{6,40}$").matches(utr)) throw PosError(L("UTR should be letters and numbers only.", "UTR में सिर्फ़ अक्षर और अंक हों।"))
        return db.withTransaction {
            if (utr.isNotEmpty() && dao.receiptsFor(i.platform, i.windowStart.toEpochDay()).any { it.utr.equals(utr, true) })
                throw PosError(L("This UTR is already recorded for this cycle.", "यह UTR इस साइकिल में पहले से दर्ज है।"))
            val now = System.currentTimeMillis()
            val r = PayoutReceipt(
                platform = i.platform, windowStart = i.windowStart.toEpochDay(), windowEnd = i.windowEnd.toEpochDay(), receivedOn = i.receivedOn.toEpochDay(),
                received = i.received, commission = i.commission, fees = i.fees, gstOnFees = i.gstOnFees, tds = i.tds, tcs = i.tcs,
                gstByPlatform = i.gstByPlatform, other = i.other, utr = utr, note = i.note.trim().take(200), expectedAtRecord = i.expected,
                createdBy = actor.id, createdAt = now,
            )
            val id = dao.insertReceipt(r)
            db.ledger().insertAll(journal(r, id, TimeUtil.startOfDay(i.receivedOn)).build())
            audit.log(actor, "PAYOUT_RECORD", "payout", id, "${i.platform} ${i.windowStart}..${i.windowEnd} received=${Money.plain(i.received)} cleared=${Money.plain(r.cleared)} expected=${Money.plain(i.expected)} utr=$utr")
            id
        }
    }

    private fun journal(r: PayoutReceipt, id: Long, date: Long) =
        Journal(date, "PAYOUT", id, "${label(r.platform)} payout ${LocalDate.ofEpochDay(r.windowStart)}–${LocalDate.ofEpochDay(r.windowEnd)}")
            .dr(Accounts.BANK, r.received).dr(Accounts.AGG_FEES, r.commission + r.fees).dr(Accounts.GST_INPUT_FEES, r.gstOnFees)
            .dr(Accounts.TDS_RECEIVABLE, r.tds).dr(Accounts.TCS_RECEIVABLE, r.tcs).dr(Accounts.GST_BY_PLATFORM, r.gstByPlatform).dr(Accounts.AGG_OTHER, r.other)
            .cr(Accounts.online(r.platform), r.cleared)

    /** Cancels a wrongly recorded payout: the receipt is kept (marked) and its journal is reversed. */
    suspend fun voidPayout(id: Long, reason: String) {
        val (actor, _) = auth.authorize(Perm.RECORD_PAYOUT, null)
        if (reason.isBlank()) throw PosError(L("Please enter a reason.", "कृपया कारण लिखें।"))
        db.withTransaction {
            val r = dao.receipt(id) ?: throw PosError(L("Payout not found.", "भुगतान नहीं मिला।"))
            if (r.voided) throw PosError(L("Already cancelled.", "पहले ही रद्द है।"))
            dao.updateReceipt(r.copy(voided = true, note = (r.note + " | cancelled: " + reason.trim()).take(300)))
            val rows = db.ledger().byRef("PAYOUT", id)
            val txn = java.util.UUID.randomUUID().toString(); val now = System.currentTimeMillis()
            db.ledger().insertAll(rows.map { it.copy(id = 0, txnId = txn, date = now, debit = it.credit, credit = it.debit, refType = "PAYOUT_VOID", narration = "Cancel payout #$id: $reason".take(200)) })
            audit.log(actor, "PAYOUT_VOID", "payout", id, reason.take(200))
        }
    }
}
