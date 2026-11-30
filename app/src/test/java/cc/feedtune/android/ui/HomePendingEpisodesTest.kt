package cc.feedtune.android.ui

import cc.feedtune.android.core.Episode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomePendingEpisodesTest {
    private fun episode(id: String, played: Boolean = false) =
        Episode(id, "feed", id, id, "https://example.com/$id.mp3", played = played)

    @Test fun automaticChannelContinuationDoesNotBecomePending() {
        val episodes = listOf(episode("current"), episode("auto-next"), episode("auto-last"))
        assertEquals(listOf("current"), homePendingEpisodes(episodes, emptyList(), "current", emptyList()).map { it.id })
    }

    @Test fun currentManualAndProgressItemsKeepTheirOrderAndAreDeduplicated() {
        val episodes = listOf(episode("current"), episode("manual"), episode("recent"), episode("older"))
        val progress = listOf(episodes[2], episodes[1], episodes[0], episodes[3])
        assertEquals(listOf("current", "manual", "recent", "older"),
            homePendingEpisodes(episodes, progress, "current", listOf("manual", "manual")).map { it.id })
    }

    @Test fun missingAndOtherModeIdsCannotEnterTheModeScopedShelf() {
        val episodes = listOf(episode("manual"))
        assertEquals(episodes, homePendingEpisodes(episodes, emptyList(), "other-mode", listOf("missing", "manual", "other-mode")))
    }

    @Test fun anEmptyShelfDoesNotFallBackToNewChannelEpisodes() {
        assertTrue(homePendingEpisodes(listOf(episode("new")), emptyList(), null, emptyList()).isEmpty())
    }

    @Test fun explicitlyRequeuedCompletedItemsRemainButCompletedCurrentIsExcluded() {
        val episodes = listOf(episode("completed-current", played = true), episode("requeued", played = true))
        assertEquals(listOf("requeued"), homePendingEpisodes(episodes, emptyList(), "completed-current", listOf("requeued")).map { it.id })
    }

    @Test fun progressOrderIsPreservedWithoutAnActivePlayer() {
        val episodes = listOf(episode("older"), episode("recent"))
        assertEquals(listOf("recent", "older"), homePendingEpisodes(episodes, episodes.reversed(), null, emptyList()).map { it.id })
    }
}
