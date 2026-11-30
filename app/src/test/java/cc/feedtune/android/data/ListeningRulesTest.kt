package cc.feedtune.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ListeningRulesTest {
    @Test fun preservesValidHistoricalStartAndMonotonicDuration() {
        assertEquals(900_000L, ListeningRules.startedAt(900_000, 12_345, 1_000_000))
        assertEquals(0L, ListeningRules.startedAt(0, 0, 1_000_000))
    }

    @Test fun adjustsOnlyWallclockStartForMillisecondSkewAndLargeRollback() {
        assertEquals(999_000L, ListeningRules.startedAt(999_001, 1_000, 1_000_000))
        assertEquals(970_000L, ListeningRules.startedAt(4_600_000, 30_000, 1_000_000))
        assertEquals(970_000L, ListeningRules.startedAt(Long.MAX_VALUE, 30_000, 1_000_000))
        assertEquals(0L, ListeningRules.startedAt(1_000_000, 30_000, 0))
        assertEquals(0L, ListeningRules.startedAt(1_000_000, 30_000, Long.MIN_VALUE))
    }

    @Test fun rejectsNegativeStartsDurationsAndOversizeChunksWithoutOverflow() {
        assertThrows(IllegalArgumentException::class.java) { ListeningRules.startedAt(-1, 1_000, 1_000_000) }
        listOf(-1L, Long.MIN_VALUE, 86_400_001L, Long.MAX_VALUE).forEach { duration ->
            assertThrows(IllegalArgumentException::class.java) { ListeningRules.startedAt(900_000, duration, 1_000_000) }
        }
        assertEquals(13_600_000L, ListeningRules.startedAt(100_000_000, 86_400_000, 100_000_000))
    }
}
