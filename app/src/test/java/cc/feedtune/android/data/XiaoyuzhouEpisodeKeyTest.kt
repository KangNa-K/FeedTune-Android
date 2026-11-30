package cc.feedtune.android.data

import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import org.junit.Assert.*
import org.junit.Test

class XiaoyuzhouEpisodeKeyTest {
    private val feed = Feed("show", "https://www.xiaoyuzhoufm.com/podcast/5e2839ca418a84a0462431b7", "节目")
    private val saved = Episode("local", feed.id, "6b03ca2b77e5b18a33315ae2", "同一集",
        "https://media.xyzcdn.net/show/opaque.m4a", publishedAt = 1_000, durationSeconds = 4265.0)
    private val incoming = ParsedEpisode("xmly_track_1034845624", saved.title,
        "https://audio.xmcdn.com/different.m4a", publishedAt = saved.publishedAt, durationSeconds = saved.durationSeconds)

    @Test fun uniqueCompleteMetadataMatchesRehostedAudioWithinTheNativeChannel() {
        assertEquals(mapOf(incoming.guid to saved.id), xiaoyuzhouEpisodeAliases(feed, listOf(saved), listOf(incoming)))
    }

    @Test fun ordinaryRssAndIncompleteMetadataNeverInferAnAlias() {
        assertTrue(xiaoyuzhouEpisodeAliases(feed.copy(sourceUrl = "https://example.com/rss"), listOf(saved), listOf(incoming)).isEmpty())
        for (entry in listOf(incoming.copy(title = ""), incoming.copy(publishedAt = 0), incoming.copy(durationSeconds = 0.0),
                incoming.copy(durationSeconds = Double.NaN))) {
            assertTrue(xiaoyuzhouEpisodeAliases(feed, listOf(saved), listOf(entry)).isEmpty())
        }
    }

    @Test fun repeatedTitlesDifferentDatesOrDurationsAndConflictingNativeIdsRemainSeparate() {
        for (entry in listOf(incoming.copy(publishedAt = saved.publishedAt + 3_600_001), incoming.copy(durationSeconds = 4267.0),
                incoming.copy(guid = "6afaaf7ea4a79edf137a0c2b"),
                incoming.copy(guid = saved.guid, transcriptUrl = "https://www.xiaoyuzhoufm.com/episode/6afaaf7ea4a79edf137a0c2b"))) {
            assertTrue(xiaoyuzhouEpisodeAliases(feed, listOf(saved), listOf(entry)).isEmpty())
        }
    }

    @Test fun independentUploadsAllowBoundedTimeAndOneSecondDurationDifferences() {
        for (entry in listOf(incoming.copy(publishedAt = saved.publishedAt + 1_629_000),
                incoming.copy(durationSeconds = saved.durationSeconds - 1))) {
            assertEquals(mapOf(incoming.guid to saved.id), xiaoyuzhouEpisodeAliases(feed, listOf(saved), listOf(entry)))
        }
    }

    @Test fun ambiguousLocalOrRemoteCandidatesAndUnidentifiedPairsAreNotJoined() {
        assertTrue(xiaoyuzhouEpisodeAliases(feed, listOf(saved, saved.copy(id = "second")), listOf(incoming)).isEmpty())
        assertTrue(xiaoyuzhouEpisodeAliases(feed, listOf(saved), listOf(incoming, incoming.copy(guid = "other"))).isEmpty())
        assertTrue(xiaoyuzhouEpisodeAliases(feed, listOf(saved.copy(guid = "unknown")), listOf(incoming)).isEmpty())
    }
}
