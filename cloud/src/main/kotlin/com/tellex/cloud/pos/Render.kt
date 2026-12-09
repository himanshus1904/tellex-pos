package com.tellex.cloud.pos

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.tellex.pos.core.Block
import com.tellex.pos.core.ReceiptDoc
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.font.FontRenderContext
import java.awt.font.LineBreakMeasurer
import java.awt.font.TextAttribute
import java.awt.font.TextLayout
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.text.AttributedString

/**
 * Draws a [ReceiptDoc] at the printer's dot width (384 for 58 mm, 576 for 80 mm) and turns it into ESC/POS raster
 * commands. The same layout as the tablet's ReceiptRenderer. Fonts are bundled (Noto Sans + Noto Sans Devanagari),
 * so Hindi and ₹ print correctly on any thermal printer without the printer needing those characters.
 */
object Render {
    init { System.setProperty("java.awt.headless", "true") }

    fun widthPx(paperMm: Int) = if (paperMm <= 58) 384 else 576

    private fun load(name: String): Font =
        Render::class.java.getResourceAsStream("/fonts/$name")!!.use { Font.createFont(Font.TRUETYPE_FONT, it) }

    private val latin by lazy { load("NotoSans-Regular.ttf") }
    private val latinBold by lazy { load("NotoSans-Bold.ttf") }
    private val deva by lazy { load("NotoSansDevanagari-Regular.ttf") }
    private val devaBold by lazy { load("NotoSansDevanagari-Bold.ttf") }

    private val frc = FontRenderContext(null, true, true)

    private fun px(size: Int) = when (size) { 2 -> 46f; 1 -> 33f; else -> 24f }

    private fun isDeva(c: Char) = c in 'ऀ'..'ॿ' || c in '꣠'..'ꣿ' || c in '᳐'..'᳿'

    /** Text with each run in the font that has its letters (joiners stay with the letters around them). */
    private fun styled(text: String, size: Int, bold: Boolean): AttributedString {
        val s = AttributedString(text)
        val l = (if (bold) latinBold else latin).deriveFont(px(size))
        val d = (if (bold) devaBold else deva).deriveFont(px(size))
        var start = 0
        var dev = isDeva(text[0])
        for (i in 1..text.length) {
            val c = if (i < text.length) text[i] else ' '
            val next = when {
                i == text.length -> !dev
                c == '‌' || c == '‍' || c == '्' -> dev
                c == ' ' -> dev
                else -> isDeva(c)
            }
            if (i == text.length || next != dev) {
                s.addAttribute(TextAttribute.FONT, if (dev) d else l, start, i)
                start = i; dev = next
            }
        }
        return s
    }

    /** One paragraph wrapped to [width]; an empty string still takes one line. */
    private class Para(val lines: List<TextLayout>, val lineHeight: Float) {
        val height get() = if (lines.isEmpty()) lineHeight else lines.sumOf { (it.ascent + it.descent + it.leading).toDouble() }.toFloat()
        fun draw(g: Graphics2D, x: Int, top: Float, width: Int, align: Int) {
            var y = top
            lines.forEach { l ->
                y += l.ascent
                val dx = when (align) { 1 -> (width - l.advance) / 2; 2 -> width - l.advance; else -> 0f }
                l.draw(g, x + dx.coerceAtLeast(0f), y)
                y += l.descent + l.leading
            }
        }
    }

    private fun para(text: String, size: Int, bold: Boolean, width: Int): Para {
        val lh = px(size) * 1.25f
        if (text.isEmpty()) return Para(emptyList(), lh)
        val out = ArrayList<TextLayout>()
        text.split('\n').forEach { part ->
            if (part.isEmpty()) return@forEach
            val m = LineBreakMeasurer(styled(part, size, bold).iterator, frc)
            while (m.position < part.length) out += m.nextLayout(width.coerceAtLeast(8).toFloat())
        }
        return Para(out, lh)
    }

    private fun advance(text: String, size: Int, bold: Boolean): Int =
        if (text.isEmpty()) 0 else TextLayout(styled(text, size, bold).iterator, frc).advance.toInt() + 2

    fun render(doc: ReceiptDoc, widthPx: Int): BufferedImage {
        val margin = 4
        val w = widthPx - margin * 2
        val ops = ArrayList<Pair<Int, (Graphics2D, Int) -> Unit>>()
        for (blk in doc.blocks) {
            when (blk) {
                is Block.Text -> {
                    val p = para(blk.text, blk.size, blk.bold, w)
                    val h = p.height.toInt() + 6
                    ops += h to { g, top ->
                        if (blk.inverted) { g.color = Color.BLACK; g.fillRect(0, top, widthPx, h); g.color = Color.WHITE }
                        p.draw(g, margin, top + 3f, w, blk.align)
                        g.color = Color.BLACK
                    }
                }
                is Block.LeftRight -> {
                    val rw = advance(blk.right, blk.size, blk.bold).coerceAtMost(w)
                    val lp = para(blk.left, blk.size, blk.bold, (w - rw - 10).coerceAtLeast(w / 3))
                    val rp = para(blk.right, blk.size, blk.bold, rw.coerceAtLeast(8))
                    val h = maxOf(lp.height, rp.height).toInt() + 4
                    ops += h to { g, top -> lp.draw(g, margin, top + 2f, w, 0); rp.draw(g, margin + w - rw, top + 2f, rw, 2) }
                }
                is Block.Columns -> {
                    val total = blk.weights.sum().takeIf { it > 0 } ?: 1f
                    val widths = blk.weights.map { (it / total * w).toInt() }
                    val ps = blk.cells.mapIndexed { i, s -> para(s, blk.size, blk.bold, (widths.getOrElse(i) { w } - 4).coerceAtLeast(8)) }
                    val h = (ps.maxOfOrNull { it.height } ?: 0f).toInt() + 4
                    ops += h to { g, top ->
                        var x = margin
                        ps.forEachIndexed { i, p -> val cw = widths.getOrElse(i) { w }; p.draw(g, x + 2, top + 2f, cw - 4, blk.aligns.getOrElse(i) { 0 }); x += cw }
                    }
                }
                is Block.Divider -> ops += 14 to { g, top ->
                    g.stroke = if (blk.dashed) BasicStroke(2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(8f, 6f), 0f) else BasicStroke(2f)
                    g.drawLine(margin, top + 7, widthPx - margin, top + 7)
                }
                is Block.Qr -> {
                    val size = (widthPx * blk.widthFraction.coerceIn(0.2f, 0.9f)).toInt()
                    val img = qr(blk.data, size)
                    ops += (size + 8) to { g, top -> if (img != null) g.drawImage(img, (widthPx - size) / 2, top + 4, null) }
                }
                is Block.Logo -> {}
                is Block.Feed -> ops += (24 * blk.lines.coerceIn(0, 10)) to { _, _ -> }
            }
        }
        val height = (ops.sumOf { it.first } + 8).coerceIn(1, 20_000)
        val img = BufferedImage(widthPx, height, BufferedImage.TYPE_BYTE_GRAY)
        val g = img.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
            g.color = Color.WHITE; g.fillRect(0, 0, widthPx, height)
            g.color = Color.BLACK
            var y = 4
            ops.forEach { (h, draw) -> if (y < height) draw(g, y); y += h }
        } finally { g.dispose() }
        return img
    }

    private fun qr(data: String, size: Int): BufferedImage? = runCatching {
        val m = QRCodeWriter().encode(data, BarcodeFormat.QR_CODE, size, size,
            mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.CHARACTER_SET to "UTF-8"))
        BufferedImage(size, size, BufferedImage.TYPE_BYTE_GRAY).also { img ->
            for (y in 0 until size) for (x in 0 until size) img.setRGB(x, y, if (m[x, y]) 0x000000 else 0xFFFFFF)
        }
    }.getOrNull()

    /** ESC/POS raster (GS v 0) in bands of 96 rows, which cheap printers accept; then feed and partial cut. */
    fun escPos(img: BufferedImage, cut: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x1B, 0x40))
        val width = img.width
        val bytesPerRow = (width + 7) / 8
        val raster = img.raster
        val px = IntArray(1)
        var y = 0
        while (y < img.height) {
            val h = minOf(96, img.height - y)
            out.write(byteArrayOf(0x1D, 0x76, 0x30, 0x00, (bytesPerRow and 0xFF).toByte(), (bytesPerRow shr 8).toByte(), (h and 0xFF).toByte(), (h shr 8).toByte()))
            for (r in 0 until h) {
                val line = ByteArray(bytesPerRow)
                for (x in 0 until width) {
                    raster.getPixel(x, y + r, px)
                    if (px[0] < 128) line[x shr 3] = (line[x shr 3].toInt() or (0x80 shr (x and 7))).toByte()
                }
                out.write(line)
            }
            y += h
        }
        out.write(byteArrayOf(0x1B, 0x64, 0x03))
        if (cut) out.write(byteArrayOf(0x1D, 0x56, 0x42, 0x10))
        return out.toByteArray()
    }

    fun escPos(doc: ReceiptDoc, paperMm: Int, cut: Boolean = true): ByteArray = escPos(render(doc, widthPx(paperMm)), cut)

    /** Opens the cash drawer on pin 2 (the usual wiring). */
    val DRAWER: ByteArray = byteArrayOf(0x1B, 0x70, 0x00, 0x19, 0xFA.toByte())
}
