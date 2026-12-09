package com.tellex.pos.print

import com.tellex.pos.core.Block
import com.tellex.pos.core.DocBuilder
import com.tellex.pos.core.ReceiptDoc

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * Draws a [ReceiptDoc] onto a white bitmap of the printer's dot width (384 for 58mm, 576 for 80mm).
 * Uses Android's text engine, so Hindi (Devanagari) and ₹ render correctly on any printer.
 */
object ReceiptRenderer {
    fun widthPx(paperMm: Int) = if (paperMm <= 58) 384 else 576

    private fun paint(size: Int, bold: Boolean): TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = when (size) { 2 -> 46f; 1 -> 33f; else -> 24f }
        typeface = Typeface.create(Typeface.SANS_SERIF, if (bold) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun layout(text: String, p: TextPaint, width: Int, align: Int): StaticLayout {
        val a = when (align) { 1 -> Layout.Alignment.ALIGN_CENTER; 2 -> Layout.Alignment.ALIGN_OPPOSITE; else -> Layout.Alignment.ALIGN_NORMAL }
        return StaticLayout.Builder.obtain(text, 0, text.length, p, width.coerceAtLeast(1)).setAlignment(a).setIncludePad(false).build()
    }

    fun render(doc: ReceiptDoc, widthPx: Int, logo: Bitmap? = null): Bitmap {
        val margin = 4
        val w = widthPx - margin * 2
        // pass 1: measure
        val ops = ArrayList<Pair<Int, (Canvas, Int) -> Unit>>() // height, draw(canvas, top)
        for (blk in doc.blocks) {
            when (blk) {
                is Block.Text -> {
                    val p = paint(blk.size, blk.bold)
                    if (blk.inverted) p.color = Color.WHITE
                    val l = layout(blk.text, p, w, blk.align)
                    val h = l.height + 6
                    ops += h to { c, top ->
                        if (blk.inverted) c.drawRect(0f, top.toFloat(), widthPx.toFloat(), (top + h).toFloat(), Paint().apply { color = Color.BLACK })
                        c.save(); c.translate(margin.toFloat(), top + 3f); l.draw(c); c.restore()
                    }
                }
                is Block.LeftRight -> {
                    val p = paint(blk.size, blk.bold)
                    val rw = p.measureText(blk.right).toInt() + 2
                    val ll = layout(blk.left, p, (w - rw - 10).coerceAtLeast(w / 3), 0)
                    val rl = layout(blk.right, p, rw.coerceAtMost(w), 2)
                    val h = maxOf(ll.height, rl.height) + 4
                    ops += h to { c, top ->
                        c.save(); c.translate(margin.toFloat(), top + 2f); ll.draw(c); c.restore()
                        c.save(); c.translate((margin + w - rl.width).toFloat(), top + 2f); rl.draw(c); c.restore()
                    }
                }
                is Block.Columns -> {
                    val p = paint(blk.size, blk.bold)
                    val total = blk.weights.sum()
                    val widths = blk.weights.map { (it / total * w).toInt() }
                    val layouts = blk.cells.mapIndexed { i, s -> layout(s, p, widths[i] - 4, blk.aligns.getOrElse(i) { 0 }) }
                    val h = (layouts.maxOfOrNull { it.height } ?: 0) + 4
                    ops += h to { c, top ->
                        var x = margin
                        layouts.forEachIndexed { i, l -> c.save(); c.translate(x + 2f, top + 2f); l.draw(c); c.restore(); x += widths[i] }
                    }
                }
                is Block.Divider -> ops += 14 to { c, top ->
                    val pp = Paint().apply { color = Color.BLACK; strokeWidth = 2f; if (blk.dashed) pathEffect = DashPathEffect(floatArrayOf(8f, 6f), 0f) }
                    c.drawLine(margin.toFloat(), top + 7f, (widthPx - margin).toFloat(), top + 7f, pp)
                }
                is Block.Qr -> {
                    val size = (widthPx * blk.widthFraction).toInt()
                    val bmp = qr(blk.data, size)
                    ops += (size + 8) to { c, top -> if (bmp != null) c.drawBitmap(bmp, ((widthPx - size) / 2).toFloat(), top + 4f, null) }
                }
                is Block.Logo -> if (logo != null) {
                    val lw = (widthPx * 0.6f).toInt()
                    val lh = (logo.height * (lw.toFloat() / logo.width)).toInt().coerceAtMost(200)
                    val scaled = Bitmap.createScaledBitmap(logo, lw, lh.coerceAtLeast(1), true)
                    ops += (lh + 8) to { c, top -> c.drawBitmap(scaled, ((widthPx - lw) / 2).toFloat(), top + 4f, null) }
                }
                is Block.Feed -> ops += (24 * blk.lines) to { _, _ -> }
            }
        }
        val height = ops.sumOf { it.first }.coerceAtLeast(1) + 8
        val bmp = Bitmap.createBitmap(widthPx, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        var y = 4
        ops.forEach { (h, draw) -> draw(canvas, y); y += h }
        return bmp
    }

    fun qr(data: String, size: Int): Bitmap? = try {
        val m = QRCodeWriter().encode(data, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.CHARACTER_SET to "UTF-8"))
        val px = IntArray(size * size) { i -> if (m[i % size, i / size]) Color.BLACK else Color.WHITE }
        Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
    } catch (e: Exception) { null }
}
