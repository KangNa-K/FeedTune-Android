package cc.feedtune.android.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QueuePolicyTest {
    @Test fun selectingSecondManualItemFromPendingSuffixSeeksTheExistingQueue() {
        val queue = listOf("A", "M1", "M2", "C")
        val index = QueuePolicy.existingSelectionIndex("M2", queue.drop(1), queue, 0)
        assertEquals(2, index)
        assertEquals(listOf("M2", "C"), queue.drop(requireNotNull(index)))
    }
    @Test fun fullQueueSelectionStillSeeksExistingItem() {
        val queue = listOf("A", "M1", "M2", "C")
        assertEquals(2, QueuePolicy.existingSelectionIndex("M2", queue, queue, 0))
    }
    @Test fun differentSourcesStillUseTheManualMergePolicy() {
        val queue = listOf("A", "M1", "M2", "C")
        for (source in listOf(listOf("M2", "M1", "C"), listOf("M2", "C"), listOf("M1", "M2", "new"))) {
            assertNull(QueuePolicy.existingSelectionIndex("M2", source, queue, 0))
        }
        assertNull(QueuePolicy.existingSelectionIndex("new", queue.drop(1), queue, 0))
        assertNull(QueuePolicy.existingSelectionIndex("M2", queue.drop(1), queue, 1))
    }
    @Test fun insertsManualItemsAfterSelectedAndPreservesVisibleSourceOrder() {
        assertEquals(listOf("first", "selected", "manual", "last"),
            QueuePolicy.build("selected", listOf("first", "selected", "last"), listOf("manual")))
    }
    @Test fun scopesIdentityAndRemovesOnlyExactDuplicates() {
        assertEquals(listOf("feedA/shared", "feedB/shared", "tail"),
            QueuePolicy.build("feedA/shared", listOf("feedA/shared", "tail"), listOf("feedB/shared", "feedB/shared")))
    }
    @Test fun selectedOutsideSourceRemainsPlayable() {
        assertEquals(listOf("selected", "manual", "tail"),
            QueuePolicy.build("selected", listOf("tail"), listOf("manual", "selected")))
    }
    @Test fun manualEntryIsNotDuplicatedInContinuation() {
        assertEquals(listOf("selected", "manual", "last"),
            QueuePolicy.build("selected", listOf("manual", "selected", "last"), listOf("manual")))
    }
}
