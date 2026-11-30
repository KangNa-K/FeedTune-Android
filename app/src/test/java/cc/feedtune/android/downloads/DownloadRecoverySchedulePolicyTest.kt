package cc.feedtune.android.downloads

import androidx.work.WorkInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadRecoverySchedulePolicyTest {
    @Test fun burstsCoalesceIntoTheSingleWaitingRecovery() {
        val waiting = listOf(RecoveryWorkSnapshot(WorkInfo.State.ENQUEUED, constraintsMatch = true))

        repeat(500) {
            assertEquals(RecoveryScheduleDecision.COALESCE, recoveryScheduleDecision(waiting, forceReplace = false))
        }
    }

    @Test fun aNewWakeupReplacesRunningWorkWithoutAppendingASuccessor() {
        val running = listOf(RecoveryWorkSnapshot(WorkInfo.State.RUNNING, constraintsMatch = true))

        assertEquals(RecoveryScheduleDecision.REPLACE, recoveryScheduleDecision(running, forceReplace = false))
    }

    @Test fun staleConstraintsAndLegacyChainsAreCollapsedToOneRequest() {
        val stale = listOf(RecoveryWorkSnapshot(WorkInfo.State.BLOCKED, constraintsMatch = false))
        val legacyChain = listOf(
            RecoveryWorkSnapshot(WorkInfo.State.RUNNING, constraintsMatch = true),
            RecoveryWorkSnapshot(WorkInfo.State.BLOCKED, constraintsMatch = true),
            RecoveryWorkSnapshot(WorkInfo.State.BLOCKED, constraintsMatch = true),
        )

        assertEquals(RecoveryScheduleDecision.REPLACE, recoveryScheduleDecision(stale, forceReplace = false))
        assertEquals(RecoveryScheduleDecision.REPLACE, recoveryScheduleDecision(legacyChain, forceReplace = false))
    }

    @Test fun settingsChangesReplaceEvenWhenOneCompatibleRequestIsWaiting() {
        val waiting = listOf(RecoveryWorkSnapshot(WorkInfo.State.ENQUEUED, constraintsMatch = true))

        assertEquals(RecoveryScheduleDecision.REPLACE, recoveryScheduleDecision(waiting, forceReplace = true))
        assertEquals(RecoveryScheduleDecision.REPLACE, recoveryScheduleDecision(emptyList(), forceReplace = false))
    }
}
