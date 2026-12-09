package com.tellex.pos.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.Shapes
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import com.tellex.pos.R
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object TxColors {
    // Tellex blue (v2.3). Every text/background pair below is checked for WCAG AA (4.5:1) contrast:
    // white on Brand 6.7, Muted on Paper 5.5, Pay on PaySoft 4.9, Running on RunningSoft 4.6, Info on InfoSoft 4.7.
    // Red is reserved for errors, voids and cancellations (Danger) so it always means "something went wrong".
    val Brand = Color(0xFF1D4ED8)
    val BrandBright = Color(0xFF3B82F6)
    val BrandDark = Color(0xFF0B1F4B)
    val BrandSoft = Color(0xFFE8EFFE)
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

    /** Top bar: deep navy where the title sits, into royal blue on the right. */
    val BarGradient = androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(BrandDark, Color(0xFF1E40AF), Color(0xFF2563EB)))

    /** Chart series, in fixed order (validated for colour-blind separation). Payment modes map to these by entity, never by rank. */
    val Series = listOf(Color(0xFF1D4ED8), Color(0xFFF47230), Color(0xFF00B894), Color(0xFFF2A600), Color(0xFFEE7FAC), Color(0xFF008A17))
}

private val scheme = lightColorScheme(
    primary = TxColors.Brand,
    onPrimary = Color.White,
    primaryContainer = TxColors.BrandSoft,
    onPrimaryContainer = TxColors.BrandDark,
    secondary = TxColors.Pay,
    onSecondary = Color.White,
    secondaryContainer = TxColors.PaySoft,
    onSecondaryContainer = TxColors.Pay,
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

@Composable
fun TellexTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, typography = typography, shapes = shapes, content = content)
}
