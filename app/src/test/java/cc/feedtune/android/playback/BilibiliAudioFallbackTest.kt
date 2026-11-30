package cc.feedtune.android.playback

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class BilibiliAudioFallbackTest {
    @Test fun ordinaryAudioStillPrefersActual320KbpsAndKeepsAllValidatedMirrors() {
        val resolver = resolver("""{"dash":{"audio":[
            {"id":30280,"bandwidth":192000,"base_url":"https://cdn.bilivideo.com/192.m4s"},
            {"bandwidth":400000,"base_url":"https://cdn.bilivideo.com/400.m4s"},
            {"bandwidth":320000,"base_url":"https://cdn.bilivideo.com/320.m4s?deadline=4102444800","backupUrl":[
                "https://backup.bilivideo.cn/320.m4s?deadline=4102444700","https://evil.example/file","https://cdn.bilivideo.com/320.m4s?deadline=4102444800"]}
        ],"flac":{"audio":{"base_url":"https://cdn.bilivideo.com/lossless.m4s"}}}}""")
        val result = resolver.resolveAudioCandidates(STABLE)!!
        assertEquals(listOf("https://cdn.bilivideo.com/320.m4s?deadline=4102444800", "https://backup.bilivideo.cn/320.m4s?deadline=4102444700"), result.urls)
        assertEquals(4102444700000L, result.expiresAt)
    }

    @Test fun absentOrUnusableOrdinaryAudioCanUseFlacAndDolbyTracks() {
        val flac = resolver("""{"dash":{"audio":[{"base_url":"file:///tmp/private"}],"flac":{"audio":{
            "baseUrl":"https://cdn.bilivideo.cn/lossless.m4s","backup_url":["https://backup.bilivideo.com/lossless.m4s"]}}}}""")
        assertEquals(listOf("https://cdn.bilivideo.cn/lossless.m4s", "https://backup.bilivideo.com/lossless.m4s"),
            flac.resolveAudioCandidates(STABLE)!!.urls)
        val dolby = resolver("""{"dash":{"dolby":{"audio":[
            {"bandwidth":128000,"base_url":"https://cdn.bilivideo.com/low.m4s"},
            {"bandwidth":448000,"base_url":"https://cdn.bilivideo.com/dolby.m4s"}]}}}""")
        assertEquals("https://cdn.bilivideo.com/dolby.m4s", dolby.resolveAudioCandidates(STABLE)!!.urls.first())
    }

    @Test fun successfulWbiResponseWithoutAudioRetriesLegacyThenExplicitProgressiveMp4() {
        val requests = mutableListOf<String>()
        val resolver = BilibiliAudioUrlResolver(requestOverride = { url, _ ->
            requests += url
            val parsed = url.toHttpUrl()
            if (parsed.encodedPath.endsWith("/nav")) nav() else if (parsed.queryParameter("fnval") == "1") {
                assertEquals("html5", parsed.queryParameter("platform"))
                assertEquals("7788", parsed.queryParameter("cid"))
                root("""{"durl":[{"url":"https://cdn.bilivideo.com/complete.mp4","backup_url":["https://backup.bilivideo.com/complete.mp4"]}]}""")
            } else root("""{"dash":{"audio":[]}}""")
        })
        assertEquals(listOf("https://cdn.bilivideo.com/complete.mp4", "https://backup.bilivideo.com/complete.mp4"),
            resolver.resolveAudioCandidates(STABLE)!!.urls)
        assertEquals(4, requests.size)
        assertTrue(requests[1].contains("/wbi/playurl"))
        assertTrue(requests[2].toHttpUrl().encodedPath == "/x/player/playurl")
    }

    @Test fun failedWbiSigningFallsBackToPublicLegacyEndpointUsingSameCookieSnapshot() {
        val requests = mutableListOf<String>()
        val resolver = BilibiliAudioUrlResolver(cookieProvider = { "SESSDATA=fixture" }, requestOverride = { url, headers ->
            requests += url
            assertEquals("SESSDATA=fixture", headers["Cookie"])
            if (url.contains("/nav")) JSONObject().put("code", -101).put("data", JSONObject()) else
                root("""{"durl":[{"url":"https://cdn.bilivideo.com/complete.mp4"}]}""")
        })
        assertEquals("https://cdn.bilivideo.com/complete.mp4", resolver.resolveAudioCandidates(STABLE)!!.urls.first())
        assertTrue(requests.last().toHttpUrl().encodedPath == "/x/player/playurl")
    }

    @Test fun sequentialDurlFragmentsAreNeverMistakenForCompleteFileMirrors() {
        val resolver = resolver("""{"durl":[{"order":1,"url":"https://cdn.bilivideo.com/part1.flv"},
            {"order":2,"url":"https://cdn.bilivideo.com/part2.flv"}]}""")
        assertThrows(IOException::class.java) { resolver.resolveAudioCandidates(STABLE) }
    }

    @Test fun previewResponseDoesNotTriggerAnyAlternateFormatRequest() {
        for ((key, value) in listOf("is_preview" to "true", "isPreview" to "true", "is_preview" to "1")) {
            var playCalls = 0
            val resolver = BilibiliAudioUrlResolver(requestOverride = { url, _ ->
                if (url.contains("/nav")) nav() else {
                    playCalls++
                    root("""{"$key":$value,"durl":[{"url":"https://cdn.bilivideo.com/trial.mp4"}]}""")
                }
            })
            assertTrue(assertThrows(IOException::class.java) { resolver.resolveAudioCandidates(STABLE) }.message.orEmpty().contains("试听"))
            assertEquals(1, playCalls)
        }
    }

    @Test fun unsafeCandidatesAreRejectedInEveryFallbackShape() {
        for (url in listOf("http://cdn.bilivideo.com/a", "https://bilivideo.com.evil.example/a", "https://user:secret@cdn.bilivideo.com/a", "file:///private/a")) {
            val resolver = resolver("""{"dash":{"flac":{"audio":{"base_url":"$url"}},"dolby":{"audio":[{"baseUrl":"$url"}]}},"durl":[{"url":"$url"}]}""")
            assertThrows(IOException::class.java) { resolver.resolveAudioCandidates(STABLE) }
        }
    }

    private fun resolver(data: String) = BilibiliAudioUrlResolver(requestOverride = { url, _ -> if (url.contains("/nav")) nav() else root(data) })
    private fun root(data: String) = JSONObject().put("code", 0).put("data", JSONObject(data))
    private fun nav() = JSONObject().put("code", -101).put("data", JSONObject().put("wbi_img", JSONObject()
        .put("img_url", "https://i0.hdslb.com/bfs/wbi/0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.jpg")
        .put("sub_url", "https://i0.hdslb.com/bfs/wbi/abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789abcdefghijklmnop.png")))

    private companion object { const val STABLE = "https://www.bilibili.com/video/BV1xx411c7mD?cid=7788" }
}
