package cc.feedtune.android.playback

import androidx.media3.common.Player

/** Keep a measured duration attached to its episode, including while the next source buffers. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlaybackProgressListener(
    private val save: (episodeId: String, positionMs: Long, durationMs: Long, manualSeek: Boolean) -> Unit,
) : Player.Listener {
    private var measuredEpisodeId: String? = null
    private var measuredDurationMs = 0L

    override fun onEvents(player: Player, events: Player.Events) {
        val id = player.currentMediaItem?.mediaId
        if (id != measuredEpisodeId) {
            measuredEpisodeId = id
            measuredDurationMs = 0
        }
        if (player.duration > 0) measuredDurationMs = player.duration
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        val item = oldPosition.mediaItem ?: return
        // Several transitions can arrive before batched onEvents. Never use the
        // current player's duration to describe a different outgoing episode.
        val duration = measuredDurationMs.takeIf { measuredEpisodeId == item.mediaId && it > 0 }
            ?: item.mediaMetadata.extras?.getLong(DURATION)?.coerceAtLeast(0) ?: 0L
        val manualSeek = reason == Player.DISCONTINUITY_REASON_SEEK &&
            newPosition.mediaItem?.mediaId == item.mediaId
        val position = if (manualSeek) newPosition.positionMs else oldPosition.positionMs
        save(item.mediaId, position.coerceAtLeast(0), duration, manualSeek)
    }
}
