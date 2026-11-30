package cc.feedtune.android.playback

import cc.feedtune.android.data.BilibiliSponsorSegment
import org.junit.Assert.*
import org.junit.Test

class SponsorPlaybackPolicyTest {
    @Test fun explicitReplayAllowsOnePassThenNormalSkippingResumes() {
        val policy = SponsorPlaybackPolicy()
        policy.setRanges(listOf(BilibiliSponsorSegment(1000, 5000), BilibiliSponsorSegment(4000, 6000)))
        assertEquals(6000L, policy.skipTarget(2000, 10_000))
        assertNotNull(policy.allow(1000))
        assertNull(policy.skipTarget(1000, 10_000))
        assertNull(policy.skipTarget(5999, 10_000))
        assertNull(policy.skipTarget(6000, 10_000)) // Pass expires on exit.
        assertEquals(6000L, policy.skipTarget(2000, 10_000))
        assertEquals(4000L, policy.skipTarget(2000, 4000)) // Bounded by EOF.
    }
    @Test fun sourceChangeAndRepeatRevokeFullItemReplayPermission() {
        val policy = SponsorPlaybackPolicy()
        policy.setRanges(listOf(BilibiliSponsorSegment(0, 6000)))
        assertNotNull(policy.allow(0))
        assertNull(policy.skipTarget(0, 6000))
        policy.clearReplay() // Repeat-one starts a new pass of the same source.
        assertEquals(6000L, policy.skipTarget(0, 6000))
        policy.setRanges(emptyList())
        assertNull(policy.allow(0))
        assertNull(policy.skipTarget(0, 6000))
    }
    @Test fun unknownSegmentCannotGrantPermissionAndSeekingOutRevokesIt() {
        val policy = SponsorPlaybackPolicy()
        policy.setRanges(listOf(BilibiliSponsorSegment(1000, 5000)))
        assertNull(policy.allow(2000))
        assertEquals(5000L, policy.skipTarget(2000, 10_000))
        policy.allow(1000)
        assertNull(policy.skipTarget(0, 10_000))
        assertEquals(5000L, policy.skipTarget(1000, 10_000))
    }
    @Test fun refreshingUnchangedRangesPreservesReplayButChangedRangesRevokeIt() {
        val policy = SponsorPlaybackPolicy()
        val range = BilibiliSponsorSegment(1000, 5000)
        policy.setRanges(listOf(range))
        policy.allow(1000)
        policy.setRanges(listOf(range, BilibiliSponsorSegment(6000, 7000)))
        assertNull(policy.skipTarget(2000, 10_000))
        policy.setRanges(listOf(BilibiliSponsorSegment(1000, 5500)))
        assertEquals(5500L, policy.skipTarget(2000, 10_000))
    }
}
