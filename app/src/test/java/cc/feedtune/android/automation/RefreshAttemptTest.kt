package cc.feedtune.android.automation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class RefreshAttemptTest {
    @Test fun handledNetworkFailureClosesAttemptBeforeLaterImportOrPagination() = runBlocking {
        var state = FeedCheckpoint(setOf("old")).preparing(setOf("old"))
        val result = refreshAndCheckpoint(
            refresh = { throw IOException("network") },
            checkpoint = { state = state.committed(setOf("old"), true, true) },
        )
        assertFalse(result.succeeded)
        assertFalse(state.refreshing)
        state = state.preparing(setOf("old", "restored", "older-page"))
            .committed(setOf("old", "restored", "older-page", "fresh"), true, true)
        assertEquals(setOf("fresh"), state.downloadIds)
        assertEquals(setOf("fresh"), state.notificationIds)
    }

    @Test fun handledTimeoutAlsoClosesAttempt() = runBlocking {
        var state = FeedCheckpoint(setOf("old")).preparing(setOf("old"))
        val result = refreshAndCheckpoint(
            refresh = { withTimeout(1) { awaitCancellation() } },
            checkpoint = { state = state.committed(setOf("old"), true, true) },
        )
        assertFalse(result.succeeded)
        assertFalse(state.refreshing)
    }

    @Test fun exceptionAfterRoomCommitStillDispatchesCommittedNewEpisode() = runBlocking {
        var state = FeedCheckpoint(setOf("old")).preparing(setOf("old"))
        var roomIds = setOf("old")
        val result = refreshAndCheckpoint(
            refresh = { roomIds = roomIds + "new"; throw IOException("after commit") },
            checkpoint = { state = state.committed(roomIds, true, true) },
        )
        assertFalse(result.succeeded)
        assertFalse(state.refreshing)
        assertEquals(setOf("new"), state.downloadIds)
        assertEquals(setOf("new"), state.notificationIds)
    }

    @Test fun cancellationPreservesRecoveryBaselineWithoutRunningCheckpoint() = runBlocking {
        val state = FeedCheckpoint(setOf("old")).preparing(setOf("old"))
        var checked = false
        try {
            refreshAndCheckpoint(refresh = { throw CancellationException("worker stopped after commit") },
                checkpoint = { checked = true })
            fail("Cancellation must propagate")
        } catch (_: CancellationException) { }
        assertFalse(checked)
        assertTrue(state.refreshing)
        val recovered = state.preparing(setOf("old", "committed-before-stop"))
            .committed(setOf("old", "committed-before-stop"), true, true)
        assertEquals(setOf("committed-before-stop"), recovered.downloadIds)
    }

    @Test fun parentTimeoutCancelsWorkerWithoutClosingItsCheckpoint() = runBlocking {
        var checked = false
        try {
            withTimeout(1) {
                refreshAndCheckpoint(refresh = { awaitCancellation() }, checkpoint = { checked = true })
            }
            fail("Parent timeout must propagate")
        } catch (_: CancellationException) { }
        assertFalse(checked)
    }

    @Test fun closingFailedAttemptRetainsAlreadyPendingDispatches() = runBlocking {
        var state = FeedCheckpoint(setOf("old"), notificationIds = setOf("old-notice"),
            downloadIds = setOf("old-download")).preparing(setOf("old"))
        refreshAndCheckpoint(refresh = { throw IOException("network") },
            checkpoint = { state = state.committed(setOf("old"), true, true) })
        assertEquals(setOf("old-notice"), state.notificationIds)
        assertEquals(setOf("old-download"), state.downloadIds)
        assertFalse(state.refreshing)
    }

    @Test fun failedReadOrCheckpointPreservesBaselineForNextAttemptEvenIfNetworkFailsAgain() = runBlocking {
        for (failAfterRead in listOf(false, true)) {
            var state = FeedCheckpoint(setOf("old")).preparing(setOf("old"))
            var roomIds = setOf("old")
            try {
                refreshAndCheckpoint(
                    refresh = { roomIds = roomIds + "new" },
                    checkpoint = {
                        if (!failAfterRead) throw IOException("read failed")
                        val ids = roomIds
                        assertEquals(setOf("old", "new"), ids)
                        throw IOException("checkpoint write failed")
                    },
                )
                fail("Read/checkpoint failure must propagate")
            } catch (_: IOException) { }
            assertTrue(state.refreshing)
            state = state.preparing(roomIds)
            refreshAndCheckpoint(refresh = { throw IOException("network still unavailable") },
                checkpoint = { state = state.committed(roomIds, true, true) })
            assertEquals(setOf("new"), state.downloadIds)
            assertEquals(setOf("new"), state.notificationIds)
            assertFalse(state.refreshing)
        }
    }
}
