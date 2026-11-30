package cc.feedtune.android.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val XIAOYUZHOU_HISTORY_START = "xyz:history:0"

/** Page a complete Xiaoyuzhou account catalogue; cursors never contain an external feed address. */
internal class XiaoyuzhouPagination(
    private val history: suspend (String) -> ParsedFeed,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private data class Cached(val feed: ParsedFeed, val fetchedAt: Long)
    private val cache = linkedMapOf<String, Cached>()
    private val mutex = Mutex()

    suspend fun loadMore(
        source: String, token: String, existing: Set<String>, existingAudioUrls: Set<String> = emptySet(),
        existingEpisodes: List<cc.feedtune.android.core.Episode> = emptyList(),
    ): ParsedFeed = mutex.withLock {
        val generation = token.takeIf { it.matches(Regex("xyz:history:[0-9]{1,9}")) }
            ?.substringAfterLast(':')?.toLongOrNull()
            ?: throw PlatformFeedException("小宇宙历史分页信息无效，请刷新订阅后重试")
        val key = FeedIdentity.canonicalSubscriptionSource(source)
        val timestamp = now()
        cache.entries.removeAll { timestamp - it.value.fetchedAt >= 5 * 60_000 }
        val complete = cache[key]?.feed ?: history(key).also {
            // Share the verified snapshot across scroll requests instead of searching Apple for each batch.
            if (cache.size >= 3) cache.remove(cache.keys.first())
            cache[key] = Cached(it, now())
        }
        val known = existing.mapTo(hashSetOf()) { it.removePrefix("xiaoyuzhou:") }
        // Room retains a saved GUID when the public page and RSS identify the same audio differently.
        // Use the same canonical URL identity as merging, including signed query parameters.
        val knownAudio = existingAudioUrls.mapNotNullTo(hashSetOf()) {
            runCatching { FeedIdentity.canonicalSource(it) }.getOrNull()
        }
        val aliases = xiaoyuzhouEpisodeAliases(cc.feedtune.android.core.Feed(key, key, complete.title),
            existingEpisodes, complete.episodes)
        val remaining = complete.episodes.filter {
            it.guid.removePrefix("xiaoyuzhou:") !in known &&
                it.guid !in aliases &&
                runCatching { FeedIdentity.canonicalSource(it.audioUrl) }.getOrNull() !in knownAudio
        }
        complete.copy(
            episodes = remaining.take(30),
            nextPage = if (remaining.size > 30) "xyz:history:${generation + 1}" else null,
        )
    }
}
