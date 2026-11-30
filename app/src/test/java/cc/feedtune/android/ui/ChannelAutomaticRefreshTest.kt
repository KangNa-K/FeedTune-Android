package cc.feedtune.android.ui

import androidx.compose.material3.SnackbarHostState
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.ImportResult
import cc.feedtune.android.core.LibraryRepository
import cc.feedtune.android.core.LibrarySnapshot
import cc.feedtune.android.core.PlaybackMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ChannelAutomaticRefreshTest {
    private val channel = Feed("channel", "https://space.bilibili.com/123456", "频道", sourceEpisodeCount = 100)

    @Test fun enteringStaleChannelsRefreshesOnceAndFreshChannelsStayLocal() = runTest {
        val repository = FakeRepository()
        var clock = 2_000_000L
        val controller = LibraryUiController(repository, backgroundScope, SnackbarHostState()) { clock }
        controller.refreshIfNeeded(channel.copy(refreshedAt = clock - 10_000))
        runCurrent()
        assertEquals(0, repository.refreshes)
        controller.refreshIfNeeded(channel.copy(refreshedAt = clock - 15 * 60_000))
        controller.refreshIfNeeded(channel)
        runCurrent()
        assertEquals(1, repository.refreshes)
        assertTrue(controller.refreshingIds.isEmpty())
        clock += 60_000
        controller.refreshIfNeeded(channel)
        runCurrent()
        assertEquals(1, repository.refreshes)
    }

    @Test fun missingCountsRefreshEvenRecentImportsAndBothPlatformsAreSupported() = runTest {
        val repository = FakeRepository()
        val clock = 2_000_000L
        val controller = LibraryUiController(repository, backgroundScope, SnackbarHostState()) { clock }
        controller.refreshIfNeeded(channel.copy(sourceEpisodeCount = null, refreshedAt = clock))
        runCurrent()
        controller.refreshIfNeeded(channel.copy(id = "xyz", sourceUrl = "https://www.xiaoyuzhoufm.com/podcast/5e2839ca418a84a0462431b7"))
        runCurrent()
        controller.refreshIfNeeded(channel.copy(id = "short", sourceUrl = "https://b23.tv/share"))
        runCurrent()
        assertEquals(3, repository.refreshes)
    }

    @Test fun failedRefreshIsThrottledButManualRetryAndLaterAutomaticRetryRemainAvailable() = runTest {
        val repository = FakeRepository().apply { failure = IOException("offline") }
        var clock = 2_000_000L
        val snackbar = SnackbarHostState()
        val controller = LibraryUiController(repository, backgroundScope, snackbar) { clock }
        controller.refreshIfNeeded(channel)
        runCurrent()
        assertEquals(1, repository.refreshes)
        assertTrue(controller.refreshingIds.isEmpty())
        assertNotNull(snackbar.currentSnackbarData)
        controller.refreshIfNeeded(channel)
        runCurrent()
        assertEquals(1, repository.refreshes)
        repository.failure = null
        controller.refresh(channel)
        runCurrent()
        assertEquals(2, repository.refreshes)
        clock += 5 * 60_000
        controller.refreshIfNeeded(channel)
        runCurrent()
        assertEquals(3, repository.refreshes)
    }

    @Test fun inFlightRefreshIsSharedAndOtherSourcesNeverAutoRefresh() = runTest {
        val repository = FakeRepository().apply { release = CompletableDeferred() }
        val controller = LibraryUiController(repository, backgroundScope, SnackbarHostState()) { 2_000_000L }
        controller.refreshIfNeeded(channel)
        controller.refreshIfNeeded(channel)
        controller.refresh(channel)
        controller.refreshIfNeeded(channel.copy(id = "rss", sourceUrl = "https://publisher.example/feed.xml"))
        controller.refreshIfNeeded(channel.copy(id = "video", sourceUrl = "https://www.bilibili.com/video/BV1xx411c7mD"))
        runCurrent()
        assertEquals(1, repository.refreshes)
        assertEquals(setOf(channel.id), controller.refreshingIds)
        repository.release!!.complete(Unit)
        runCurrent()
        assertTrue(controller.refreshingIds.isEmpty())
    }

    private class FakeRepository : LibraryRepository {
        override val library = MutableStateFlow(LibrarySnapshot())
        var refreshes = 0
        var failure: IOException? = null
        var release: CompletableDeferred<Unit>? = null
        override suspend fun refreshFeed(feedId: String) {
            refreshes++
            release?.await()
            failure?.let { throw it }
        }
        override suspend fun importFeed(url: String, mode: PlaybackMode): ImportResult = error("unexpected import")
        override suspend fun deleteFeed(feedId: String) = Unit
        override suspend fun setFavorite(episodeId: String, favorite: Boolean) = Unit
        override suspend fun setPlayed(episodeId: String, played: Boolean) = Unit
        override suspend fun saveProgress(episodeId: String, positionMs: Long, durationMs: Long) = Unit
        override suspend fun setDownloadedFile(episodeId: String, path: String?) = Unit
    }
}
