package cc.feedtune.android.accounts

import cc.feedtune.android.data.playableFeed
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class XiaoyuzhouCatalogueClientTest {
    private val pid = "0123456789abcdef01234567"
    private val free = "111111111111111111111111"
    private val paid = "222222222222222222222222"
    private val account = XiaoyuzhouAccount("access", "refresh", "device")
    private fun response(json: String, status: Int = 200) = AccountResponse(status, Headers.headersOf(), JSONObject(json))

    @Test fun paginatedAccountCataloguePreservesPaidRowsAndNeverTurnsTheirPreviewIntoPlayableAudio() = runBlocking {
        var pages = 0
        val client = XiaoyuzhouCatalogueClient(AccountTransport { request ->
            assertEquals("api.xiaoyuzhoufm.com", request.url.host)
            assertEquals("access", request.header("x-jike-access-token"))
            if (request.url.encodedPath == "/v1/podcast/get") response("""{"data":{"pid":"$pid","title":"节目","author":"作者","episodeCount":2}}""")
            else {
                val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                assertEquals("100", body.getString("limit")); assertEquals("desc", body.getString("order"))
                if (pages++ == 0) response("""{"data":[{"eid":"$free","pid":"another-co-creator","title":"免费","status":"NORMAL","payType":"FREE","media":{"id":"m","source":{"url":"https://media.xyzcdn.net/full","mode":"PUBLIC"}}}],"loadMoreKey":{"id":"next","direction":"desc"}}""")
                else {
                    assertEquals("next", body.getJSONObject("loadMoreKey").getString("id"))
                    response("""{"data":[{"eid":"$paid","title":"付费","payType":"PAY","media":{"source":{"url":"https://media.xyzcdn.net/preview","mode":"PUBLIC"}}},{"eid":"$free","title":"重复"}]}""")
                }
            }
        }, XiaoyuzhouContentBudget(0))
        val catalog = (client.fetch(account, pid) as AccountContentOutcome.Available).value
        assertEquals(2, pages); assertEquals(2, catalog.entries.size); assertTrue(catalog.containsPaidEpisodes)
        val paidRow = catalog.entries.single { it.isPaid }
        assertNull(paidRow.audioUrl); assertEquals("https://www.xiaoyuzhoufm.com/episode/$paid", paidRow.officialUrl)
        assertEquals(1, catalog.playableFeed().episodes.size)
        assertTrue(catalog.playableFeed().episodes.single().transcriptUrl!!.contains("mediaId=m"))
    }

    @Test fun repeatedObjectCursorOrEmptyContinuationNeverReturnsPartialSuccess() = runBlocking {
        for (empty in listOf(false, true)) {
            var pages = 0
            val client = XiaoyuzhouCatalogueClient(AccountTransport { request ->
                if (request.url.encodedPath == "/v1/podcast/get") response("""{"data":{"pid":"$pid","title":"节目"}}""")
                else {
                    pages++
                    val rows = if (empty && pages > 1) "[]" else """[{"eid":"$paid","title":"付费","payType":"PAY"}]"""
                    response("""{"data":$rows,"loadMoreKey":{"same":1}}""")
                }
            }, XiaoyuzhouContentBudget(0))
            assertEquals(AccountContentOutcome.InvalidResponse, client.fetch(account, pid)); assertEquals(2, pages)
        }
    }

    @Test fun hiddenOrPrivateFreeMediaNeverAppearsAsAnOfficialFullEpisode() = runBlocking {
        val client = XiaoyuzhouCatalogueClient(AccountTransport { request ->
            if (request.url.encodedPath == "/v1/podcast/get") response("""{"data":{"pid":"$pid","title":"节目"}}""")
            else response("""{"data":[{"eid":"$free","title":"私密","isPrivateMedia":true,"media":{"source":{"url":"https://media.xyzcdn.net/preview"}}},{"eid":"$paid","title":"已删除","status":"DELETED","payType":"PAY"}]}""")
        }, XiaoyuzhouContentBudget(0))
        assertTrue((client.fetch(account, pid) as AccountContentOutcome.Available).value.entries.isEmpty())
    }

    @Test fun catalogueNeedsMatchingPodcastAndReturnsTypedFailureOnLaterPage() = runBlocking {
        val mismatch = XiaoyuzhouCatalogueClient(AccountTransport { response("""{"data":{"pid":"$free","title":"错误节目"}}""") }, XiaoyuzhouContentBudget(0))
        assertEquals(AccountContentOutcome.InvalidResponse, mismatch.fetch(account, pid))
        val denied = XiaoyuzhouCatalogueClient(AccountTransport { request ->
            if (request.url.encodedPath == "/v1/podcast/get") response("""{"data":{"pid":"$pid","title":"节目"}}""")
            else response("{}", 403)
        }, XiaoyuzhouContentBudget(0))
        assertEquals(AccountContentOutcome.Forbidden, denied.fetch(account, pid))
    }

    @Test fun paidCatalogueRemainsMetadataOnlyEvenWithAnExplicitFullGrantAndSignedUrl() = runBlocking {
        val client = XiaoyuzhouCatalogueClient(AccountTransport { request ->
            when (request.url.encodedPath) {
                "/v1/podcast/get" -> response("""{"data":{"pid":"$pid","title":"节目"}}""")
                "/v1/episode/list" -> response("""{"data":[{"eid":"$paid","title":"已购付费","payType":"PAY_EPISODE","trial":{"type":"ALL_ALLOWED"},"media":{"source":{"mode":"PUBLIC","url":"https://pmedia.xyzcdn.net/full?auth_key=fixture"}}}]}""")
                else -> error("Catalogue must not resolve or cache a private-media URL")
            }
        }, XiaoyuzhouContentBudget(0))
        val row = (client.fetch(account, pid) as AccountContentOutcome.Available).value.entries.single()
        assertTrue(row.isPaid)
        assertNull(row.audioUrl)
        assertFalse(row.transcriptLocator.contains("auth_key"))
    }
}
