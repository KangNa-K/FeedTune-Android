package cc.feedtune.android.playback

import cc.feedtune.android.core.*

/** Main-thread service state. Only the physical player's natural completion calls completed(). */
internal class SleepTimerPolicy {
    private val timers = mutableMapOf<PlaybackMode, SleepTimerState>()
    private val monotonicDeadlines = mutableMapOf<PlaybackMode, Long>()
    fun state(mode: PlaybackMode) = timers[mode] ?: SleepTimerState()
    fun snapshot(): Map<PlaybackMode, SleepTimerState> = timers.toMap()

    fun select(mode: PlaybackMode, selection: SleepTimerSelection, now: Long, elapsed: Long) {
        monotonicDeadlines.remove(mode)
        val value = when (selection.kind) {
            SleepTimerKind.OFF -> SleepTimerState()
            SleepTimerKind.DURATION -> if (selection.minutes <= 0) SleepTimerState() else {
                val duration = selection.minutes.coerceAtMost(180) * 60_000L
                monotonicDeadlines[mode] = elapsed + duration
                SleepTimerState(SleepTimerKind.DURATION, now + duration)
            }
            SleepTimerKind.END_CURRENT -> SleepTimerState(SleepTimerKind.END_CURRENT, remainingEpisodes = 1)
            SleepTimerKind.AFTER_EPISODES -> if (selection.episodes <= 0) SleepTimerState() else
                SleepTimerState(SleepTimerKind.AFTER_EPISODES, remainingEpisodes = selection.episodes.coerceAtMost(100))
        }
        if (value.kind == SleepTimerKind.OFF) timers.remove(mode) else timers[mode] = value
    }

    fun restore(values: Map<PlaybackMode, SleepTimerState>, now: Long, elapsed: Long) {
        timers.clear(); monotonicDeadlines.clear()
        values.forEach { (mode, value) ->
            if (value.kind == SleepTimerKind.DURATION) {
                val remaining = (value.endAt ?: 0) - now
                if (remaining > 0) {
                    timers[mode] = value
                    monotonicDeadlines[mode] = elapsed + remaining.coerceAtMost(180 * 60_000L)
                }
            } else if (value.countsEpisodes && value.remainingEpisodes in 1..100) timers[mode] = value
        }
    }

    /** Expired inactive-mode timers clear without pausing a different mode. */
    fun tick(activeMode: PlaybackMode, elapsed: Long, now: Long? = null): Boolean {
        // Keep the displayed/persisted wall deadline aligned after a clock change,
        // while execution continues to use the monotonic clock in this process.
        if (now != null) monotonicDeadlines.forEach { (mode, deadline) ->
            val timer = timers[mode] ?: return@forEach
            val adjusted = now + (deadline - elapsed).coerceAtLeast(0)
            if (kotlin.math.abs((timer.endAt ?: adjusted) - adjusted) > 2000)
                timers[mode] = timer.copy(endAt = adjusted)
        }
        val expired = monotonicDeadlines.filterValues { elapsed >= it }.keys.toList()
        expired.forEach { timers.remove(it); monotonicDeadlines.remove(it) }
        return activeMode in expired
    }

    fun completed(mode: PlaybackMode): Boolean {
        val value = state(mode)
        if (!value.countsEpisodes) return false
        if (value.remainingEpisodes <= 1) {
            timers.remove(mode)
            return true
        }
        timers[mode] = value.copy(remainingEpisodes = value.remainingEpisodes - 1)
        return false
    }
}
