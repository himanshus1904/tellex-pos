package com.tellex.pos.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.tellex.pos.ui.theme.TxColors

/**
 * Small Canvas charts for the dashboard. They mirror the website's charts (web/src/ui/charts.tsx) so the app, the PC
 * page and the owner portal look alike: colour follows the entity (cash is always series 1),
 * never its rank, and every chart carries a text description for screen readers.
 */
object ChartColors {
    private val S = TxColors.Series
    val MODE = mapOf("CASH" to S[0], "CARD" to S[1], "UPI" to S[2], "ONLINE" to S[3], "CREDIT" to S[4], "WALLET" to S[5])
    val CHANNEL = mapOf("DINE_IN" to S[0], "TAKEAWAY" to S[2], "DELIVERY" to S[5], "EXPRESS" to S[4], "SWIGGY" to S[1], "ZOMATO" to S[3])
    fun of(map: Map<String, Color>, key: String, i: Int): Color = map[key] ?: S[i % S.size]
    /** Non-peak columns: a light step of the brand blue (#9DB8F2, same as --brand-col on the web). */
    val COLUMN = Color(0xFF9DB8F2)
}

class ChartSlice(val key: String, val label: String, val amount: Long, val color: Color)

/** Ring chart with a 2 dp surface gap between segments and a centred label. */
@Composable
fun DonutChart(slices: List<ChartSlice>, center: String, centerLabel: String, modifier: Modifier = Modifier, size: Dp = 180.dp, describe: String = "") {
    val total = slices.sumOf { it.amount.coerceAtLeast(0) }
    Box(modifier.size(size).semantics { contentDescription = describe }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(size)) {
            val stroke = this.size.minDimension * 0.17f
            val inset = stroke / 2
            val arcSize = Size(this.size.width - stroke, this.size.height - stroke)
            if (total <= 0) {
                drawArc(TxColors.Line, 0f, 360f, false, Offset(inset, inset), arcSize, style = Stroke(stroke))
                return@Canvas
            }
            val gapDeg = if (slices.count { it.amount > 0 } > 1) (2.dp.toPx() / (arcSize.width / 2)) * (180f / Math.PI.toFloat()) else 0f
            var start = -90f
            slices.filter { it.amount > 0 }.forEach { s ->
                val sweep = 360f * s.amount / total
                val drawn = (sweep - gapDeg).coerceAtLeast(0.3f)
                drawArc(s.color, start + gapDeg / 2, drawn, false, Offset(inset, inset), arcSize, style = Stroke(stroke, cap = StrokeCap.Butt))
                start += sweep
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = size * 0.2f)) {
            Text(centerLabel, style = MaterialTheme.typography.bodySmall, color = TxColors.Muted, maxLines = 1)
            Text(center, style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"), color = TxColors.Ink, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Legend rows: dot, name, value, share. Text stays in text colours; only the dot carries the series colour. */
@Composable
fun ChartLegend(slices: List<ChartSlice>, fmt: (Long) -> String, modifier: Modifier = Modifier) {
    val total = slices.sumOf { it.amount.coerceAtLeast(0) }.coerceAtLeast(1)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        slices.forEach { s ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(TxColors.Paper).padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(s.color))
                Spacer(Modifier.width(10.dp))
                Text(s.label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = TxColors.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(fmt(s.amount), style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"), fontWeight = FontWeight.SemiBold, color = TxColors.Ink)
                Text("${Math.round(s.amount * 100.0 / total)}%", Modifier.width(48.dp), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted, textAlign = TextAlign.End)
            }
        }
    }
}

class ColumnPoint(val label: String, val value: Long, val strong: Boolean)

/** Vertical columns on one axis with a recessive grid; peaks are drawn in the full brand blue. */
@Composable
fun ColumnChart(points: List<ColumnPoint>, axisFmt: (Long) -> String, modifier: Modifier = Modifier, height: Dp = 200.dp, describe: String = "") {
    val max = niceMax(points.maxOfOrNull { it.value } ?: 0)
    val ticks = 4
    Column(modifier.semantics { contentDescription = describe }) {
        Row(Modifier.fillMaxWidth().height(height)) {
            Column(Modifier.width(44.dp).height(height), verticalArrangement = Arrangement.SpaceBetween, horizontalAlignment = Alignment.End) {
                (ticks downTo 0).forEach { i -> Text(axisFmt(max * i / ticks), style = MaterialTheme.typography.labelSmall, color = TxColors.Muted, maxLines = 1) }
            }
            Spacer(Modifier.width(8.dp))
            Canvas(Modifier.weight(1f).height(height)) {
                val lineH = 6.dp.toPx() // half a label's height, so grid lines meet the tick labels
                val top = lineH; val bottom = this.size.height - lineH; val plotH = bottom - top
                for (i in 0..ticks) {
                    val y = top + plotH * i / ticks
                    drawLine(TxColors.Line, Offset(0f, y), Offset(this.size.width, y), 1.dp.toPx(),
                        pathEffect = if (i == ticks) null else PathEffect.dashPathEffect(floatArrayOf(4f, 4f)))
                }
                if (points.isEmpty() || max <= 0) return@Canvas
                val slot = this.size.width / points.size
                val barW = (slot * 0.62f).coerceAtMost(40.dp.toPx())
                val r = 4.dp.toPx().coerceAtMost(barW / 2)
                points.forEachIndexed { i, p ->
                    if (p.value <= 0) return@forEachIndexed
                    val h = (plotH * p.value / max).coerceAtLeast(2f)
                    val x = slot * i + (slot - barW) / 2
                    val y = bottom - h
                    val color = if (p.strong) TxColors.Brand else ChartColors.COLUMN
                    // Rounded top, square base: anchored to the baseline.
                    val path = Path().apply {
                        val rr = r.coerceAtMost(h)
                        moveTo(x, bottom); lineTo(x, y + rr)
                        quadraticTo(x, y, x + rr, y); lineTo(x + barW - rr, y)
                        quadraticTo(x + barW, y, x + barW, y + rr); lineTo(x + barW, bottom); close()
                    }
                    drawPath(path, color)
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(start = 52.dp, top = 4.dp)) {
            val step = if (points.size > 12) 2 else 1
            points.forEachIndexed { i, p ->
                Text(if (i % step == 0) p.label else "", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall,
                    color = if (p.strong) TxColors.Brand else TxColors.Muted, fontWeight = if (p.strong) FontWeight.Bold else FontWeight.Normal,
                    textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Clip)
            }
        }
    }
}

/** Ranked horizontal bars (top items). */
@Composable
fun HBarList(rows: List<Triple<String, String, Long>>, modifier: Modifier = Modifier) {
    val max = rows.maxOfOrNull { it.third }?.coerceAtLeast(1) ?: 1
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        rows.forEachIndexed { i, (label, right, v) ->
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(TxColors.Paper).padding(horizontal = 12.dp, vertical = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(24.dp).clip(RoundedCornerShape(6.dp)).background(if (i == 0 || i == 1) TxColors.Brand else TxColors.BrandSoft), contentAlignment = Alignment.Center) {
                        Text("${i + 1}", style = MaterialTheme.typography.labelMedium, color = if (i < 2) Color.White else TxColors.Brand)
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = TxColors.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(right, style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"), color = TxColors.Muted)
                }
                Spacer(Modifier.height(8.dp))
                Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(TxColors.Line)) {
                    Box(Modifier.fillMaxWidth(v.toFloat() / max).height(6.dp).clip(RoundedCornerShape(3.dp)).background(if (i == 0) TxColors.Brand else ChartColors.COLUMN))
                }
            }
        }
    }
}

/** Single stacked bar (channel mix) with 2 dp gaps and a wrapped legend underneath. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun StackBar(slices: List<ChartSlice>, modifier: Modifier = Modifier) {
    val total = slices.sumOf { it.amount.coerceAtLeast(0) }
    Column(modifier) {
        Row(Modifier.fillMaxWidth().height(12.dp).clip(RoundedCornerShape(6.dp)).background(TxColors.Line), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            if (total > 0) slices.filter { it.amount > 0 }.forEach { s -> Box(Modifier.weight(s.amount.toFloat() / total).height(12.dp).background(s.color)) }
        }
        Spacer(Modifier.height(8.dp))
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            slices.forEach { s ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).clip(RoundedCornerShape(2.dp)).background(s.color)); Spacer(Modifier.width(6.dp))
                    Text("${s.label} ${if (total > 0) Math.round(s.amount * 100.0 / total) else 0}%", style = MaterialTheme.typography.bodySmall, color = TxColors.Ink)
                }
            }
        }
    }
}

/** Round an axis maximum up to 1/2/2.5/5 × 10^n so tick labels stay readable. */
fun niceMax(v: Long): Long {
    if (v <= 0) return 0
    var mag = 1L
    while (mag * 10 <= v) mag *= 10
    for (m in longArrayOf(10, 20, 25, 50, 100)) { val c = mag * m / 10; if (c >= v) return c }
    return mag * 10
}
