package com.tellex.pos

import com.tellex.pos.core.Bps
import com.tellex.pos.core.Discount
import com.tellex.pos.core.Money
import com.tellex.pos.core.PinHasher
import com.tellex.pos.core.TaxEngine
import com.tellex.pos.core.TaxInput
import com.tellex.pos.core.TaxLine
import com.tellex.pos.core.TaxMode
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.core.Validators
import com.tellex.pos.core.JournalLines
import com.tellex.pos.core.Permissions
import com.tellex.pos.core.Perm
import com.tellex.pos.core.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.LocalDate

class MoneyTest {
    @Test fun indianGrouping() {
        assertEquals("₹0.00", Money.format(0))
        assertEquals("₹999.00", Money.format(99900))
        assertEquals("₹1,000.50", Money.format(100050))
        assertEquals("₹1,25,000.00", Money.format(12500000))
        assertEquals("₹1,23,45,678.09", Money.format(1234567809))
        assertEquals("-₹50.00", Money.format(-5000))
        assertEquals("₹1,250", Money.short(125000))
    }

    @Test fun parse() {
        assertEquals(12000L, Money.parse("120"))
        assertEquals(12050L, Money.parse("120.5"))
        assertEquals(12005L, Money.parse("120.05"))
        assertEquals(12500000L, Money.parse("1,25,000"))
        assertNull(Money.parse("12.345"))
        assertNull(Money.parse("-5"))
        assertNull(Money.parse("abc"))
        assertNull(Money.parse(""))
        assertEquals("120.5".let { Money.parse(it) }?.let { Money.toInput(it) }, "120.50")
    }

    @Test fun bps() {
        assertEquals(500, Bps.parse("5"))
        assertEquals(250, Bps.parse("2.5"))
        assertEquals("2.5%", Bps.format(250))
        assertEquals("18%", Bps.format(1800))
        assertNull(Bps.parse("101"))
    }

    @Test fun roundHalfUp() {
        assertEquals(3L, Money.divRound(5, 2))
        assertEquals(2L, Money.divRound(4, 2))
        assertEquals(1L, Money.divRound(149, 100))
        assertEquals(2L, Money.divRound(150, 100))
    }
}

class TaxEngineTest {
    private fun input(lines: List<Pair<Long, Int>>, inclusive: Boolean = false, inter: Boolean = false, discount: Discount? = null, mode: TaxMode = TaxMode.GST_REGULAR, round: Boolean = true, charges: List<TaxLine> = emptyList()) =
        TaxInput(lines.mapIndexed { i, (g, b) -> TaxLine("l$i", g, b) }, charges, mode, inclusive, inter, discount, round)

    @Test fun exclusiveIntraState() {
        // 2 x 240 + 4 x 50 = 680 @5%
        val r = TaxEngine.compute(input(listOf(48000L to 500, 20000L to 500)))
        assertEquals(68000L, r.taxable)
        assertEquals(1700L, r.cgst); assertEquals(1700L, r.sgst); assertEquals(0L, r.igst)
        assertEquals(71400L, r.grandTotal)
        assertEquals(0L, r.roundOff)
    }

    @Test fun exclusiveRoundOff() {
        // 333 @5% = 16.65 tax -> CGST 8.33 (rounded half-up from 8.325) each => 349.66 -> 350
        val r = TaxEngine.compute(input(listOf(33300L to 500)))
        assertEquals(833L, r.cgst); assertEquals(833L, r.sgst)
        assertEquals(35000L, r.grandTotal)
        assertEquals(34L, r.roundOff)
        assertEquals(r.taxable + r.totalTax + r.roundOff, r.grandTotal)
    }

    @Test fun inclusive() {
        // 105 inclusive @5% -> taxable 100, tax 5
        val r = TaxEngine.compute(input(listOf(10500L to 500), inclusive = true))
        assertEquals(10000L, r.taxable)
        assertEquals(250L, r.cgst); assertEquals(250L, r.sgst)
        assertEquals(10500L, r.grandTotal)
    }

    @Test fun inclusiveOddPaise() {
        val r = TaxEngine.compute(input(listOf(9900L to 500), inclusive = true, round = false))
        assertEquals(9900L, r.taxable + r.totalTax)
        assertEquals(9900L, r.grandTotal)
    }

    @Test fun interStateIgst() {
        val r = TaxEngine.compute(input(listOf(100000L to 1800), inter = true))
        assertEquals(18000L, r.igst); assertEquals(0L, r.cgst)
        assertEquals(118000L, r.grandTotal)
    }

    @Test fun discountBeforeTaxAcrossRates() {
        // 1000 @5% + 500 @18%, 10% discount => taxable 900 + 450
        val r = TaxEngine.compute(input(listOf(100000L to 500, 50000L to 1800), discount = Discount.Percent(1000)))
        assertEquals(15000L, r.discount)
        val five = r.rows.first { it.taxBps == 500 }; val eighteen = r.rows.first { it.taxBps == 1800 }
        assertEquals(90000L, five.taxable); assertEquals(45000L, eighteen.taxable)
        assertEquals(2250L, five.cgst); assertEquals(4050L, eighteen.cgst)
        assertEquals(r.taxable + r.totalTax + r.roundOff, r.grandTotal)
    }

    @Test fun flatDiscountCappedAtSubtotal() {
        val r = TaxEngine.compute(input(listOf(10000L to 500), discount = Discount.Flat(50000)))
        assertEquals(10000L, r.discount); assertEquals(0L, r.grandTotal)
    }

    @Test fun allocationSumsExactly() {
        val a = TaxEngine.allocate(1001, listOf(333, 333, 334))
        assertEquals(1001L, a.sum())
        val b = TaxEngine.allocate(7, listOf(1, 1, 1))
        assertEquals(7L, b.sum())
    }

    @Test fun identicalLinesDiscountedIndividually() {
        val r = TaxEngine.compute(input(listOf(10000L to 500, 10000L to 500), discount = Discount.Flat(1001)))
        assertEquals(1001L, r.discount)
        assertEquals(18999L, r.taxable)
    }

    @Test fun compositionNoTax() {
        val r = TaxEngine.compute(input(listOf(12345L to 500), mode = TaxMode.COMPOSITION))
        assertEquals(0L, r.totalTax)
        assertEquals(12300L, r.grandTotal)
        assertEquals(-45L, r.roundOff)
    }

    @Test fun chargesNotDiscounted() {
        val r = TaxEngine.compute(input(listOf(10000L to 500), discount = Discount.Percent(5000), charges = listOf(TaxLine("pack", 2000, 500, false))))
        assertEquals(5000L, r.discount)
        assertEquals(7000L, r.taxable)
    }

    @Test fun randomInvariant() {
        val rnd = java.util.Random(42)
        repeat(2000) {
            val lines = (1..rnd.nextInt(8) + 1).map { (rnd.nextInt(99999) + 1).toLong() to listOf(0, 500, 1200, 1800, 2800)[rnd.nextInt(5)] }
            val inclusive = rnd.nextBoolean(); val inter = rnd.nextBoolean()
            val disc = if (rnd.nextBoolean()) Discount.Percent(rnd.nextInt(3000)) else Discount.Flat(rnd.nextInt(5000).toLong())
            val r = TaxEngine.compute(input(lines, inclusive, inter, disc))
            assertEquals(r.taxable + r.totalTax + r.roundOff, r.grandTotal)
            assertEquals(0L, r.grandTotal % 100)
            assertTrue(r.roundOff in -50..50)
            if (!inter) r.rows.forEach { assertTrue(kotlin.math.abs(it.cgst - it.sgst) <= 1) }
        }
    }
}

class TimeAndValidationTest {
    @Test fun financialYear() {
        assertEquals("2026-27", TimeUtil.financialYear(LocalDate.of(2026, 4, 1)))
        assertEquals("2025-26", TimeUtil.financialYear(LocalDate.of(2026, 3, 31)))
        assertEquals("2026-27", TimeUtil.financialYear(LocalDate.of(2027, 2, 10)))
        assertEquals("2099-00", TimeUtil.financialYear(LocalDate.of(2099, 12, 1)))
    }

    @Test fun gstin() {
        assertTrue(Validators.isValidGstin("27AAPFU0939F1ZV"))
        assertFalse(Validators.isValidGstin("27AAPFU0939F1ZX")) // bad checksum
        assertFalse(Validators.isValidGstin("27AAPFU0939F1Z"))
    }

    @Test fun mobileAndUpi() {
        assertTrue(Validators.isValidIndianMobile("9876543210"))
        assertFalse(Validators.isValidIndianMobile("1234567890"))
        assertTrue(Validators.isValidUpiId("shop.name@okaxis"))
        assertFalse(Validators.isValidUpiId("shop name@okaxis"))
        assertTrue(Validators.isValidIpv4("192.168.1.100"))
        assertFalse(Validators.isValidIpv4("192.168.1.300"))
    }

    @Test fun pins() {
        assertTrue(PinHasher.isTrivial("1111")); assertTrue(PinHasher.isTrivial("1234")); assertTrue(PinHasher.isTrivial("654321"))
        assertFalse(PinHasher.isValidPin("123", 4)); assertTrue(PinHasher.isValidPin("2580", 4))
        val h = PinHasher.hash("2580")
        assertTrue(PinHasher.verify("2580", h.hashHex, h.saltHex))
        assertFalse(PinHasher.verify("2581", h.hashHex, h.saltHex))
        assertFalse(PinHasher.hash("2580").hashHex == h.hashHex) // salted
    }
}

class DomainTest {
    @Test fun journalBalances() {
        val rows = JournalLines("BILL", "1", "t").dr("Cash", 71400).cr("Sales", 68000).cr("CGST", 1700).cr("SGST", 1700).lines()
        assertEquals(rows.sumOf { it.debit }, rows.sumOf { it.credit })
        val neg = JournalLines("BILL", "1", "t").dr("Cash", 35000).cr("Sales", 33300).cr("CGST", 833).cr("SGST", 833).cr("Round Off", 34).lines()
        assertEquals(neg.sumOf { it.debit }, neg.sumOf { it.credit })
        val roundDown = JournalLines("BILL", "1", "t").dr("Cash", 12300).cr("Sales", 12345).cr("Round Off", -45).lines()
        assertEquals(roundDown.sumOf { it.debit }, roundDown.sumOf { it.credit })
    }

    @Test fun journalRejectsImbalance() {
        try { JournalLines("BILL", "1", "t").dr("Cash", 100).cr("Sales", 99).lines(); fail("should throw") } catch (e: IllegalStateException) {}
    }

    @Test fun permissionMatrix() {
        assertTrue(Permissions.has(Role.OWNER, Perm.VOID_BILL))
        assertFalse(Permissions.has(Role.ADMIN, Perm.VOID_BILL, ownerOnlyVoid = true))
        assertTrue(Permissions.has(Role.ADMIN, Perm.VOID_BILL, ownerOnlyVoid = false))
        assertFalse(Permissions.has(Role.ADMIN, Perm.COMPANY_SETTINGS))
        assertTrue(Permissions.has(Role.CASHIER, Perm.BILL_AND_PAY))
        assertFalse(Permissions.has(Role.CASHIER, Perm.CANCEL_ITEM))
        assertFalse(Permissions.has(Role.CASHIER, Perm.HIGH_DISCOUNT))
        assertTrue(Permissions.has(Role.WAITER, Perm.TAKE_ORDER))
        assertFalse(Permissions.has(Role.WAITER, Perm.BILL_AND_PAY))
        assertEquals(listOf(Role.OWNER), Permissions.approverRoles(Perm.VOID_BILL, true))
    }
}
