package cc.feedtune.android.ui

import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.ListeningRecord
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.settings.LibraryLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfiguredHomeTest {
    private fun episode(id: String, publishedAt: Long = 0, positionMs: Long = 0, played: Boolean = false, favorite: Boolean = false,
        dismissedAt: Long? = null) =
        Episode(id, "feed", id, id, "https://example.com/$id.mp3", publishedAt = publishedAt,
            positionMs = positionMs, played = played, favorite = favorite, newEpisodesDismissedAt = dismissedAt)

    @Test fun sectionOrderingHonorsHiddenSectionsDeduplicatesAndIgnoresFutureUnknownKeys() {
        val layout = LibraryLayout(
            sections = listOf("favorites", "future-section", "continue", "favorites", "playlists"),
            hiddenSections = setOf("continue", "statistics"),
        )
        assertEquals(listOf("favorites", "playlists", "updates", "pending"), configuredHomeSections(layout))
    }

    @Test fun allSectionsCanBeHiddenWithoutRestoringDefaults() {
        val defaults = LibraryLayout()
        assertTrue(configuredHomeSections(defaults.copy(hiddenSections = defaults.sections.toSet())).isEmpty())
    }

    @Test fun continueUsesLatestListeningRecordAndExcludesCompletedAndUnstartedEpisodes() {
        val episodes = listOf(episode("older", positionMs = 20), episode("recent", positionMs = 10),
            episode("completed", positionMs = 90, played = true), episode("new"))
        val records = listOf(
            ListeningRecord(episodeId = "recent", mode = PlaybackMode.PODCAST, startedAt = 3, listenedMs = 1),
            ListeningRecord(episodeId = "older", mode = PlaybackMode.PODCAST, startedAt = 2, listenedMs = 1),
            ListeningRecord(episodeId = "recent", mode = PlaybackMode.PODCAST, startedAt = 1, listenedMs = 1),
        )
        assertEquals(listOf("recent", "older"), configuredHomeEpisodes("continue", episodes, records).map { it.id })
    }

    @Test fun pendingKeepsCurrentAndManualOrderWithoutMissingDuplicateOrOtherModeIds() {
        val episodes = listOf(episode("current"), episode("first"), episode("second"), episode("previous"))
        val queue = listOf("second", "other-mode", "missing", "first", "second")
        assertEquals(listOf("current", "second", "first"),
            configuredHomeEpisodes("pending", episodes, emptyList(), "current", queue).map { it.id })
    }

    @Test fun queueStartsAtBeginningWhenCurrentItemIsFromAnotherSource() {
        assertEquals(listOf("second", "first"), configuredHomeEpisodes("pending", listOf(episode("first"), episode("second")),
            emptyList(), "other-mode", listOf("second", "first")).map { it.id })
    }

    @Test fun unplayedFilterPreservesUpdateChronologyAndDoesNotMutateEpisodes() {
        val episodes = listOf(episode("older", publishedAt = 1), episode("played", publishedAt = 3, played = true), episode("new", publishedAt = 2))
        assertEquals(listOf("new", "older"), configuredHomeEpisodes("updates", episodes, emptyList(), filter = HomeEpisodeFilter.UNPLAYED).map { it.id })
        assertEquals(listOf("older", "played", "new"), episodes.map { it.id })
    }

    @Test fun offlineFilterUsesVerifiedAvailabilityAndKeepsQueueOrder() {
        val episodes = listOf(episode("first"), episode("stream"), episode("second"))
        assertEquals(listOf("second", "first"), configuredHomeEpisodes("pending", episodes, emptyList(),
            manualQueueIds = listOf("second", "stream", "first"), filter = HomeEpisodeFilter.OFFLINE, offlineIds = setOf("first", "second")).map { it.id })
    }

    @Test fun configuredPendingIncludesUnfinishedItemsWithoutAutomaticChannelContinuation() {
        val episodes = listOf(episode("current"), episode("auto-next"), episode("progress", positionMs = 10))
        assertEquals(listOf("current", "progress"), configuredHomeEpisodes("pending", episodes, emptyList(), "current").map { it.id })
    }

    @Test fun favoritesFilterCannotIntroduceNonFavorites() {
        val episodes = listOf(episode("ordinary", favorite = false), episode("favorite", favorite = true),
            episode("played-favorite", favorite = true, played = true))
        assertEquals(listOf("favorite"), configuredHomeEpisodes("favorites", episodes, emptyList(), filter = HomeEpisodeFilter.UNPLAYED).map { it.id })
    }

    @Test fun defaultAndConfiguredUpdatesExcludePlayedAndDismissedEpisodes() {
        val episodes = listOf(episode("new", 3), episode("cleared", 4, dismissedAt = 9),
            episode("played", 5, played = true), episode("in-progress", 1, positionMs = 100))
        assertEquals(listOf("new", "in-progress"), updateEpisodes(episodes).map { it.id })
        assertEquals(updateEpisodes(episodes), configuredHomeEpisodes("updates", episodes, emptyList()))
    }

    @Test fun dismissedAndAllFiltersKeepPlayedContentOutAndMaintainChronologicalOrder() {
        val episodes = listOf(episode("old-clear", 1, dismissedAt = 4), episode("new", 3),
            episode("new-clear", 2, dismissedAt = 8), episode("played-clear", 4, played = true, dismissedAt = 8))
        assertEquals(listOf("new-clear", "old-clear"), updateEpisodes(episodes, UpdatesFilter.DISMISSED).map { it.id })
        assertEquals(listOf("new", "new-clear", "old-clear"), updateEpisodes(episodes, UpdatesFilter.ALL).map { it.id })
    }

    @Test fun clearingAndRestoringStatusLeavesProgressAndFavoriteIntact() {
        val original = episode("progress", positionMs = 120, favorite = true)
        val dismissed = original.copy(newEpisodesDismissedAt = 20)
        assertTrue(updateEpisodes(listOf(dismissed)).isEmpty())
        assertEquals(listOf(dismissed), updateEpisodes(listOf(dismissed), UpdatesFilter.DISMISSED))
        assertEquals(listOf(original), updateEpisodes(listOf(dismissed.copy(newEpisodesDismissedAt = null))))
        assertEquals(120L, dismissed.positionMs)
        assertTrue(dismissed.favorite)
    }

    @Test fun offlineHomeFilterCannotReintroduceClearedOrPlayedNewContent() {
        val episodes = listOf(episode("offline"), episode("stream"), episode("cleared", dismissedAt = 1), episode("played", played = true))
        assertEquals(listOf("offline"), configuredHomeEpisodes("updates", episodes, emptyList(),
            filter = HomeEpisodeFilter.OFFLINE, offlineIds = setOf("offline", "cleared", "played")).map { it.id })
    }

    @Test fun updateOrderBreaksEqualDatesByStableIdInEveryStatusFilter() {
        val episodes = listOf(episode("z", 1), episode("a", 1), episode("m", 1, dismissedAt = 3))
        assertEquals(listOf("a", "z"), updateEpisodes(episodes).map { it.id })
        assertEquals(listOf("a", "m", "z"), updateEpisodes(episodes, UpdatesFilter.ALL).map { it.id })
    }
}
