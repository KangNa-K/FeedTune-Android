package cc.feedtune.android.playback

import cc.feedtune.android.core.Episode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Independent of player views and transcripts; retries when episode metadata or resolved duration changes. */
internal class PlaybackChapterLoader(
    private val scope: CoroutineScope,
    private val load: suspend (episodeId: String, durationMs: Long) -> Unit,
) {
    private data class Request(val id: String, val audioUrl: String, val chaptersUrl: String?,
        val description: String, val durationMs: Long)
    private var request: Request? = null
    private var job: Job? = null

    fun update(episode: Episode?, durationMs: Long) {
        val next = episode?.let {
            val metadataDuration = it.durationSeconds.takeIf { seconds -> seconds.isFinite() && seconds > 0 }
                ?.let { seconds -> (seconds * 1000).toLong() } ?: 0L
            Request(it.id, it.audioUrl, it.chaptersUrl, it.description,
                durationMs.takeIf { duration -> duration > 0 } ?: metadataDuration)
        }
        if (next == request) return
        job?.cancel()
        request = next
        job = next?.let { target -> scope.launch {
            try {
                load(target.id, target.durationMs)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: java.io.IOException) {
                // Chapter lookup must not interrupt audio; a published description fallback stays usable.
            }
        } }
    }
}
