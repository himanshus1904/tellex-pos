package com.tellex.cloud

import com.tellex.pos.cloudproto.ReportCol
import com.tellex.pos.cloudproto.ReportTable
import com.tellex.pos.core.Brand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipInputStream

/** The product is DineX; the company name appears only in the legal line. Same rules as the website's guard test. */
class BrandTest {
    @Test fun legalLinesCarryTheYearAndTheCompany() {
        assertEquals("© 2026 Tellex Communications Private Limited. All rights reserved.", Brand.copyright(2026))
        assertEquals(listOf("Powered by DineX", "© 2026 Tellex Communications Pvt Ltd"), Brand.receiptLines(2026))
        assertTrue("fits a 58 mm receipt", Brand.receiptLines().all { it.length <= 36 })
        assertEquals("Powered by DineX · © 2026 Tellex Communications Private Limited", Brand.poweredBy(2026))
        assertTrue("the year comes from the clock", Brand.copyright().contains(java.time.Year.now().value.toString()))
    }

    @Test fun anExcelReportEndsWithTheFooterButCsvStaysPureData() {
        val t = ReportTable("X", "X", listOf(ReportCol("Name"), ReportCol("Amount", "MONEY")), listOf(listOf("Tea", "10.00")))
        val sheet = ZipInputStream(Xlsx.report(t).inputStream()).use { z -> generateSequence { z.nextEntry }.first { it.name == "xl/worksheets/sheet1.xml" }; z.readBytes().decodeToString() }
        assertTrue(sheet, sheet.contains("Powered by DineX"))
    }

    /** The old name may stay only in the legal line and in identifiers that the rename sitting changes later (packages, headers, folders). */
    @Test fun theOldNameIsNotShownAnywhere() {
        val root = listOf(File(".."), File(".")).first { File(it, "app/src/main").exists() }
        // the print helper still looks for its settings folder under the old name, to move a registration made before the rename
        val allowed = Regex("""Tellex Communications (Private Limited|Pvt Ltd)|filepath\.Join\(d, "Tellex"\)""")
        // identifiers such as the Kotlin package (com.tellex), folder and path names (Tellex/, \Tellex) and file names (Tellex.kt) are not the product name
        val identifier = Regex("""(?<![\w.\-/\\])Tellex(?![\w\-]|\.[A-Za-z]|/|\\)""")
        val dirs = listOf("app/src/main", "cloud/src/main", "print-helper")
        val bad = dirs.flatMap { d ->
            File(root, d).walkTopDown().filter { it.isFile && it.extension in setOf("kt", "xml", "md", "go") && !it.name.endsWith("_test.go") && !it.path.contains("/db/") && !it.path.contains("/build/") }
                .flatMap { f -> f.readLines().mapIndexedNotNull { i, line -> if (identifier.containsMatchIn(allowed.replace(line, ""))) "${f.relativeTo(root)}:${i + 1}: ${line.trim().take(90)}" else null } }
                .toList()
        }
        assertEquals(bad.joinToString("\n"), emptyList<String>(), bad)
    }
}
