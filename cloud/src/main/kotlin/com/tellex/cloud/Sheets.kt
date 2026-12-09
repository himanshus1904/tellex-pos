package com.tellex.cloud

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamException
import javax.xml.stream.XMLStreamReader

class SheetData(val name: String, val rows: List<List<String>>)

/**
 * Reads the payout files restaurants download from Zomato / Swiggy: .xlsx (every sheet) or .csv.
 * Files come from users, so the reader is defensive: no DTDs or external entities, hard limits on unzipped size,
 * sheet count and rows, and a clear message for formats it cannot read.
 */
object Sheets {
    const val MAX_ROWS = 200_000
    const val MAX_COLS = 400
    private const val MAX_ENTRY = 64L * 1024 * 1024
    private const val MAX_TOTAL = 128L * 1024 * 1024
    private const val MAX_SHEETS = 64
    /** Cells kept across the whole workbook (a month of payouts is well under a million) and characters per cell. */
    private const val MAX_CELLS = 3_000_000
    private const val MAX_CELL_CHARS = 1_000
    private const val MAX_SHARED_CHARS = 24_000_000L
    private fun tooBig(): Nothing = throw bad("This file is too large to read. Upload one payout period at a time.")

    fun read(bytes: ByteArray): List<SheetData> = when {
        bytes.isEmpty() -> throw bad("The file is empty.")
        bytes.size >= 2 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() -> xlsx(bytes)
        bytes.size >= 4 && bytes[0] == 0xD0.toByte() && bytes[1] == 0xCF.toByte() && bytes[2] == 0x11.toByte() ->
            throw bad("This is an old Excel file (.xls). Open it in Excel, save it as .xlsx or .csv, and upload again.")
        bytes.size >= 4 && bytes[0] == '%'.code.toByte() && bytes[1] == 'P'.code.toByte() -> throw bad("This is a PDF. Download the Excel (.xlsx) payout file instead.")
        else -> listOf(SheetData("CSV", csv(text(bytes))))
    }

    /** UTF-8 (with or without BOM); otherwise Windows-1252, as older Excel saves CSV. */
    fun text(b: ByteArray): String {
        val s = try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b)).toString() } catch (_: CharacterCodingException) { String(b, Charset.forName("windows-1252")) }
        if (s.indexOf('\u0000') >= 0) throw bad("This file could not be read. Upload the .xlsx or .csv payout file.")
        return s.removePrefix("﻿")
    }

    private fun delimiter(s: String): Char {
        val sample = s.lineSequence().filter { it.isNotBlank() }.take(10).toList()
        return listOf(',', ';', '\t', '|').maxByOrNull { d -> sample.sumOf { line -> var q = false; line.count { c -> if (c == '"') q = !q; !q && c == d } } } ?: ','
    }

    /** RFC 4180 CSV: quoted cells, doubled quotes, line breaks inside quotes. */
    fun csv(s: String): List<List<String>> {
        val d = delimiter(s)
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val cell = StringBuilder()
        var q = false
        var i = 0
        fun endCell() { if (row.size < MAX_COLS) row.add(cell.toString().trim()); cell.setLength(0) }
        fun endRow() {
            endCell()
            if (row.any { it.isNotEmpty() }) rows.add(row)
            if (rows.size > MAX_ROWS) throw bad("The file has more than $MAX_ROWS rows. Upload one payout period at a time.")
            row = ArrayList()
        }
        while (i < s.length) {
            val c = s[i]
            if (q) {
                if (c == '"') { if (i + 1 < s.length && s[i + 1] == '"') { cell.append('"'); i++ } else q = false } else cell.append(c)
            } else when (c) {
                '"' -> if (cell.isBlank()) { cell.setLength(0); q = true } else cell.append(c)
                d -> endCell()
                '\r' -> {}
                '\n' -> endRow()
                else -> cell.append(c)
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) endRow()
        return rows
    }

    // ---------------- xlsx ----------------

    private fun factory(): XMLInputFactory = XMLInputFactory.newInstance().apply {
        setProperty(XMLInputFactory.SUPPORT_DTD, false)
        setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
        setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, true)
        setProperty(XMLInputFactory.IS_COALESCING, true)
    }

    private fun xlsx(bytes: ByteArray): List<SheetData> {
        val parts = HashMap<String, ByteArray>()
        var total = 0L
        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    val n = e.name.trimStart('/')
                    val wanted = !e.isDirectory && (n == "xl/workbook.xml" || n == "xl/_rels/workbook.xml.rels" || n == "xl/sharedStrings.xml" ||
                        (n.startsWith("xl/worksheets/") && n.endsWith(".xml") && '/' !in n.removePrefix("xl/worksheets/")))
                    if (!wanted) continue
                    if (parts.size > MAX_SHEETS + 3) throw bad("The workbook has too many sheets.")
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(64 * 1024)
                    var size = 0L
                    while (true) {
                        val k = z.read(buf); if (k < 0) break
                        size += k; total += k
                        if (size > MAX_ENTRY || total > MAX_TOTAL) tooBig()
                        out.write(buf, 0, k)
                    }
                    parts[n] = out.toByteArray()
                }
            }
        } catch (e: ZipException) { throw bad("This Excel file is damaged. Download it again and upload.") }
        val wb = parts["xl/workbook.xml"] ?: throw bad("This is not an Excel workbook. Upload the .xlsx or .csv payout file.")
        try {
            val shared = parts["xl/sharedStrings.xml"]?.let { sharedStrings(it) } ?: emptyList()
            val rels = parts["xl/_rels/workbook.xml.rels"]?.let { rels(it) } ?: emptyMap()
            val sheets = sheetList(wb)
            val out = ArrayList<SheetData>()
            val cells = IntArray(1)
            sheets.forEachIndexed { i, (name, rid) ->
                val path = rels[rid]?.let { resolve(it) } ?: "xl/worksheets/sheet${i + 1}.xml"
                val data = parts[path] ?: return@forEachIndexed
                out += SheetData(name, sheet(data, shared, cells))
            }
            if (out.isEmpty()) throw bad("The workbook has no sheets with data.")
            return out
        } catch (e: XMLStreamException) { throw bad("This Excel file could not be read. Open it in Excel, save it again as .xlsx, and upload.") }
    }

    private fun resolve(target: String): String {
        if (target.startsWith("/")) return target.trimStart('/')
        val parts = ArrayList<String>(listOf("xl"))
        for (p in target.split('/')) when (p) { ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1); ".", "" -> {}; else -> parts.add(p) }
        return parts.joinToString("/")
    }

    private inline fun parse(b: ByteArray, onStart: (XMLStreamReader) -> Unit) {
        val r = factory().createXMLStreamReader(ByteArrayInputStream(b))
        try { while (r.hasNext()) if (r.next() == XMLStreamConstants.START_ELEMENT) onStart(r) } finally { r.close() }
    }

    private fun attr(r: XMLStreamReader, local: String): String? {
        for (i in 0 until r.attributeCount) if (r.getAttributeLocalName(i) == local) return r.getAttributeValue(i)
        return null
    }

    private fun sheetList(b: ByteArray): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        parse(b) { r -> if (r.localName == "sheet") out += (attr(r, "name") ?: "Sheet${out.size + 1}") to (attr(r, "id").orEmpty()) }
        if (out.size > MAX_SHEETS) throw bad("The workbook has too many sheets.")
        return out
    }

    private fun rels(b: ByteArray): Map<String, String> {
        val out = HashMap<String, String>()
        parse(b) { r -> if (r.localName == "Relationship") { val id = attr(r, "Id"); val t = attr(r, "Target"); if (id != null && t != null) out[id] = t } }
        return out
    }

    /** Text of every <si>, joining rich-text runs and skipping phonetic hints. */
    private fun sharedStrings(b: ByteArray): List<String> {
        val out = ArrayList<String>()
        val r = factory().createXMLStreamReader(ByteArrayInputStream(b))
        try {
            val sb = StringBuilder(); var inSi = false; var inT = false; var phonetic = 0; var chars = 0L
            while (r.hasNext()) when (r.next()) {
                XMLStreamConstants.START_ELEMENT -> when (r.localName) {
                    "si" -> { inSi = true; sb.setLength(0) }
                    "rPh" -> phonetic++
                    "t" -> inT = inSi && phonetic == 0
                }
                XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> if (inT && sb.length < MAX_CELL_CHARS) sb.append(r.text)
                XMLStreamConstants.END_ELEMENT -> when (r.localName) {
                    "si" -> {
                        val t = sb.take(MAX_CELL_CHARS).toString(); out += t; inSi = false; chars += t.length
                        if (out.size > 1_000_000 || chars > MAX_SHARED_CHARS) tooBig()
                    }
                    "rPh" -> phonetic--
                    "t" -> inT = false
                }
            }
        } finally { r.close() }
        return out
    }

    /** Column number from a cell reference like "AB12" (A = 0). */
    fun col(ref: String): Int {
        var n = 0; var any = false
        for (ch in ref) { if (ch in 'A'..'Z') { n = n * 26 + (ch - 'A' + 1); any = true } else if (ch in 'a'..'z') { n = n * 26 + (ch - 'a' + 1); any = true } else break }
        return if (any) n - 1 else -1
    }

    private fun sheet(b: ByteArray, shared: List<String>, cells: IntArray): List<List<String>> {
        val rows = ArrayList<List<String>>()
        val r = factory().createXMLStreamReader(ByteArrayInputStream(b))
        try {
            var row: Array<String?>? = null; var nextCol = 0
            var cellCol = 0; var cellType = ""; val v = StringBuilder(); var inV = false; var inIsT = false; var inIs = false
            while (r.hasNext()) when (r.next()) {
                XMLStreamConstants.START_ELEMENT -> when (r.localName) {
                    "row" -> { row = arrayOfNulls(16); nextCol = 0 }
                    "c" -> {
                        val ref = attr(r, "r")
                        cellCol = ref?.let { col(it) }?.takeIf { it >= 0 } ?: nextCol
                        nextCol = cellCol + 1
                        cellType = attr(r, "t").orEmpty(); v.setLength(0)
                    }
                    "v" -> inV = true
                    "is" -> inIs = true
                    "t" -> inIsT = inIs
                }
                XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> if ((inV || inIsT) && v.length < MAX_CELL_CHARS) v.append(r.text)
                XMLStreamConstants.END_ELEMENT -> when (r.localName) {
                    "v" -> inV = false
                    "t" -> inIsT = false
                    "is" -> inIs = false
                    "c" -> {
                        val cur = row
                        if (cur != null && cellCol < MAX_COLS) {
                            val raw = v.toString()
                            val value = when (cellType) {
                                "s" -> raw.trim().toIntOrNull()?.let { shared.getOrNull(it) }.orEmpty()
                                "b" -> if (raw.trim() == "1") "TRUE" else "FALSE"
                                "e" -> ""
                                else -> raw
                            }.trim()
                            val grown = if (cellCol >= cur.size) cur.copyOf(maxOf(cellCol + 1, cur.size * 2)) else cur
                            grown[cellCol] = value
                            row = grown
                        }
                    }
                    "row" -> {
                        val cur = row
                        if (cur != null) {
                            val last = cur.indexOfLast { !it.isNullOrEmpty() }
                            if (last >= 0) {
                                cells[0] += last + 1
                                if (cells[0] > MAX_CELLS) tooBig()
                                rows += List(last + 1) { cur[it].orEmpty().take(MAX_CELL_CHARS) }
                            }
                            if (rows.size > MAX_ROWS) throw bad("The file has more than $MAX_ROWS rows. Upload one payout period at a time.")
                        }
                        row = null
                    }
                }
            }
        } finally { r.close() }
        return rows
    }
}
