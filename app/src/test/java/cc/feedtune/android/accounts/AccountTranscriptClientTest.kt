package cc.feedtune.android.accounts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.Request
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AccountTranscriptClientTest {
    private val eid = "0123456789abcdef01234567"
    private val pid = "abcdef0123456789abcdef01"
    private val other = "111111111111111111111111"
    private val account = XiaoyuzhouAccount("access", "refresh", "device")
    private fun source(locator: String? = null) = XiaoyuzhouTranscriptSource("xiaoyuzhou:$eid", "https://audio.example/a.mp3", transcriptUrl = locator)
    private fun response(text: String, status: Int = 200, headers: Headers = Headers.headersOf()) = AccountResponse(status, headers, JSONObject(text))
    private fun body(request: Request): JSONObject = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
    private fun client(transport: AccountTransport) = client(transport, PlatformContentTransport { error("No CDN request expected") })
    private fun client(transport: AccountTransport, resources: PlatformContentTransport) =
        AccountTranscriptClient(transport, resources, XiaoyuzhouContentBudget(0))

    @Test fun provenanceRejectsArbitraryHexGuidsAndConflictingPlatformIds() {
        assertNull(XiaoyuzhouIdentity.episode(eid, "https://wavpub.example/$eid.mp3", "https://rss.example/feed"))
        assertNull(XiaoyuzhouIdentity.episode("rss-guid", "https://media.xyzcdn.net/$pid/$eid.mp3"))
        assertNull(XiaoyuzhouIdentity.episode("xiaoyuzhou:$eid", "https://dts-api.xiaoyuzhoufm.com/track/$pid/$other"))
        assertNull(XiaoyuzhouIdentity.episode("https://www.xiaoyuzhoufm.com.evil.test/episode/$eid", ""))
        assertNull(XiaoyuzhouIdentity.episode("https://user:secret@www.xiaoyuzhoufm.com/episode/$eid", ""))
        assertEquals(eid, XiaoyuzhouIdentity.episode(eid, "https://audio.example/a.mp3", "https://feed.xyzfm.space/rss")!!.id)
        // The official tracking route carries an exact eid segment, followed by the media path.
        assertEquals(eid, XiaoyuzhouIdentity.episode("rss-guid", "https://dts-api.xiaoyuzhoufm.com/track/$pid/$eid/audio.mp3")?.id)
        assertNull(XiaoyuzhouIdentity.episode("rss-guid", "https://dts-api.xiaoyuzhoufm.com/track/$pid/$eid.mp3"))
    }

    @Test fun unknownIdentityAndMissingLoginNeverIssueRequests() = runBlocking {
        val client = client { error("No account request expected") }
        assertEquals(AccountContentOutcome.UnrecognizedSource, client.fetch(account, XiaoyuzhouTranscriptSource(eid, "https://audio.example/a.mp3")))
        assertEquals(AccountContentOutcome.LoginRequired, client.fetch(null, source()))
    }

    @Test fun nativeProtocolUsesDetailMediaThenTranscriptAndCookieFreeHighlightDownload() = runBlocking {
        val requests = mutableListOf<Request>()
        val client = client(AccountTransport { request ->
            requests += request
            assertEquals("access", request.header("x-jike-access-token"))
            assertEquals("device", request.header("x-jike-device-id"))
            when (request.url.encodedPath) {
                "/v1/episode/get" -> {
                    assertEquals("GET", request.method); assertEquals(eid, request.url.queryParameter("eid"))
                    response("""{"data":{"eid":"$eid","transcriptMediaId":"media-1"}}""")
                }
                "/v1/episode-transcript/get" -> {
                    assertEquals("POST", request.method)
                    assertEquals("media-1", body(request).getString("mediaId"))
                    assertEquals(eid, body(request).getString("eid"))
                    response("""{"data":{"data":{"highlightUrl":"https://media.xyzcdn.net/highlight.json","transcriptUrl":"https://media.xyzcdn.net/plain.json"}}}""")
                }
                else -> error("Unexpected request")
            }
        }, PlatformContentTransport { request ->
            assertEquals("/highlight.json", request.url.encodedPath)
            assertEquals(XiaoyuzhouAppIdentity.USER_AGENT, request.header("User-Agent"))
            assertNull(request.header("Cookie")); assertNull(request.header("x-jike-access-token")); assertNull(request.header("Authorization"))
            PlatformContentResponse(200, """[{"text":"你好，世界！","startMs":1200,"offsets":[{"word":"你好","ts":0},{"word":"世界","ts":400}]}]""".toByteArray())
        })
        val value = (client.fetch(account, source()) as AccountContentOutcome.Available).value
        assertEquals(2, requests.size)
        assertEquals(2, JSONObject(value.json).getInt("xiaoyuzhouHighlightVersion"))
        val segment = JSONObject(value.json).getJSONArray("segments").getJSONObject(0)
        assertEquals(1.2, segment.getDouble("startTime"), 0.0001)
        val words = segment.getJSONArray("words")
        assertEquals("你好，", words.getJSONObject(0).getString("body"))
        assertEquals("世界！", words.getJSONObject(1).getString("body"))
        assertEquals(1.6, words.getJSONObject(1).getDouble("startTime"), 0.0001)
        assertTrue(value.locator.contains("mediaId=media-1"))
        assertFalse(value.locator.contains("access"))
    }

    @Test fun highlightFailureFallsBackToParagraphWithoutMarkingUpgradeComplete() = runBlocking {
        var calls = 0
        val client = client(AccountTransport { response("""{"data":{"highlightUrl":"https://media.xyzcdn.net/h","transcriptUrl":"https://media.xyzcdn.net/p"}}""") },
            PlatformContentTransport { request ->
                calls++
                if (request.url.encodedPath == "/h") throw IOException("offline")
                PlatformContentResponse(200, """[{"text":"可用段落","startMs":1000}]""".toByteArray())
            })
        val value = (client.fetch(account, source(XiaoyuzhouIdentity.Episode(eid, "hint").transcriptLocator)) as AccountContentOutcome.Available).value
        assertEquals(2, calls); assertFalse(value.highlightChecked)
        assertFalse(JSONObject(value.json).has("xiaoyuzhouHighlightVersion"))
    }

    @Test fun onlyConfirmedMissingMediaIsAbsentAndFailuresAreDistinctWithoutRetry() = runBlocking {
        val expected = mapOf(401 to AccountContentOutcome.LoginRequired, 403 to AccountContentOutcome.Forbidden,
            412 to AccountContentOutcome.Forbidden, 429 to AccountContentOutcome.RateLimited(60), 503 to AccountContentOutcome.NetworkFailure)
        for ((status, outcome) in expected) {
            var calls = 0
            val client = client { calls++; response("{}", status, Headers.headersOf("Retry-After", "60")) }
            assertEquals(outcome, client.fetch(account, source())); assertEquals(1, calls)
        }
        assertEquals(AccountContentOutcome.Absent, client { response("""{"data":{"eid":"$eid"}}""") }.fetch(account, source()))
        assertEquals(AccountContentOutcome.InvalidResponse, client { response("""{"data":{"eid":"$other","media":{"id":"m"}}}""") }.fetch(account, source()))
        assertEquals(AccountContentOutcome.NetworkFailure, client { throw IOException("token secret must not escape") }.fetch(account, source()))
    }

    @Test fun staleHintIsResolvedOnceAndPermissionFailureWithoutHintDoesNotRetry() = runBlocking {
        val hints = mutableListOf<String>()
        var details = 0
        val client = client(AccountTransport { request ->
            if (request.url.encodedPath == "/v1/episode/get") {
                details++; response("""{"data":{"eid":"$eid","transcript":{"mediaId":"new"}}}""")
            } else {
                hints += body(request).getString("mediaId")
                if (hints.last() == "old") response("{}", 404)
                else response("""{"data":{"transcriptUrl":"https://media.xyzcdn.net/p"}}""")
            }
        }, PlatformContentTransport { PlatformContentResponse(200, """[{"text":"稿","startMs":0}]""".toByteArray()) })
        assertTrue(client.fetch(account, source(XiaoyuzhouIdentity.Episode(eid, "old").transcriptLocator)) is AccountContentOutcome.Available)
        assertEquals(listOf("old", "new"), hints); assertEquals(1, details)
        var denied = 0
        assertEquals(AccountContentOutcome.Forbidden, client { denied++; response("{}", 403) }
            .fetch(account, source()))
        assertEquals(1, denied)
    }

    @Test fun staleHintRejectedAsForbiddenRefreshesOnceButUnchangedHintRemainsForbidden() = runBlocking {
        val hints = mutableListOf<String>()
        var details = 0
        val client = client(AccountTransport { request ->
            when (request.url.encodedPath) {
                "/v1/episode/get" -> {
                    details++
                    response("""{"data":{"eid":"$eid","transcriptMediaId":"new"}}""")
                }
                "/v1/episode-transcript/get" -> {
                    val mediaId = body(request).getString("mediaId")
                    hints += mediaId
                    if (mediaId == "old") response("{}", 403)
                    else response("""{"data":{"transcriptUrl":"https://media.xyzcdn.net/p"}}""")
                }
                else -> error("Unexpected request")
            }
        }, PlatformContentTransport {
            PlatformContentResponse(200, """[{"text":"更新后的稿","startMs":0}]""".toByteArray())
        })

        val result = client.fetch(account, source(XiaoyuzhouIdentity.Episode(eid, "old").transcriptLocator))
        assertTrue(result is AccountContentOutcome.Available)
        assertEquals(listOf("old", "new"), hints)
        assertEquals(1, details)

        var unchangedRequests = 0
        val unchanged = client(AccountTransport { request ->
            unchangedRequests++
            if (request.url.encodedPath == "/v1/episode/get") {
                response("""{"data":{"eid":"$eid","transcriptMediaId":"old"}}""")
            } else response("{}", 403)
        }).fetch(account, source(XiaoyuzhouIdentity.Episode(eid, "old").transcriptLocator))
        assertEquals(AccountContentOutcome.Forbidden, unchanged)
        assertEquals(2, unchangedRequests)
    }

    @Test fun foreignOrInsecureCdnLinksAreInvalidAndNeverRequested() = runBlocking {
        for (url in listOf("https://xyzcdn.net.evil.test/p", "http://media.xyzcdn.net/p", "https://token@media.xyzcdn.net/p", "https://media.xyzcdn.net:444/p")) {
            val client = client { response(JSONObject().put("data", JSONObject().put("transcriptUrl", url)).toString()) }
            assertEquals(AccountContentOutcome.InvalidResponse, client.fetch(account, source(XiaoyuzhouIdentity.Episode(eid, "m").transcriptLocator)))
        }
    }

    @Test fun cancellationPropagatesInsteadOfReturningAbsentOrTryingFallback() = runBlocking {
        var downloads = 0
        val client = client(AccountTransport { response("""{"data":{"highlightUrl":"https://media.xyzcdn.net/h","transcriptUrl":"https://media.xyzcdn.net/p"}}""") },
            PlatformContentTransport { downloads++; throw CancellationException("cancel") })
        try { client.fetch(account, source(XiaoyuzhouIdentity.Episode(eid, "m").transcriptLocator)); fail("Cancellation expected") }
        catch (_: CancellationException) { }
        assertEquals(1, downloads)
    }

    @Test fun conversionPreservesUntimedPrefixPunctuationAndRejectsReversedTokenOrder() {
        val converted = JSONObject(XiaoyuzhouTranscriptConverter.convert("""[{"text":"开场，你好，世界！","startMs":2000,"speaker":"主持人","offsets":[{"word":"你好","ts":300},{"word":"不存在","ts":400},{"word":"世界","ts":600}]}]""", true))
        val row = converted.getJSONArray("segments").getJSONObject(0)
        assertEquals("主持人", row.getString("speaker"))
        val words = row.getJSONArray("words")
        assertEquals("开场，", words.getJSONObject(0).getString("body"))
        assertEquals(row.getString("body"), (0 until words.length()).joinToString("") { words.getJSONObject(it).getString("body") })
        val reversed = JSONObject(XiaoyuzhouTranscriptConverter.convert("""[{"text":"你好世界","startMs":0,"offsets":[{"word":"世界","ts":0},{"word":"你好","ts":100}]}]""", true))
        assertFalse(reversed.getJSONArray("segments").getJSONObject(0).has("words"))
    }
}
