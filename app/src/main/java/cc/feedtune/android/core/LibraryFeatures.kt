package cc.feedtune.android.core

import kotlinx.coroutines.flow.StateFlow

data class LocalPlaylist(val id: String, val title: String, val mode: PlaybackMode, val episodeIds: List<String> = emptyList(),
    val feedIds: List<String> = emptyList(), val icon: String = "", val isVisible: Boolean = true,
    val artworkUrl: String? = null, val modifiedAt: Long = 0, val compatibilityJson: String? = null)
data class ListeningRecord(val id: Long = 0, val episodeId: String, val mode: PlaybackMode, val startedAt: Long, val listenedMs: Long, val portableId: String = "", val deviceId: String = "", val sessionId: String = "", val feedId: String = "", val feedTitle: String = "")
data class TimedWord(val text: String, val startMs: Long, val endMs: Long)
data class TextCue(val text: String, val startMs: Long = -1, val endMs: Long = -1, val words: List<TimedWord> = emptyList(), val translation: String = "", val romanization: String = "", val speaker: String = "")
data class Chapter(val title: String, val startMs: Long, val endMs: Long = -1)
data class EpisodeDocument(val episodeId: String, val cues: List<TextCue> = emptyList(), val chapters: List<Chapter> = emptyList(), val offsetMs: Long = 0, val source: String = "",
    val originalContent: String? = null, val originalContentType: String? = null)
data class LocalFeatures(val playlists: List<LocalPlaylist> = emptyList(), val listening: List<ListeningRecord> = emptyList(), val documents: Map<String, EpisodeDocument> = emptyMap(), val searches: List<String> = emptyList())

interface LocalContentRepository {
    val features: StateFlow<LocalFeatures>
    suspend fun createPlaylist(title: String, mode: PlaybackMode): String
    suspend fun renamePlaylist(id: String, title: String)
    suspend fun deletePlaylist(id: String)
    suspend fun setPlaylistItems(id: String, episodeIds: List<String>)
    suspend fun setPlaylistFeeds(id: String, feedIds: List<String>) { }
    suspend fun updatePlaylist(playlist: LocalPlaylist) { renamePlaylist(playlist.id, playlist.title) }
    /** listenedMs is actual monotonic elapsed time supplied by playback, independent of seek position. */
    suspend fun recordListening(episodeId: String, mode: PlaybackMode, startedAt: Long, listenedMs: Long)
    suspend fun clearListening()
    suspend fun importDocument(episodeId: String, filename: String, content: String)
    /** On successful return, features.value reflects the committed document. */
    suspend fun loadPublisherDocument(episodeId: String)
    /** Explicit retry against Xiaoyuzhou; refreshes only transcript text and preserves chapters. */
    suspend fun matchXiaoyuzhouTranscript(episodeId: String) { loadPublisherDocument(episodeId) }
    /** Playback requests platform text when no text has already been saved. */
    suspend fun loadAutomaticTranscript(episodeId: String) { }
    /** Loads chapters independently of transcripts, using show-note timestamps as a local fallback. */
    suspend fun loadChapters(episodeId: String, durationMs: Long = 0) { }
    /** Clears publisher text/chapters and updates features.value before returning; keeps imports/offsets. */
    suspend fun clearPublisherDocuments()
    suspend fun setDocumentOffset(episodeId: String, offsetMs: Long)
    suspend fun saveSearch(query: String)
    suspend fun clearSearches()
}
