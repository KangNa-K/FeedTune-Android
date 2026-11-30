package cc.feedtune.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaylistOrderTest {
    private val saved = listOf("chapter-10", "chapter-2", "chapter-1")

    @Test fun draftMovesPreserveUserOrderWithoutSortingChapterTitles() {
        val draft = PlaylistOrderDraft(saved).move("chapter-1", "chapter-10")
        assertEquals(listOf("chapter-1", "chapter-10", "chapter-2"), draft.commitAgainst(saved))
        // Preview movement never mutates the saved source. Cancelling simply discards the draft.
        assertEquals(listOf("chapter-10", "chapter-2", "chapter-1"), saved)
    }

    @Test fun staleDraftCannotOverwriteANewerOrderOrReintroduceRemovedMembers() {
        val draft = PlaylistOrderDraft(saved).move("chapter-1", "chapter-10")
        assertNull(draft.commitAgainst(saved.reversed()))
        assertNull(draft.commitAgainst(saved.dropLast(1)))
        assertNull(draft.commitAgainst(saved + "new-chapter"))
        assertNull(draft.commitAgainst(emptyList()))
    }

    @Test fun missingDragTargetsAndNoMovementAreNoOps() {
        val draft = PlaylistOrderDraft(saved)
        assertEquals(draft, draft.move("deleted", "chapter-1"))
        assertEquals(draft, draft.move("chapter-1", "deleted"))
        assertEquals(saved, draft.move("chapter-2", "chapter-2").commitAgainst(saved))
    }

    @Test fun selectionCannotMixFeedAndEpisodeMembersEvenWhenOriginalOrderIsUnchanged() {
        val episodes = PlaylistOrderDraft(saved, saved + "another-episode")
        assertNull(episodes.commitAgainst(saved, listOf("new-feed")))
        val feeds = PlaylistOrderDraft(listOf("book"), listOf("book", "another-book"))
        assertNull(feeds.commitAgainst(listOf("book"), listOf("chapter")))
        assertEquals(listOf("book", "another-book"), feeds.commitAgainst(listOf("book")))
    }

    @Test fun unavailableMembersSurviveSelectionEditsUntilExplicitlyRemoved() {
        val original = listOf("unavailable", "chapter")
        val added = PlaylistOrderDraft(original, original + "new-chapter")
        assertEquals(listOf("unavailable", "chapter", "new-chapter"), added.commitAgainst(original))
        val explicitlyRemoved = added.copy(ids = added.ids - "unavailable")
        assertEquals(listOf("chapter", "new-chapter"), explicitlyRemoved.commitAgainst(original))
        assertEquals(listOf("unavailable", "chapter"), original)
    }
}
