package com.tellex.pos.ui.reports

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import com.tellex.pos.core.L
import com.tellex.pos.core.TimeUtil
import com.tellex.pos.ui.T
import com.tellex.pos.ui.components.BigButton
import com.tellex.pos.ui.components.BtnKind
import com.tellex.pos.ui.tr
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

data class DateRange(val from: Long, val to: Long, val key: String) {
    companion object {
        fun of(a: LocalDate, b: LocalDate, key: String) = DateRange(TimeUtil.startOfDay(a), TimeUtil.endOfDay(b), key)
        fun today() = TimeUtil.today().let { of(it, it, "today") }
        fun yesterday() = TimeUtil.today().minusDays(1).let { of(it, it, "yesterday") }
        fun last7() = TimeUtil.today().let { of(it.minusDays(6), it, "7d") }
        fun thisMonth() = TimeUtil.today().let { of(it.withDayOfMonth(1), it, "month") }
        fun lastMonth() = TimeUtil.today().withDayOfMonth(1).minusMonths(1).let { of(it, it.plusMonths(1).minusDays(1), "lastmonth") }
    }
    fun label() = if (TimeUtil.date(from) == TimeUtil.date(to)) TimeUtil.date(from) else "${TimeUtil.date(from)} – ${TimeUtil.date(to)}"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DateRangePicker(current: DateRange, onChange: (DateRange) -> Unit) {
    var picking by remember { mutableStateOf(0) } // 0 none, 1 from, 2 to
    var tmpFrom by remember { mutableStateOf<LocalDate?>(null) }
    val presets = listOf(DateRange.today() to tr(T.today), DateRange.yesterday() to tr(T.yesterday), DateRange.last7() to tr(T.last7), DateRange.thisMonth() to tr(T.thisMonth), DateRange.lastMonth() to tr(T.lastMonth))
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        presets.forEach { (r, label) ->
            item { BigButton(label, { onChange(r) }, kind = if (current.key == r.key) BtnKind.BRAND else BtnKind.NEUTRAL, height = 48.dp) }
        }
        item { BigButton(if (current.key == "custom") current.label() else tr(L("Pick dates", "तारीख चुनें")), { picking = 1 }, kind = if (current.key == "custom") BtnKind.BRAND else BtnKind.NEUTRAL, height = 48.dp) }
    }
    if (picking != 0) {
        val state = rememberDatePickerState(initialSelectedDateMillis = System.currentTimeMillis(), selectableDates = object : androidx.compose.material3.SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis <= System.currentTimeMillis() + 86_400_000
        })
        DatePickerDialog(
            onDismissRequest = { picking = 0 },
            confirmButton = {
                TextButton(onClick = {
                    val d = state.selectedDateMillis?.let { Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate() } ?: return@TextButton
                    if (picking == 1) { tmpFrom = d; picking = 2 }
                    else { val f = tmpFrom ?: d; onChange(DateRange.of(minOf(f, d), maxOf(f, d), "custom")); picking = 0 }
                }) { Text(if (picking == 1) tr(L("Next: end date", "आगे: आखिरी तारीख")) else tr(T.done)) }
            },
            dismissButton = { TextButton(onClick = { picking = 0 }) { Text(tr(T.cancel)) } },
        ) {
            Text(if (picking == 1) tr(L("Choose START date", "शुरुआती तारीख चुनें")) else tr(L("Choose END date", "आखिरी तारीख चुनें")), modifier = Modifier.padding(16.dp))
            DatePicker(state)
        }
    }
}

