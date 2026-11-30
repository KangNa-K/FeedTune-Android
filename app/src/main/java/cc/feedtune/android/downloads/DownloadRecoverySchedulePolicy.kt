package cc.feedtune.android.downloads

import androidx.work.WorkInfo

internal data class RecoveryWorkSnapshot(
    val state: WorkInfo.State,
    val constraintsMatch: Boolean,
)

internal enum class RecoveryScheduleDecision { COALESCE, REPLACE }

internal fun recoveryScheduleDecision(
    active: List<RecoveryWorkSnapshot>,
    forceReplace: Boolean,
): RecoveryScheduleDecision {
    if (forceReplace) return RecoveryScheduleDecision.REPLACE
    if (active.size != 1) return RecoveryScheduleDecision.REPLACE

    val only = active.single()
    return if (only.constraintsMatch &&
        (only.state == WorkInfo.State.ENQUEUED || only.state == WorkInfo.State.BLOCKED)
    ) RecoveryScheduleDecision.COALESCE else RecoveryScheduleDecision.REPLACE
}
