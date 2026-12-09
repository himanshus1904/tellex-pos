package com.tellex.pos.recon

import com.tellex.pos.core.Money
import java.time.DayOfWeek
import java.time.LocalDate

/*
 * Settlement maths for Zomato / Swiggy payouts. Pure Kotlin: the same code runs on the device (level 1:
 * expected payout per cycle) and in the cloud (level 2: checking the platform's payout file).
 * Every rate comes from the restaurant's own rate card; nothing about a platform's terms is hard-coded.
 */

enum class Cycle { WEEKLY, DAILY, EVERY_N_DAYS }

data class CycleRule(
    val type: Cycle = Cycle.WEEKLY,
    /** Weekly window starts on this weekday, 1 = Monday. */
    val windowStartDay: Int = 1,
    /** Weekly: payout weekday after the window ends. Daily / every-N: days after the window ends. */
    val payoutDay: Int = 4,
    val everyNDays: Int = 7,
    val anchor: LocalDate = LocalDate.of(2024, 1, 1),
    val skipSunday: Boolean = true,
)

data class Window(val start: LocalDate, val end: LocalDate, val due: LocalDate)

object SettlementCalendar {
    fun window(rule: CycleRule, day: LocalDate): Window {
        val (start, end) = when (rule.type) {
            Cycle.DAILY -> day to day
            Cycle.WEEKLY -> {
                val startDow = rule.windowStartDay.coerceIn(1, 7)
                val back = ((day.dayOfWeek.value - startDow) + 7) % 7
                val s = day.minusDays(back.toLong()); s to s.plusDays(6)
            }
            Cycle.EVERY_N_DAYS -> {
                val n = rule.everyNDays.coerceIn(1, 31).toLong()
                val k = Math.floorDiv(day.toEpochDay() - rule.anchor.toEpochDay(), n)
                val s = rule.anchor.plusDays(k * n); s to s.plusDays(n - 1)
            }
        }
        return Window(start, end, due(rule, end))
    }

    fun due(rule: CycleRule, windowEnd: LocalDate): LocalDate {
        var d = when (rule.type) {
            Cycle.WEEKLY -> {
                val target = rule.payoutDay.coerceIn(1, 7)
                var x = windowEnd.plusDays(1)
                while (x.dayOfWeek.value != target) x = x.plusDays(1)
                x
            }
            else -> windowEnd.plusDays(rule.payoutDay.coerceIn(0, 60).toLong())
        }
        if (rule.skipSunday && d.dayOfWeek == DayOfWeek.SUNDAY) d = d.plusDays(1)
        return d
    }

    /** Windows touching [from]..[to], newest first. */
    fun windows(rule: CycleRule, from: LocalDate, to: LocalDate): List<Window> {
        val out = ArrayList<Window>()
        var w = window(rule, to)
        while (!w.end.isBefore(from) && out.size < 400) { out += w; w = window(rule, w.start.minusDays(1)) }
        return out
    }
}

enum class Base { AFTER_DISCOUNT_BEFORE_TAX, GROSS_WITH_TAX }

data class Rates(
    val commissionBps: Int = 0,
    val base: Base = Base.AFTER_DISCOUNT_BEFORE_TAX,
    val commissionOnPackaging: Boolean = true,
    val paymentFeeBps: Int = 0,
    val fixedFeePerOrder: Long = 0,
    val gstOnFeesBps: Int = 1800,
    val tdsBps: Int = 10,
    val tcsBps: Int = 0,
    val platformPaysGst: Boolean = true,
)

/** One delivered aggregator order, amounts in paise as on our bill. */
data class OrderAmounts(val itemsGross: Long, val discount: Long, val packaging: Long, val tax: Long, val total: Long)

data class Expected(
    val commission: Long, val paymentFee: Long, val fixedFee: Long, val gstOnFees: Long,
    val tds: Long, val tcs: Long, val gstByPlatform: Long, val net: Long,
) {
    val deductions: Long get() = commission + paymentFee + fixedFee + gstOnFees + tds + tcs + gstByPlatform

    operator fun plus(o: Expected) = Expected(commission + o.commission, paymentFee + o.paymentFee, fixedFee + o.fixedFee, gstOnFees + o.gstOnFees,
        tds + o.tds, tcs + o.tcs, gstByPlatform + o.gstByPlatform, net + o.net)

    companion object { val ZERO = Expected(0, 0, 0, 0, 0, 0, 0, 0) }
}

object PayoutMath {
    private fun pct(amount: Long, bps: Int) = Money.divRound(amount * bps.coerceIn(0, 10_000), 10_000)

    fun expected(o: OrderAmounts, r: Rates): Expected {
        val food = o.itemsGross - o.discount
        val base = when (r.base) {
            Base.AFTER_DISCOUNT_BEFORE_TAX -> food + if (r.commissionOnPackaging) o.packaging else 0
            Base.GROSS_WITH_TAX -> o.total
        }
        val commission = pct(base, r.commissionBps)
        val paymentFee = pct(o.total, r.paymentFeeBps)
        val fixed = r.fixedFeePerOrder.coerceAtLeast(0)
        val gstOnFees = pct(commission + paymentFee + fixed, r.gstOnFeesBps)
        val preTax = o.total - o.tax
        val tds = pct(preTax, r.tdsBps)
        val tcs = pct(preTax, r.tcsBps)
        val gst = if (r.platformPaysGst) o.tax else 0
        return Expected(commission, paymentFee, fixed, gstOnFees, tds, tcs, gst, o.total - commission - paymentFee - fixed - gstOnFees - tds - tcs - gst)
    }
}

enum class CycleStatus { COLLECTING, DUE, OVERDUE, RECEIVED, SHORT, EXCESS }

object CycleState {
    /**
     * [cleared] is what recorded payouts cleared (received + the deductions entered with them).
     * A cycle is RECEIVED when what was cleared matches what was expected within [tolerance].
     */
    fun status(w: Window, today: LocalDate, expectedTotal: Long, cleared: Long, receivedAny: Boolean, tolerance: Long): CycleStatus = when {
        receivedAny && kotlin.math.abs(expectedTotal - cleared) <= tolerance -> CycleStatus.RECEIVED
        receivedAny && cleared < expectedTotal -> CycleStatus.SHORT
        receivedAny -> CycleStatus.EXCESS
        !today.isAfter(w.end) -> CycleStatus.COLLECTING
        today.isAfter(w.due) -> CycleStatus.OVERDUE
        else -> CycleStatus.DUE
    }
}
