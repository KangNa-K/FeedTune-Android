package cc.feedtune.android.data

import cc.feedtune.android.accounts.AccountResponse
import cc.feedtune.android.accounts.AccountTransport
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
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
class BilibiliChapterClientTest {
    private val bvid = "BV1234567890"
    private fun response(text: String, status: Int = 200) = AccountResponse(status, Headers.headersOf(), JSONObject(text))

    @Test fun identityRejectsForeignHostsAmbiguousPartsAndDirectCdnAddresses() {
        assertEquals(2, BilibiliChapterSource.fromUrl("https://www.bilibili.com/video/$bvid?p=2&cid=22")!!.page)
        for (url in listOf("https://bilibili.com.evil.test/video/$bvid", "https://cdn.bilivideo.com/video/$bvid",
            "https://www.bilibili.com/video/$bvid?p=0", "https://www.bilibili.com/video/$bvid?p=1&p=2",
            "https://user:secret@www.bilibili.com/video/$bvid", "https://www.bilibili.com/video/$bvid?cid=bad")) {
            assertNull(url, BilibiliChapterSource.fromUrl(url))
        }
    }

    @Test fun parserKeepsOnlyTypeTwoFiniteUniqueChaptersInsideDuration() {
        val chapters = BilibiliChapterParser.parse(JSONArray("""[
            {"type":1,"from":0,"content":"高光"},{"type":2,"from":10.5,"content":"  二\n段  "},
            {"type":2,"from":0,"content":"开场"},{"type":2,"from":10.5,"content":"重复"},
            {"type":2,"from":-1,"content":"负数"},{"type":2,"from":true,"content":"布尔值"},
            {"type":2,"from":30,"content":"超出长度"},{"type":2,"from":4,"content":"  "}
        ]"""), 30.0)
        assertEquals(listOf(0L, 10_500L), chapters.map { it.startMs })
        assertEquals("二 段", chapters.last().title)
    }

    @Test fun resolvesRequestedPartByPageNumberAndSharesSuccessfulCache() = runBlocking {
        val paths = mutableListOf<String>()
        val client = BilibiliChapterClient(AccountTransport { request ->
            paths += request.url.encodedPath
            assertEquals("SESSDATA=secret", request.header("Cookie"))
            if (request.url.encodedPath == "/x/web-interface/view")
                response("""{"code":0,"data":{"bvid":"$bvid","pages":[{"page":2,"cid":22,"duration":30},{"page":1,"cid":11,"duration":10}]}}""")
            else {
                assertEquals("22", request.url.queryParameter("cid"))
                response("""{"code":0,"data":{"view_points":[{"type":2,"from":2,"content":"第二 P"}]}}""")
            }
        }, { "SESSDATA=secret" })
        val source = BilibiliChapterSource.fromUrl("https://www.bilibili.com/video/$bvid?p=2")!!
        val first = async { client.chapters(source) }
        val second = async { client.chapters(source) }
        assertEquals(first.await(), second.await()); assertEquals(2, paths.size)
        assertEquals("第二 P", first.await().single().title)
    }

    @Test fun failedResponsesAreRetryableAndAccountChangesCannotReuseOldCache() = runBlocking {
        var cookie = "old"
        var calls = 0
        val client = BilibiliChapterClient(AccountTransport {
            calls++
            if (calls == 1) response("{}", 503) else response("""{"code":0,"data":{"view_points":[]}}""")
        }, { cookie })
        val source = BilibiliChapterSource.fromUrl("https://www.bilibili.com/video/$bvid?cid=11")!!
        try { client.chapters(source); fail("Expected failed lookup") } catch (_: IOException) { }
        assertTrue(client.chapters(source).isEmpty()); assertEquals(2, calls)
        assertTrue(client.chapters(source).isEmpty()); assertEquals(2, calls)
        cookie = "new"
        assertTrue(client.chapters(source).isEmpty()); assertEquals(3, calls)
    }
}
