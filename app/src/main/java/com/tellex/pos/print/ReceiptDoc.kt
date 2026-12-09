package com.tellex.pos.print

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Printer-independent receipt description. Rendered to a bitmap for both preview and printing. */
@Serializable
data class ReceiptDoc(val blocks: List<Block>)

@Serializable
sealed class Block {
    /** size: 0 normal, 1 large, 2 extra large. align: 0 left, 1 center, 2 right */
    @Serializable @SerialName("t")
    data class Text(val text: String, val size: Int = 0, val bold: Boolean = false, val align: Int = 0, val inverted: Boolean = false) : Block()

    @Serializable @SerialName("lr")
    data class LeftRight(val left: String, val right: String, val size: Int = 0, val bold: Boolean = false) : Block()

    @Serializable @SerialName("cols")
    data class Columns(val cells: List<String>, val weights: List<Float>, val aligns: List<Int>, val bold: Boolean = false, val size: Int = 0) : Block()

    @Serializable @SerialName("hr")
    data class Divider(val dashed: Boolean = true) : Block()

    @Serializable @SerialName("qr")
    data class Qr(val data: String, val widthFraction: Float = 0.55f) : Block()

    @Serializable @SerialName("logo")
    data object Logo : Block()

    @Serializable @SerialName("feed")
    data class Feed(val lines: Int = 1) : Block()
}

class DocBuilder {
    private val b = ArrayList<Block>()
    fun text(t: String, size: Int = 0, bold: Boolean = false, align: Int = 0, inverted: Boolean = false) = apply { if (t.isNotEmpty()) b += Block.Text(t, size, bold, align, inverted) }
    fun center(t: String, size: Int = 0, bold: Boolean = false) = text(t, size, bold, 1)
    fun lr(l: String, r: String, size: Int = 0, bold: Boolean = false) = apply { b += Block.LeftRight(l, r, size, bold) }
    fun cols(cells: List<String>, weights: List<Float>, aligns: List<Int>, bold: Boolean = false, size: Int = 0) = apply { b += Block.Columns(cells, weights, aligns, bold, size) }
    fun hr(dashed: Boolean = true) = apply { b += Block.Divider(dashed) }
    fun qr(data: String, frac: Float = 0.55f) = apply { b += Block.Qr(data, frac) }
    fun logo() = apply { b += Block.Logo }
    fun feed(n: Int = 1) = apply { b += Block.Feed(n) }
    fun build() = ReceiptDoc(b.toList())
}
