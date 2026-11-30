package cc.feedtune.android.data

import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = android.app.Application::class)
class FeedFetcherTest {
    @Test fun shortLinkExpansionAndPlatformParsingUseTheSameFetcherPathWithoutRssFallback() = runBlocking {
        for (short in listOf("https://b23.tv/example", "https://bili2233.cn/example", "https://163cn.tv/bmdrwWkJ")) {
            val netease = short.contains("163cn.tv")
            val target = if (netease) "https://music.163.com/m/playlist?id=13964403714&userid=341026673"
                else "https://www.bilibili.com/video/BV1xx411c7mD"
            val requests = mutableListOf<String>()
            val resolver = HttpPlatformFeedResolver(PlatformHttpTransport { url, _ ->
                requests += url
                when {
                    url == short -> PlatformHttpResponse(200, target, ByteArray(0))
                    netease -> PlatformHttpResponse(200, url, """{"code":200,"result":{"name":"真得听","trackCount":1,
                        "tracks":[{"id":42,"name":"歌曲","duration":1000}]}}""".toByteArray())
                    else -> PlatformHttpResponse(200, url, """{"code":0,"data":{"title":"视频",
                        "pages":[{"cid":11,"page":1,"part":"视频","duration":60}]}}""".toByteArray())
                }
            })
            val client = OkHttpClient.Builder().addInterceptor { error("Must not request RSS") }.build()
            try {
                val fetcher = OkHttpFeedFetcher(client, FeedParser { _, _ -> error("Must not parse RSS") }, resolver)
                val source = fetcher.resolveSourceUrl(short)
                assertEquals(if (netease) "https://music.163.com/#/playlist?id=13964403714" else target, source)
                val imported = fetcher.fetchForImport(source, null) as FeedResponse.Content
                assertEquals(if (netease) "netease:track:42" else "BV1xx411c7mD:11", imported.feed.episodes.single().guid)
                assertEquals(1, requests.count { it == short })
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    @Test fun sendsConditionalHeadersAndUsesFinalRedirectedUrlAsParserBase() = runBlocking {
        val onBackgroundThread = AtomicBoolean(false)
        val callerThread = Thread.currentThread()
        var parsedBase: String? = null
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            onBackgroundThread.set(Thread.currentThread() != callerThread)
            assertEquals("\"old\"", chain.request().header("If-None-Match"))
            assertEquals("yesterday", chain.request().header("If-Modified-Since"))
            response(chain, 200).newBuilder()
                .request(chain.request().newBuilder().url("https://cdn.example/redirect/feed.xml").build())
                .header("ETag", "\"new\"").build()
        }.build()
        val fetcher = OkHttpFeedFetcher(client, FeedParser { input, base ->
            assertEquals("<rss/>", input.bufferedReader().readText())
            parsedBase = base
            ParsedFeed("Parsed")
        })
        try {
            val fetched = fetcher.fetch("https://example.com/feed", FeedValidators("\"old\"", "yesterday")) as FeedResponse.Content
            assertEquals("Parsed", fetched.feed.title)
            assertEquals("\"new\"", fetched.validators.etag)
            assertEquals("https://cdn.example/redirect/feed.xml", parsedBase)
            assertTrue(onBackgroundThread.get())
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test fun notModifiedNeverParsesAndHttpFailureIsReported() = runBlocking {
        for (status in listOf(304, 503)) {
            val client = OkHttpClient.Builder().addInterceptor { response(it, status) }.build()
            try {
                val fetcher = OkHttpFeedFetcher(client, FeedParser { _, _ -> error("Must not parse") })
                if (status == 304) {
                    assertTrue(fetcher.fetch("https://example.com/feed", FeedValidators()) is FeedResponse.NotModified)
                } else {
                    assertThrows(IOException::class.java) { runBlocking { fetcher.fetch("https://example.com/feed", FeedValidators()) } }
                }
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    @Test fun rssCompletenessRequiresAnExplicitSignalAndNoMissingOrPaginatedRows() = runBlocking {
        var payload = "<rss><channel><title>节目</title></channel></rss>"
        var complete = false
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            response(chain, 200, payload).newBuilder().apply {
                if (complete) header("X-RSSMusic-Complete", "true")
            }.build()
        }.build()
        try {
            val fetcher = OkHttpFeedFetcher(client)
            suspend fun isComplete() = (fetcher.fetch("https://example.com/feed.xml", FeedValidators())
                as FeedResponse.Content).feed.isCompleteSnapshot
            assertFalse(isComplete())
            complete = true
            assertTrue(isComplete())
            payload = "<rss><channel><title>节目</title><item><guid>缺音频</guid></item></channel></rss>"
            assertFalse(isComplete())
            payload = """<feed xmlns="http://www.w3.org/2005/Atom"><title>节目</title>
                <link rel="next" href="https://example.com/archive.xml"/></feed>"""
            assertFalse(isComplete())
            complete = false
            payload = """<feed xmlns="http://www.w3.org/2005/Atom" xmlns:fh="http://purl.org/syndication/history/1.0">
                <title>节目</title><fh:complete/></feed>"""
            assertTrue(isComplete())
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test fun knownOversizeBodyIsRejectedBeforeParserRuns() {
        val client = OkHttpClient.Builder().addInterceptor {
            response(it, 200, "a".repeat(MAX_FEED_BYTES.toInt() + 1))
        }.build()
        try {
            val fetcher = OkHttpFeedFetcher(client, FeedParser { _, _ -> error("Must reject size before parsing") })
            assertThrows(FeedParseException::class.java) { runBlocking { fetcher.fetch("https://example.com/feed", FeedValidators()) } }
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test fun sevenMiBFiresideSizedFeedIsAcceptedWithinBoundedLimit() = runBlocking {
        val payload = "<rss><channel><title>Fireside</title>" + " ".repeat(7 * 1024 * 1024) + "</channel></rss>"
        var parsedBytes = 0
        val client = OkHttpClient.Builder().addInterceptor { response(it, 200, payload) }.build()
        try {
            val fetcher = OkHttpFeedFetcher(client, FeedParser { input, _ ->
                parsedBytes = input.readBytes().size
                ParsedFeed("Fireside")
            })
            val result = fetcher.fetch("https://feeds.fireside.fm/show/rss", FeedValidators()) as FeedResponse.Content
            assertEquals("Fireside", result.feed.title)
            assertEquals(payload.toByteArray().size, parsedBytes)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test fun convertedPlatformFeedUsesResolverBeforeIssuingAnRssRequest() = runBlocking {
        var receivedTitle: String? = null
        val client = OkHttpClient.Builder().addInterceptor { error("Platform conversion must not request an RSS URL") }.build()
        val resolver = object : PlatformFeedResolver {
            override suspend fun resolve(sourceUrl: String, titleHint: String?): ParsedFeed? {
                receivedTitle = titleHint
                return ParsedFeed("Converted", episodes = listOf(
                    ParsedEpisode("stable-guid", "Converted episode", "https://audio.example/episode.mp3"),
                ))
            }
        }
        try {
            val fetcher = OkHttpFeedFetcher(client, FeedParser { _, _ -> error("RSS parser must not run") }, resolver)
            val result = fetcher.fetch("https://space.bilibili.com/1479442448", FeedValidators(), "陈鲁豫-慢谈")
                as FeedResponse.Content
            assertEquals("陈鲁豫-慢谈", receivedTitle)
            assertEquals("Converted", result.feed.title)
            assertEquals("stable-guid", result.feed.episodes.single().guid)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test fun initialImportUsesDirectCatalogueWhileRefreshKeepsHistoryResolution() = runBlocking {
        val source = "https://www.xiaoyuzhoufm.com/podcast/5e2839ca418a84a0462431b7"
        val calls = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { error("Must not request RSS for a public page") }.build()
        val resolver = object : PlatformFeedResolver {
            override suspend fun resolveForImport(sourceUrl: String, titleHint: String?): ParsedFeed {
                assertEquals(source, sourceUrl)
                assertEquals("OPML 节目名称", titleHint)
                calls += "import"
                return ParsedFeed("公开目录")
            }

            override suspend fun resolve(sourceUrl: String, titleHint: String?): ParsedFeed {
                assertEquals(source, sourceUrl)
                calls += "refresh"
                return ParsedFeed("补充历史")
            }
        }
        try {
            val fetcher = OkHttpFeedFetcher(client, FeedParser { _, _ -> error("Must not parse RSS") }, resolver)
            val imported = fetcher.fetchForImport(source, "OPML 节目名称") as FeedResponse.Content
            assertEquals("公开目录", imported.feed.title)
            val refreshed = fetcher.fetch(source, FeedValidators()) as FeedResponse.Content
            assertEquals("补充历史", refreshed.feed.title)
            assertEquals(listOf("import", "refresh"), calls)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test fun historyRequestsForwardSavedAudioIdentitiesToThePlatformResolver() = runBlocking {
        val source = "https://www.xiaoyuzhoufm.com/podcast/5e2839ca418a84a0462431b7"
        val audio = setOf("https://audio.example/episode.mp3")
        val client = OkHttpClient.Builder().addInterceptor { error("Must use the platform resolver") }.build()
        val resolver = object : PlatformFeedResolver {
            override suspend fun resolve(sourceUrl: String, titleHint: String?): ParsedFeed? = null
            override suspend fun loadMore(
                sourceUrl: String, nextPage: String, existingGuids: Set<String>, existingAudioUrls: Set<String>,
            ): ParsedFeed {
                assertEquals(source, sourceUrl)
                assertEquals("xyz:history:2", nextPage)
                assertEquals(setOf("saved-guid"), existingGuids)
                assertEquals(audio, existingAudioUrls)
                return ParsedFeed("历史内容")
            }
        }
        try {
            val page = OkHttpFeedFetcher(client = client, platformResolver = resolver)
                .loadMore(source, "xyz:history:2", setOf("saved-guid"), audio)
            assertEquals("历史内容", page!!.title)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private fun response(chain: Interceptor.Chain, status: Int, body: String = "<rss/>"): Response = Response.Builder()
        .request(chain.request()).protocol(Protocol.HTTP_1_1).code(status).message("Test")
        .body(body.toResponseBody("application/xml".toMediaType())).build()
}
