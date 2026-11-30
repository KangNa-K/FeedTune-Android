package cc.feedtune.android.playback

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class AudioPolicyTest {
    @Test fun equalPowerForEveryPhaseAndDuration() {
        for (seconds in 1..12) for (ms in 0..seconds*1000 step 7) {
            val (a,b)=AudioPolicy.equalPower(ms.toFloat()/(seconds*1000))
            assertEquals(1f,a*a+b*b,.00001f)
        }
        assertEquals(1f,AudioPolicy.equalPower(-1f).first,0f)
        assertEquals(1f,AudioPolicy.equalPower(2f).second,0f)
    }
    @Test fun measuredGainRaisesQuietAndLowersLoudWithConservativePeakBound() {
        assertTrue(AudioPolicy.normalization(-30f,.02f)!!>1f)
        assertTrue(AudioPolicy.normalization(-8f,.8f)!!<1f)
        for (level in -59..5) for (peak in listOf(.001f,.05f,.5f,1f,2f,8f)) {
            val gain=AudioPolicy.normalization(level.toFloat(),peak)!!
            assertTrue(peak*gain*sqrt(2f)<=AudioPolicy.CEILING+.00001f)
        }
    }
    @Test fun missingSilentOrNonfiniteMeasurementsCannotActivateNormalization() {
        for (level in listOf(Float.NaN,Float.POSITIVE_INFINITY,-70f,-61f,6f)) assertNull(AudioPolicy.normalization(level,.5f))
        for (peak in listOf(0f,-1f,Float.NaN,Float.POSITIVE_INFINITY,9f)) assertNull(AudioPolicy.normalization(-16f,peak))
        assertNull(AudioPolicy.replayGain(31f,.5f))
    }
    @Test fun overlapWorstCaseSumIsPeakBoundedEvenForCorrelatedFullScaleTracks() {
        for (i in 0..1000) {
            val (a,b)=AudioPolicy.equalPower(i/1000f)
            for (pa in listOf(.1f,AudioPolicy.CEILING,1f)) for (pb in listOf(.1f,AudioPolicy.CEILING,1f)) {
                val h=AudioPolicy.overlapHeadroom(a,b,pa,pb)
                assertTrue(h*(a*pa+b*pb)<=AudioPolicy.CEILING+.00001f)
            }
        }
    }
    @Test fun lateSeeksAndShortTracksNeverScheduleSubsecondFades() {
        assertNull(TransitionPlan.fixed(180000,180000,179000,12000,"test"))
        assertNull(TransitionPlan.fixed(2400,180000,0,6000,"test"))
        val p=TransitionPlan.fixed(9000,180000,0,12000,"test")!!
        assertEquals(3000L,p.durationMs)
        assertEquals(9000L,p.outMs+p.durationMs)
    }
    @Test fun exactAutomationRetainsFastBassSwapAndEntrancePoints() {
        val bass=AutomationCurve(doubleArrayOf(0.0,1.0,.94,1.0,1.0,0.0))
        assertEquals(1f,bass.at(.94),0f)
        assertEquals(.5f,bass.at(.97),.00001f)
        assertEquals(0f,bass.at(1.0),0f)
        val entrance=AutomationCurve(doubleArrayOf(0.0,0.0,.03,1.0))
        assertEquals(.5f,entrance.at(.015),.00001f)
        assertEquals(1f,entrance.at(.03),0f)
    }
    @Test fun clockCorrectionTargetsTheOutgoingClockIncludingIncomingOffsetAndDelay() {
        val p=TransitionPlan(outMs=8000,inMs=2000,durationMs=16000,switchMs=8000,
            status="BeatMix",inDelayMs=480,onBeat=true)
        val outgoing=10000L
        val target=p.incomingPositionAt(outgoing)
        assertEquals(3520L,target)
        // Both a late and an early incoming clock must land at the same target.
        for(incoming in listOf(3300L,3700L)) {
            val drift=(outgoing-p.outMs)-(incoming-p.inMs+p.inDelayMs)
            assertEquals(target,incoming+drift)
        }
        assertEquals(outgoing-p.outMs,target-p.inMs+p.inDelayMs)
    }
}
