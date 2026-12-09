package com.tellex.pos

import com.tellex.pos.cloudproto.CounterPack
import com.tellex.pos.cloudproto.DiscountIn
import com.tellex.pos.cloudproto.Entitlement
import com.tellex.pos.cloudproto.FloorArea
import com.tellex.pos.cloudproto.KitchenRoute
import com.tellex.pos.cloudproto.LineIn
import com.tellex.pos.cloudproto.OfflinePay
import com.tellex.pos.cloudproto.OfflineSeries
import com.tellex.pos.cloudproto.OrderBrief
import com.tellex.pos.cloudproto.OrderDto
import com.tellex.pos.cloudproto.OrderItemDto
import com.tellex.pos.cloudproto.PricesDto
import com.tellex.pos.cloudproto.SellCategory
import com.tellex.pos.cloudproto.SellItemDto
import com.tellex.pos.cloudproto.SellMenu
import com.tellex.pos.cloudproto.TableLite
import com.tellex.pos.cloudproto.WorkPeriod
import com.tellex.pos.core.BillingRules
import com.tellex.pos.core.PosError
import com.tellex.pos.core.ShopProfile
import com.tellex.pos.pos.OfflineDraft
import com.tellex.pos.pos.OfflineMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.UUID

/** The counter's offline bill: priced and summed exactly as the cloud will check it, with the cashier's limits. */
class OfflineMathTest {
    private val kitchen = UUID.randomUUID()
    private val bar = UUID.randomUUID()
    private val cat = UUID.randomUUID()
    private val paneer = UUID.randomUUID()
    private val lassi = UUID.randomUUID()
    private val gone = UUID.randomUUID()
    private val table = UUID.randomUUID()
    private val day = WorkPeriod(UUID.randomUUID(), 0, "Ravi", 0, null, null, null, null, "")

    private fun item(id: UUID, name: String, dineIn: Long, takeaway: Long?, k: UUID, available: Boolean = true, taxBps: Int? = 500) =
        SellItemDto(id, name.take(2), name, "", cat, true, PricesDto(dineIn, takeaway), taxBps, available, false, 0, 1, emptyList(), k)

    private fun pack(day: WorkPeriod? = this.day, rules: BillingRules = BillingRules(cashierMaxDiscountBps = 1000)) = CounterPack(
        version = "v1", serverTime = 0, profile = ShopProfile("Spice Route"), rules = rules,
        menu = SellMenu(1, listOf(SellCategory(cat, "Main", "", 1)),
            listOf(item(paneer, "Paneer Tikka", 20000, 21000, kitchen), item(lassi, "Lassi", 6000, null, bar, taxBps = null),
                item(gone, "Biryani", 25000, null, kitchen, available = false)),
            emptyList(), emptyList(), emptyList()),
        areas = listOf(FloorArea(UUID.randomUUID(), "Hall")), tables = listOf(TableLite(table, "T1", UUID.randomUUID())), staff = emptyList(),
        printers = emptyList(), kitchens = listOf(KitchenRoute(kitchen, "Kitchen"), KitchenRoute(bar, "Bar")), day = day,
        series = "C1", fy = "2026-27", lastNo = 7, entitlement = Entitlement(true),
    )

    private fun rule(block: () -> Unit): String = try { block(); fail("expected a rule"); "" } catch (e: PosError) { e.msg.en }

    @Test fun aTakeawayIsPricedFromTheCopyAndSummedLikeTheCloud() {
        val pv = OfflineMath.preview(pack(), OfflineDraft("TAKEAWAY", cart = listOf(LineIn(paneer, 2), LineIn(lassi, 1))))
        assertEquals("takeaway price; lassi falls back to dine-in", 2 * 21000L + 6000, pv.calc.tax.itemsGross)
        assertEquals("missing tax uses the outlet default", 500, pv.lines.single { it.itemId == lassi }.taxBps)
        assertEquals(pv.calc.tax.taxable + pv.calc.tax.cgst + pv.calc.tax.sgst + pv.calc.tax.roundOff, pv.total)
        assertEquals(2, pv.newLines.size)
    }

    @Test fun aCachedTableKeepsItsLinesAndAddsTheNewOnes() {
        val itemId = UUID.randomUUID()
        val order = OrderDto(
            OrderBrief(UUID.randomUUID(), 12, "DINE_IN", table, "OPEN", 3, 40000, 2, 0, "Raju", "", "", "", false, null, null, null, 0, 1),
            "T1", 2, "", "", null, null,
            listOf(OrderItemDto(itemId, paneer, "Paneer Tikka", "", "", emptyList(), 2, 19000, false, "", "ACTIVE", "", null, 4, null, 500, true),
                OrderItemDto(UUID.randomUUID(), paneer, "Paneer Tikka", "", "", emptyList(), 1, 19000, false, "", "CANCELLED", "wrong", null, 4, null, 500, true)),
            emptyList(),
        )
        val pv = OfflineMath.preview(pack(), OfflineDraft("DINE_IN", order = order, cart = listOf(LineIn(lassi, 1))))
        val cached = pv.lines.single { it.orderItemId == itemId }
        assertEquals("the order's own price stays (it was priced when sent)", 19000L, cached.unitPrice)
        assertEquals("cancelled lines are not billed", 2 * 19000L + 6000, pv.calc.tax.itemsGross)
        assertEquals("only the new line gets a KOT here", listOf(lassi), pv.newLines.map { it.itemId })
    }

    @Test fun whatCannotBeBilledOffline() {
        val p = pack()
        assertTrue(rule { OfflineMath.preview(p, OfflineDraft("SWIGGY", cart = listOf(LineIn(paneer, 1)))) }.contains("cannot be made offline"))
        assertTrue(rule { OfflineMath.preview(p, OfflineDraft("DINE_IN", cart = listOf(LineIn(paneer, 1)))) }.contains("Choose a table"))
        assertTrue(rule { OfflineMath.preview(p, OfflineDraft("TAKEAWAY", cart = listOf(LineIn(gone, 1)))) }.contains("out of stock"))
        assertTrue(rule { OfflineMath.preview(p, OfflineDraft("TAKEAWAY")) }.contains("No items"))
        assertTrue(rule { OfflineMath.preview(p, OfflineDraft("TAKEAWAY", cart = listOf(LineIn(paneer, 1000)))) }.contains("quantities"))
    }

    @Test fun paymentsAndDiscountRules() {
        val p = pack()
        val d = OfflineDraft("TAKEAWAY", cart = listOf(LineIn(paneer, 5)))
        val pv = OfflineMath.preview(p, d)
        val total = pv.total
        OfflineMath.checkPay(p, d, pv, listOf(OfflinePay("CASH", total - 100), OfflinePay("UPI", 100, "UTR1")), false)
        assertTrue(rule { OfflineMath.checkPay(p, d, pv, listOf(OfflinePay("CREDIT", total)), false) }.contains("cash, card or UPI"))
        assertTrue(rule { OfflineMath.checkPay(p, d, pv, listOf(OfflinePay("CASH", total - 1)), false) }.contains("add up"))
        assertTrue(rule { OfflineMath.checkPay(p, d, pv, emptyList(), false) }.contains("Add the payment"))

        val big = OfflineDraft("TAKEAWAY", cart = d.cart, discount = DiscountIn("PERCENT", 1500), discountReason = "Regular")
        val bigPv = OfflineMath.preview(p, big)
        assertTrue(rule { OfflineMath.checkPay(p, big, bigPv, listOf(OfflinePay("CASH", bigPv.total)), false) }.contains("manager"))
        OfflineMath.checkPay(p, big, bigPv, listOf(OfflinePay("CASH", bigPv.total)), true)
        val noReason = OfflineDraft("TAKEAWAY", cart = d.cart, discount = DiscountIn("FLAT", 1000))
        val nrPv = OfflineMath.preview(p, noReason)
        assertTrue(rule { OfflineMath.checkPay(p, noReason, nrPv, listOf(OfflinePay("CASH", nrPv.total)), false) }.contains("reason"))
        assertTrue(rule { OfflineMath.preview(p, OfflineDraft("TAKEAWAY", cart = d.cart, discount = DiscountIn("PERCENT", 20_000))) }.contains("valid discount"))
    }

    @Test fun theBillCarriesItsSeriesNumberDayAndPrintedTotals() {
        val p = pack()
        val d = OfflineDraft("TAKEAWAY", cart = listOf(LineIn(paneer, 1)), discount = DiscountIn("PERCENT", 500), discountReason = "Staff", customerPhone = "98-220 11111")
        val pv = OfflineMath.preview(p, d)
        val b = OfflineMath.make(UUID.randomUUID(), p, d, pv, listOf(OfflinePay("CASH", pv.total)), UUID.randomUUID(), null, "2026-27", 8, 1_000, "")
        assertEquals("C1/26-27/0008", b.label)
        assertEquals(day.id, b.workPeriodId)
        assertEquals("5%", b.discountLabel)
        assertEquals("9822011111", b.customerPhone)
        assertEquals(b.taxable + b.cgst + b.sgst + b.igst + b.roundOff, b.total)
        // a closed day in the copy: the cloud picks the right day
        val closed = pack(day = day.copy(closedAt = 5))
        assertNull(OfflineMath.make(UUID.randomUUID(), closed, d, pv, listOf(OfflinePay("CASH", pv.total)), UUID.randomUUID(), null, "2026-27", 9, 1_000, "").workPeriodId)
    }

    @Test fun aCartWhoseSendGotNoAnswerCarriesItsRequestId() {
        val p = pack()
        val d = OfflineDraft("TAKEAWAY", cart = listOf(LineIn(paneer, 1)), submitRequestId = "r-cart-0001", maybeSent = true)
        val pv = OfflineMath.preview(p, d)
        assertEquals("the cloud matches it to the KOT it may already have made", "r-cart-0001",
            OfflineMath.make(UUID.randomUUID(), p, d, pv, listOf(OfflinePay("CASH", pv.total)), UUID.randomUUID(), null, "2026-27", 10, 1_000, "").submitRequestId)
    }

    @Test fun oneKotPerKitchenForTheNewLines() {
        val p = pack()
        val d = OfflineDraft("TAKEAWAY", cart = listOf(LineIn(paneer, 1), LineIn(lassi, 2), LineIn(paneer, 1, note = "less spicy")))
        val pv = OfflineMath.preview(p, d)
        val b = OfflineMath.make(UUID.randomUUID(), p, d, pv, listOf(OfflinePay("CASH", pv.total)), UUID.randomUUID(), null, "2026-27", 8, 1_000, "")
        val kots = OfflineMath.kots(b, pv.newLines, p.kitchens.associate<_, UUID?, String> { it.id to it.name }, "Ravi")
        assertEquals(listOf(kitchen, bar), kots.map { it.first })
        assertEquals(listOf("Kitchen", "Bar"), kots.map { it.second.kitchen })
        assertEquals("less spicy", kots.first().second.items.last().note)
    }

    @Test fun offlineSeriesLabels() {
        assertEquals("C1/24-25/0001", OfflineSeries.label("C1", "2024-25", 1))
        assertEquals("C12/24-25/12345", OfflineSeries.label("C12", "2024-25", 12345))
    }
}
