package com.tellex.cloud

import com.tellex.pos.cloudproto.ThemeDto
import com.tellex.pos.cloudproto.ThemeTokens
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Turns the one colour a restaurant picks into every shade the screens need, so the website, the counter app and the
 * public bill page all use the same finished set and no colour maths exists anywhere else.
 *
 * It works in OKLCH (lightness, chroma, hue): only the lightness is moved, so a pick stays recognisably the same colour.
 * Readability is enforced in both directions (WCAG contrast, 4.5:1 for text):
 *  1. text ON the colour: white when it reaches 4.5; else the colour is darkened the least that makes white work (at most
 *     [MAX_DARKEN]); only a colour too light for that (yellow) gets near-black text instead;
 *  2. the colour AS text, icon or border on white, paper, the sunken grey and its own soft tint ([primaryText]);
 *  3. the dark shade: at least 7:1 with white.
 * Hex colours only come out of [Colour.hex], so nothing derived from a request can ever be anything else than #RRGGBB.
 */
object Theme {
    /** The DineX purple of the logo. The default shades come from it, so they pass the same rules as any other pick. */
    const val DEFAULT_PICK = "#8B55FF"
    const val MAX_DARKEN = 0.12

    /** The neutrals the colour is checked against; the same values as the website's token file (a test keeps them equal). */
    const val INK = "#16151D"
    const val WHITE = "#FFFFFF"
    const val PAPER = "#F7F7FA"
    const val SUNKEN = "#F1F1F6"

    private val hexPattern = Regex("^#[0-9A-Fa-f]{6}$")

    /** The exact #RRGGBB in capitals, or null when [s] is not one. Shorthand (#FFF), names and rgb() are refused. */
    fun valid(s: String?): String? = s?.trim()?.takeIf { hexPattern.matches(it) }?.uppercase()

    val default: Derived by lazy { derive(DEFAULT_PICK) }

    class Derived(val tokens: ThemeTokens, val adjust: String, val warnings: List<String>)

    fun derive(pickHex: String): Derived {
        val pick = Colour.parse(valid(pickHex) ?: throw IllegalArgumentException("not a #RRGGBB colour"))
        val ink = Colour.parse(INK); val white = Colour.parse(WHITE)
        val (l0, c0, h0) = pick.lch()
        fun atBase(l: Double, c: Double = c0) = Colour.fromLch(l, c, h0)

        // 1) text on the colour
        var primary = pick; var onPrimary = white; var adjust = ""
        if (pick.contrast(white) < 4.5) {
            var l = l0
            while (l > 0 && atBase(l).contrast(white) < 4.5) l -= STEP
            if (l0 - l <= MAX_DARKEN) { primary = atBase(l); adjust = "DARKENED" }
            else {
                // too light to darken far: keep the colour and put dark text on it, lifting it only if even that is short
                onPrimary = ink; adjust = "DARK_TEXT"
                if (pick.contrast(ink) < 4.5) { var up = l0; while (up < 1 && atBase(up).contrast(ink) < 4.5) up += STEP; primary = atBase(up) }
            }
        }
        val (lp, cp, hp) = primary.lch()
        fun at(l: Double, c: Double = cp) = Colour.fromLch(l, c, hp)

        // the soft tint depends on hue and chroma only, so the colour-as-text check below can use it
        val soft = at(0.955, minOf(cp, 0.035))
        // 2) the colour as text, an icon or a border
        val grounds = listOf(Colour.parse(PAPER), white, Colour.parse(SUNKEN), soft)
        var text = primary; var lt = lp
        while (lt > 0 && grounds.any { text.contrast(it) < 4.5 }) { lt -= STEP; text = at(lt) }
        // 3) the dark shade
        var ld = minOf(lp, 0.30); var dark = at(ld, minOf(cp, 0.13))
        while (ld > 0 && dark.contrast(white) < 7.0) { ld -= STEP; dark = at(ld, minOf(cp, 0.13)) }
        // hover and the bright accent; a very dark pick cannot get darker, so it moves up instead
        val mid = if (lp >= 0.25) at(lp - 0.06) else at(lp + 0.10)
        val bright = if (lp >= 0.25) at(minOf(lp + 0.07, maxOf(lp, 0.92))) else at(lp + 0.20)

        val warnings = buildList {
            if (h0 in 15.0..40.0 && c0 >= 0.12) add("ERROR_LOOKALIKE")
            if (l0 >= 0.93) add("VERY_LIGHT")
            if (l0 <= 0.18) add("VERY_DARK")
        }
        return Derived(ThemeTokens(primary.hex(), onPrimary.hex(), text.hex(), dark.hex(), WHITE, soft.hex(), mid.hex(), bright.hex()), adjust, warnings)
    }

    /** What the Colours screen gets: the pick, the finished set, and anything worth telling the owner. */
    fun dto(pick: String?, updatedAt: Long?): ThemeDto {
        val p = valid(pick)
        val d = if (p == null) default else derive(p)
        return ThemeDto(p, p == null, d.tokens, d.adjust, d.warnings, updatedAt)
    }

    /** The finished set for a stored pick, or null for the default (clients already carry the default). */
    fun tokensFor(stored: String?): ThemeTokens? = valid(stored)?.let { derive(it).tokens }

    /** The :root block of the public bill page's stylesheet. Only server-made hex strings go in. */
    fun css(t: ThemeTokens): String =
        ":root{--brand:${t.primary};--on-brand:${t.onPrimary};--brand-text:${t.primaryText};--brand-dark:${t.primaryDark};" +
            "--on-brand-dark:${t.onPrimaryDark};--brand-soft:${t.primarySoft};--brand-mid:${t.primaryMid};--brand-bright:${t.primaryBright}}\n"

    /** server field -> website CSS variable. A test keeps this equal to ThemeTokens and to the website's token file. */
    val cssVariables = linkedMapOf(
        "primary" to "--brand", "onPrimary" to "--on-brand", "primaryText" to "--brand-text", "primaryDark" to "--brand-dark",
        "onPrimaryDark" to "--on-brand-dark", "primarySoft" to "--brand-soft", "primaryMid" to "--brand-mid", "primaryBright" to "--brand-bright",
    )

    private const val STEP = 0.002
}

/** An sRGB colour with the conversions OKLCH needs. */
class Colour(val r: Int, val g: Int, val b: Int) {
    fun hex(): String = "#%02X%02X%02X".format(r, g, b)

    private fun lin(c: Int): Double { val v = c / 255.0; return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4) }
    private fun luminance(): Double = 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)

    /** WCAG contrast ratio, 1..21. */
    fun contrast(o: Colour): Double {
        val a = luminance(); val b2 = o.luminance()
        return (maxOf(a, b2) + 0.05) / (minOf(a, b2) + 0.05)
    }

    /** Lightness, chroma, hue (degrees) in OKLCH. */
    fun lch(): Triple<Double, Double, Double> {
        val rl = lin(r); val gl = lin(g); val bl = lin(b)
        val l = cbrt(0.4122214708 * rl + 0.5363325363 * gl + 0.0514459929 * bl)
        val m = cbrt(0.2119034982 * rl + 0.6806995451 * gl + 0.1073969566 * bl)
        val s = cbrt(0.0883024619 * rl + 0.2817188376 * gl + 0.6299787005 * bl)
        val ol = 0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s
        val oa = 1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s
        val ob = 0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s
        val h = Math.toDegrees(atan2(ob, oa)).let { if (it < 0) it + 360 else it }
        return Triple(ol, hypot(oa, ob), h)
    }

    companion object {
        fun parse(hex: String) = Colour(hex.substring(1, 3).toInt(16), hex.substring(3, 5).toInt(16), hex.substring(5, 7).toInt(16))

        private fun toSrgb(lin: Double): Int {
            val c = lin.coerceIn(0.0, 1.0)
            val v = if (c <= 0.0031308) 12.92 * c else 1.055 * c.pow(1 / 2.4) - 0.055
            return (v * 255).roundToInt().coerceIn(0, 255)
        }

        /** The colour with this lightness, chroma and hue; chroma is reduced until it fits the screen's range. */
        fun fromLch(l: Double, chroma: Double, hue: Double): Colour {
            var c = chroma
            var rgb = DoubleArray(3)
            repeat(40) {
                val a = c * cos(Math.toRadians(hue)); val b = c * sin(Math.toRadians(hue))
                val l3 = (l + 0.3963377774 * a + 0.2158037573 * b).pow(3)
                val m3 = (l - 0.1055613458 * a - 0.0638541728 * b).pow(3)
                val s3 = (l - 0.0894841775 * a - 1.2914855480 * b).pow(3)
                rgb = doubleArrayOf(
                    4.0767416621 * l3 - 3.3077115913 * m3 + 0.2309699292 * s3,
                    -1.2684380046 * l3 + 2.6097574011 * m3 - 0.3413193965 * s3,
                    -0.0041960863 * l3 - 0.7034186147 * m3 + 1.7076147010 * s3,
                )
                if (rgb.all { it >= -1e-6 && it <= 1 + 1e-6 }) return Colour(toSrgb(rgb[0]), toSrgb(rgb[1]), toSrgb(rgb[2]))
                c *= 0.96
            }
            return Colour(toSrgb(rgb[0]), toSrgb(rgb[1]), toSrgb(rgb[2]))
        }
    }
}
