package cc.feedtune.android.playback

import cc.feedtune.android.data.BilibiliChapterSource
import cc.feedtune.android.data.BilibiliSponsorSegment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal sealed interface SponsorLookupResult {
    data class Cached(val hit: SponsorCacheHit) : SponsorLookupResult
    data class Updated(val segments: List<BilibiliSponsorSegment>, val persisted: Boolean) : SponsorLookupResult
    data class Failed(val cached: SponsorCacheHit?) : SponsorLookupResult
}

/** Publish disk markers before any network wait so offline audio can skip at once.
 * The injected public-source client has no account/credential dependency.
 */
internal class SponsorSegmentLookup(
    private val cache: SponsorSegmentCache,
    private val fetch: suspend (BilibiliChapterSource) -> List<BilibiliSponsorSegment>,
) {
    suspend fun load(source: BilibiliChapterSource, force: Boolean = false, onCached: (SponsorCacheHit) -> Unit): SponsorLookupResult {
        val hit = withContext(Dispatchers.IO) { cache.lookup(source) }
        currentCoroutineContext().ensureActive()
        if (hit != null) {
            onCached(hit)
            if (!force && hit.fresh) return SponsorLookupResult.Cached(hit)
        }
        return try {
            val segments = withContext(Dispatchers.IO) { BilibiliSponsorSegment.normalize(fetch(source)) }
            currentCoroutineContext().ensureActive()
            val persisted = withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                runCatching { cache.recordSuccess(source, segments) }.isSuccess
            }
            SponsorLookupResult.Updated(segments, persisted)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            SponsorLookupResult.Failed(hit)
        }
    }
}
