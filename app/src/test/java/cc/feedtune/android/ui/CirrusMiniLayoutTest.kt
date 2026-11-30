package cc.feedtune.android.ui

import org.junit.Assert.*
import org.junit.Test

class CirrusMiniLayoutTest {
    @Test fun dockIsReservedBeforeChoosingAToolbarTier() {
        assertEquals(1, cirrusMiniLayout(880f, true, true, true).tier)
        assertEquals(2, cirrusMiniLayout(904f, true, true, true).tier)
        val compact = cirrusMiniLayout(600f, true, true, true)
        assertEquals(0, compact.tier)
        assertEquals(536f, compact.barWidth, 0f)
        assertEquals(600f, compact.groupWidth, 0f)
    }

    @Test fun hiddenButtonsMakeRoomWithoutOverflowingNarrowWindows() {
        assertEquals(1, cirrusMiniLayout(540f, false, false, true).tier)
        assertEquals(2, cirrusMiniLayout(760f, false, false, false).tier)
        for (width in listOf(0f, 280f, 320f, 393f, 600f, 840f, 1000f, 1600f, 2400f)) {
            val layout = cirrusMiniLayout(width, true, true, true)
            assertTrue("width=$width layout=$layout", layout.groupWidth <= width)
            assertTrue(layout.barWidth >= 0f)
            assertTrue(layout.barWidth <= 1240f)
        }
        assertFalse(cirrusMiniLayout(393f, true, true, true).dock)
        assertEquals(1240f, cirrusMiniLayout(2400f, true, true, true).barWidth, 0f)
    }

    @Test fun playModeCyclesThroughTheSupportedRealQueueModes() {
        var repeatMode = 0
        var shuffle = false
        val seen = mutableListOf<Pair<Int, Boolean>>()
        repeat(4) {
            val next = nextMiniPlaybackMode(repeatMode, shuffle)
            seen += next
            repeatMode = next.first
            shuffle = next.second
        }
        assertEquals(listOf(2 to false, 1 to false, 0 to true, 0 to false), seen)
    }

    @Test fun weeklyDurationKeepsItsLargeLeadingNumberAndRemainingMinutes() {
        assertEquals(listOf(CirrusDurationPart(1, "小时"), CirrusDurationPart(26, "分")), cirrusWeekDurationParts(86 * 60_000L))
        assertEquals(listOf(CirrusDurationPart(59, "分")), cirrusWeekDurationParts(59 * 60_000L))
        assertEquals(listOf(CirrusDurationPart(0, "分")), cirrusWeekDurationParts(-1))
    }
}
