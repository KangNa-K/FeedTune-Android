package cc.feedtune.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class FeedEpisodeCountTest {
    @Test fun thirtyTwoEpisodeChannelKeepsTheSameTotalWhileLoadingTheLastTwo() {
        assertEquals("32 集", feedEpisodeCount(32, 30, true))
        assertEquals("32 集", feedEpisodeCount(32, 32, false))
    }

    @Test fun firstPageShowsOnlyTheSourceTotal() {
        assertEquals(
            "128 集",
            feedEpisodeCount(sourceEpisodeCount = 128, loadedCount = 30, hasNextPage = true),
        )
    }

    @Test fun aMissingCursorDoesNotHideAKnownIncompleteTotal() {
        assertEquals("128 集", feedEpisodeCount(128, 30, false))
    }

    @Test fun unknownTotalsNeverPresentTheFirstPageAsTheWholeChannel() {
        assertEquals("集数待更新", feedEpisodeCount(null, 30, true))
        assertEquals("集数待更新", feedEpisodeCount(-1, 30, true))
        assertEquals("集数待更新", feedEpisodeCount(null, 0, true))
    }

    @Test fun completeFeedsAndStaleSourceTotalsKeepAllLoadedEpisodesInTheCount() {
        assertEquals("128 集", feedEpisodeCount(128, 128, false))
        assertEquals("135 集", feedEpisodeCount(128, 135, false))
        assertEquals("30 集", feedEpisodeCount(null, 30, false))
        assertEquals("0 集", feedEpisodeCount(null, 0, false))
    }

    @Test fun aRemainingCursorDoesNotAddLoadingCounts() {
        assertEquals("30 集", feedEpisodeCount(30, 30, true))
        assertEquals("35 集", feedEpisodeCount(30, 35, true))
    }

    @Test fun searchAndFiltersCountMatchesOnlyWithinTheLoadedRange() {
        assertEquals(
            "匹配 4 集",
            feedEpisodeCount(128, 30, true, matchingCount = 4),
        )
        assertEquals(
            "匹配 0 集",
            feedEpisodeCount(null, 30, true, matchingCount = 0),
        )
        assertEquals(
            "匹配 4 集",
            feedEpisodeCount(30, 30, false, matchingCount = 4),
        )
    }
}
