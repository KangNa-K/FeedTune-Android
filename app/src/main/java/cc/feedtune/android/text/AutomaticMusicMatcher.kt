package cc.feedtune.android.text

import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.data.RoomLibraryRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Shared by browsing and playback. User selections are rechecked inside the commit transaction. */
internal class AutomaticMusicMatcher(
    private val repository: RoomLibraryRepository,
    private val client: LyricsSearchClient = LyricsSearchClient(),
) {
    private val lock = Mutex()
    private val requests = Semaphore(2)
    private val inFlight = mutableSetOf<String>()
    private val attempted = mutableSetOf<String>()

    suspend fun match(episodes: List<Episode>) = coroutineScope {
        episodes.distinctBy(Episode::id).chunked(2).forEach { batch ->
            batch.map { episode -> async { matchOne(episode) } }.awaitAll()
        }
    }

    private suspend fun matchOne(episode: Episode) = requests.withPermit {
        val current = repository.library.value
        if (current.feeds.none { it.id == episode.feedId && it.mode == PlaybackMode.MUSIC }) return@withPermit
        val details = runCatching { JSONObject(episode.compatibilityJson.orEmpty()).optJSONObject("_feedtuneBackup")
            ?.optJSONObject("details") }.getOrNull()
        val document = repository.features.value.documents[episode.id]
        if (MatchedMusicMetadata.parse(details?.optString("lyricsText")) != null ||
            details?.optString("lyricsSource") in setOf("manual", "local", "matched") ||
            document?.source?.startsWith("local:") == true && details?.optString("lyricsSource") !in setOf("automatic", "remote")) return@withPermit
        val key = "${episode.id}:${episode.title}"
        if (!lock.withLock { key !in attempted && inFlight.add(key) }) return@withPermit
        var finished = false
        try {
            val queries = LyricsSearchClient.automaticQueries(episode.title)
            for (query in queries) {
                // RSS author is frequently the uploader/channel. iOS also searches automatic music by title.
                val result = withContext(Dispatchers.IO) { client.search(query, episode.title, durationSeconds = episode.durationSeconds) }
                val candidate = LyricsSearchClient.bestAutomaticCandidate(result.candidates,
                    LyricsSearchClient.suggestedQuery(episode.title), "", episode.durationSeconds)
                if (candidate != null) {
                    finished = repository.applyAutomaticMusicSelection(episode, candidate, document)
                    return@withPermit
                }
                if (result.errors.isNotEmpty()) return@withPermit
            }
            finished = true
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Keep playback available; an explicit search exposes provider errors and allows retry.
        } finally {
            lock.withLock {
                inFlight.remove(key)
                if (finished) attempted.add(key)
            }
        }
    }
}
