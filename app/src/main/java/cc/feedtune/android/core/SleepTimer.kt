package cc.feedtune.android.core

enum class SleepTimerKind { OFF, DURATION, END_CURRENT, AFTER_EPISODES }

/** A request, separate from the service's live remaining count/deadline. */
data class SleepTimerSelection(
    val kind: SleepTimerKind = SleepTimerKind.OFF,
    val minutes: Int = 0,
    val episodes: Int = 0,
) {
    companion object {
        val Off = SleepTimerSelection()
        val EndCurrent = SleepTimerSelection(SleepTimerKind.END_CURRENT)
        fun duration(minutes: Int) = SleepTimerSelection(SleepTimerKind.DURATION, minutes = minutes)
        fun afterEpisodes(count: Int) = SleepTimerSelection(SleepTimerKind.AFTER_EPISODES, episodes = count)
    }
}

data class SleepTimerState(
    val kind: SleepTimerKind = SleepTimerKind.OFF,
    val endAt: Long? = null,
    val remainingEpisodes: Int = 0,
) {
    val countsEpisodes get() = kind == SleepTimerKind.END_CURRENT || kind == SleepTimerKind.AFTER_EPISODES
}
