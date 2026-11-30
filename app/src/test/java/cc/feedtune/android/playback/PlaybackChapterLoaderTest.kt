package cc.feedtune.android.playback

import cc.feedtune.android.core.Episode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PlaybackChapterLoaderTest {
    private val episode = Episode("one", "feed", "guid", "节目", "https://example.com/audio.mp3",
        description = "00:00 开场\n00:30 主题", durationSeconds = 60.0)

    @Test fun loadsOnSelectionWithoutOpeningAnyTextOrChapterPanel() = runTest {
        val requests = mutableListOf<Pair<String, Long>>()
        val loader = PlaybackChapterLoader(backgroundScope) { id, duration -> requests += id to duration }
        loader.update(episode, 0)
        runCurrent()
        assertEquals(listOf("one" to 60_000L), requests)
        loader.update(episode.copy(positionMs = 20_000, favorite = true), 60_000)
        runCurrent()
        assertEquals(1, requests.size)
    }

    @Test fun durationBecomesKnownAfterPlaybackAndRefreshesOnlyOnce() = runTest {
        val durations = mutableListOf<Long>()
        val loader = PlaybackChapterLoader(backgroundScope) { _, duration -> durations += duration }
        loader.update(episode.copy(durationSeconds = Double.NaN), 0)
        runCurrent()
        loader.update(episode.copy(durationSeconds = Double.NaN), 90_000)
        runCurrent()
        loader.update(episode.copy(durationSeconds = Double.NaN), 90_000)
        runCurrent()
        assertEquals(listOf(0L, 90_000L), durations)
    }

    @Test fun switchingEpisodesCancelsPendingLookupAndNeverPublishesOldResult() = runTest {
        val cancelled = mutableListOf<String>()
        val started = mutableListOf<String>()
        val loader = PlaybackChapterLoader(backgroundScope) { id, _ ->
            started += id
            try { awaitCancellation() } catch (error: CancellationException) { cancelled += id; throw error }
        }
        loader.update(episode, 0)
        runCurrent()
        loader.update(episode.copy(id = "two"), 0)
        runCurrent()
        assertEquals(listOf("one", "two"), started)
        assertEquals(listOf("one"), cancelled)
        loader.update(null, 0)
        runCurrent()
        assertEquals(listOf("one", "two"), cancelled)
    }

    @Test fun lateLibraryMetadataRefreshAndSourceChangesTriggerFreshLookup() = runTest {
        var count = 0
        val loader = PlaybackChapterLoader(backgroundScope) { _, _ -> count++ }
        loader.update(null, 60_000)
        runCurrent()
        assertEquals(0, count)
        loader.update(episode, 60_000)
        runCurrent()
        loader.update(episode.copy(description = "00:10 修订的时间轴"), 60_000)
        runCurrent()
        loader.update(episode.copy(chaptersUrl = "https://example.com/chapters.json"), 60_000)
        runCurrent()
        assertEquals(3, count)
    }

    @Test fun failedLookupDoesNotKillPlaybackScopeOrPreventNextEpisode() = runTest {
        val requests = mutableListOf<String>()
        val loader = PlaybackChapterLoader(backgroundScope) { id, _ -> requests += id; throw IOException("offline") }
        loader.update(episode, 60_000)
        runCurrent()
        loader.update(episode.copy(id = "two"), 60_000)
        runCurrent()
        assertEquals(listOf("one", "two"), requests)
    }
}
