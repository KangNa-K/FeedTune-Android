package cc.feedtune.android.data

import cc.feedtune.android.accounts.PlatformContentResponse
import cc.feedtune.android.accounts.PlatformContentTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class BilibiliSponsorClientTest {
    private val bvid = "BV1234567890"

    @Test fun parserFiltersVideoCidCategoryAndActionAndMergesOnlyValidRanges() {
        val segments = BilibiliSponsorClient.parse("""[
            {"videoID":"other","segments":[{"cid":22,"category":"sponsor","actionType":"skip","segment":[0,100]}]},
            {"videoID":"$bvid","segments":[
              {"cid":22,"category":"sponsor","actionType":"skip","segment":[10,20]},
              {"cid":"22","category":"sponsor","actionType":"skip","segment":[18,25]},
              {"cid":11,"category":"sponsor","actionType":"skip","segment":[1,8]},
              {"cid":22,"category":"intro","actionType":"skip","segment":[1,8]},
              {"cid":22,"category":"sponsor","actionType":"mute","segment":[1,8]},
              {"cid":22,"category":"sponsor","actionType":"skip","segment":[-1,8]},
              {"cid":22,"category":"sponsor","actionType":"skip","segment":[50,40]}
            ]}
        ]""", bvid, 22)
        assertEquals(listOf(BilibiliSponsorSegment(10_000, 25_000)), segments)
    }

    @Test fun hashBucketRequestsExcludePrivateQueryAndCredentialsAndUseHttpsMirrorFallback() = runBlocking {
        val urls = mutableListOf<String>()
        val client = BilibiliSponsorClient(PlatformContentTransport { request ->
            urls += request.url.toString()
            assertNull(request.header("Cookie")); assertNull(request.header("Authorization"))
            assertTrue(request.url.isHttps)
            if (urls.size == 1) PlatformContentResponse(503, byteArrayOf()) else PlatformContentResponse(404, byteArrayOf())
        })
        val source = BilibiliChapterSource.fromUrl("https://www.bilibili.com/video/$bvid?p=2&cid=22&private=secret")!!
        assertTrue(client.segments(source).isEmpty())
        assertEquals(2, urls.size)
        val prefix = MessageDigest.getInstance("SHA-256").digest(bvid.toByteArray()).take(2).joinToString("") { "%02x".format(it.toInt() and 255) }
        assertTrue(urls.all { it.endsWith("/api/skipSegments/$prefix") && "secret" !in it && bvid !in it })
    }

    @Test fun unknownCidResolvesTheRequestedPageBeforeSponsorQuery() = runBlocking {
        var calls = 0
        val client = BilibiliSponsorClient(PlatformContentTransport { request ->
            calls++
            val text = if (request.url.host == "api.bilibili.com")
                """{"code":0,"data":{"bvid":"$bvid","pages":[{"page":1,"cid":11},{"page":2,"cid":22}]}}"""
            else """[{"videoID":"$bvid","segments":[{"cid":22,"category":"sponsor","actionType":"skip","segment":[1,2]}]}]"""
            PlatformContentResponse(200, text.toByteArray())
        })
        assertEquals(listOf(BilibiliSponsorSegment(1000, 2000)), client.segments(BilibiliChapterSource.fromUrl("https://www.bilibili.com/video/$bvid?p=2")!!))
        assertEquals(2, calls)
    }

    @Test fun skipTargetClampsDurationAndAllowsExplicitReplay() {
        val segment = BilibiliSponsorSegment(1000, 5000)
        assertEquals(4000L, BilibiliSponsorSegment.skipTarget(2000, 4000, listOf(segment)))
        assertNull(BilibiliSponsorSegment.skipTarget(2000, 4000, listOf(segment), replaying = segment))
        assertNull(BilibiliSponsorSegment.skipTarget(5000, 10_000, listOf(segment)))
    }

    @Test fun cancellationNeverTriesAnotherMirror() = runBlocking {
        var calls = 0
        val client = BilibiliSponsorClient(PlatformContentTransport { calls++; throw CancellationException("cancel") })
        try { client.segments(BilibiliChapterSource.fromUrl("https://www.bilibili.com/video/$bvid?cid=22")!!); fail("Expected cancellation") }
        catch (_: CancellationException) { }
        assertEquals(1, calls)
    }
}
