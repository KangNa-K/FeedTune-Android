package cc.feedtune.android.playback

/** Media time policy shared by preparation and the running two-deck controller. */
internal object TransitionTiming {
    // Leave time for PCM already queued to the outgoing AudioTrack. A newly armed
    // processor cannot retroactively change those samples.
    const val ARM_LEAD_MS = 400L
    const val PREPARE_LEAD_MS = 1500L
    const val MAX_PHASE_CATCHUP_MS = 250L

    fun minimumRemaining(plan: TransitionPlan): Long = if(plan.style==2)250 else 1000
    fun hasRoom(plan: TransitionPlan,position: Long): Boolean =
        plan.outMs+plan.durationMs-position>=minimumRemaining(plan)
    fun canArm(plan: TransitionPlan,renderedPosition: Long): Boolean =
        plan.outMs-renderedPosition>=ARM_LEAD_MS
    fun canCatchUp(plan: TransitionPlan,position: Long): Boolean =
        position-plan.outMs<=minOf(MAX_PHASE_CATCHUP_MS,plan.durationMs/8)
    fun replanPosition(position: Long,renderedPosition: Long): Long =
        maxOf(position,renderedPosition)+PREPARE_LEAD_MS-ARM_LEAD_MS

    // Both deck positions are media clocks. Predict the extra media time consumed
    // while a seek is executed; the next observation measures that estimate again.
    fun correctionTarget(plan: TransitionPlan,outgoing: Long,seekLatencyMs: Long,speed: Float): Long =
        plan.incomingPositionAt(outgoing+(seekLatencyMs.coerceIn(0,500)*speed).toLong())
}
