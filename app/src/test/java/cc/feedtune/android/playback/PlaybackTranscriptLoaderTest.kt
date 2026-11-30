package cc.feedtune.android.playback

import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.PlaybackMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PlaybackTranscriptLoaderTest {
    private val feed = Feed("feed", "https://example.com/rss", "节目")
    private val episode = Episode("one", feed.id, "guid", "单集", "https://example.com/audio.mp3")

    @Test fun automaticallyLoadsPodcastWithoutOpeningTranscriptPanelAndIgnoresProgressTicks() = runTest {
        val requests = mutableListOf<String>()
        val loader = PlaybackTranscriptLoader(backgroundScope) { requests += it }
        loader.update(episode, feed, "session")
        runCurrent()
        loader.update(episode.copy(positionMs = 25_000, favorite = true), feed, "session")
        runCurrent()
        assertEquals(listOf("one"), requests)
    }

    @Test fun loginAfterPlaybackStartsLoadsAndMusicOrAudiobookNeverLoads() = runTest {
        var count = 0
        val loader = PlaybackTranscriptLoader(backgroundScope) { count++ }
        loader.update(episode, feed, null)
        runCurrent()
        assertEquals(0, count)
        loader.update(episode, feed, "account")
        runCurrent()
        assertEquals(1, count)
        for (mode in listOf(PlaybackMode.MUSIC, PlaybackMode.AUDIOBOOK)) {
            loader.update(episode, feed.copy(mode = mode), "account")
            runCurrent()
        }
        assertEquals(1, count)
    }

    @Test fun failedAutomaticRequestIsNotRepeatedByProgressAndCanLoadNextSelectionOrSession() = runTest {
        val requests = mutableListOf<String>()
        val loader = PlaybackTranscriptLoader(backgroundScope) { requests += it; throw IOException("offline") }
        loader.update(episode, feed, "first")
        runCurrent()
        loader.update(episode.copy(positionMs = 1_000), feed, "first")
        runCurrent()
        assertEquals(1, requests.size)
        loader.update(episode, feed, "second")
        runCurrent()
        loader.update(episode.copy(id = "two"), feed, "second")
        runCurrent()
        assertEquals(listOf("one", "one", "two"), requests)
    }

    @Test fun episodeSwitchAndLogoutCancelPendingRequests() = runTest {
        val cancelled = mutableListOf<String>()
        val loader = PlaybackTranscriptLoader(backgroundScope) { id ->
            try { awaitCancellation() }
            catch (error: CancellationException) { cancelled += id; throw error }
        }
        loader.update(episode, feed, "session")
        runCurrent()
        loader.update(episode.copy(id = "two"), feed, "session")
        runCurrent()
        loader.update(episode.copy(id = "two"), feed, null)
        runCurrent()
        assertEquals(listOf("one", "two"), cancelled)
    }
}
