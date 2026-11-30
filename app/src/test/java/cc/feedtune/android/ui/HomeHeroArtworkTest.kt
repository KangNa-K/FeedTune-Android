package cc.feedtune.android.ui

import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeHeroArtworkTest {
    private val feedA = Feed("feed-a", "https://example.com/a", "频道 A", artworkUrl = "https://example.com/a-cover")
    private val feedB = Feed("feed-b", "https://example.com/b", "频道 B", artworkUrl = "https://example.com/b-cover")

    @Test fun continuingCardUsesDistinctChannelCoversFromItsPendingEpisodes() {
        val first = episode("episode-1", feedA.id, "episode-cover-1")
        val second = episode("episode-2", feedA.id, "episode-cover-2")
        val third = episode("episode-3", feedB.id, "episode-cover-3")
        val unrelatedFallback = episode("recent", "other-feed", "recent-cover")

        val covers = homeHeroArtwork(
            continuingEpisodes = listOf(first, second, third),
            fallbackEpisodes = listOf(unrelatedFallback),
            feeds = listOf(feedA, feedB).associateBy { it.id },
        )

        assertEquals(
            listOf(
                HomeHeroArtwork(feedA.artworkUrl, first.title),
                HomeHeroArtwork(feedB.artworkUrl, third.title),
            ),
            covers,
        )
    }

    @Test fun emptyContinuingListKeepsExistingEpisodeCoverFallback() {
        val episode = episode("recent", feedA.id, "episode-cover")

        val covers = homeHeroArtwork(emptyList(), listOf(episode), mapOf(feedA.id to feedA))

        assertEquals(listOf(HomeHeroArtwork("episode-cover", episode.title)), covers)
    }

    private fun episode(id: String, feedId: String, artwork: String) = Episode(
        id = id,
        feedId = feedId,
        guid = id,
        title = "节目 $id",
        audioUrl = "https://example.com/$id.mp3",
        artworkUrl = artwork,
    )
}
