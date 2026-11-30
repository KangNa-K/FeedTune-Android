package cc.feedtune.android.playback

import cc.feedtune.android.data.BilibiliSponsorSegment

/** One explicit replay pass belongs to the current source/pass only. Lookup and
 * normalization stay in the shared data client; the service owns this permission.
 */
internal class SponsorPlaybackPolicy {
    var ranges: List<BilibiliSponsorSegment> = emptyList()
        private set
    private var allowed: BilibiliSponsorSegment? = null
    fun setRanges(value: List<BilibiliSponsorSegment>) {
        ranges = BilibiliSponsorSegment.normalize(value)
        // Refreshing the same source must not interrupt an explicit replay.
        // Source changes first set an empty list; changed/deleted ranges revoke it.
        allowed = allowed?.takeIf { it in ranges }
    }
    fun clearReplay() { allowed = null }
    fun allow(startMs: Long): BilibiliSponsorSegment? = ranges.firstOrNull { it.startMs == startMs }?.also { allowed = it }
    fun skipTarget(position: Long, duration: Long): Long? {
        allowed?.let { if (position !in it.startMs until it.endMs) clearReplay() }
        return BilibiliSponsorSegment.skipTarget(position, duration, ranges, allowed)
    }
}
