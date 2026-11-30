package cc.feedtune.android.settings

import cc.feedtune.android.core.Feed
import org.junit.Assert.assertEquals
import org.junit.Test

class LibraryLayoutOrderingTest {
    private fun feed(id: String, title: String = id, refreshedAt: Long = 0) = Feed(
        id, "https://example.com/$id", title, refreshedAt = refreshedAt,
    )

    @Test fun manualOrderingKeepsKnownPositionsAndAppendsNewSubscriptionsByTitle() {
        val feeds = listOf(feed("new-z", "Zulu"), feed("second"), feed("new-a", "Alpha"), feed("first"))
        val result = orderedFeeds(feeds, LibraryLayout(feedSort = "manual", feedOrder = listOf("deleted", "first", "second")))
        assertEquals(listOf("first", "second", "new-a", "new-z"), result.map { it.id })
        assertEquals(listOf("new-z", "second", "new-a", "first"), feeds.map { it.id })
    }

    @Test fun recentOrderUsesStableIdentityWhenRefreshTimesTie() {
        val feeds = listOf(feed("older", refreshedAt = 1), feed("z", refreshedAt = 5), feed("a", refreshedAt = 5))
        assertEquals(listOf("a", "z", "older"), orderedFeeds(feeds, LibraryLayout(feedSort = "recent")).map { it.id })
    }

    @Test fun titleSortIsCaseInsensitiveAndStableForEqualTitles() {
        val feeds = listOf(feed("z", "alpha"), feed("last", "Beta"), feed("a", "ALPHA"))
        assertEquals(listOf("a", "z", "last"), orderedFeeds(feeds, LibraryLayout()).map { it.id })
    }

    @Test fun changingGridAndHomePreferencesDoesNotChangeSubscriptionOrder() {
        val feeds = listOf(feed("a"), feed("b"))
        val layout = LibraryLayout(feedSort = "manual", feedOrder = listOf("b", "a"))
        assertEquals(
            orderedFeeds(feeds, layout),
            orderedFeeds(feeds, layout.copy(columns = 3, customizedHome = true, hiddenEntries = setOf("organization"))),
        )
    }
}
