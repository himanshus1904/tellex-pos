package com.tellex.cloud

import com.tellex.pos.recon.OrderAmounts
import com.tellex.pos.recon.PayoutMath
import com.tellex.pos.recon.Rates
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.sql.DriverManager
import java.time.LocalDate
import java.time.ZoneId
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Test data: one order as the platform's file would show it, with fees exactly per [rates] unless overridden. */
internal data class L(val ref: String, val day: LocalDate, val item: Long, val status: String = "Delivered", val commission: Long? = null, val tcs: Long = 0, val pack: Long = 20_00)

internal val RATES = Rates(commissionBps = 2000, paymentFeeBps = 180, gstOnFeesBps = 1800, tdsBps = 10, tcsBps = 0, platformPaysGst = true)
internal val IST = ZoneId.of("Asia/Kolkata")

internal fun tax(l: L) = (l.item + l.pack) * 5 / 100
internal fun total(l: L) = l.item + l.pack + tax(l)

/** CSV the way platforms export it: rupees with decimals, deductions negative. */
internal fun csvOf(lines: List<L>, header: String = "Order ID,Order Date,Order Status,Subtotal,Packaging charge,Taxes,Total customer payable,Commission,Payment mechanism fee,GST on service fee,TDS u/s 194O,TCS,GST paid by platform u/s 9(5),Net payable,UTR"): String {
    fun r(p: Long) = "%d.%02d".format(p / 100, kotlin.math.abs(p % 100))
    val sb = StringBuilder(header).append('\n')
    for (l in lines) {
        val e = PayoutMath.expected(OrderAmounts(l.item, 0, l.pack, tax(l), total(l)), RATES)
        val commission = l.commission ?: e.commission
        val gstOnFees = com.tellex.pos.core.Money.divRound((commission + e.paymentFee) * 1800, 10_000)
        val cancelled = l.status != "Delivered"
        val net = if (cancelled) 0 else total(l) - commission - e.paymentFee - gstOnFees - e.tds - l.tcs - tax(l)
        sb.append(listOf(l.ref, l.day.toString(), l.status, r(l.item), r(l.pack), r(tax(l)), r(total(l)),
            if (cancelled) "0.00" else "-" + r(commission), if (cancelled) "0.00" else "-" + r(e.paymentFee), if (cancelled) "0.00" else "-" + r(gstOnFees),
            if (cancelled) "0.00" else "-" + r(e.tds), "-" + r(l.tcs), if (cancelled) "0.00" else "-" + r(tax(l)), r(net), "UTR777").joinToString(",")).append('\n')
    }
    return sb.toString()
}

private fun netOf(lines: List<L>) = Match.run("ZOMATO", PayoutParser.parse(Sheets.read(csvOf(lines).toByteArray())), emptyList(), emptyList(), emptyList()).summary.net

class ReconLogicTest {
    private val d = LocalDate.of(2026, 11, 10)

    private fun bill(key: String, ref: String, l: L?, total: Long = l?.let { total(it) } ?: 0, status: String = "PAID", day: LocalDate = d) =
        PosBill(key, "B$key", day, status, ref, l?.item ?: 0, 0, l?.pack ?: 0, l?.let { tax(it) } ?: 0, total)

    @Test fun headersAreRecognisedByName() {
        val want = mapOf(
            "Order ID" to PField.ORDER_ID, "Zomato Order No." to PField.ORDER_ID, "Order Date" to PField.DATE, "Payout Date" to null, "Order Status" to PField.STATUS,
            "Settlement status" to null, "Commission" to PField.COMMISSION, "Commission %" to null, "Commission rate" to null, "GST on Service Fee" to PField.GST_ON_FEES,
            "CGST on commission" to PField.GST_ON_FEES, "TDS u/s 194O" to PField.TDS, "TCS (IGST)" to PField.TCS, "Net Payable" to PField.NET,
            "Payment Mechanism Fee" to PField.PAYMENT_FEE, "Restaurant Discount (Promo)" to PField.RESTAURANT_DISC, "Zomato discount" to null,
            "Packaging Charge" to PField.PACKAGING, "UTR No" to PField.UTR, "Total Customer Payable" to PField.ORDER_TOTAL, "Subtotal" to PField.ITEM_TOTAL,
            "GST paid by Zomato on behalf of restaurant" to PField.GST_BY_PLATFORM, "Taxes" to PField.TAXES, "Long distance fee" to PField.OTHER,
            "Restaurant ID" to null, "" to null,
        )
        for ((h, f) in want) assertEquals("header '$h'", f, PayoutParser.classify(h))
    }

    @Test fun amountsAndDatesInEveryUsualShape() {
        assertEquals(123450L, PayoutParser.paise("₹1,234.50")); assertEquals(-1230L, PayoutParser.paise("(12.30)")); assertEquals(-1230L, PayoutParser.paise("-12.3"))
        assertEquals(120000L, PayoutParser.paise("1.2E3")); assertEquals(4000L, PayoutParser.paise("Rs. 40")); assertEquals(12345L, PayoutParser.paise("123.45000000001"))
        assertNull(PayoutParser.paise("#N/A")); assertNull(PayoutParser.paise("abc")); assertNull(PayoutParser.paise(""))
        assertEquals(d, PayoutParser.date("2026-11-10")); assertEquals(d, PayoutParser.date("10/11/2026")); assertEquals(d, PayoutParser.date("10-Nov-2026"))
        assertEquals(d, PayoutParser.date("10 Nov 2026 13:45")); assertEquals(d, PayoutParser.date("2026-11-10 13:45:00")); assertEquals(d, PayoutParser.date("46336"))
        assertNull(PayoutParser.date("soon"))
        assertEquals("CANCELLED", PayoutParser.status("Customer cancelled")); assertEquals("CANCELLED", PayoutParser.status("Undelivered")); assertEquals("DELIVERED", PayoutParser.status("DELIVERED"))
    }

    @Test fun messyFileIsStillRead() {
        val text = """
            Payout statement,,,,
            Restaurant: Test Dhaba,,,,
            ,,,,
            " Order ID ",Order Date,Status,Total customer payable,Commission,Net Payable
            ZMT-1,10/11/2026,Delivered,"₹1,000.00",(200.00),750.00
            ZMT-2,10/11/2026,Delivered,500,#N/A,400
            Total,,,1500,,1150
            ,,,,
            Order ID,Order Date,Status,Net Payable,Commission,Total customer payable
            ZMT-3,11/11/2026,Delivered,80,-10,100
            ZMT-1,10/11/2026,Refund,-50,,
        """.trimIndent()
        val p = PayoutParser.parse(Sheets.read(text.toByteArray()))
        assertEquals(listOf("ZMT-1", "ZMT-2", "ZMT-3"), p.lines.map { it.ref })
        val z1 = p.lines.first { it.ref == "ZMT-1" }
        assertEquals(100_000L, z1.orderTotal); assertEquals(20_000L, z1.commission); assertEquals(70_000L, z1.net); assertEquals("CANCELLED", z1.status); assertEquals(2, z1.rows)
        assertEquals(8_000L, p.lines.first { it.ref == "ZMT-3" }.net)                  // second header block re-maps the columns
        assertTrue(p.warnings.any { "more than one row" in it })
    }

    @Test fun unreadableFilesAreRefusedWithTheReason() {
        for ((bytes, words) in listOf(byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0, 0) to ".xls", "%PDF-1.4".toByteArray() to "PDF",
                "Name,Phone\nA,1\n".toByteArray() to "No order list", ByteArray(0) to "empty", "PK\u0003\u0004garbage".toByteArray() to "not an Excel workbook")) {
            try { PayoutParser.parse(Sheets.read(bytes)); fail("should refuse: $words") } catch (e: ApiError) { assertTrue("${e.message} should mention $words", e.message!!.contains(words)) }
        }
    }

    @Test fun everyKindOfDifferenceIsFound() {
        val l1 = L("ZMT-1001", d, 450_00, commission = 110_00)       // commission overcharged
        val l2 = L("77771002", d, 300_00)                             // POS has only the last digits
        val l3 = L("X-555", d, 200_00)                                // POS bill without an id
        val l5 = L("ZMT-1005", d, 150_00)                             // never billed here
        val l6 = L("ZMT-1006", d, 250_00, status = "Cancelled")       // cancelled there, billed here
        val l7 = L("ZMT-1007", d, 100_00, status = "Cancelled")       // cancelled, never billed: fine
        val l8 = L("ZMT-1008", d, 260_00, tcs = 5_00)                 // TCS on food
        val lines = listOf(l1, l2, l3, l5, l6, l7, l8)
        val bills = listOf(bill("1", "ZMT-1001", l1), bill("2", "1002", l2), bill("3", "", l3), bill("4", "ZMT-1004", L("", d, 120_00)),
            bill("6", "ZMT-1006", l6), bill("8", "zmt 1008", l8), bill("9", "ZMT-OLD", L("", d, 99_00), day = d.minusDays(20)))
        val net = netOf(lines)
        val r = Match.run("ZOMATO", PayoutParser.parse(Sheets.read(csvOf(lines).toByteArray())), bills,
            listOf(RateRow(d.minusDays(30), RATES, 100, 1000)), listOf(Receipt(d.minusDays(1), d.plusDays(5), net - 50_00, "UTR777")))
        val got = r.issues.map { it.category to it.orderRef }.toSet()
        assertEquals(setOf(
            Match.COMMISSION_WRONG to "ZMT-1001", Match.SUGGESTED_MATCH to "X-555", Match.MISSING_IN_PAYOUT to "ZMT-1004", Match.MISSING_IN_POS to "ZMT-1005",
            Match.STATUS_MISMATCH to "ZMT-1006", Match.TCS_WRONG to "ZMT-1008", Match.PAYOUT_SHORT to "",
        ), got)
        val c = r.issues.first { it.category == Match.COMMISSION_WRONG }
        assertEquals(94_00L, c.expected); assertEquals(110_00L, c.actual)
        assertEquals(4, r.summary.matched); assertEquals(1, r.summary.partialIds); assertEquals(-50_00L, r.summary.difference)
    }

    @Test fun sameErrorOnMostOrdersIsOneIssue() {
        val lines = (1..12).map { L("ZMT-$it", d, 100_00, commission = 50_00) }
        val r = Match.run("ZOMATO", PayoutParser.parse(Sheets.read(csvOf(lines).toByteArray())), lines.mapIndexed { i, l -> bill("$i", l.ref, l) },
            listOf(RateRow(d, RATES, 100, 1000)), emptyList())
        val c = r.issues.filter { it.category == Match.COMMISSION_WRONG }
        assertEquals(1, c.size); assertEquals("", c[0].orderRef)
        assertTrue(r.summary.warnings.any { "12 of 12" in it })
    }

    @Test fun withoutARateCardNothingIsCalledWrong() {
        val l = L("ZMT-1", d, 100_00, commission = 99_00)
        val r = Match.run("SWIGGY", PayoutParser.parse(Sheets.read(csvOf(listOf(l)).toByteArray())), listOf(bill("1", "ZMT-1", l)), emptyList(), emptyList())
        assertEquals(listOf(Match.NO_RATE_CARD), r.issues.map { it.category })
    }

    @Test fun xlsxIsReadLikeCsv() {
        val lines = listOf(L("ZMT-1", d, 100_00), L("ZMT-2", d.plusDays(1), 200_00))
        val fromCsv = PayoutParser.parse(Sheets.read(csvOf(lines).toByteArray())).lines
        val fromXlsx = PayoutParser.parse(Sheets.read(xlsx(csvOf(lines), dateAsSerial = true))).lines
        assertEquals(fromCsv.map { it.copy(raw = emptyMap()) }, fromXlsx.map { it.copy(raw = emptyMap()) })
    }

    @Test fun xmlEntitiesAreNotExpanded() {
        val evil = """<?xml version="1.0"?><!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/passwd">]><workbook><sheets><sheet name="&e;" r:id="rId1" xmlns:r="r"/></sheets></workbook>"""
        try { Sheets.read(zip(mapOf("xl/workbook.xml" to evil))); fail() } catch (e: ApiError) { assertFalse(e.message!!.contains("root")) }
    }

    @Test fun csvCellsCannotBecomeFormulas() {
        assertEquals("'=HYPERLINK(1)", csvCell("=HYPERLINK(1)")); assertEquals("-12.50", csvCell("-12.50")); assertEquals("\"a, b\"", csvCell("a, b")); assertEquals("'@x", csvCell("@x"))
    }
}

/** Minimal .xlsx: shared strings for text, numbers as numbers, dates optionally as Excel serials. */
internal fun xlsx(csv: String, dateAsSerial: Boolean = false): ByteArray {
    val rows = Sheets.csv(csv)
    val shared = ArrayList<String>()
    fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    val sheet = StringBuilder("""<?xml version="1.0" encoding="UTF-8"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
    rows.forEachIndexed { ri, row ->
        sheet.append("<row r=\"${ri + 1}\">")
        row.forEachIndexed { ci, v ->
            val ref = ('A' + ci).toString() + (ri + 1)
            val date = runCatching { LocalDate.parse(v) }.getOrNull()
            when {
                date != null && dateAsSerial -> sheet.append("<c r=\"$ref\" s=\"1\"><v>${date.toEpochDay() - LocalDate.of(1899, 12, 30).toEpochDay()}</v></c>")
                v.toDoubleOrNull() != null && ri > 0 -> sheet.append("<c r=\"$ref\"><v>$v</v></c>")
                else -> { shared += v; sheet.append("<c r=\"$ref\" t=\"s\"><v>${shared.size - 1}</v></c>") }
            }
        }
        sheet.append("</row>")
    }
    sheet.append("</sheetData></worksheet>")
    val ss = StringBuilder("""<?xml version="1.0" encoding="UTF-8"?><sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""")
    shared.forEach { ss.append("<si><r><t>").append(esc(it.take(3))).append("</t></r><r><t xml:space=\"preserve\">").append(esc(it.drop(3))).append("</t></r></si>") }
    ss.append("</sst>")
    return zip(mapOf(
        "xl/workbook.xml" to """<?xml version="1.0"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Summary" sheetId="1" r:id="rId9"/><sheet name="Order level" sheetId="2" r:id="rId1"/></sheets></workbook>""",
        "xl/_rels/workbook.xml.rels" to """<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Target="worksheets/sheet7.xml" Type="x"/><Relationship Id="rId9" Target="/xl/worksheets/sheet1.xml" Type="x"/></Relationships>""",
        "xl/sharedStrings.xml" to ss.toString(),
        "xl/worksheets/sheet1.xml" to """<?xml version="1.0"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>Total payout</t></is></c><c r="B1"><v>1</v></c></row></sheetData></worksheet>""",
        "xl/worksheets/sheet7.xml" to sheet.toString(),
    ))
}

internal fun zip(parts: Map<String, String>): ByteArray {
    val bo = ByteArrayOutputStream()
    ZipOutputStream(bo).use { z -> parts.forEach { (n, t) -> z.putNextEntry(ZipEntry(n)); z.write(t.toByteArray()); z.closeEntry() } }
    return bo.toByteArray()
}
