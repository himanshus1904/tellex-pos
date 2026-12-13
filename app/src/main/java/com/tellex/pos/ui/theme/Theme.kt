package com.tellex.pos.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.Shapes
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.lerp
import com.tellex.pos.cloudproto.ThemeTokens
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import com.tellex.pos.R
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object TxColors {
    // The fixed colours: neutrals, statuses and the chart palette. They never change with the restaurant's colour
    // (the brand family lives in [BrandColors] and is read through [LocalBrand]).
    // Every text/background pair below is checked for WCAG AA (4.5:1) contrast:
    // Muted on Paper 5.5, Pay on PaySoft 4.9, Running on RunningSoft 4.6, Info on InfoSoft 4.7.
    // Red is reserved for errors, voids and cancellations (Danger) so it always means "something went wrong".
    val Ink = Color(0xFF0F172A)
    val Muted = Color(0xFF5B6475)
    val Paper = Color(0xFFF4F6FB)
    val Surface = Color(0xFFFFFFFF)
    val Line = Color(0xFFE3E8F0)
    val Pay = Color(0xFF147A3A)
    val PaySoft = Color(0xFFE7F6EC)
    val Running = Color(0xFFB45309)
    val RunningSoft = Color(0xFFFEF3E2)
    val Info = Color(0xFF0E7490)
    val InfoSoft = Color(0xFFE0F4F7)
    val Danger = Color(0xFFC2262E)
    val DangerSoft = Color(0xFFFDECEC)
    val Warn = Color(0xFFFFD58A)
    val Veg = Color(0xFF1E8E3E)
    val NonVeg = Color(0xFF8B3A0E)

    /** Chart series, in fixed order (validated for colour-blind separation). Payment modes map to these by entity, never by rank. */
    val Series = listOf(Color(0xFF1D4ED8), Color(0xFFF47230), Color(0xFF00B894), Color(0xFFF2A600), Color(0xFFEE7FAC), Color(0xFF008A17))
}

/**
 * The restaurant's colour as Compose colours. The server derives every shade from the one colour the owner picked
 * ([ThemeTokens]); this only parses them, so the app and the website can never disagree. A set that cannot be read
 * falls back to the DineX purple, so a bad value can never blank the screen.
 */
@Immutable
class BrandColors(
    /** Fills: buttons, top bars. */
    val primary: Color,
    /** Text and icons on [primary]. */
    val onPrimary: Color,
    /** The colour used as text, an icon or a border on white and paper. */
    val primaryText: Color,
    /** The dark shade (top bars). */
    val primaryDark: Color,
    val onPrimaryDark: Color,
    /** Soft tint: selected rows and chips. */
    val primarySoft: Color,
    val primaryMid: Color,
    val primaryBright: Color,
) {
    /** Top bar: the dark shade, lifting very slightly toward the colour on the right (text stays readable all along). */
    val barGradient: Brush = Brush.horizontalGradient(listOf(primaryDark, lerp(primaryDark, primary, 0.18f)))

    /** Non-peak chart columns: a light step of the colour (the website's --brand-col). */
    val column: Color = lerp(Color.White, primary, 0.45f)

    companion object {
        /** DineX purple. Equal to the website's default set (guarded by BrandColorsTest). */
        val DEFAULT_TOKENS = ThemeTokens(
            primary = "#8852FB", onPrimary = "#FFFFFF", primaryText = "#8047F0", primaryDark = "#331767", onPrimaryDark = "#FFFFFF",
            primarySoft = "#F0EEFF", primaryMid = "#773CE6", primaryBright = "#9976FD",
        )
        val Default: BrandColors by lazy { parse(DEFAULT_TOKENS)!! }

        /** null (no colour chosen) or an unreadable set gives the default. */
        fun from(t: ThemeTokens?): BrandColors = (t?.let { parse(it) }) ?: Default

        /** "#RRGGBB" only; anything else is not a colour. */
        fun hex(s: String): Color? {
            if (s.length != 7 || s[0] != '#') return null
            val v = s.substring(1).toIntOrNull(16) ?: return null
            if (s.substring(1).any { it !in '0'..'9' && it !in 'A'..'F' && it !in 'a'..'f' }) return null
            return Color(red = (v shr 16) and 0xFF, green = (v shr 8) and 0xFF, blue = v and 0xFF)
        }

        private fun parse(t: ThemeTokens): BrandColors? {
            val all = listOf(t.primary, t.onPrimary, t.primaryText, t.primaryDark, t.onPrimaryDark, t.primarySoft, t.primaryMid, t.primaryBright).map { hex(it) ?: return null }
            return BrandColors(all[0], all[1], all[2], all[3], all[4], all[5], all[6], all[7])
        }
    }
}

val LocalBrand = staticCompositionLocalOf { BrandColors.Default }

/**
 * Material's own colour roles follow the restaurant's colour too. `primary` is the text-safe shade ([BrandColors.primaryText]),
 * because Material draws text buttons, focused field labels, switches and progress bars with it, and those sit on white;
 * white on that shade is readable by construction. Our own filled buttons and bars use [BrandColors.primary] directly.
 */
private fun scheme(b: BrandColors) = lightColorScheme(
    primary = b.primaryText,
    onPrimary = Color.White,
    primaryContainer = b.primarySoft,
    onPrimaryContainer = b.primaryDark,
    secondary = TxColors.Pay,
    onSecondary = Color.White,
    // selected chips and tabs (Material's secondary container) follow the restaurant's colour, like the website's selected chips
    secondaryContainer = b.primarySoft,
    onSecondaryContainer = b.primaryText,
    tertiary = TxColors.Info,
    onTertiary = Color.White,
    tertiaryContainer = TxColors.InfoSoft,
    onTertiaryContainer = TxColors.Info,
    errorContainer = TxColors.DangerSoft,
    onErrorContainer = TxColors.Danger,
    background = TxColors.Paper,
    onBackground = TxColors.Ink,
    surface = TxColors.Surface,
    onSurface = TxColors.Ink,
    surfaceVariant = Color(0xFFEEF2F8),
    onSurfaceVariant = TxColors.Muted,
    surfaceContainer = TxColors.Surface,
    surfaceContainerHigh = TxColors.Surface,
    surfaceContainerHighest = Color(0xFFEEF2F8),
    surfaceContainerLow = TxColors.Paper,
    outline = Color(0xFF8A94A6),
    outlineVariant = TxColors.Line,
    error = TxColors.Danger,
    onError = Color.White,
)

private val base = FontFamily(
    Font(R.font.inter_regular, FontWeight.Normal),
    Font(R.font.inter_medium, FontWeight.Medium),
    Font(R.font.inter_semibold, FontWeight.SemiBold),
    Font(R.font.inter_bold, FontWeight.Bold),
)
private val typography = Typography(
    displaySmall = TextStyle(fontFamily = base, fontWeight = FontWeight.Bold, fontSize = 34.sp, lineHeight = 40.sp),
    headlineMedium = TextStyle(fontFamily = base, fontWeight = FontWeight.Bold, fontSize = 28.sp, lineHeight = 34.sp),
    headlineSmall = TextStyle(fontFamily = base, fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 30.sp),
    titleLarge = TextStyle(fontFamily = base, fontWeight = FontWeight.Bold, fontSize = 22.sp, lineHeight = 28.sp),
    titleMedium = TextStyle(fontFamily = base, fontWeight = FontWeight.SemiBold, fontSize = 19.sp, lineHeight = 25.sp),
    titleSmall = TextStyle(fontFamily = base, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, lineHeight = 22.sp),
    bodyLarge = TextStyle(fontFamily = base, fontSize = 18.sp, lineHeight = 25.sp),
    bodyMedium = TextStyle(fontFamily = base, fontSize = 16.sp, lineHeight = 22.sp),
    bodySmall = TextStyle(fontFamily = base, fontSize = 14.sp, lineHeight = 19.sp),
    labelLarge = TextStyle(fontFamily = base, fontWeight = FontWeight.Bold, fontSize = 18.sp, lineHeight = 22.sp),
    labelMedium = TextStyle(fontFamily = base, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 19.sp),
    labelSmall = TextStyle(fontFamily = base, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, lineHeight = 16.sp),
)

private val shapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(20.dp),
)

/** [tokens] null = the DineX default colour. */
@Composable
fun DineXTheme(tokens: ThemeTokens? = null, content: @Composable () -> Unit) {
    val brand = remember(tokens) { BrandColors.from(tokens) }
    CompositionLocalProvider(LocalBrand provides brand) {
        MaterialTheme(colorScheme = remember(brand) { scheme(brand) }, typography = typography, shapes = shapes, content = content)
    }
}
