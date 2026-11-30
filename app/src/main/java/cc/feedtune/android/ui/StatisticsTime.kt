package cc.feedtune.android.ui

import cc.feedtune.android.core.ListeningRecord
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale

internal fun statisticsDayStart(date: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Long =
    date.atStartOfDay(zone).toInstant().toEpochMilli()

internal fun statisticsLocalDate(time: Long, zone: ZoneId = ZoneId.systemDefault()): LocalDate =
    Instant.ofEpochMilli(time).atZone(zone).toLocalDate()

internal fun statisticsWeekStart(now: Long, zone: ZoneId = ZoneId.systemDefault()): Long =
    statisticsDayStart(statisticsLocalDate(now, zone).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)), zone)

internal fun statisticsDateLabel(now: Long): String = DateTimeFormatter.ofPattern("M月d日 · EEEE", Locale.SIMPLIFIED_CHINESE)
    .format(statisticsLocalDate(now))

/** Half-open wall-clock intervals split real listening at calendar boundaries, without counting seeking or pauses. */
internal fun listeningTimeInRange(records: List<ListeningRecord>, start: Long, end: Long): Long =
    records.fold(0L) { total, record ->
        val duration = recordTimeInRange(record, start, end)
        total + duration.coerceAtMost(Long.MAX_VALUE - total)
    }

internal fun recordTimeInRange(record: ListeningRecord, start: Long, end: Long): Long {
    if (record.listenedMs <= 0 || record.startedAt < 0 || end <= start) return 0
    val recordEnd = record.startedAt + record.listenedMs.coerceAtMost(Long.MAX_VALUE - record.startedAt)
    val overlapStart = maxOf(record.startedAt, start)
    val overlapEnd = minOf(recordEnd, end)
    return if (overlapEnd > overlapStart) overlapEnd - overlapStart else 0
}

internal fun listeningDuration(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    val minutes = seconds / 60
    return when {
        minutes >= 60 -> "${minutes / 60} 小时 ${minutes % 60} 分"
        minutes > 0 -> "$minutes 分钟"
        seconds > 0 -> "$seconds 秒"
        else -> "0 分钟"
    }
}

internal fun statisticsRangeStart(range: String, today: LocalDate, date: LocalDate = today): Long = when (range) {
    "今天" -> statisticsDayStart(today)
    "本周" -> statisticsDayStart(today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)))
    "本月" -> statisticsDayStart(today.withDayOfMonth(1))
    "今年" -> statisticsDayStart(today.withDayOfYear(1))
    "指定日期" -> statisticsDayStart(date)
    else -> 0L
}
