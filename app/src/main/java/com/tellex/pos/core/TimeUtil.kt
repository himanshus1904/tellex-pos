package com.tellex.pos.core

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object TimeUtil {
    private val zone: ZoneId get() = ZoneId.systemDefault()
    private val dateFmt = DateTimeFormatter.ofPattern("dd-MM-yyyy", Locale.ENGLISH)
    private val timeFmt = DateTimeFormatter.ofPattern("hh:mm a", Locale.ENGLISH)
    private val dateTimeFmt = DateTimeFormatter.ofPattern("dd-MM-yyyy hh:mm a", Locale.ENGLISH)
    private val fileFmt = DateTimeFormatter.ofPattern("yyyyMMdd_HHmm", Locale.ENGLISH)

    fun now(): Long = System.currentTimeMillis()
    fun toLocal(ms: Long): LocalDateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), zone)
    fun date(ms: Long): String = toLocal(ms).format(dateFmt)
    fun time(ms: Long): String = toLocal(ms).format(timeFmt)
    fun dateTime(ms: Long): String = toLocal(ms).format(dateTimeFmt)
    fun fileStamp(ms: Long = now()): String = toLocal(ms).format(fileFmt)

    fun startOfDay(d: LocalDate): Long = d.atStartOfDay(zone).toInstant().toEpochMilli()
    fun endOfDay(d: LocalDate): Long = d.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1
    fun today(): LocalDate = LocalDate.now(zone)
    fun localDate(ms: Long): LocalDate = toLocal(ms).toLocalDate()

    /** Indian financial year label, April–March. 15-May-2026 -> "2026-27"; 10-Feb-2027 -> "2026-27". */
    fun financialYear(ms: Long): String = financialYear(localDate(ms))
    fun financialYear(d: LocalDate): String {
        val start = if (d.monthValue >= 4) d.year else d.year - 1
        return "$start-${((start + 1) % 100).toString().padStart(2, '0')}"
    }

    // ---- explicit time zone (the cloud serves outlets in their own zone; the device uses its own clock zone above)
    val INDIA: ZoneId = ZoneId.of("Asia/Kolkata")
    // the cloud formats in each outlet's own time zone, never the server's
    fun date(ms: Long, zone: ZoneId): String = Instant.ofEpochMilli(ms).atZone(zone).format(dateFmt)
    fun time(ms: Long, zone: ZoneId): String = Instant.ofEpochMilli(ms).atZone(zone).format(timeFmt)
    fun dateTime(ms: Long, zone: ZoneId): String = Instant.ofEpochMilli(ms).atZone(zone).format(dateTimeFmt)
    fun zoneOf(id: String?): ZoneId = runCatching { ZoneId.of(id.orEmpty()) }.getOrDefault(INDIA)
    fun localDate(ms: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
    fun financialYear(ms: Long, zone: ZoneId): String = financialYear(localDate(ms, zone))
    fun startOfDay(d: LocalDate, zone: ZoneId): Long = d.atStartOfDay(zone).toInstant().toEpochMilli()
    fun endOfDay(d: LocalDate, zone: ZoneId): Long = d.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1

    fun minutesSince(ms: Long): Long = ((now() - ms) / 60000).coerceAtLeast(0)
}
