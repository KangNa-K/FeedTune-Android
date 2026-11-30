package cc.feedtune.android.playback

import kotlin.math.*

/** Gains are separate from the session volume; the overlap's worst-case sum is bounded. */
internal object AudioPolicy {
    const val CEILING = 0.89125094f // -1 dBFS
    fun equalPower(progress: Float): Pair<Float, Float> {
        val angle = progress.coerceIn(0f, 1f) * PI / 2
        return cos(angle).toFloat() to sin(angle).toFloat()
    }
    fun normalization(lufs: Float, peak: Float): Float? {
        if (!lufs.isFinite() || lufs <= -60f || lufs > 5f || !peak.isFinite() || peak <= 0f || peak > 8f) return null
        // Sample peaks get 3 dB of intersample headroom. The PCM stage also bounds
        // individual samples. Never claim a measured true peak from a sample peak.
        return min(10f.pow((-16f - lufs) / 20f), CEILING / (peak * sqrt(2f))).coerceIn(.01f, 4f)
    }
    fun replayGain(db: Float, peak: Float): Float? {
        if (!db.isFinite() || db !in -30f..20f || !peak.isFinite() || peak <= 0f || peak > 8f) return null
        return min(10f.pow(db / 20f), CEILING / (peak * sqrt(2f))).coerceIn(.01f, 4f)
    }
    fun overlapHeadroom(out: Float, into: Float, peakOut: Float, peakIn: Float): Float =
        min(1f, CEILING / (out * peakOut + into * peakIn).coerceAtLeast(.0001f))
}

/** Wall-clock listening only. No media-position deltas, speed multiplication, or overlap sum. */
internal class ListeningClock {
    data class Chunk(val id: String, val startedAt: Long, val listenedMs: Long)
    private var id: String? = null
    private var startWall = 0L
    private var lastElapsed = 0L
    private var accumulated = 0L
    private var wasPlaying = false
    fun update(item: String?, playing: Boolean, elapsed: Long, wall: Long): List<Chunk> {
        val chunks = mutableListOf<Chunk>()
        if (wasPlaying) accumulated += (elapsed - lastElapsed).coerceAtLeast(0)
        if (id != item || !playing || accumulated >= 30_000) {
            if (accumulated > 0) id?.let { chunks += Chunk(it, startWall, accumulated) }
            accumulated = 0
            startWall = wall
        }
        if (id != item || !wasPlaying && playing) startWall = wall
        id = item; wasPlaying = playing && item != null; lastElapsed = elapsed
        return chunks
    }
}
