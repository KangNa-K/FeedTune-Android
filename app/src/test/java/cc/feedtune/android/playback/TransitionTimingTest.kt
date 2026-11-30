package cc.feedtune.android.playback

import org.junit.Assert.*
import org.junit.Test

class TransitionTimingTest {
    @Test fun lateReadyMustScheduleAheadOfRenderedPcmRatherThanFadeMissingAudio() {
        val old=TransitionPlan(14000,0,4000,2000,"crossfade")
        assertFalse(TransitionTiming.canArm(old,13750))
        val position=TransitionTiming.replanPosition(13400,13750)
        // Cirrus adds its 400 ms start margin. Replanning leaves a full 1.5 s
        // for the same standby decoder to finish preparation, beyond rendered PCM.
        val replacement=TransitionPlan.fixed(18000,18000,position,4000,"crossfade")!!
        assertTrue(replacement.outMs>=13750+TransitionTiming.PREPARE_LEAD_MS)
        assertTrue(TransitionTiming.canArm(replacement,13750))
        assertEquals(18000L,replacement.outMs+replacement.durationMs)
    }
    @Test fun shortMainThreadStallCanCatchUpButNeverConsumeTheWholeOverlap() {
        val beat=TransitionPlan(8180,500,30720,15360,"BeatMix",onBeat=true)
        assertTrue(TransitionTiming.canCatchUp(beat,beat.outMs+80))
        assertTrue(TransitionTiming.canCatchUp(beat,beat.outMs+250))
        assertFalse(TransitionTiming.canCatchUp(beat,beat.outMs+900))
        val natural=TransitionPlan(17000,200,500,0,"NaturalEnd",style=2,onBeat=true)
        assertFalse(TransitionTiming.canCatchUp(natural,17100))
        assertFalse(TransitionTiming.hasRoom(natural,17300))
    }
    @Test fun correctionUsesMeasuredSeekExecutionTimeAndPlaybackSpeed() {
        val beat=TransitionPlan(8000,500,30000,15000,"BeatMix",inDelayMs=100,onBeat=true)
        // A seek observed to take 80 wall ms must land 120 media ms ahead at 1.5x.
        val target=TransitionTiming.correctionTarget(beat,10000,80,1.5f)
        assertEquals(2520L,target)
        assertEquals(0L,(10120-beat.outMs)-(target-beat.inMs+beat.inDelayMs))
        assertEquals(beat.incomingPositionAt(10000),TransitionTiming.correctionTarget(beat,10000,-50,1f))
    }
    @Test fun measuredLatencyConvergesWithoutTempoStretching() {
        val beat=TransitionPlan(8000,500,30000,15000,"BeatMix",onBeat=true)
        var latency=0L
        val actualSeekLatency=92L
        // Start with a 64 ms late incoming AudioTrack. The next observation
        // includes seek execution time; estimating the residual converges to 0.
        var drift=64L
        for(attempt in 0..2) {
            if(kotlin.math.abs(drift)<=15)break
            latency=(latency+drift).coerceIn(0,500)
            val outgoing=10000L+attempt*600
            val target=TransitionTiming.correctionTarget(beat,outgoing,latency,1f)
            drift=(outgoing+actualSeekLatency-beat.outMs)-(target-beat.inMs)
        }
        assertTrue(kotlin.math.abs(drift)<=15)
        assertEquals(actualSeekLatency,latency)
    }
}
