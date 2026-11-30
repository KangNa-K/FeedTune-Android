package cc.feedtune.android.downloads

import androidx.media3.common.C
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import java.util.TreeSet

/** A runtime-adjustable LRU for expendable streaming spans, never durable downloads. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class StreamingCacheEvictor(private var limit: Long) : CacheEvictor {
    private val spans = TreeSet<CacheSpan>(compareBy<CacheSpan> { it.lastTouchTimestamp }.thenBy { it.key }.thenBy { it.position })
    private var bytes = 0L
    @Synchronized fun setLimit(cache: Cache, value: Long) { limit = value.coerceAtLeast(1); evict(cache, 0) }
    override fun requiresCacheSpanTouches() = true
    override fun onCacheInitialized() = Unit
    @Synchronized override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) {
        if (length != C.LENGTH_UNSET.toLong()) evict(cache, length)
    }
    @Synchronized override fun onSpanAdded(cache: Cache, span: CacheSpan) { if (spans.add(span)) bytes += span.length; evict(cache, 0) }
    @Synchronized override fun onSpanRemoved(cache: Cache, span: CacheSpan) { if (spans.remove(span)) bytes -= span.length }
    @Synchronized override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) { onSpanRemoved(cache, oldSpan); onSpanAdded(cache, newSpan) }
    private fun evict(cache: Cache, adding: Long) {
        while (bytes + adding > limit && spans.isNotEmpty()) cache.removeSpan(spans.first())
    }
}
