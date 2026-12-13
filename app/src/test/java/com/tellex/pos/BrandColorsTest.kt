package com.tellex.pos

import androidx.compose.ui.graphics.Color
import com.tellex.pos.cloudproto.ThemeTokens
import com.tellex.pos.ui.theme.BrandColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The app only applies the colours the server derived; these tests keep that parsing safe and the default in step with the website. */
class BrandColorsTest {
    private fun lum(c: Color): Double {
        fun f(v: Float): Double { val x = v.toDouble(); return if (x <= 0.03928) x / 12.92 else Math.pow((x + 0.055) / 1.055, 2.4) }
        return 0.2126 * f(c.red) + 0.7152 * f(c.green) + 0.0722 * f(c.blue)
    }
    private fun contrast(a: Color, b: Color): Double { val x = lum(a); val y = lum(b); return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05) }

    private val d = BrandColors.DEFAULT_TOKENS

    @Test fun defaultFollowsTheWebsiteDefault() {
        // app/ is the working directory of the unit tests; the website's tokens.css is the one place the default lives
        val css = File("../web/src/styles/tokens.css").readText()
        fun v(name: String) = Regex("--$name:\\s*(#[0-9A-Fa-f]{6})").find(css)!!.groupValues[1].uppercase()
        assertEquals(v("brand"), d.primary); assertEquals(v("on-brand"), d.onPrimary); assertEquals(v("brand-text"), d.primaryText)
        assertEquals(v("brand-dark"), d.primaryDark); assertEquals(v("on-brand-dark"), d.onPrimaryDark)
        assertEquals(v("brand-soft"), d.primarySoft); assertEquals(v("brand-mid"), d.primaryMid); assertEquals(v("brand-bright"), d.primaryBright)
    }

    @Test fun noColourChosenIsTheDefault() {
        assertSame(BrandColors.Default, BrandColors.from(null))
    }

    @Test fun anUnreadableSetFallsBackToTheDefaultInsteadOfBreakingTheScreen() {
        for (bad in listOf("", "8852FB", "#8852F", "#8852FBB", "#GGGGGG", "red", "-12345".padStart(7, '#'), "#+12345", "rgb(1,2,3)")) {
            assertNull("'$bad' must not parse", BrandColors.hex(bad))
            val t = ThemeTokens(bad, d.onPrimary, d.primaryText, d.primaryDark, d.onPrimaryDark, d.primarySoft, d.primaryMid, d.primaryBright)
            assertSame(BrandColors.Default, BrandColors.from(t))
        }
    }

    @Test fun parsesHexInEitherCase() {
        assertEquals(Color(0x88, 0x52, 0xFB), BrandColors.hex("#8852FB"))
        assertEquals(Color(0x88, 0x52, 0xFB), BrandColors.hex("#8852fb"))
        assertNotNull(BrandColors.hex("#000000")); assertNotNull(BrandColors.hex("#FFFFFF"))
    }

    @Test fun aServerSetIsAppliedAsSent() {
        val t = ThemeTokens("#0B7A4B", "#FFFFFF", "#0B7A4B", "#0A3622", "#FFFFFF", "#E6F5EC", "#096B42", "#2FA36F")
        val b = BrandColors.from(t)
        assertEquals(BrandColors.hex("#0B7A4B"), b.primary)
        assertEquals(BrandColors.hex("#E6F5EC"), b.primarySoft)
    }

    @Test fun theDefaultIsReadableWhereTextSitsOnIt() {
        val b = BrandColors.Default
        assertTrue("on primary", contrast(b.onPrimary, b.primary) >= 4.5)
        assertTrue("on dark", contrast(b.onPrimaryDark, b.primaryDark) >= 7.0)
        assertTrue("text on paper", contrast(b.primaryText, Color(0xFFF7F7FA)) >= 4.5)
        assertTrue("text on soft", contrast(b.primaryText, b.primarySoft) >= 4.5)
        // the top bar's gradient runs from the dark shade toward the colour: white must stay readable at its far end
        assertTrue("bar end", contrast(b.onPrimaryDark, androidx.compose.ui.graphics.lerp(b.primaryDark, b.primary, 0.18f)) >= 4.5)
    }
}
