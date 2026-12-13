package com.tellex.pos.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.compositeOver
import com.tellex.pos.core.Money
import com.tellex.pos.core.L
import com.tellex.pos.ui.T
import com.tellex.pos.ui.theme.LocalBrand
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr

enum class BtnKind { PAY, BRAND, NEUTRAL, DANGER, INFO }

@Composable
fun BigButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: BtnKind = BtnKind.PAY,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    loading: Boolean = false,
    height: Dp = 60.dp,
) {
    val content: @Composable RowScope.() -> Unit = {
        if (loading) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 3.dp, color = LocalContentColorFor(kind))
        else if (icon != null) Icon(icon, null, Modifier.size(24.dp))
        if (icon != null || loading) Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 2, textAlign = TextAlign.Center)
    }
    val mod = modifier.heightIn(min = height)
    val brand = LocalBrand.current
    // tighter side padding than Material's 24dp, so three buttons in a row on a phone keep whole words
    val pad = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
    when (kind) {
        BtnKind.DANGER -> OutlinedButton(
            onClick = onClick, enabled = enabled && !loading, modifier = mod, shape = MaterialTheme.shapes.medium,
            border = BorderStroke(2.dp, if (enabled) TxColors.Danger else TxColors.Line),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = TxColors.Danger), contentPadding = pad, content = content,
        )
        BtnKind.NEUTRAL -> OutlinedButton(
            onClick = onClick, enabled = enabled && !loading, modifier = mod, shape = MaterialTheme.shapes.medium,
            border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.outline),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = TxColors.Ink), contentPadding = pad, content = content,
        )
        else -> Button(
            onClick = onClick, enabled = enabled && !loading, modifier = mod, shape = MaterialTheme.shapes.medium,
            colors = ButtonDefaults.buttonColors(
                containerColor = when (kind) { BtnKind.PAY -> TxColors.Pay; BtnKind.INFO -> TxColors.Info; else -> brand.primary },
                contentColor = if (kind == BtnKind.PAY || kind == BtnKind.INFO) Color.White else brand.onPrimary,
            ), contentPadding = pad, content = content,
        )
    }
}

@Composable
private fun LocalContentColorFor(kind: BtnKind) = when (kind) { BtnKind.DANGER -> TxColors.Danger; BtnKind.NEUTRAL -> TxColors.Ink; BtnKind.PAY, BtnKind.INFO -> Color.White; else -> LocalBrand.current.onPrimary }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TxTopBar(title: String, onBack: (() -> Unit)? = null, subtitle: String? = null, actions: @Composable RowScope.() -> Unit = {}) {
    TopAppBar(
        title = {
            Column {
                Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = LocalBrand.current.onPrimaryDark.copy(alpha = 0.9f), maxLines = 1)
            }
        },
        navigationIcon = {
            if (onBack != null) IconButton(onClick = onBack, modifier = Modifier.size(56.dp)) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr(T.back), Modifier.size(28.dp)) }
        },
        actions = actions,
        modifier = Modifier.background(LocalBrand.current.barGradient),
        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, titleContentColor = LocalBrand.current.onPrimaryDark,
            navigationIconContentColor = LocalBrand.current.onPrimaryDark, actionIconContentColor = LocalBrand.current.onPrimaryDark),
    )
}

/** One action of the top bar. */
class BarItem(val text: String, val icon: ImageVector, val onClick: () -> Unit)

/**
 * The top bar's actions. On a wide screen all of them; on a phone the first [inline] and a "More" menu for the rest, so
 * nothing is pushed off the edge of the screen (in Hindi the labels are longer still).
 */
@Composable
fun RowScope.BarActions(items: List<BarItem>, inline: Int = 2) {
    val narrow = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp < 600
    val shown = if (narrow && items.size > inline + 1) items.take(inline) else items
    shown.forEach { BarAction(it.text, it.icon, it.onClick) }
    if (shown.size < items.size) {
        var open by remember { mutableStateOf(false) }
        Box {
            BarAction(tr(L("More", "और")), Icons.Filled.MoreVert) { open = true }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                items.drop(shown.size).forEach { i ->
                    DropdownMenuItem(text = { Text(i.text) }, leadingIcon = { Icon(i.icon, null) }, onClick = { open = false; i.onClick() })
                }
            }
        }
    }
}

/** Icon + text action for the top bar (never icon-only). */
@Composable
fun BarAction(text: String, icon: ImageVector, onClick: () -> Unit) {
    TextButton(onClick = onClick, colors = ButtonDefaults.textButtonColors(contentColor = LocalBrand.current.onPrimaryDark), modifier = Modifier.heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)) {
        Icon(icon, null, Modifier.size(22.dp)); Spacer(Modifier.width(4.dp)); Text(text, style = MaterialTheme.typography.labelMedium, maxLines = 1)
    }
}

@Composable
fun VegMark(isVeg: Boolean, size: Dp = 16.dp) {
    val c = if (isVeg) TxColors.Veg else TxColors.NonVeg
    Box(Modifier.size(size).border(1.6.dp, c, RoundedCornerShape(2.dp)), contentAlignment = Alignment.Center) {
        if (isVeg) Box(Modifier.size(size * 0.5f).clip(CircleShape).background(c))
        else Text("▲", color = c, style = MaterialTheme.typography.labelSmall.copy(fontSize = (size.value * 0.55f).sp, lineHeight = (size.value * 0.6f).sp))
    }
}

@Composable
fun MoneyText(paise: Long, modifier: Modifier = Modifier, style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyLarge, color: Color = Color.Unspecified, bold: Boolean = false) {
    Text(Money.format(paise), modifier, style = style.copy(fontFeatureSettings = "tnum", fontWeight = if (bold) FontWeight.Bold else style.fontWeight), color = color)
}

/** Soft slate-tinted shadow used by every card, so surfaces lift off the paper background (neutral: it never follows the brand colour). */
fun Modifier.softShadow(shape: androidx.compose.ui.graphics.Shape, elevation: Dp = 6.dp): Modifier =
    this.shadow(elevation, shape, clip = false, ambientColor = TxColors.Ink.copy(alpha = 0.10f), spotColor = TxColors.Ink.copy(alpha = 0.16f))

/** The standard premium card: white, 16 dp corners, hairline border, soft shadow. */
@Composable
fun TxCard(modifier: Modifier = Modifier, padding: Dp = 16.dp, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val shape = MaterialTheme.shapes.large
    Surface(
        modifier = modifier.softShadow(shape).let { if (onClick != null) it.clip(shape).clickable(onClick = onClick) else it },
        color = TxColors.Surface, shape = shape, border = BorderStroke(1.dp, TxColors.Line),
    ) {
        Column(Modifier.padding(padding), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
fun SectionCard(modifier: Modifier = Modifier, title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    TxCard(modifier.fillMaxWidth()) {
        if (title != null) SectionHeader(title)
        content()
    }
}

/** Card heading with an optional muted subtitle and a trailing slot (chip, toggle, link). */
@Composable
fun SectionHeader(title: String, sub: String? = null, trailing: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = TxColors.Ink)
            if (!sub.isNullOrBlank()) Text(sub, style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
        }
        if (trailing != null) trailing()
    }
}

/**
 * Dashboard KPI tile: small caps label, a big tabular figure, and a footnote. [badge] is a short chip
 * (e.g. "+12.4%") whose colours the caller picks; [accent] tints the tile for attention states.
 */
@Composable
fun KpiTile(
    label: String, value: String, modifier: Modifier = Modifier, foot: String? = null,
    badge: String? = null, badgeFg: Color = TxColors.Pay, badgeBg: Color = TxColors.PaySoft,
    accent: Color? = null, onClick: (() -> Unit)? = null,
) {
    val shape = MaterialTheme.shapes.large
    Surface(
        modifier = modifier.softShadow(shape, 4.dp).let { if (onClick != null) it.clip(shape).clickable(onClick = onClick) else it },
        color = if (accent != null) accent.copy(alpha = 0.06f).compositeOver(TxColors.Surface) else TxColors.Surface,
        shape = shape, border = BorderStroke(1.dp, accent?.copy(alpha = 0.45f) ?: TxColors.Line),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label.uppercase(), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.8.sp), color = accent ?: TxColors.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (badge != null) StatusPill(badge, badgeFg, badgeBg)
            }
            Text(value, style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"), color = TxColors.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!foot.isNullOrBlank()) Text(foot, style = MaterialTheme.typography.bodySmall, color = TxColors.Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
fun TxField(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    keyboard: KeyboardType = KeyboardType.Text,
    error: String? = null,
    singleLine: Boolean = true,
    enabled: Boolean = true,
    maxLen: Int = 200,
    placeholder: String? = null,
) {
    OutlinedTextField(
        value = value,
        onValueChange = { if (it.length <= maxLen) onChange(it) },
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it) } },
        modifier = modifier.fillMaxWidth(),
        singleLine = singleLine,
        enabled = enabled,
        isError = error != null,
        supportingText = error?.let { { Text(it, color = TxColors.Danger) } },
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        textStyle = MaterialTheme.typography.bodyLarge,
        shape = MaterialTheme.shapes.medium,
    )
}

/** Rupee entry. Holds raw text; caller parses with Money.parse. */
@Composable
fun MoneyField(value: String, onChange: (String) -> Unit, label: String, modifier: Modifier = Modifier, error: String? = null) {
    TxField(value, { s -> if (s.isEmpty() || Regex("^\\d{0,9}(\\.\\d{0,2})?$").matches(s)) onChange(s) }, "$label (₹)", modifier, KeyboardType.Decimal, error, maxLen = 12)
}

@Composable
fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit, sub: String? = null, enabled: Boolean = true) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(MaterialTheme.shapes.medium).clickable(enabled = enabled) { onChange(!checked) }.padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
        }
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled, colors = SwitchDefaults.colors(checkedTrackColor = TxColors.Pay))
    }
}

/** Large-touch single choice (radio-like chips). */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun <T> ChoiceRow(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit, modifier: Modifier = Modifier) {
    androidx.compose.foundation.layout.FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (v, label) ->
            val sel = v == selected
            val brand = LocalBrand.current
            Surface(
                onClick = { onSelect(v) },
                shape = MaterialTheme.shapes.medium,
                color = if (sel) brand.primarySoft else TxColors.Surface,
                border = BorderStroke(if (sel) 2.dp else 1.dp, if (sel) brand.primaryText else TxColors.Line),
                modifier = Modifier.heightIn(min = 52.dp),
            ) {
                Box(Modifier.padding(horizontal = 18.dp, vertical = 12.dp), contentAlignment = Alignment.Center) {
                    Text(label, style = MaterialTheme.typography.titleSmall, color = if (sel) brand.primaryDark else TxColors.Ink)
                }
            }
        }
    }
}

@Composable
fun <T> Dropdown(label: String, options: List<Pair<T, String>>, selected: T?, onSelect: (T) -> Unit, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    Box(modifier.fillMaxWidth()) {
        OutlinedButton(
            onClick = { open = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp), shape = MaterialTheme.shapes.medium,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline), colors = ButtonDefaults.outlinedButtonColors(contentColor = TxColors.Ink),
        ) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodySmall, color = TxColors.Muted)
                Text(options.firstOrNull { it.first == selected }?.second ?: "—", style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(Icons.Default.ArrowDropDown, null)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (v, l) -> DropdownMenuItem(text = { Text(l, style = MaterialTheme.typography.bodyLarge) }, onClick = { onSelect(v); open = false }, modifier = Modifier.heightIn(min = 52.dp)) }
        }
    }
}

@Composable
fun EmptyState(text: String, modifier: Modifier = Modifier, icon: ImageVector? = null, action: (@Composable () -> Unit)? = null) {
    Column(modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        if (icon != null) Icon(icon, null, Modifier.size(64.dp), tint = TxColors.Muted)
        Spacer(Modifier.height(12.dp))
        Text(text, style = MaterialTheme.typography.titleMedium, color = TxColors.Muted, textAlign = TextAlign.Center)
        if (action != null) { Spacer(Modifier.height(16.dp)); action() }
    }
}

@Composable
fun ConfirmDialog(title: String, message: String, confirmText: String, onConfirm: () -> Unit, onDismiss: () -> Unit, danger: Boolean = false) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = { Text(message, style = MaterialTheme.typography.bodyLarge) },
        confirmButton = { BigButton(confirmText, { onConfirm() }, kind = if (danger) BtnKind.DANGER else BtnKind.PAY, height = 52.dp) },
        dismissButton = { BigButton(tr(T.no), onDismiss, kind = BtnKind.NEUTRAL, height = 52.dp) },
    )
}

/** Asks for a reason, with quick one-tap reasons for low-literacy users. */
@Composable
fun ReasonDialog(title: String, quick: List<String>, confirmText: String, onConfirm: (String) -> Unit, onDismiss: () -> Unit, extra: (@Composable ColumnScope.() -> Unit)? = null) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                extra?.invoke(this)
                ChoiceRow(quick.map { it to it }, text, { text = it })
                TxField(text, { text = it }, tr(T.reason), maxLen = 120)
            }
        },
        confirmButton = { BigButton(confirmText, { onConfirm(text.trim()) }, kind = BtnKind.DANGER, enabled = text.isNotBlank(), height = 52.dp) },
        dismissButton = { BigButton(tr(T.close), onDismiss, kind = BtnKind.NEUTRAL, height = 52.dp) },
    )
}

@Composable
fun InfoRow(label: String, value: String, bold: Boolean = false, color: Color = Color.Unspecified) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = if (bold) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge, color = if (color == Color.Unspecified) TxColors.Ink else color)
        Text(value, style = (if (bold) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge).copy(fontFeatureSettings = "tnum"), color = color)
    }
}

@Composable
fun Divider() = HorizontalDivider(color = TxColors.Line)

@Composable
fun StatusPill(text: String, fg: Color, bg: Color) {
    Box(Modifier.clip(RoundedCornerShape(50)).background(bg).padding(horizontal = 10.dp, vertical = 4.dp)) {
        Text(text, color = fg, style = MaterialTheme.typography.labelMedium)
    }
}

/** Card-like list row with a big touch target. */
@Composable
fun ListRow(title: String, sub: String? = null, modifier: Modifier = Modifier, trailing: (@Composable () -> Unit)? = null, leading: (@Composable () -> Unit)? = null, onClick: (() -> Unit)? = null) {
    Surface(
        modifier = modifier.fillMaxWidth().heightIn(min = 64.dp).softShadow(MaterialTheme.shapes.medium, 2.dp).let { if (onClick != null) it.clip(MaterialTheme.shapes.medium).clickable(onClick = onClick) else it },
        color = TxColors.Surface, shape = MaterialTheme.shapes.medium, border = BorderStroke(1.dp, TxColors.Line),
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (leading != null) { leading(); Spacer(Modifier.width(12.dp)) }
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (!sub.isNullOrBlank()) Text(sub, style = MaterialTheme.typography.bodyMedium, color = TxColors.Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (trailing != null) { Spacer(Modifier.width(8.dp)); trailing() }
        }
    }
}

/** Max-width centered column for forms on tablets. */
@Composable
fun FormColumn(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 760.dp).fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            content = content,
        )
    }
}
