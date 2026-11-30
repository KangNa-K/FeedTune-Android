package cc.feedtune.android.playback

import cc.feedtune.android.core.*
import org.junit.Assert.*
import org.junit.Test

class SleepTimerPolicyTest {
    private val podcast = PlaybackMode.PODCAST
    @Test fun repeatOneCountsNaturalPassesAndStopsExactlyOnLastPass() {
        val timers = SleepTimerPolicy()
        val gate = EpisodeCompletionGate()
        timers.select(podcast, SleepTimerSelection.afterEpisodes(2), 1000, 100)
        assertTrue(gate.naturalEnd())
        assertFalse(timers.completed(podcast))
        assertFalse(gate.naturalEnd()) // Duplicate end-of-item / ENDED callback.
        assertEquals(1, timers.state(podcast).remainingEpisodes)
        gate.nextPass() // Repeat-one: same media ID and index, new playback pass.
        assertTrue(gate.naturalEnd())
        assertTrue(timers.completed(podcast))
        assertEquals(SleepTimerKind.OFF, timers.state(podcast).kind)
    }
    @Test fun manualSkipsAndSeekingToEndNeverConsumeAnEpisode() {
        val timers = SleepTimerPolicy()
        val gate = EpisodeCompletionGate()
        timers.select(podcast, SleepTimerSelection.EndCurrent, 0, 0)
        gate.nextPass() // User skips to another item: no natural-end call.
        gate.manualSeek(10_000, 10_000)
        assertFalse(gate.naturalEnd())
        gate.nextPass() // Automatic handoff caused by that seek also doesn't count.
        assertEquals(1, timers.state(podcast).remainingEpisodes)
        gate.manualSeek(5_000, 10_000) // Seek in the middle, then actually finish.
        assertTrue(gate.naturalEnd())
        assertTrue(timers.completed(podcast))
    }
    @Test fun seekingBackFromEndRearmsNaturalCompletion() {
        val gate = EpisodeCompletionGate()
        gate.manualSeek(10_000, 10_000)
        assertFalse(gate.naturalEnd())
        gate.manualSeek(0, 10_000)
        assertTrue(gate.naturalEnd())
    }
    @Test fun durationUsesMonotonicClockAndExpiresWhilePaused() {
        val timers = SleepTimerPolicy()
        timers.select(podcast, SleepTimerSelection.duration(1), 1_000_000, 5_000)
        assertEquals(1_060_000L, timers.state(podcast).endAt)
        assertFalse(timers.tick(podcast, 64_999))
        assertTrue(timers.tick(podcast, 65_000))
        assertFalse(timers.tick(podcast, 65_001))
    }
    @Test fun inactiveModeExpiryDoesNotStopOtherModeOrConsumeItsCounter() {
        val timers = SleepTimerPolicy()
        timers.select(podcast, SleepTimerSelection.duration(1), 0, 0)
        timers.select(PlaybackMode.MUSIC, SleepTimerSelection.afterEpisodes(3), 0, 0)
        assertFalse(timers.tick(PlaybackMode.MUSIC, 60_000))
        assertEquals(SleepTimerKind.OFF, timers.state(podcast).kind)
        assertEquals(3, timers.state(PlaybackMode.MUSIC).remainingEpisodes)
    }
    @Test fun changingWallClockUpdatesCountdownWithoutChangingStopTime() {
        val timers = SleepTimerPolicy()
        timers.select(podcast, SleepTimerSelection.duration(1), 1_000_000, 5_000)
        assertFalse(timers.tick(podcast, 10_000, 2_000_000))
        assertEquals(2_055_000L, timers.state(podcast).endAt)
        assertFalse(timers.tick(podcast, 64_999, 2_054_999))
        assertTrue(timers.tick(podcast, 65_000, 2_055_000))
    }
    @Test fun restoreRetainsDeadlineAndCountButDiscardsExpiredAndInvalidTimers() {
        val timers = SleepTimerPolicy()
        timers.restore(mapOf(
            podcast to SleepTimerState(SleepTimerKind.DURATION, 80_000),
            PlaybackMode.MUSIC to SleepTimerState(SleepTimerKind.AFTER_EPISODES, remainingEpisodes = 2),
            PlaybackMode.AUDIOBOOK to SleepTimerState(SleepTimerKind.DURATION, 10_000),
        ), now = 50_000, elapsed = 1_000)
        assertEquals(2, timers.state(PlaybackMode.MUSIC).remainingEpisodes)
        assertEquals(SleepTimerKind.OFF, timers.state(PlaybackMode.AUDIOBOOK).kind)
        assertFalse(timers.tick(podcast, 30_999))
        assertTrue(timers.tick(podcast, 31_000))
    }
    @Test fun offAndInvalidSelectionsClearPreviousTimerAndLongValuesAreBounded() {
        val timers = SleepTimerPolicy()
        timers.select(podcast, SleepTimerSelection.duration(Int.MAX_VALUE), 0, 0)
        assertEquals(180 * 60_000L, timers.state(podcast).endAt)
        timers.select(podcast, SleepTimerSelection.afterEpisodes(Int.MAX_VALUE), 0, 0)
        assertEquals(100, timers.state(podcast).remainingEpisodes)
        timers.select(podcast, SleepTimerSelection.afterEpisodes(0), 0, 0)
        assertEquals(SleepTimerKind.OFF, timers.state(podcast).kind)
        assertFalse(timers.tick(podcast, Long.MAX_VALUE))
    }
}
