package cc.feedtune.android.playback

import kotlin.math.abs

/** Renderer-thread sink observations, projected to one monotonic instant for both decks.
 * A Player position can be masked by a seek or held at its last maximum while the sink
 * settles. Neither that value nor STATE_READY proves that the new audio is advancing.
 */
internal class DeckOutputClock {
    private data class Sample(val positionUs: Long, val atUs: Long, val speed: Float)
    private var sample: Sample? = null
    private var steadySinceUs = 0L

    @Synchronized fun reset() { sample = null; steadySinceUs = 0L }

    @Synchronized fun observe(positionUs: Long, atUs: Long, speed: Float) {
        if (positionUs < 0 || !speed.isFinite() || speed <= 0) { reset(); return }
        val previous = sample
        val deltaUs = previous?.let { atUs - it.atUs } ?: 0L
        // A sink may be polled twice in one renderer iteration. Re-reading the
        // same frame is not new clock evidence and must not restart settling.
        if(previous!=null && positionUs==previous.positionUs && deltaUs in 0..MAX_AGE_US) return
        val residualUs = previous?.let { positionUs - it.positionUs - (deltaUs * it.speed).toLong() } ?: 0L
        // Discontinuities, stopped output, and large clock jumps need a new settling window.
        if (previous == null || deltaUs <= 0 || deltaUs > MAX_AGE_US || previous.speed != speed ||
            positionUs <= previous.positionUs || abs(residualUs) > MAX_STEP_ERROR_US) steadySinceUs = atUs
        sample = Sample(positionUs, atUs, speed)
    }

    @Synchronized fun positionUs(atUs: Long): Long? {
        val current = sample ?: return null
        val ageUs = atUs - current.atUs
        if (ageUs !in 0..MAX_AGE_US || current.atUs - steadySinceUs < SETTLE_US) return null
        return current.positionUs + (ageUs * current.speed).toLong()
    }

    companion object {
        private const val MAX_AGE_US = 50_000L
        private const val SETTLE_US = 200_000L
        private const val MAX_STEP_ERROR_US = 20_000L

        /** Estimate seek-to-output latency only after the replacement sink clock is advancing. */
        fun seekLatencyMs(startedUs: Long, targetMs: Long, positionUs: Long, atUs: Long, speed: Float): Long =
            ((atUs - startedUs - (positionUs - targetMs * 1000) / speed) / 1000).toLong().coerceIn(0, 500)
    }
}
