package cc.feedtune.android.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ApplePodcastResolverTest {
    @Test fun platformResolverUsesCountryAndExactCollectionRatherThanFirstResultOrEpisodeQueryId() = runBlocking {
        val requests = mutableListOf<String>()
        val resolver = HttpPlatformFeedResolver(PlatformHttpTransport { url, headers ->
            requests += url
            assertFalse(headers.keys.any { it.equals("Cookie", true) || it.equals("Authorization", true) })
            if (url.toHttpUrl().host == "itunes.apple.com") {
                val request = url.toHttpUrl()
                assertEquals("12345", request.queryParameter("id"))
                assertEquals("podcast", request.queryParameter("entity"))
                assertEquals("cn", request.queryParameter("country"))
                response(url, directory(
                    item(999, "https://wrong.example/rss"),
                    item(12345, "https://wrong.example/song", kind = "song"),
                    item(12345, "https://publisher.example/rss#fragment"),
                ))
            } else {
                assertEquals("https://publisher.example/rss", url)
                response("https://cdn.example/podcasts/feed.xml", RSS)
            }
        })
        val feed = resolver.resolve("https://podcasts.apple.com/CN/podcast/show/id12345?i=999&utm_source=share", null)!!
        assertEquals("Publisher title", feed.title)
        assertEquals("https://cdn.example/podcasts/audio.mp3", feed.episodes.single().audioUrl)
        assertEquals(2, requests.size)
    }

    @Test fun legacyItunesLinksDefaultToUsAndLeadingZeroIdIsNormalized() = runBlocking {
        val resolver = ApplePodcastResolver(PlatformHttpTransport { url, _ ->
            assertEquals("us", url.toHttpUrl().queryParameter("country"))
            assertEquals("12345", url.toHttpUrl().queryParameter("id"))
            response(url, directory(item(12345, "https://publisher.example/rss")))
        })
        assertEquals("https://publisher.example/rss", resolver.resolve("https://itunes.apple.com/podcast/name/id00012345").feedUrl)
    }

    @Test fun unsupportedHostsRoutesIdsCredentialsAndPortsNeverReachLookup() = runBlocking {
        val resolver = ApplePodcastResolver(PlatformHttpTransport { _, _ -> error("Must not request") })
        for (source in listOf(
            "https://podcasts.apple.com.evil.example/cn/podcast/name/id12345",
            "https://podcasts.apple.com/cn/album/name/id12345", "https://podcasts.apple.com/cn/podcast/name/id0",
            "https://podcasts.apple.com/cn/podcast/name/id-1", "https://podcasts.apple.com/cn/podcast/name/id１２３",
            "https://podcasts.apple.com/cn/podcast/name/id12345/extra", "https://podcasts.apple.com:444/cn/podcast/name/id12345",
            "https://user:password@podcasts.apple.com/cn/podcast/name/id12345", "file:///cn/podcast/name/id12345",
        )) assertTrue(source, runCatching { resolver.resolve(source) }.exceptionOrNull() is PlatformFeedException)
    }

    @Test fun missingExactCollectionInvalidFeedsAndLookupErrorsFailWithoutRssRequest() = runBlocking {
        val invalid = listOf(
            directory(item(999, "https://publisher.example/rss")),
            directory(item(12345, "https://podcasts.apple.com/us/podcast/name/id12345")),
            directory(item(12345, "https://user:password@publisher.example/rss")),
            directory(item(12345, "file:///private/feed.xml")),
            directory(item(12345, "relative.xml")),
            """{"results":[{"kind":"podcast","collectionId":"12345","feedUrl":"https://publisher.example/rss"}]}""",
            """{"results":[{"kind":"podcast","collectionId":12345}]}""", "{}", "not json",
        )
        for (body in invalid) {
            var calls = 0
            val resolver = ApplePodcastResolver(PlatformHttpTransport { url, _ -> calls++; response(url, body) })
            assertTrue(body, runCatching { resolver.resolve(SHARE) }.exceptionOrNull() is PlatformFeedException)
            assertEquals(1, calls)
        }
        for (status in listOf(403, 404, 429, 503)) {
            val resolver = ApplePodcastResolver(PlatformHttpTransport { url, _ -> PlatformHttpResponse(status, url, byteArrayOf(1)) })
            assertTrue(runCatching { resolver.resolve(SHARE) }.exceptionOrNull()?.message.orEmpty().contains(status.toString()))
        }
    }

    @Test fun arbitraryLookupRedirectAndHtmlRssAreRejected() = runBlocking {
        val redirected = ApplePodcastResolver(PlatformHttpTransport { _, _ ->
            response("https://evil.example/lookup", directory(item(12345, "https://publisher.example/rss")))
        })
        assertTrue(runCatching { redirected.resolve(SHARE) }.exceptionOrNull() is PlatformFeedException)
        val html = HttpPlatformFeedResolver(PlatformHttpTransport { url, _ ->
            response(url, if (url.toHttpUrl().host == "itunes.apple.com") directory(item(12345, "https://publisher.example/rss")) else "<html>Login</html>")
        })
        assertTrue(runCatching { html.resolve(SHARE, null) }.exceptionOrNull() is FeedParseException)
    }

    @Test fun cancellationIsNotReportedAsMissingPodcast() = runBlocking {
        val resolver = ApplePodcastResolver(PlatformHttpTransport { _, _ -> throw CancellationException("cancelled") })
        assertTrue(runCatching { resolver.resolve(SHARE) }.exceptionOrNull() is CancellationException)
    }

    private fun response(url: String, body: String) = PlatformHttpResponse(200, url, body.toByteArray())
    private fun directory(vararg items: JSONObject) = JSONObject().put("results", JSONArray(items)).toString()
    private fun item(id: Long, feed: String, kind: String = "podcast") = JSONObject()
        .put("kind", kind).put("collectionId", id).put("collectionName", "Directory title").put("feedUrl", feed)

    private companion object {
        const val SHARE = "https://podcasts.apple.com/us/podcast/name/id12345"
        const val RSS = """<rss version="2.0"><channel><title>Publisher title</title><item><guid>one</guid><title>Episode</title><enclosure url="audio.mp3" type="audio/mpeg"/></item></channel></rss>"""
    }
}
