package cc.feedtune.android.playback

import org.junit.Assert.*
import org.junit.Test

class DeckOutputClockTest {
    @Test fun bothRendererSamplesAreProjectedToTheSameInstant() {
        val outgoing=DeckOutputClock()
        val incoming=DeckOutputClock()
        for(t in 0L..300_000L step 10_000L) {
            outgoing.observe(8_000_000+t,t,1f)
            outgoing.observe(8_000_000+t,t+1,1f) // duplicate poll within a renderer iteration
            incoming.observe(500_000+t+4_000,t+4_000,1f)
        }
        val at=310_000L
        assertEquals(8_310_000L,outgoing.positionUs(at)!!)
        assertEquals(810_000L,incoming.positionUs(at)!!)
        assertEquals(0L,(outgoing.positionUs(at)!!-8_000_000)-(incoming.positionUs(at)!!-500_000))
    }

    @Test fun readySeekMaskingAndStalledOutputNeverBecomeAClockMeasurement() {
        val clock=DeckOutputClock()
        for(t in 0L..300_000L step 10_000L)clock.observe(900_000,t,1f)
        assertNull(clock.positionUs(300_000)) // decoder READY at a masked seek target
        for(t in 310_000L..600_000L step 10_000L)clock.observe(900_000+t-300_000,t,1f)
        assertNotNull(clock.positionUs(600_000))
        assertNull(clock.positionUs(660_000)) // renderer stopped updating
        clock.reset()
        assertNull(clock.positionUs(600_000)) // old seek's observation cannot survive flush
    }

    @Test fun timestampJumpMustSettleAgainInsteadOfSpendingAnAlignmentCorrection() {
        val clock=DeckOutputClock()
        for(t in 0L..300_000L step 10_000L)clock.observe(1_000_000+t,t,1f)
        assertNotNull(clock.positionUs(300_000))
        clock.observe(1_100_000,310_000,1f) // incoming AudioTrack corrected a startup timestamp
        assertNull(clock.positionUs(310_000))
        for(t in 320_000L..520_000L step 10_000L)clock.observe(1_100_000+t-310_000,t,1f)
        assertNotNull(clock.positionUs(520_000))
    }

    @Test fun audibleSeekLatencyIncludesOutputStartupAndHonorsPlaybackSpeed() {
        // READY happened at 20 ms, but new audio actually started at 92 ms. Sampling
        // at 400 ms / 1.5x measures that 92 ms rather than treating READY as output.
        assertEquals(92L,DeckOutputClock.seekLatencyMs(1_000_000,2_000,
            2_462_000,1_400_000,1.5f))
        assertEquals(0L,DeckOutputClock.seekLatencyMs(1_000_000,2_000,
            2_800_000,1_400_000,1f))
        assertEquals(500L,DeckOutputClock.seekLatencyMs(1_000_000,2_000,
            2_100_000,2_000_000,1f))
    }

    @Test fun measuredOutputLatencyCorrectsTheLoggedOscillationWithoutChangingTolerance() {
        val plan=TransitionPlan(8_180,500,30_720,15_360,"BeatMix",onBeat=true)
        // Observed -122 ms is an ahead incoming sink, not negative seek latency.
        // A first reset with no prediction exposes the true 92 ms output delay.
        val outgoingAtSeek=8_638L
        val target=TransitionTiming.correctionTarget(plan,outgoingAtSeek,0,1f)
        val sampleTimeUs=400_000L
        val outputPositionUs=target*1000+(400-92)*1000
        val measured=DeckOutputClock.seekLatencyMs(0,target,outputPositionUs,sampleTimeUs,1f)
        assertEquals(92L,measured)
        val nextOut=9_146L
        val nextTarget=TransitionTiming.correctionTarget(plan,nextOut,measured,1f)
        val drift=(nextOut+92-plan.outMs)-(nextTarget-plan.inMs)
        assertTrue("Strict alignment remains +/-15 ms",kotlin.math.abs(drift)<=15)
        assertEquals(0L,drift)
    }
}
