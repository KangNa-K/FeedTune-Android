package cc.feedtune.android.playback

import cc.feedtune.android.network.PlatformRequestBlockedException
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class BilibiliAudioUrlResolverTest {
    @Test fun restrictedWbiPlayurlDoesNotRefreshNavOrTryLegacyOrProgressive() {
        for (code in listOf(-352, -412, -799, -509)) {
            val requests = mutableListOf<String>()
            val resolver = BilibiliAudioUrlResolver(requestOverride = { url, _ ->
                val path = url.toHttpUrl().encodedPath
                requests += path
                if (path == "/x/web-interface/nav") wbiNav()
                else JSONObject().put("code", code).put("message", "请求过于频繁")
            })

            val failure = runCatching {
                resolver.resolveAudioCandidates("https://www.bilibili.com/video/BV1xx411c7mD?cid=7788")
            }.exceptionOrNull()

            assertEquals("Code $code must not refresh nav or request another playurl endpoint or format",
                listOf("/x/web-interface/nav", "/x/player/wbi/playurl"), requests)
            assertTrue("Code $code must remain a restriction", failure is PlatformRequestBlockedException)
        }
    }

    @Test fun restrictedNavDoesNotRetryOrFallBackToPlayurl() {
        for (code in listOf(-352, -412, -799, -509)) {
            val requests = mutableListOf<String>()
            val resolver = BilibiliAudioUrlResolver(requestOverride = { url, _ ->
                requests += url.toHttpUrl().encodedPath
                wbiNav().put("code", code)
            })

            val failure = runCatching {
                resolver.resolveAudioCandidates("https://www.bilibili.com/video/BV1xx411c7mD?cid=7788")
            }.exceptionOrNull()

            assertEquals("Code $code must stop at nav even when signing images are present",
                listOf("/x/web-interface/nav"), requests)
            assertTrue("Code $code must remain a restriction", failure is PlatformRequestBlockedException)
        }
    }

    @Test fun restrictedLegacyPlayurlDoesNotTryProgressive() {
        for (code in listOf(-352, -412, -799, -509)) {
            val requests = mutableListOf<String>()
            val resolver = BilibiliAudioUrlResolver(requestOverride = { url, _ ->
                requests += url
                when (url.toHttpUrl().encodedPath) {
                    "/x/web-interface/nav" -> wbiNav()
                    "/x/player/wbi/playurl" -> JSONObject().put("code", 0)
                        .put("data", JSONObject().put("dash", JSONObject().put("audio", JSONArray())))
                    else -> JSONObject().put("code", code).put("message", "请求过于频繁")
                }
            })

            val failure = runCatching {
                resolver.resolveAudioCandidates("https://www.bilibili.com/video/BV1xx411c7mD?cid=7788")
            }.exceptionOrNull()

            assertEquals("Code $code must stop before the progressive request",
                listOf("/x/web-interface/nav", "/x/player/wbi/playurl", "/x/player/playurl"),
                requests.map { it.toHttpUrl().encodedPath })
            assertEquals("4048", requests.last().toHttpUrl().queryParameter("fnval"))
            assertTrue("Code $code must remain a restriction", failure is PlatformRequestBlockedException)
        }
    }

    @Test fun anonymousNavRetainsWbiKeyAcrossVideoResolutions() {
        val requests = mutableListOf<String>()
        val audioUrl = "https://primary.bilivideo.com/audio.m4s?deadline=4102444800"
        val resolver = BilibiliAudioUrlResolver(requestOverride = { url, headers ->
            requests += url
            assertNull(headers["Cookie"])
            if (url.toHttpUrl().encodedPath == "/x/web-interface/nav") wbiNav()
            else JSONObject().put("code", 0).put("data", JSONObject().put("dash", JSONObject().put("audio", JSONArray()
                .put(JSONObject().put("id", 30280).put("base_url", audioUrl)))))
        })

        for (cid in listOf(7788, 8899)) {
            assertEquals(listOf(audioUrl), resolver.resolveAudioCandidates(
                "https://www.bilibili.com/video/BV1xx411c7mD?cid=$cid")?.urls)
        }

        assertEquals(listOf("/x/web-interface/nav", "/x/player/wbi/playurl", "/x/player/wbi/playurl"),
            requests.map { it.toHttpUrl().encodedPath })
        assertEquals(listOf("7788", "8899"), requests.drop(1).map { it.toHttpUrl().queryParameter("cid") })
        assertTrue(requests.drop(1).all { !it.toHttpUrl().queryParameter("w_rid").isNullOrBlank() })
    }

    @Test fun oneResolutionUsesOneCookieSnapshotAndCannotCacheAcrossAnAccountSwitch() {
        val cookie = AtomicReference<String?>(null)
        val navEntered = CountDownLatch(1)
        val finishNav = CountDownLatch(1)
        val firstNav = AtomicBoolean(true)
        val observedCookies = mutableListOf<String?>()
        val resolver = BilibiliAudioUrlResolver(cookieProvider = cookie::get, requestOverride = { url, headers ->
            observedCookies += headers["Cookie"]
            if (url.contains("/nav")) {
                if (firstNav.compareAndSet(true, false)) {
                    navEntered.countDown()
                    check(finishNav.await(3, TimeUnit.SECONDS))
                }
                wbiNav()
            } else JSONObject().put("code", 0).put("data", JSONObject().put("dash", JSONObject().put("audio", JSONArray()
                .put(JSONObject().put("id", 30280).put("base_url", "https://primary.bilivideo.com/audio.m4s?deadline=4102444800")))))
        })
        val pool = Executors.newSingleThreadExecutor()
        val stable = "https://www.bilibili.com/video/BV1xx411c7mD?cid=7788"
        try {
            val pending = pool.submit<BilibiliResolvedAudio?> { resolver.resolveAudioCandidates(stable) }
            assertTrue(navEntered.await(3, TimeUnit.SECONDS))
            cookie.set("SESSDATA=account-a")
            finishNav.countDown()
            val failure = runCatching { pending.get(3, TimeUnit.SECONDS) }.exceptionOrNull()
            assertTrue(failure is ExecutionException && failure.cause is IOException)
            assertTrue("Every request in the abandoned resolution uses the original anonymous snapshot", observedCookies.all { it == null })

            cookie.set(null)
            assertTrue(resolver.resolveAudioCandidates(stable)?.urls?.isNotEmpty() == true)
        } finally {
            finishNav.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun loginAndLogoutInvalidateResolvedAudioAndAttachCredentialsOnlyToApiRequests() {
        var cookie: String? = null
        var playRequests = 0
        val observedCookies = mutableListOf<String?>()
        val resolver = BilibiliAudioUrlResolver(cookieProvider = { cookie }, requestOverride = { url, headers ->
            observedCookies += headers["Cookie"]
            if (url.contains("/nav")) wbiNav() else {
                playRequests++
                JSONObject().put("code", 0).put("data", JSONObject().put("dash", JSONObject().put("audio", JSONArray()
                    .put(JSONObject().put("id", 30280).put("base_url", "https://primary.bilivideo.com/audio-$playRequests.m4s?deadline=4102444800")))))
            }
        })
        val stable = "https://www.bilibili.com/video/BV1xx411c7mD?cid=7788"
        resolver.resolveAudioCandidates(stable)
        cookie = "SESSDATA=account-a"
        val loggedIn = resolver.resolveAudioCandidates(stable)
        assertEquals(2, playRequests)
        assertEquals("SESSDATA=account-a", observedCookies.last())
        val spec = resolver.resolveDataSpec(androidx.media3.datasource.DataSpec.Builder().setUri(stable).build())
        assertTrue(spec.httpRequestHeaders.keys.none { it.equals("Cookie", true) })
        cookie = null
        resolver.resolveAudioCandidates(stable)
        // The anonymous result can be reused; the authenticated result cannot escape into it.
        assertTrue(resolver.resolveAudioCandidates(stable) != loggedIn)
        resolver.invalidate(stable)
        resolver.resolveAudioCandidates(stable)
        assertNull(observedCookies.last())
    }

    @Test fun stableVideoUrlResolvesToShortLivedPublicAudioOnlyAtPlaybackTime() {
        val requests = mutableListOf<String>()
        val resolver = BilibiliAudioUrlResolver(requestOverride = { url, _ ->
            requests += url
            when {
                url.startsWith("https://api.bilibili.com/x/web-interface/nav") -> JSONObject()
                    .put("code", -101)
                    .put("data", JSONObject().put("wbi_img", JSONObject()
                        .put("img_url", "https://i0.hdslb.com/bfs/wbi/0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.jpg")
                        .put("sub_url", "https://i0.hdslb.com/bfs/wbi/abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789abcdefghijklmnop.png")))
                url.startsWith("https://api.bilibili.com/x/player/wbi/playurl") -> JSONObject()
                    .put("code", 0)
                    .put("data", JSONObject().put("dash", JSONObject().put("audio", JSONArray()
                        .put(JSONObject().put("id", 30216).put("bandwidth", 64_000)
                            .put("base_url", "https://upos-sz-mirrorcos.bilivideo.com/audio.mp4?deadline=4102444800"))
                        .put(JSONObject().put("id", 30280).put("bandwidth", 192_000)
                            .put("base_url", "https://upos-sz-mirrorcos.bilivideo.com/better.mp4?deadline=4102444800")))))
                else -> error("Unexpected Bilibili endpoint: ${url.substringBefore('?')}")
            }
        })
        val stable = "https://www.bilibili.com/video/BV1xx411c7mD?cid=7788"

        val first = resolver.resolveStableUrl(stable)
        val second = resolver.resolveStableUrl(stable)

        assertEquals("https://upos-sz-mirrorcos.bilivideo.com/better.mp4?deadline=4102444800", first)
        assertEquals(first, second)
        assertEquals(2, requests.size)
        assertTrue(requests.single { it.contains("wbi/playurl") }.contains("w_rid="))
        assertTrue(requests.none { it.contains("Cookie") })
    }

    @Test fun unrelatedAndUntrustedVideoUrlsAreNeverRewritten() {
        val resolver = BilibiliAudioUrlResolver(requestOverride = { _, _ -> error("Must not request") })
        assertEquals("https://example.com/video/BV1xx411c7mD?cid=7788",
            resolver.resolveStableUrl("https://example.com/video/BV1xx411c7mD?cid=7788"))
        assertEquals("https://www.bilibili.com/video/BAD?cid=7788",
            resolver.resolveStableUrl("https://www.bilibili.com/video/BAD?cid=7788"))
    }

    @Test fun acceptsCurrentBilivideoCnCdnHostsReturnedByPublicPlayurl() {
        val resolver = BilibiliAudioUrlResolver(requestOverride = { url, _ ->
            when {
                url.startsWith("https://api.bilibili.com/x/web-interface/nav") -> JSONObject()
                    .put("code", -101)
                    .put("data", JSONObject().put("wbi_img", JSONObject()
                        .put("img_url", "https://i0.hdslb.com/bfs/wbi/0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.jpg")
                        .put("sub_url", "https://i0.hdslb.com/bfs/wbi/abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789abcdefghijklmnop.png")))
                url.startsWith("https://api.bilibili.com/x/player/wbi/playurl") -> JSONObject()
                    .put("code", 0)
                    .put("data", JSONObject().put("dash", JSONObject().put("audio", JSONArray()
                        .put(JSONObject().put("id", 30280).put("bandwidth", 192_000)
                            .put("baseUrl", "https://xy36x249x83x75xy.mcdn.bilivideo.cn:8082/audio.m4s?deadline=4102444800")))))
                else -> error("Unexpected Bilibili endpoint: ${url.substringBefore('?')}")
            }
        })

        assertEquals(
            "https://xy36x249x83x75xy.mcdn.bilivideo.cn:8082/audio.m4s?deadline=4102444800",
            resolver.resolveStableUrl("https://www.bilibili.com/video/BV1xx411c7mD?cid=7788"),
        )
    }

    @Test fun keepsPrimaryAndBackupUrlsWhilePreservingStableRequestIdentity() {
        val primary = "https://primary.bilivideo.com/audio.m4s?deadline=4102444800"
        val backup = "https://backup.bilivideo.com/audio.m4s?deadline=4102444800"
        val resolver = BilibiliAudioUrlResolver(requestOverride = { url, _ ->
            when {
                url.startsWith("https://api.bilibili.com/x/web-interface/nav") -> wbiNav()
                url.startsWith("https://api.bilibili.com/x/player/wbi/playurl") -> JSONObject()
                    .put("code", 0)
                    .put("data", JSONObject().put("dash", JSONObject().put("audio", JSONArray()
                        .put(JSONObject().put("id", 30280).put("bandwidth", 192_000)
                            .put("base_url", primary)
                            .put("backup_url", JSONArray().put(backup))))))
                else -> error("Unexpected Bilibili endpoint: ${url.substringBefore('?')}")
            }
        })
        val stable = "https://www.bilibili.com/video/BV1xx411c7mD?cid=7788&p=2"

        val resolved = resolver.resolveAudioCandidates(stable)
        assertEquals(listOf(primary, backup), resolved?.urls)

        val spec = androidx.media3.datasource.DataSpec.Builder()
            .setUri(android.net.Uri.parse(stable)).setPosition(7).setLength(99).setKey("episode-7").build()
        val rewritten = resolver.resolveDataSpec(spec)
        assertEquals(stable, spec.uri.toString())
        assertEquals("episode-7", spec.key)
        assertEquals(7L, spec.position)
        assertEquals(99L, spec.length)
        assertEquals("episode-7", rewritten.key)
        assertEquals(7L, rewritten.position)
        assertEquals(99L, rewritten.length)
        assertEquals(BilibiliAudioRequestPolicy.USER_AGENT, rewritten.httpRequestHeaders["User-Agent"])
        assertEquals(BilibiliAudioRequestPolicy.REFERER, rewritten.httpRequestHeaders["Referer"])
        assertEquals(BilibiliAudioRequestPolicy.ORIGIN, rewritten.httpRequestHeaders["Origin"])
        assertEquals("*/*", rewritten.httpRequestHeaders["Accept"])
        assertEquals("identity", rewritten.httpRequestHeaders["Accept-Encoding"])
    }

    @Test fun simultaneousPreheatAndPlaybackShareOnePlayurlResolution() {
        val calls = AtomicInteger()
        val playurlEntered = CountDownLatch(1)
        val allowPlayurlToFinish = CountDownLatch(1)
        val resolver = BilibiliAudioUrlResolver(requestOverride = { url, _ ->
            calls.incrementAndGet()
            when {
                url.startsWith("https://api.bilibili.com/x/web-interface/nav") -> wbiNav()
                url.startsWith("https://api.bilibili.com/x/player/wbi/playurl") -> {
                    playurlEntered.countDown()
                    check(allowPlayurlToFinish.await(3, TimeUnit.SECONDS))
                    JSONObject().put("code", 0).put("data", JSONObject().put("dash", JSONObject().put("audio", JSONArray()
                        .put(JSONObject().put("id", 30280).put("bandwidth", 192_000)
                            .put("base_url", "https://primary.bilivideo.com/audio.m4s?deadline=4102444800")))))
                }
                else -> error("Unexpected Bilibili endpoint: ${url.substringBefore('?')}")
            }
        })
        val pool = Executors.newFixedThreadPool(2)
        val stable = "https://www.bilibili.com/video/BV1xx411c7mD?cid=7788"
        try {
            val preheat = pool.submit<BilibiliResolvedAudio?> { resolver.resolveAudioCandidates(stable) }
            assertTrue(playurlEntered.await(3, TimeUnit.SECONDS))
            val playback = pool.submit<BilibiliResolvedAudio?> { resolver.resolveAudioCandidates(stable) }
            allowPlayurlToFinish.countDown()

            assertEquals(preheat.get(3, TimeUnit.SECONDS), playback.get(3, TimeUnit.SECONDS))
            assertEquals(2, calls.get()) // one nav key fetch and one playurl request
        } finally {
            allowPlayurlToFinish.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun slowPreheatOfDifferentVideoDoesNotBlockPlaybackResolution() {
        val preheatEntered = CountDownLatch(1)
        val finishPreheat = CountDownLatch(1)
        val resolver = BilibiliAudioUrlResolver(requestOverride = { url, _ ->
            if (url.contains("/nav")) wbiNav()
            else {
                if (url.contains("cid=11&")) {
                    preheatEntered.countDown()
                    check(finishPreheat.await(5, TimeUnit.SECONDS))
                }
                JSONObject().put("code", 0).put("data", JSONObject().put("dash", JSONObject().put("audio", JSONArray()
                    .put(JSONObject().put("id", 30280).put("base_url", "https://primary.bilivideo.com/audio.m4s")))))
            }
        })
        val pool = Executors.newFixedThreadPool(2)
        try {
            val preheat = pool.submit<BilibiliResolvedAudio?> {
                resolver.resolveAudioCandidates("https://www.bilibili.com/video/BV1xx411c7mD?cid=11")
            }
            assertTrue(preheatEntered.await(3, TimeUnit.SECONDS))
            val playback = pool.submit<BilibiliResolvedAudio?> {
                resolver.resolveAudioCandidates("https://www.bilibili.com/video/BV1xx411c7mD?cid=22")
            }
            assertEquals("https://primary.bilivideo.com/audio.m4s", playback.get(2, TimeUnit.SECONDS)?.urls?.first())
            finishPreheat.countDown()
            preheat.get(3, TimeUnit.SECONDS)
        } finally {
            finishPreheat.countDown()
            pool.shutdownNow()
        }
    }

    private fun wbiNav(): JSONObject = JSONObject()
        .put("code", -101)
        .put("data", JSONObject().put("wbi_img", JSONObject()
            .put("img_url", "https://i0.hdslb.com/bfs/wbi/0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.jpg")
            .put("sub_url", "https://i0.hdslb.com/bfs/wbi/abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789abcdefghijklmnop.png")))
}
