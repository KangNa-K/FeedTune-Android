package cc.feedtune.android.core

import kotlinx.coroutines.flow.StateFlow

enum class PlaybackMode(val label: String, val itemLabel: String) {
    PODCAST("播客", "节目"), MUSIC("音乐", "歌单"), AUDIOBOOK("有声书", "书籍")
}

data class Feed(
    val id: String,
    val sourceUrl: String,
    val title: String,
    val description: String = "",
    val author: String = "",
    val artworkUrl: String? = null,
    val mode: PlaybackMode = PlaybackMode.PODCAST,
    val refreshedAt: Long = 0,
    val nextPage: String? = null,
    val sourceEpisodeCount: Int? = null,
    val customTitle: String? = null,
    val customDescription: String? = null,
    val customArtworkUrl: String? = null,
    val modifiedAt: Long = 0,
    val compatibilityJson: String? = null,
)

data class Episode(
    val id: String,
    val feedId: String,
    val guid: String,
    val title: String,
    val audioUrl: String,
    val description: String = "",
    val author: String = "",
    val artworkUrl: String? = null,
    val publishedAt: Long = 0,
    val durationSeconds: Double = 0.0,
    val favorite: Boolean = false,
    val positionMs: Long = 0,
    val played: Boolean = false,
    val localPath: String? = null,
    val transcriptUrl: String? = null,
    val chaptersUrl: String? = null,
    val saved: Boolean = false,
    val playedAt: Long? = null,
    val changedAt: Long = 0,
    val compatibilityJson: String? = null,
    val newEpisodesDismissedAt: Long? = null,
)

data class LibraryPlaylist(
    val id: String,
    val name: String,
    val mode: PlaybackMode,
    val feedIds: List<String> = emptyList(),
    val episodeIds: List<String> = emptyList(),
    val icon: String = "",
    val isVisible: Boolean = true,
    val artworkUrl: String? = null,
    val modifiedAt: Long = 0,
    val compatibilityJson: String? = null,
)

data class LibrarySnapshot(
    val feeds: List<Feed> = emptyList(),
    val episodes: List<Episode> = emptyList(),
    val playlists: List<LibraryPlaylist> = emptyList(),
)
data class ImportResult(val title: String, val episodeCount: Int, val alreadyExists: Boolean = false)

interface LibraryRepository {
    val library: StateFlow<LibrarySnapshot>
    suspend fun autoMatchMusicMetadata(episodes: List<Episode>) = Unit
    suspend fun importFeed(url: String, mode: PlaybackMode): ImportResult
    suspend fun refreshFeed(feedId: String)
    suspend fun loadMore(feedId: String): Int = 0
    suspend fun deleteFeed(feedId: String)
    suspend fun setFavorite(episodeId: String, favorite: Boolean)
    suspend fun setPlayed(episodeId: String, played: Boolean)
    suspend fun setNewEpisodeDismissed(episodeId: String, dismissed: Boolean) = Unit
    suspend fun saveProgress(episodeId: String, positionMs: Long, durationMs: Long)
    /** Periodic checkpoints must not undo an explicit “played” action. Explicit seeks use saveProgress. */
    suspend fun savePlaybackProgress(episodeId: String, positionMs: Long, durationMs: Long) {
        saveProgress(episodeId, positionMs, durationMs)
    }
    suspend fun setDownloadedFile(episodeId: String, path: String?)
}

data class PlayerSnapshot(
    val episodeId: String? = null,
    val title: String = "",
    val author: String = "",
    val artworkUrl: String? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val speed: Float = 1f,
    val queueIds: List<String> = emptyList(),
    val error: String? = null,
    val sleepEndAt: Long? = null,
    val shuffle: Boolean = false,
    val repeatMode: Int = 0,
    val transitionStatus: String = "无缝衔接",
    val normalizationActive: Boolean = false,
    val sleepTimer: SleepTimerState = SleepTimerState(),
    val speedIsChannelOverride: Boolean = false,
    val dialogueEnhancement: Boolean = false,
    val dialogueIsChannelOverride: Boolean = false,
    val sponsorRanges: List<Pair<Long, Long>> = emptyList(),
    val sponsorStatus: String? = null,
    val canGoPrevious: Boolean? = null,
    val canGoNext: Boolean? = null,
    val seekable: Boolean = true,
    /** Explicit, unconsumed choices only; queueIds also contains automatic source continuation. */
    val manualQueueIds: List<String> = emptyList(),
)

interface PlaybackActions {
    val state: StateFlow<PlayerSnapshot>
    fun play(episode: Episode, source: List<Episode>)
    fun prefetch(episodes: List<Episode>) {}
    fun toggle()
    fun next()
    fun previous()
    fun seekTo(positionMs: Long)
    fun enqueue(episode: Episode)
    fun removeFromQueue(index: Int)
    fun setSpeed(speed: Float)
    fun setSleepTimer(minutes: Int?)
    fun setSleepTimerSelection(selection: SleepTimerSelection) {
        setSleepTimer(selection.minutes.takeIf { selection.kind == SleepTimerKind.DURATION })
    }
    fun setSpeed(speed: Float, rememberChannel: Boolean) = setSpeed(speed)
    fun setDialogueEnhancement(enabled: Boolean, rememberChannel: Boolean = true) {}
    fun replaySponsor(startMs: Long) {}
    fun retrySponsorLookup() {}
    fun clearError()
    fun moveQueueItem(from: Int, to: Int) {}
    fun clearUpcoming() {}
    fun setShuffle(enabled: Boolean) {}
    fun setRepeatMode(mode: Int) {}
    /** Opt-in queue editing; implementations without support retain legacy current-item protection. */
    fun removeQueueItem(index: Int, allowCurrent: Boolean = false) = removeFromQueue(index)
    /** Stops playback and clears the entire queue when supported; never substitutes clearUpcoming. */
    fun clearQueue() {}
}

enum class DownloadStatus { QUEUED, DOWNLOADING, PAUSED, COMPLETED, FAILED }
data class DownloadProgress(
    val status: DownloadStatus,
    val bytes: Long = 0,
    val totalBytes: Long = -1,
    val error: String? = null,
)

interface DownloadActions {
    val downloads: StateFlow<Map<String, DownloadProgress>>
    fun download(episode: Episode)
    fun pause(episodeId: String)
    fun remove(episodeId: String)
}
