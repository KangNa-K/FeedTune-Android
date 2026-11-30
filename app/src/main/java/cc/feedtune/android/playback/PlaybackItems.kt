package cc.feedtune.android.playback

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.PlaybackMode
import java.io.File

internal const val MANUAL = "manual"
internal const val REMOTE_URL = "remote_url"
internal const val DURATION = "duration_ms"
internal const val SLEEP_COMMAND = "cc.feedtune.SLEEP"
internal const val SLEEP_END = "sleep_end"
internal const val TRANSITION_STATUS = "transition_status"
internal const val ACTIVE_AUDIO_DECKS = "active_audio_decks"
internal const val NORMALIZATION_ACTIVE = "normalization_active"
internal const val FEED_ID = "feed_id"
internal const val PLAYBACK_MODE = "playback_mode"
internal const val SLEEP_KIND = "sleep_kind"
internal const val SLEEP_COUNT = "sleep_count"
internal const val SPEED_COMMAND = "cc.feedtune.SCOPED_SPEED"
internal const val DIALOGUE_COMMAND = "cc.feedtune.DIALOGUE"
internal const val DIALOGUE_ENABLED = "dialogue_enabled"
internal const val SPEED_CHANNEL = "speed_channel"
internal const val DIALOGUE_CHANNEL = "dialogue_channel"
internal const val SPONSOR_REPLAY_COMMAND = "cc.feedtune.SPONSOR_REPLAY"
internal const val SPONSOR_RETRY_COMMAND = "cc.feedtune.SPONSOR_RETRY"
internal const val SPONSOR_RANGES = "sponsor_ranges"
internal const val SPONSOR_STATUS = "sponsor_status"

/** Replace display metadata only; retain URI, cache key, queue identity and manual queue flags. */
internal fun MediaItem.withLibraryMetadata(episodes: Map<String, Episode>): MediaItem {
    val episode = episodes[mediaId] ?: return this
    val metadata = mediaMetadata
    val cover = episode.artworkUrl?.let(Uri::parse)
    if (metadata.title?.toString() == episode.title && metadata.artist?.toString() == episode.author &&
        metadata.artworkUri == cover) return this
    return buildUpon().setMediaMetadata(metadata.buildUpon().setTitle(episode.title).setArtist(episode.author)
        .setArtworkUri(cover).build()).build()
}

/** Keep queue identity/cache metadata when downloads become available or are removed. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun MediaItem.withDownloadedSource(episodes: Map<String, Episode>): MediaItem {
    // Absence from an initial/unloaded library is not evidence that a restored
    // download was removed. Only a known episode may replace its file source.
    val episode = episodes[mediaId] ?: return this
    val currentUri = localConfiguration?.uri ?: return this
    val uri = episode.localPath?.let(::File)?.takeIf { it.isFile && it.length() > 0 }?.let(Uri::fromFile)
        ?: if (currentUri.scheme == "file") Uri.parse(episode.audioUrl) else return this
    if (currentUri == uri) return this
    return buildUpon().setUri(uri).build()
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun Episode.mediaItem(manual: Boolean = false, mode: PlaybackMode? = null): MediaItem {
    val uri = localPath?.let(::File)?.takeIf { it.isFile && it.length() > 0 }?.let(Uri::fromFile)
        ?: Uri.parse(audioUrl)
    return MediaItem.Builder()
        .setMediaId(id)
        .setUri(uri)
        .setCustomCacheKey(id)
        .setMediaMetadata(MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(author)
            .setArtworkUri(artworkUrl?.let(Uri::parse))
            .setMediaType(when(mode) {
                PlaybackMode.MUSIC -> MediaMetadata.MEDIA_TYPE_MUSIC
                PlaybackMode.AUDIOBOOK -> MediaMetadata.MEDIA_TYPE_AUDIO_BOOK_CHAPTER
                else -> MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE
            })
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setExtras(Bundle().apply {
                putBoolean(MANUAL, manual)
                putString(REMOTE_URL, audioUrl)
                putLong(DURATION, (durationSeconds * 1000).toLong())
                putString(FEED_ID, feedId)
                putString(PLAYBACK_MODE, mode?.name)
            }).build())
        .build()
}
