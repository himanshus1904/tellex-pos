package com.tellex.cloud

import com.tellex.pos.cloudproto.ReportCol
import com.tellex.pos.cloudproto.ReportTable
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A one-sheet Excel file for a report. Money and count columns are real numbers (they add up in Excel); text goes in as
 * inline strings, which Excel never evaluates, so a customer name like "=HYPERLINK(...)" stays text.
 */
object Xlsx {
    private fun esc(s: String) = buildString(s.length) {
        s.forEach { c ->
            when {
                c == '&' -> append("&amp;"); c == '<' -> append("&lt;"); c == '>' -> append("&gt;"); c == '"' -> append("&quot;")
                c == '\t' || c == '\n' || c == '\r' -> append(c)
                c < ' ' || c == '￾' || c == '￿' -> {}            // not allowed in XML
                else -> append(c)
            }
        }
    }

    private fun col(i: Int): String { var n = i + 1; val sb = StringBuilder(); while (n > 0) { val r = (n - 1) % 26; sb.insert(0, ('A' + r)); n = (n - 1) / 26 }; return sb.toString() }

    fun report(t: ReportTable): ByteArray {
        val sheet = StringBuilder()
        sheet.append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><cols>""")
        t.cols.forEachIndexed { i, c -> sheet.append("""<col min="${i + 1}" max="${i + 1}" width="${(12 * c.weight).coerceIn(8f, 60f)}" customWidth="1"/>""") }
        sheet.append("</cols><sheetData>")
        var r = 0
        fun row(cells: List<String>, header: Boolean, bold: Boolean) {
            r++
            sheet.append("<row r=\"$r\">")
            cells.forEachIndexed { i, v ->
                val ref = "${col(i)}$r"
                val numeric = !header && t.cols.getOrNull(i)?.type in setOf(ReportCol.MONEY, ReportCol.NUMBER)
                val style = if (bold) " s=\"1\"" else if (numeric && t.cols[i].type == ReportCol.MONEY) " s=\"2\"" else ""
                val num = if (numeric) v.replace(",", "").toBigDecimalOrNull() else null
                when {
                    v.isEmpty() -> {}
                    num != null -> sheet.append("<c r=\"$ref\"$style><v>${num.toPlainString()}</v></c>")
                    else -> sheet.append("<c r=\"$ref\" t=\"inlineStr\"$style><is><t xml:space=\"preserve\">${esc(v)}</t></is></c>")
                }
            }
            sheet.append("</row>")
        }
        row(t.cols.map { it.title }, header = true, bold = true)
        t.rows.forEach { row(it, header = false, bold = false) }
        t.totals?.let { row(it, header = false, bold = true) }
        // a footer for people reading the file (CSV stays pure data so accounting imports are not disturbed)
        r++
        row(listOf(com.tellex.pos.core.Brand.poweredBy()), header = false, bold = false)
        sheet.append("</sheetData></worksheet>")

        val title = esc(t.title.take(31).replace(Regex("[\\\\/?*\\[\\]:]"), " "))
        val files = linkedMapOf(
            "[Content_Types].xml" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/><Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/></Types>""",
            "_rels/.rels" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""",
            "xl/workbook.xml" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="$title" sheetId="1" r:id="rId1"/></sheets></workbook>""",
            "xl/_rels/workbook.xml.rels" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/></Relationships>""",
            "xl/styles.xml" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><numFmts count="1"><numFmt numFmtId="164" formatCode="#,##0.00"/></numFmts><fonts count="2"><font><sz val="11"/><name val="Calibri"/></font><font><b/><sz val="11"/><name val="Calibri"/></font></fonts><fills count="2"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill></fills><borders count="1"><border/></borders><cellStyleXfs count="1"><xf/></cellStyleXfs><cellXfs count="3"><xf/><xf fontId="1" applyFont="1"/><xf numFmtId="164" applyNumberFormat="1"/></cellXfs></styleSheet>""",
            "xl/worksheets/sheet1.xml" to sheet.toString(),
        )
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> files.forEach { (name, text) -> z.putNextEntry(ZipEntry(name)); z.write(text.toByteArray(Charsets.UTF_8)); z.closeEntry() } }
        return out.toByteArray()
    }
}
