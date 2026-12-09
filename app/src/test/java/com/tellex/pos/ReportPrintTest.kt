package com.tellex.pos

import com.tellex.pos.cloudproto.ReportCol
import com.tellex.pos.cloudproto.ReportPrint
import com.tellex.pos.cloudproto.ReportTable
import com.tellex.pos.cloudproto.ReportType
import com.tellex.pos.core.Block
import com.tellex.pos.ui.counter.ReportRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class ReportPrintTest {
    private fun cols(vararg c: Pair<String, String>) = c.map { ReportCol(it.first, it.second) }

    @Test fun narrowPaperKeepsNameCountAndAmount() {
        assertEquals(listOf(0, 1, 2), ReportPrint.columns(ReportTable("ITEM_SALES", "Items", cols("Item" to "TEXT", "Qty" to "NUMBER", "Amount" to "MONEY"), emptyList())))
        // sales summary: date, bills, net (not gross)
        assertEquals(listOf(0, 1, 5), ReportPrint.columns(ReportTable("SALES_SUMMARY", "S", cols("Date" to "TEXT", "Bills" to "NUMBER", "Gross" to "MONEY", "Discount" to "MONEY",
            "Tax" to "MONEY", "Net" to "MONEY"), emptyList())))
        // paid bills: bill, amount
        assertEquals(listOf(0, 4), ReportPrint.columns(ReportTable("PAID_BILLS", "P", cols("Bill" to "TEXT", "Date" to "TEXT", "Table" to "TEXT", "Customer" to "TEXT",
            "Amount" to "MONEY", "Paid by" to "TEXT"), emptyList())))
    }

    @Test fun theSlipHasRowsAndTotals() {
        val t = ReportTable("PAYMENT_MODES", "Payment mode summary", cols("Mode" to "TEXT", "Bills" to "NUMBER", "Amount" to "MONEY"),
            listOf(listOf("Cash", "3", "630.00"), listOf("UPI", "1", "220.50")), listOf("TOTAL", "", "850.50"), from = 0, to = 1)
        val doc = ReportPrint.doc(t, "Spice Route", ZoneId.of("Asia/Kolkata"))
        val rows = doc.blocks.filterIsInstance<Block.Columns>()
        assertEquals(listOf("Mode", "Bills", "Amount"), rows.first().cells)
        assertEquals(listOf("UPI", "1", "220.50"), rows[2].cells)
        assertTrue(rows.last().bold); assertEquals("850.50", rows.last().cells.last())
    }

    @Test fun cashiersSeeTheirFewReports() {
        assertEquals(setOf("SALES_SUMMARY", "ITEM_SALES", "PAYMENT_MODES", "ORDER_TYPES", "PAID_BILLS"), ReportType.entries.filter { it.cashier }.map { it.name }.toSet())
        assertEquals(25, ReportType.entries.size)
    }

    @Test fun rangesFollowTheOutletsCalendar() {
        val zone = ZoneId.of("Asia/Kolkata")
        val now = ZonedDateTime.of(2026, 12, 10, 1, 30, 0, 0, zone).toInstant().toEpochMilli()      // 1:30 am in India
        val midnight = ZonedDateTime.of(2026, 12, 10, 0, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals(midnight to now, ReportRange.TODAY.span(zone, now))
        assertEquals(midnight - 86_400_000 to midnight - 1, ReportRange.YESTERDAY.span(zone, now))
        assertEquals(ZonedDateTime.of(2026, 12, 1, 0, 0, 0, 0, zone).toInstant().toEpochMilli(), ReportRange.MONTH.span(zone, now).first)
        assertEquals(midnight - 6 * 86_400_000, ReportRange.WEEK.span(zone, now).first)
    }
}
