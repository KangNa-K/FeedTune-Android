package cc.feedtune.android.data

import cc.feedtune.android.text.DescriptionChapterParser
import cc.feedtune.android.text.DocumentResourceException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class XiaoyuzhouEpisodeClientTest {
    private val episodeId = "6b03ca2b77e5b18a33315ae2"
    private val otherId = "66c0594c0ed65f2e6940fb70"
    private val pageUrl = "https://www.xiaoyuzhoufm.com/episode/$episodeId"

    @Test fun publicRequestNeedsNoAccountAndSendsOnlyHtmlAcceptHeader() = runBlocking {
        var calls = 0
        val client = client { url, headers ->
            calls++
            assertEquals(pageUrl, url)
            assertEquals(mapOf("Accept" to "text/html"), headers)
            response(page(episode().put("shownotes", "<p>公开简介</p>")))
        }

        assertEquals(XiaoyuzhouEpisodeNotes("公开简介", 60_000), client.notes(episodeId))
        assertEquals(1, calls)
    }

    @Test fun keepsOnlyTheEpisodesOwnTimelineAndPrefersShownotesOverShortDescription() = runBlocking {
        val html = page(episode().put("duration", 125.5)
            .put("shownotes", "<p>本期简介</p><p>00:00 开场</p><p>01:05 深入讨论</p>")
            .put("description", "短摘要"))

        val notes = clientReturning(html).notes(episodeId)

        assertEquals("本期简介\n\n00:00 开场\n\n01:05 深入讨论", notes.description)
        assertEquals(125_500L, notes.durationMs)
        assertEquals(listOf("开场", "深入讨论"),
            DescriptionChapterParser.parse(notes.description, notes.durationMs).map { it.title })
    }

    @Test fun notesWithoutATimelineStayChapterlessEvenWhenCommentsContainTimestamps() = runBlocking {
        // Synthetic notes for the reported episode, not a captured claim about its full wording.
        val html = page(episode().put("duration", 4265)
            .put("shownotes", "<p>文艺复兴！本期一起聊聊古早网络流行语。</p>")
            .put("description", "短摘要")
            .put("comments", JSONArray().put(JSONObject().put("text", "00:00 评论中的开场"))),
            "<section id='comments'>01:00 网友时间轴</section>")

        val notes = clientReturning(html).notes(episodeId)

        assertEquals("文艺复兴！本期一起聊聊古早网络流行语。", notes.description)
        assertEquals(4_265_000L, notes.durationMs)
        assertTrue(DescriptionChapterParser.parse(notes.description, notes.durationMs).isEmpty())
    }

    @Test fun cleansHtmlEntitiesBlocksAndUnsafeMarkup() = runBlocking {
        val html = page(episode().put("shownotes",
            "<p>甲&nbsp;&amp;&nbsp;乙 &#x4E2D;&#25991; &quot;访谈&quot;</p>" +
                "<p>00:30 &lt;话题&gt; &#39;开始&#39;</p>" +
                "<script>00:40 不要读取脚本</script><style>不要读取样式</style>"))

        val notes = clientReturning(html).notes(episodeId)

        assertEquals("甲 & 乙 中文 \"访谈\"\n\n00:30 <话题> '开始'", notes.description)
        assertFalse(notes.description.contains("不要读取"))
    }

    @Test fun missingNullBlankOrNonStringShownotesFallBackToDescription() = runBlocking {
        for (shownotes in listOf(null, JSONObject.NULL, "", " \n\t", 42, JSONObject())) {
            val episode = episode().put("description", "<p>00:00 简介中的时间轴 &amp; 内容</p>")
            if (shownotes != null) episode.put("shownotes", shownotes)

            val notes = clientReturning(page(episode)).notes(episodeId)

            assertEquals("00:00 简介中的时间轴 & 内容", notes.description)
        }
    }

    @Test fun validShownotesDoNotRequireADescriptionOrPodcastObject() = runBlocking {
        val episode = JSONObject().put("eid", episodeId).put("shownotes", "完整简介")

        assertEquals(XiaoyuzhouEpisodeNotes("完整简介", 0), clientReturning(page(episode)).notes(episodeId))
    }

    @Test fun explicitlyEmptyDescriptionIsAValidChapterlessResult() = runBlocking {
        val notes = clientReturning(page(episode().put("shownotes", " ").put("description", "")))
            .notes(episodeId)

        assertEquals("", notes.description)
        assertTrue(DescriptionChapterParser.parse(notes.description, notes.durationMs).isEmpty())
    }

    @Test fun missingOrInvalidDescriptionIsATypedFailureWhenShownotesAreUnavailable() = runBlocking {
        for (description in listOf(null, JSONObject.NULL, 42, JSONArray(), JSONObject())) {
            val episode = episode().apply { remove("description") }
            if (description != null) episode.put("description", description)

            assertTrue(failure { clientReturning(page(episode)).notes(episodeId) } is DocumentResourceException)
        }
    }

    @Test fun invalidIdsAreRejectedBeforeAnyRequest() = runBlocking {
        var calls = 0
        val client = client { _, _ -> calls++; error("Invalid ID must not be requested") }
        for (id in listOf("", " $episodeId", "$episodeId ", episodeId.uppercase(),
            episodeId.dropLast(1), "${episodeId}0", "g".repeat(24), pageUrl, "../$episodeId")) {
            assertTrue(id, failure { client.notes(id) } is DocumentResourceException)
        }
        assertEquals(0, calls)
    }

    @Test fun missingWrongTypeOrMismatchedEidCannotUseOtherMatchingPageData() = runBlocking {
        for (eid in listOf(null, JSONObject.NULL, 123, otherId, episodeId.uppercase(), " $episodeId")) {
            val episode = episode().apply { remove("eid") }
            if (eid != null) episode.put("eid", eid)
            val root = JSONObject().put("eid", episodeId).put("props", JSONObject().put("pageProps",
                JSONObject().put("episode", episode).put("comments", JSONArray().put(
                    JSONObject().put("eid", episodeId).put("shownotes", "00:00 错误来源")))))
            val html = "<script id='__NEXT_DATA__'>$root</script>"

            assertTrue(failure { clientReturning(html).notes(episodeId) } is DocumentResourceException)
        }
    }

    @Test fun acceptsOnlyOfficialHttpsEpisodeRedirectsWithTheSameIdAndDefaultPort() = runBlocking {
        for (finalUrl in listOf(pageUrl, "$pageUrl/", "$pageUrl?utm_source=share",
            "https://www.xiaoyuzhoufm.com:443/episode/$episodeId",
            "https://xiaoyuzhoufm.com/episode/$episodeId")) {
            val client = client { _, _ -> response(page(episode()), finalUrl = finalUrl) }

            assertEquals(finalUrl, "简短介绍", client.notes(episodeId).description)
        }
    }

    @Test fun rejectsForeignInsecureCredentialedWrongPortAndWrongEpisodeRedirects() = runBlocking {
        for (finalUrl in listOf(
            "https://example.com/episode/$episodeId",
            "https://www.xiaoyuzhoufm.com.example.com/episode/$episodeId",
            "https://api.xiaoyuzhoufm.com/episode/$episodeId",
            "http://www.xiaoyuzhoufm.com/episode/$episodeId",
            "https://www.xiaoyuzhoufm.com:444/episode/$episodeId",
            "https://user:secret@www.xiaoyuzhoufm.com/episode/$episodeId",
            "https://www.xiaoyuzhoufm.com/episode/$otherId",
            "https://www.xiaoyuzhoufm.com/podcast/$episodeId",
            "$pageUrl/comments", "$pageUrl//", "https://www.xiaoyuzhoufm.com/episode/%36${episodeId.drop(1)}",
            "/episode/$episodeId", "not a URL", "file:///episode/$episodeId",
        )) {
            val client = client { _, _ -> response(page(episode()), finalUrl = finalUrl) }

            assertTrue(finalUrl, failure { client.notes(episodeId) } is DocumentResourceException)
        }
    }

    @Test fun missingNextDataMalformedJsonAndMissingEpisodeAreTypedFailures() = runBlocking {
        for (html in listOf(
            "", "<html><body>验证页面</body></html>",
            "<script data-id='__NEXT_DATA__'>{}</script>",
            "<script id='__NEXT_DATA__'>{not json</script>",
            "<script id='__NEXT_DATA__'>[]</script>",
            "<script id='__NEXT_DATA__'>{}</script>",
            "<script id='__NEXT_DATA__'>{\"props\":{\"pageProps\":{\"episode\":null}}}</script>",
            "<script id='__NEXT_DATA__'>{\"props\":{\"pageProps\":{\"episode\":[]}}}</script>",
        )) {
            assertTrue(html, failure { clientReturning(html).notes(episodeId) } is DocumentResourceException)
        }
    }

    @Test fun acceptsMultilineNextDataWithEitherQuoteStyleAndReorderedAttributes() = runBlocking {
        val root = JSONObject().put("props", JSONObject().put("pageProps", JSONObject().put("episode", episode())))
        val html = "<HTML><SCRIPT type='application/json' nonce='test' ID = '__NEXT_DATA__'>\n$root\n</SCRIPT ></HTML>"

        assertEquals("简短介绍", clientReturning(html).notes(episodeId).description)
    }

    @Test fun httpFailuresAreTypedAndNeverParsedAsSuccessfulNotes() = runBlocking {
        for (status in listOf(301, 302, 400, 401, 403, 404, 410, 429, 500, 503)) {
            val client = client { _, _ -> response(page(episode()), code = status) }

            val error = failure { client.notes(episodeId) }

            assertTrue(error is DocumentResourceException)
            assertTrue(error.message.orEmpty().contains(status.toString()))
        }
    }

    @Test fun ioFailurePropagatesAndDoesNotPreventAnExplicitRetry() = runBlocking {
        var calls = 0
        val expected = IOException("offline")
        val client = client { _, _ ->
            calls++
            if (calls == 1) throw expected
            response(page(episode()))
        }

        assertSame(expected, failure { client.notes(episodeId) })
        assertEquals("简短介绍", client.notes(episodeId).description)
        assertEquals(2, calls)
    }

    @Test fun acceptsExactlyFourMiBAndRejectsOneAdditionalByte() = runBlocking {
        val html = page(episode())
        val body = (" ".repeat(MAX_RESPONSE_BYTES - html.toByteArray(Charsets.UTF_8).size) + html)
            .toByteArray(Charsets.UTF_8)
        val atLimit = client { _, _ -> PlatformHttpResponse(200, pageUrl, body) }
        val overLimit = client { _, _ -> PlatformHttpResponse(200, pageUrl, body + byteArrayOf(32)) }

        assertEquals(MAX_RESPONSE_BYTES, body.size)
        assertEquals("简短介绍", atLimit.notes(episodeId).description)
        assertTrue(failure { overLimit.notes(episodeId) } is DocumentResourceException)
    }

    @Test fun sizeLimitCountsUtf8BytesInsteadOfCharacters() = runBlocking {
        val html = page(episode().put("shownotes", "中".repeat(MAX_RESPONSE_BYTES / 3 + 1)))
        assertTrue(html.length < MAX_RESPONSE_BYTES)
        assertTrue(html.toByteArray(Charsets.UTF_8).size > MAX_RESPONSE_BYTES)

        assertTrue(failure { clientReturning(html).notes(episodeId) } is DocumentResourceException)
    }

    @Test fun malformedUtf8IsATypedFormatFailure() = runBlocking {
        val client = client { _, _ ->
            PlatformHttpResponse(200, pageUrl, page(episode()).toByteArray(Charsets.UTF_8) + byteArrayOf(0xff.toByte()))
        }

        assertTrue(failure { client.notes(episodeId) } is DocumentResourceException)
    }

    @Test fun absentNonpositiveNonfiniteOrOverflowingDurationBecomesZero() = runBlocking {
        for (duration in listOf(null, JSONObject.NULL, 0, -1, true, "bad", "NaN", "Infinity", "-Infinity", 1e308)) {
            val episode = episode().apply { remove("duration") }
            if (duration != null) episode.put("duration", duration)

            assertEquals("duration=$duration", 0L, clientReturning(page(episode)).notes(episodeId).durationMs)
        }
    }

    @Test fun positiveFractionalSecondsAreConvertedToMilliseconds() = runBlocking {
        for ((seconds, milliseconds) in listOf(0.125 to 125L, 1.2345 to 1234L, 4265.0 to 4_265_000L)) {
            assertEquals(milliseconds,
                clientReturning(page(episode().put("duration", seconds))).notes(episodeId).durationMs)
        }
    }

    @Test fun transportCancellationPropagatesUnchangedWithoutRetry() = runBlocking {
        val cancelled = CancellationException("cancelled")
        var calls = 0
        val client = client { _, _ -> calls++; throw cancelled }

        assertSame(cancelled, failure { client.notes(episodeId) })
        assertEquals(1, calls)
    }

    @Test fun anAlreadyCancelledCallerDoesNotStartARequest() = runBlocking {
        var calls = 0
        val client = client { _, _ -> calls++; response(page(episode())) }
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().cancel()
            client.notes(episodeId)
            error("Cancelled caller must not receive notes")
        }
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(0, calls)
    }

    @Test fun cancellationWhileWaitingDoesNotBecomeAnEmptySuccessfulResult() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var calls = 0
        val client = client { _, _ -> calls++; started.complete(Unit); awaitCancellation() }
        val pending = async { client.notes(episodeId) }
        started.await()
        pending.cancel()

        assertTrue(failure { pending.await() } is CancellationException)
        assertEquals(1, calls)
    }

    @Test fun cancellationBeforeAResponseIsParsedStillPropagates() = runBlocking {
        var returned = false
        val client = client { _, _ ->
            currentCoroutineContext().cancel()
            response(page(episode()))
        }
        val job = launch {
            client.notes(episodeId)
            returned = true
        }
        job.join()

        assertTrue(job.isCancelled)
        assertFalse(returned)
    }

    private fun episode() = JSONObject().put("eid", episodeId).put("description", "简短介绍").put("duration", 60)

    private fun page(episode: JSONObject, otherHtml: String = ""): String {
        val root = JSONObject().put("props", JSONObject().put("pageProps", JSONObject().put("episode", episode)))
        val embeddedJson = root.toString().replace("<", "\\u003c")
        return "<html><head><script id=\"__NEXT_DATA__\" type=\"application/json\">$embeddedJson</script></head>" +
            "<body>$otherHtml</body></html>"
    }

    private fun response(html: String, code: Int = 200, finalUrl: String = pageUrl) =
        PlatformHttpResponse(code, finalUrl, html.toByteArray(Charsets.UTF_8))

    private fun clientReturning(html: String) = client { _, _ -> response(html) }

    private fun client(handler: suspend (String, Map<String, String>) -> PlatformHttpResponse) =
        XiaoyuzhouEpisodeClient(PlatformHttpTransport(handler))

    private suspend fun failure(block: suspend () -> Any?): Throwable {
        try {
            block()
        } catch (error: Throwable) {
            return error
        }
        throw AssertionError("Expected request to fail")
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
    }
}
