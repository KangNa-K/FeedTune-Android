package cc.feedtune.android.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import java.io.IOException

internal data class BilibiliResolvedAudio(
    val urls: List<String>,
    val expiresAt: Long,
) {
    init {
        require(urls.isNotEmpty())
    }
}

/** The request contract used by Bilibili DASH CDN edges. */
internal object BilibiliAudioRequestPolicy {
    const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    const val REFERER = "https://www.bilibili.com/"
    const val ORIGIN = "https://www.bilibili.com"

    val cdnHeaders: Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to REFERER,
        "Origin" to ORIGIN,
        "Accept" to "*/*",
        "Accept-Encoding" to "identity",
    )

    fun isBilibiliCdn(uri: Uri): Boolean {
        val host = uri.host?.lowercase() ?: return false
        return host == "bilivideo.com" || host.endsWith(".bilivideo.com") ||
            host == "bilivideo.cn" || host.endsWith(".bilivideo.cn") ||
            host == "akamaized.net" || host.endsWith(".akamaized.net") ||
            host == "akamaized.com" || host.endsWith(".akamaized.com")
    }
}

/**
 * Keeps the stable episode URL as the Media3 cache identity while reading a
 * short-lived Bilibili CDN URL. A failed edge is replaced with the advertised
 * backup edge, and a 403 gets one fresh playurl resolution.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class BilibiliAudioDataSource(
    private val delegateFactory: DataSource.Factory,
    private val resolver: BilibiliAudioUrlResolver,
) : BaseDataSource(true) {
    private var delegate: DataSource? = null
    private var originalSpec: DataSpec? = null
    private var stableSourceUrl: String? = null
    private var candidateUrls: List<String> = emptyList()
    private var candidateIndex = 0
    private var bytesRead = 0L
    private var refreshAttempted = false
    private var transferStarted = false

    override fun open(dataSpec: DataSpec): Long {
        close()
        originalSpec = dataSpec
        val sourceUrl = dataSpec.uri.toString()
        val resolved = resolver.resolveAudioCandidates(sourceUrl)
        stableSourceUrl = resolved?.let { sourceUrl }
        candidateUrls = resolved?.urls ?: listOf(dataSpec.uri.toString())
        candidateIndex = 0
        bytesRead = 0L
        refreshAttempted = false
        transferInitializing(dataSpec)
        return openCurrent(position = dataSpec.position)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (true) {
            val current = delegate ?: throw IllegalStateException("BilibiliAudioDataSource is not open")
            try {
                return current.read(buffer, offset, length).also { count ->
                    if (count > 0) {
                        bytesRead += count
                        bytesTransferred(count)
                    }
                }
            } catch (error: IOException) {
                closeDelegateForRetry()
                retryAfterFailure(error)
            }
        }
    }

    override fun getUri(): Uri? = delegate?.uri ?: originalSpec?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        delegate?.responseHeaders ?: emptyMap()

    override fun close() {
        var failure: IOException? = null
        try {
            delegate?.close()
        } catch (error: IOException) {
            failure = error
        } finally {
            delegate = null
            if (transferStarted) {
                transferStarted = false
                transferEnded()
            }
            originalSpec = null
            stableSourceUrl = null
            candidateUrls = emptyList()
            candidateIndex = 0
            bytesRead = 0L
            refreshAttempted = false
        }
        failure?.let { throw it }
    }

    private fun openCurrent(position: Long): Long {
        var lastFailure: IOException? = null
        while (true) {
            val spec = candidateSpec(position)
            val next = delegateFactory.createDataSource()
            delegate = next
            try {
                val result = next.open(spec)
                if (!transferStarted) {
                    transferStarted(originalSpec ?: spec)
                    transferStarted = true
                }
                return result
            } catch (error: IOException) {
                lastFailure = error
                closeDelegateForRetry()
                if (advanceToNextCandidate()) continue
                if (refreshAfter(error)) continue
                throw lastFailure
            }
        }
    }

    private fun retryAfterFailure(error: IOException) {
        if (advanceToNextCandidate() || refreshAfter(error)) {
            openCurrent(originalSpec!!.position + bytesRead)
            return
        }
        throw error
    }

    private fun candidateSpec(position: Long): DataSpec {
        val original = originalSpec ?: error("BilibiliAudioDataSource is not open")
        val uri = Uri.parse(candidateUrls[candidateIndex])
        val headers = original.httpRequestHeaders.toMutableMap().apply {
            if (BilibiliAudioRequestPolicy.isBilibiliCdn(uri)) putAll(BilibiliAudioRequestPolicy.cdnHeaders)
        }
        val remaining: Long = if (original.length == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong()
        else (original.length - bytesRead).coerceAtLeast(0L)
        return original.buildUpon()
            .setUri(uri)
            .setPosition(position)
            .setLength(remaining)
            .setHttpRequestHeaders(headers)
            .build()
    }

    private fun advanceToNextCandidate(): Boolean {
        if (candidateIndex + 1 >= candidateUrls.size) return false
        candidateIndex += 1
        return true
    }

    private fun refreshAfter(error: IOException): Boolean {
        val source = stableSourceUrl ?: return false
        if (refreshAttempted || !isForbidden(error)) return false
        refreshAttempted = true
        resolver.invalidate(source)
        val refreshed = resolver.resolveAudioCandidates(source, forceRefresh = true) ?: return false
        candidateUrls = refreshed.urls
        candidateIndex = 0
        return true
    }

    private fun isForbidden(error: IOException): Boolean =
        (error as? HttpDataSource.InvalidResponseCodeException)?.responseCode == 403

    private fun closeDelegateForRetry() {
        val current = delegate ?: return
        delegate = null
        runCatching { current.close() }
    }

    internal class Factory(
        private val delegateFactory: DataSource.Factory,
        private val resolver: BilibiliAudioUrlResolver,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = BilibiliAudioDataSource(delegateFactory, resolver)
    }
}
