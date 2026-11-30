package cc.feedtune.android.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

internal data class FeedValidators(val etag: String? = null, val lastModified: String? = null)

internal sealed interface FeedResponse {
    data class Content(val feed: ParsedFeed, val validators: FeedValidators) : FeedResponse
    data class NotModified(val validators: FeedValidators) : FeedResponse
}

internal fun interface FeedFetcher {
    suspend fun resolveSourceUrl(sourceUrl: String): String = sourceUrl
    suspend fun fetch(sourceUrl: String, validators: FeedValidators): FeedResponse

    suspend fun fetch(sourceUrl: String, validators: FeedValidators, titleHint: String?): FeedResponse =
        fetch(sourceUrl, validators)

    suspend fun fetchForImport(sourceUrl: String, titleHint: String?): FeedResponse =
        fetch(sourceUrl, FeedValidators(), titleHint)

    suspend fun loadMore(sourceUrl: String, nextPage: String, existingGuids: Set<String>): ParsedFeed? = null
    suspend fun loadMore(
        sourceUrl: String, nextPage: String, existingGuids: Set<String>, existingAudioUrls: Set<String>,
    ): ParsedFeed? = loadMore(sourceUrl, nextPage, existingGuids)
    suspend fun loadMore(
        sourceUrl: String, nextPage: String, existingGuids: Set<String>, existingAudioUrls: Set<String>,
        existingEpisodes: List<cc.feedtune.android.core.Episode>,
    ): ParsedFeed? = loadMore(sourceUrl, nextPage, existingGuids, existingAudioUrls)
    fun configureXiaoyuzhouCatalogueLoader(loader: suspend (String) -> ParsedFeed) = Unit
    suspend fun channelArtwork(sourceUrl: String): String? = null
    suspend fun channelMetadata(sourceUrl: String): ChannelMetadata? = channelArtwork(sourceUrl)?.let { ChannelMetadata(it) }
}

private fun feedHttpClient(bilibiliCookie: () -> String? = { null }): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .addNetworkInterceptor(cc.feedtune.android.accounts.BilibiliCookiePolicy.interceptor(bilibiliCookie))
        .addNetworkInterceptor { chain ->
            // Validate redirect targets too, before sending the redirected HTTP request.
            try {
                FeedIdentity.checkedUrl(chain.request().url.toString())
            } catch (exception: IllegalArgumentException) {
                throw IOException("订阅重定向地址不安全", exception)
            }
            chain.proceed(chain.request())
        }
        .build()

internal class OkHttpFeedFetcher(
    private val client: OkHttpClient = feedHttpClient(),
    private val parser: FeedParser = XmlFeedParser(),
    private val platformResolver: PlatformFeedResolver = HttpPlatformFeedResolver(client),
) : FeedFetcher {
    constructor(bilibiliCookie: () -> String?) : this(client = feedHttpClient(bilibiliCookie))
    override suspend fun resolveSourceUrl(sourceUrl: String): String =
        withContext(Dispatchers.IO) { platformResolver.resolveSourceUrl(sourceUrl) }
    override suspend fun channelArtwork(sourceUrl: String): String? =
        withContext(Dispatchers.IO) { platformResolver.channelArtwork(sourceUrl) }
    override suspend fun channelMetadata(sourceUrl: String): ChannelMetadata? =
        withContext(Dispatchers.IO) { platformResolver.channelMetadata(sourceUrl) }
    override suspend fun loadMore(sourceUrl: String, nextPage: String, existingGuids: Set<String>): ParsedFeed? =
        loadMore(sourceUrl, nextPage, existingGuids, emptySet())
    override suspend fun loadMore(
        sourceUrl: String, nextPage: String, existingGuids: Set<String>, existingAudioUrls: Set<String>,
    ): ParsedFeed? = withContext(Dispatchers.IO) {
        platformResolver.loadMore(sourceUrl, nextPage, existingGuids, existingAudioUrls)
    }
    override suspend fun loadMore(
        sourceUrl: String, nextPage: String, existingGuids: Set<String>, existingAudioUrls: Set<String>,
        existingEpisodes: List<cc.feedtune.android.core.Episode>,
    ): ParsedFeed? = withContext(Dispatchers.IO) {
        platformResolver.loadMore(sourceUrl, nextPage, existingGuids, existingAudioUrls, existingEpisodes)
    }
    override fun configureXiaoyuzhouCatalogueLoader(loader: suspend (String) -> ParsedFeed) {
        platformResolver.configureXiaoyuzhouCatalogueLoader(loader)
    }
    override suspend fun fetch(sourceUrl: String, validators: FeedValidators): FeedResponse =
        fetch(sourceUrl, validators, null)

    override suspend fun fetchForImport(sourceUrl: String, titleHint: String?): FeedResponse =
        fetch(sourceUrl, FeedValidators(), titleHint, importing = true)

    override suspend fun fetch(sourceUrl: String, validators: FeedValidators, titleHint: String?): FeedResponse =
        fetch(sourceUrl, validators, titleHint, importing = false)

    private suspend fun fetch(sourceUrl: String, validators: FeedValidators, titleHint: String?, importing: Boolean): FeedResponse = withContext(Dispatchers.IO) {
        val source = FeedIdentity.canonicalSubscriptionSource(sourceUrl)
        val resolved = if (importing) platformResolver.resolveForImport(source, titleHint)
            else platformResolver.resolve(source, titleHint)
        resolved?.let {
            return@withContext FeedResponse.Content(it, FeedValidators())
        }
        fetchRss(source, validators)
    }

    private suspend fun fetchRss(source: String, validators: FeedValidators): FeedResponse {
        val request = Request.Builder().url(FeedIdentity.canonicalSource(source))
            .header("Accept", "application/rss+xml, application/atom+xml, application/xml, text/xml;q=0.9, */*;q=0.1")
            .header("User-Agent", "FeedTune-Android/1")
            .apply {
                validators.etag?.let { header("If-None-Match", it) }
                validators.lastModified?.let { header("If-Modified-Since", it) }
            }.build()
        return client.newCall(request).awaitResponse().use { response ->
            val receivedValidators = FeedValidators(response.header("ETag"), response.header("Last-Modified"))
            if (response.code == 304) return@use FeedResponse.NotModified(receivedValidators)
            if (!response.isSuccessful) throw IOException("订阅请求失败（HTTP ${response.code}）")
            val body = response.body ?: throw IOException("订阅响应为空")
            if (body.contentLength() > MAX_FEED_BYTES) throw FeedParseException("订阅响应超过 16 MiB")
            val complete = response.code == 200 && response.header("X-RSSMusic-Complete").equals("true", ignoreCase = true)
            val parsed = parser.parse(body.byteStream(), response.request.url.toString(), complete)
            FeedResponse.Content(parsed.copy(isCompleteSnapshot = response.code == 200 && parsed.isCompleteSnapshot), receivedValidators)
        }
    }

    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isCancelled) continuation.resumeWith(Result.failure(e))
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response) { _, value, _ -> value.close() }
            }
        })
    }
}
