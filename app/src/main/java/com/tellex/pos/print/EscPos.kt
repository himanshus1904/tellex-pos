package com.tellex.pos.print

import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayOutputStream

/** Converts a rendered receipt bitmap into ESC/POS raster commands (GS v 0), chunked for cheap printers. */
object EscPos {
    private val INIT = byteArrayOf(0x1B, 0x40)
    private val CUT = byteArrayOf(0x1D, 0x56, 0x42, 0x10) // feed + partial cut (ignored by printers without cutter)

    fun fromBitmap(bmp: Bitmap, cut: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(INIT)
        val width = bmp.width
        val bytesPerRow = (width + 7) / 8
        val rows = IntArray(width)
        val chunk = 96
        var y = 0
        while (y < bmp.height) {
            val h = minOf(chunk, bmp.height - y)
            out.write(byteArrayOf(0x1D, 0x76, 0x30, 0x00, (bytesPerRow and 0xFF).toByte(), (bytesPerRow shr 8).toByte(), (h and 0xFF).toByte(), (h shr 8).toByte()))
            for (r in 0 until h) {
                bmp.getPixels(rows, 0, width, 0, y + r, width, 1)
                val line = ByteArray(bytesPerRow)
                for (x in 0 until width) {
                    val c = rows[x]
                    val lum = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
                    if (lum < 128 && Color.alpha(c) > 64) line[x shr 3] = (line[x shr 3].toInt() or (0x80 shr (x and 7))).toByte()
                }
                out.write(line)
            }
            y += h
        }
        out.write(byteArrayOf(0x1B, 0x64, 0x03)) // feed 3 lines
        if (cut) out.write(CUT)
        return out.toByteArray()
    }
}
