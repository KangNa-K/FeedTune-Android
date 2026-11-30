package cc.feedtune.android.playback

import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer

/** setMediaItems calls cloneAndSet even for an identical list, replacing the realized order. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun ExoPlayer.resetPlaylistPreservingShuffle(items: List<MediaItem>, index: Int, positionMs: Long) {
    val order = shuffleOrder
    setMediaItems(items, index, positionMs)
    setShuffleOrder(order)
}

/** Same identities/indices, different sources. Preserve position and the actual shuffle permutation. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun ExoPlayer.replaceSourcesPreservingPosition(from: Int, to: Int, items: List<MediaItem>) {
    val index = currentMediaItemIndex
    val currentSourceChanged = index in from until to &&
        getMediaItemAt(index).localConfiguration != items[index - from].localConfiguration
    if (currentSourceChanged) {
        // Media3 implements a source replacement as add/remove. If the current
        // holder disappears it can select a different successor or reset to zero.
        val updated = (0 until mediaItemCount).map { slot ->
            if (slot in from until to) items[slot - from] else getMediaItemAt(slot)
        }
        resetPlaylistPreservingShuffle(updated, index, currentPosition)
    } else {
        // Replacing only upcoming holders leaves the current decoder running.
        // Their remove/insert would still randomize their position in shuffle.
        val order = shuffleOrder
        replaceMediaItems(from, to, items)
        setShuffleOrder(order)
    }
}
