package cc.feedtune.android.playback

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import cc.feedtune.android.core.LibrarySnapshot
import cc.feedtune.android.core.PlaybackMode

/** Current library edits win; a restored session can resolve before Room loads. */
internal fun playbackMode(item: MediaItem?, library: LibrarySnapshot): PlaybackMode {
    val episode = library.episodes.firstOrNull { it.id == item?.mediaId }
    return library.feeds.firstOrNull { it.id == episode?.feedId }?.mode
        ?: runCatching { PlaybackMode.valueOf(item?.mediaMetadata?.extras?.getString(PLAYBACK_MODE).orEmpty()) }.getOrNull()
        ?: when (item?.mediaMetadata?.mediaType) {
            MediaMetadata.MEDIA_TYPE_MUSIC -> PlaybackMode.MUSIC
            MediaMetadata.MEDIA_TYPE_AUDIO_BOOK_CHAPTER -> PlaybackMode.AUDIOBOOK
            else -> PlaybackMode.PODCAST
        }
}
