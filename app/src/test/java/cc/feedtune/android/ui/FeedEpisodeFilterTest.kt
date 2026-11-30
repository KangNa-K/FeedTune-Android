package cc.feedtune.android.ui

import cc.feedtune.android.core.Episode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedEpisodeFilterTest {
    private val unplayed = episode("unplayed", played = false)
    private val played = episode("played", played = true)

    @Test fun detailPageOffersOnlyPlaybackStatusFilters() {
        assertEquals(listOf("全部", "未播放", "已播放"), feedEpisodeFilters)
    }

    @Test fun playbackFiltersSeparatePlayedEpisodesAndKeepAllAsFallback() {
        assertTrue(feedEpisodeMatchesFilter(unplayed, "全部"))
        assertTrue(feedEpisodeMatchesFilter(played, "全部"))
        assertTrue(feedEpisodeMatchesFilter(unplayed, "未播放"))
        assertFalse(feedEpisodeMatchesFilter(played, "未播放"))
        assertFalse(feedEpisodeMatchesFilter(unplayed, "已播放"))
        assertTrue(feedEpisodeMatchesFilter(played, "已播放"))
    }

    private fun episode(id: String, played: Boolean) = Episode(
        id = id,
        feedId = "feed",
        guid = id,
        title = id,
        audioUrl = "https://example.com/$id.mp3",
        played = played,
    )
}
