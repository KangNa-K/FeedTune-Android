package cc.feedtune.android.playback

import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.PlaybackMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.IOException

/** One automatic request per selection/source/session; progress ticks never retry failures. */
internal class PlaybackTranscriptLoader(
    private val scope: CoroutineScope,
    private val load: suspend (episodeId: String) -> Unit,
) {
    private data class Request(val id: String, val guid: String, val audioUrl: String,
        val transcriptUrl: String?, val feedUrl: String, val session: Any)
    private var request: Request? = null
    private var job: Job? = null

    fun update(episode: Episode?, feed: Feed?, accountSession: Any?) {
        val next = if (episode != null && feed?.mode == PlaybackMode.PODCAST && accountSession != null) {
            Request(episode.id, episode.guid, episode.audioUrl, episode.transcriptUrl, feed.sourceUrl, accountSession)
        } else null
        if (next == request) return
        job?.cancel()
        request = next
        job = next?.let { target -> scope.launch {
            try { load(target.id) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: IOException) {
                // Playback stays usable. An explicit menu request retries and explains the actual failure.
            }
        } }
    }
}
