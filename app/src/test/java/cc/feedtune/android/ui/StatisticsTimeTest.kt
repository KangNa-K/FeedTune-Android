package cc.feedtune.android.ui

import cc.feedtune.android.core.ListeningRecord
import cc.feedtune.android.core.PlaybackMode
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class StatisticsTimeTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")
    private fun record(start: Long, duration: Long) = ListeningRecord(
        episodeId = "actual-listening", mode = PlaybackMode.PODCAST, startedAt = start, listenedMs = duration,
    )

    @Test fun midnightSplitsOneRealListeningRecordAcrossAdjacentDaysWithoutDoubleCounting() {
        val day = LocalDate.of(2026, 11, 27)
        val midnight = statisticsDayStart(day, shanghai)
        val rows = listOf(record(midnight - 30_000, 90_000))
        val yesterday = listeningTimeInRange(rows, statisticsDayStart(day.minusDays(1), shanghai), midnight)
        val today = listeningTimeInRange(rows, midnight, statisticsDayStart(day.plusDays(1), shanghai))
        assertEquals(30_000L, yesterday)
        assertEquals(60_000L, today)
        assertEquals(90_000L, yesterday + today)
    }

    @Test fun mondayIsLocalWeekBoundaryAndOnlyOverlappingTimeCounts() {
        val monday = statisticsDayStart(LocalDate.of(2026, 11, 23), shanghai)
        val friday = Instant.parse("2026-11-27T04:00:00Z").toEpochMilli()
        assertEquals(monday, statisticsWeekStart(friday, shanghai))
        assertEquals(monday, statisticsWeekStart(monday, shanghai))
        val records = listOf(record(monday - 120_000, 180_000), record(monday + 120_000, 45_000))
        assertEquals(105_000L, listeningTimeInRange(records, statisticsWeekStart(friday, shanghai), friday))
        assertEquals(120_000L, listeningTimeInRange(records, monday - 7 * 86_400_000L, monday))
    }

    @Test fun partialRecordsAreClippedAtNowAndExactBoundaryRecordsDoNotLeak() {
        val records = listOf(record(1_000, 3_000), record(4_000, 500), record(0, 1_000))
        assertEquals(2_000L, listeningTimeInRange(records, 2_000, 4_000))
        assertEquals(500L, listeningTimeInRange(records, 4_000, 4_500))
        assertEquals(0L, listeningTimeInRange(records, 4_500, 8_000))
        assertEquals(0L, listeningTimeInRange(records, 2_000, 2_000))
        assertEquals(0L, listeningTimeInRange(records, 4_000, 2_000))
    }

    @Test fun invalidRecordsAreIgnoredAndLargeTotalsSaturateWithoutOverflow() {
        assertEquals(0L, listeningTimeInRange(listOf(record(-1, 20), record(0, -1), record(0, 0)), 0, 100))
        val huge = record(1, Long.MAX_VALUE)
        assertEquals(Long.MAX_VALUE - 1, listeningTimeInRange(listOf(huge), 0, Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, listeningTimeInRange(listOf(huge, huge), 0, Long.MAX_VALUE))
    }

    @Test fun daylightSavingDaysUseCalendarBoundariesRatherThanFixedTwentyFourHours() {
        val zone = ZoneId.of("America/New_York")
        val spring = LocalDate.of(2026, 3, 8)
        val autumn = LocalDate.of(2026, 11, 1)
        val shortStart = statisticsDayStart(spring, zone)
        val shortEnd = statisticsDayStart(spring.plusDays(1), zone)
        val longStart = statisticsDayStart(autumn, zone)
        val longEnd = statisticsDayStart(autumn.plusDays(1), zone)
        assertEquals(23 * 3_600_000L, shortEnd - shortStart)
        assertEquals(25 * 3_600_000L, longEnd - longStart)
        assertEquals(23 * 3_600_000L, listeningTimeInRange(listOf(record(shortStart, 24 * 3_600_000L)), shortStart, shortEnd))
    }
}
