package cc.feedtune.android.network

import cc.feedtune.android.accounts.AccountContentOutcome
import cc.feedtune.android.accounts.OkHttpAccountTransport
import cc.feedtune.android.accounts.XiaoyuzhouAccountException
import cc.feedtune.android.accounts.XiaoyuzhouFailure
import cc.feedtune.android.accounts.accountContentOutcome
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class PlatformRequestPolicyTest {
    private val page = "https://www.xiaoyuzhoufm.com/podcast/5e2839ca418a84a0462431b7"
    private val html = "<script id=\"__NEXT_DATA__\">{}</script>"

    private fun response(request: Request, code: Int = 200, body: String = "{\"code\":0}",
                         headers: Headers = Headers.headersOf("Content-Type", "application/json")): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("test")
            .headers(headers).body(body.toResponseBody(headers["Content-Type"]?.toMediaType())).build()

    private fun client(policy: PlatformRequestPolicy, sender: (Request) -> Response) =
        OkHttpClient.Builder().addInterceptor(policy).addInterceptor { sender(it.request()) }.build()

    private fun OkHttpClient.read(url: String, headers: Headers = Headers.Builder().build()): String =
        newCall(Request.Builder().url(url).headers(headers).build()).execute().use { it.body!!.string() }

    @Test fun allClientInstancesShareTheProviderBudgetButOtherProvidersCanProceed() {
        val clock = AtomicLong()
        val policy = PlatformRequestPolicy(now = clock::get, pause = { clock.addAndGet(it) })
        val times = mutableListOf<Long>()
        val first = client(policy) { times += clock.get(); response(it) }
        val second = client(policy) { times += clock.get(); response(it) }
        first.read("https://app.bilibili.com/first")
        second.read("https://api.bilibili.com/second")
        second.read("https://api.xiaoyuzhoufm.com/third")
        first.read("https://www.xiaoyuzhoufm.com/fourth")
        assertEquals(listOf(0L, 1_000L, 1_000L, 2_000L), times)
    }

    @Test fun retryAfterStopsAllBilibiliEndpointsWithoutResendingAndExpiresNormally() {
        val clock = AtomicLong()
        val policy = PlatformRequestPolicy(now = clock::get, pause = { clock.addAndGet(it) })
        var requests = 0
        val http = client(policy) {
            requests++
            if (requests == 1) response(it, 429, headers = Headers.headersOf("Retry-After", "180")) else response(it)
        }
        val first = runCatching { http.read("https://app.bilibili.com/list") }.exceptionOrNull()
        assertTrue(first is PlatformRequestBlockedException)
        assertEquals(180L, (first as PlatformRequestBlockedException).retryAfterSeconds)
        val second = runCatching { http.read("https://api.bilibili.com/view") }.exceptionOrNull()
        assertTrue(second is PlatformRequestBlockedException)
        assertEquals(1, requests)
        http.read("https://api.xiaoyuzhoufm.com/list")
        assertEquals(2, requests)
        clock.set(180_000)
        http.read("https://api.bilibili.com/view")
        assertEquals(3, requests)
    }

    @Test fun retryAfterSupportsHttpDatesAndInvalidValuesUseTheMinimumCooldown() {
        val wall = Instant.parse("2026-11-29T00:00:00Z")
        val date = DateTimeFormatter.RFC_1123_DATE_TIME.format(wall.plusSeconds(120).atZone(ZoneOffset.UTC))
        for ((header, expected) in listOf(date to 120L, "invalid" to 60L, "-1" to 60L, "0" to 60L)) {
            val http = client(PlatformRequestPolicy(wallTime = { wall.toEpochMilli() })) {
                response(it, 429, headers = Headers.headersOf("Retry-After", header))
            }
            val error = runCatching { http.read("https://api.bilibili.com/list") }.exceptionOrNull()
            assertEquals(expected, (error as PlatformRequestBlockedException).retryAfterSeconds)
        }
    }

    @Test fun successfulHttpWithBilibiliRiskCodeStillStopsTheNextEndpoint() {
        for (code in listOf(-352, -412, -799, -509)) {
            var requests = 0
            val http = client(PlatformRequestPolicy()) { requests++; response(it, body = "{\"code\":$code}") }
            val first = runCatching { http.read("https://app.bilibili.com/list") }.exceptionOrNull() as PlatformRequestBlockedException
            assertEquals(PlatformRestrictionReason.RESTRICTED, first.reason)
            assertEquals(code.toString(), first.businessCode)
            assertFalse(first.isCooldown)
            val second = runCatching { http.read("https://api.bilibili.com/other") }.exceptionOrNull() as PlatformRequestBlockedException
            assertEquals(first.reason, second.reason)
            assertEquals(first.businessCode, second.businessCode)
            assertTrue(second.isCooldown)
            assertEquals(1, requests)
        }
    }

    @Test fun xiaoyuzhouAccountRestrictionAlsoStopsPublicPageFetching() {
        for (status in listOf(403, 412, 418, 429)) {
            var requests = 0
            val http = client(PlatformRequestPolicy()) { requests++; response(it, status) }
            val first = runCatching { http.read("https://web-api.xiaoyuzhoufm.com/login") }.exceptionOrNull()
            assertEquals(status, (first as PlatformRequestBlockedException).status)
            assertTrue(runCatching { http.read(page) }.exceptionOrNull() is PlatformRequestBlockedException)
            assertEquals(1, requests)
        }
    }

    @Test fun xiaoyuzhouUsesKnownCaptchaAndFrequencySignalsWithoutGuessingFrom1013Alone() {
        for (body in listOf("{\"code\":1037}", "{\"error\":{\"code\":1003}}", "{\"code\":1013,\"message\":\"请求过于频繁\"}")) {
            val http = client(PlatformRequestPolicy()) { response(it, body = body) }
            assertTrue(runCatching { http.read("https://web-api.xiaoyuzhoufm.com/login") }.exceptionOrNull() is PlatformRequestBlockedException)
        }
        val http = client(PlatformRequestPolicy(minimumIntervalMs = 0)) { response(it, body = "{\"code\":1013}") }
        repeat(2) { assertEquals("{\"code\":1013}", http.read("https://web-api.xiaoyuzhoufm.com/login")) }
    }

    @Test fun captchaReasonAndBusinessCodeSurviveTheProviderWideCooldown() {
        for (status in listOf(200, 400)) for (code in listOf(1003, 1037)) {
            val clock = AtomicLong()
            var requests = 0
            val http = client(PlatformRequestPolicy(minimumIntervalMs = 0, now = clock::get)) {
                requests++; response(it, status, "{\"data\":{\"error\":{\"code\":$code}}}")
            }
            val first = runCatching { http.read("https://web-api.xiaoyuzhoufm.com/login") }.exceptionOrNull() as PlatformRequestBlockedException
            assertEquals(if (status == 200) null else status, first.status)
            assertEquals(PlatformRestrictionReason.CAPTCHA, first.reason)
            assertEquals(code.toString(), first.businessCode)
            assertFalse(first.isCooldown)
            assertEquals(60L, first.retryAfterSeconds)

            clock.set(1_001)
            val second = runCatching { http.read(page) }.exceptionOrNull() as PlatformRequestBlockedException
            assertEquals(first.status, second.status)
            assertEquals(first.reason, second.reason)
            assertEquals(first.businessCode, second.businessCode)
            assertTrue(second.isCooldown)
            assertEquals(59L, second.retryAfterSeconds)
            assertEquals(1, requests)
        }
    }

    @Test fun captchaCodeAliasesMatchAuthAndIgnoreAnOuterSuccessCode() {
        for (field in listOf("code", "errorCode", "error_code", "error_no")) {
            val http = client(PlatformRequestPolicy()) {
                response(it, body = "{\"code\":0,\"error\":{\"$field\":\"1003\"}}")
            }
            val error = runCatching { http.read("https://web-api.xiaoyuzhoufm.com/login") }.exceptionOrNull() as PlatformRequestBlockedException
            assertEquals(PlatformRestrictionReason.CAPTCHA, error.reason)
            assertEquals("1003", error.businessCode)
        }
    }

    @Test fun expiredCaptchaMetadataDoesNotLeakIntoSuccessfulOrLaterRestrictedResponses() {
        val clock = AtomicLong()
        var requests = 0
        val http = client(PlatformRequestPolicy(minimumIntervalMs = 0, now = clock::get)) {
            when (++requests) {
                1 -> response(it, body = "{\"code\":1037}")
                2 -> response(it, body = "{\"code\":1013}")
                else -> response(it, 429, "{\"code\":1013}")
            }
        }
        val url = "https://web-api.xiaoyuzhoufm.com/login"
        assertTrue(runCatching { http.read(url) }.exceptionOrNull() is PlatformRequestBlockedException)
        clock.set(60_000)
        assertEquals("{\"code\":1013}", http.read(url))
        val first = runCatching { http.read(url) }.exceptionOrNull() as PlatformRequestBlockedException
        assertEquals(PlatformRestrictionReason.RATE_LIMITED, first.reason)
        assertEquals("1013", first.businessCode)
        assertFalse(first.isCooldown)
        val second = runCatching { http.read(page) }.exceptionOrNull() as PlatformRequestBlockedException
        assertEquals(PlatformRestrictionReason.RATE_LIMITED, second.reason)
        assertEquals("1013", second.businessCode)
        assertTrue(second.isCooldown)
        assertEquals(3, requests)
    }

    @Test fun repeatedPublicPagesReuseBoundedMemoryBytesUntilExpiry() {
        val clock = AtomicLong()
        var requests = 0
        val http = client(PlatformRequestPolicy(now = clock::get, pause = { clock.addAndGet(it) })) {
            requests++; response(it, body = html, headers = Headers.headersOf("Content-Type", "text/html; charset=utf-8"))
        }
        assertEquals(html, http.read(page))
        assertEquals(html, http.read(page))
        assertEquals(1, requests)
        clock.set(60_000)
        assertEquals(html, http.read(page))
        assertEquals(2, requests)
    }

    @Test fun credentialsNoStoreAndNonPageResponsesAreNeverCached() {
        for (headers in listOf(Headers.headersOf("Cookie", "session=private"),
            Headers.headersOf("Authorization", "Bearer private"), Headers.headersOf("x-jike-access-token", "private"),
            Headers.headersOf("Cache-Control", "no-cache"), Headers.headersOf("Cache-Control", "no-store"))) {
            var requests = 0
            val http = client(PlatformRequestPolicy(minimumIntervalMs = 0)) {
                requests++; response(it, body = html, headers = Headers.headersOf("Content-Type", "text/html"))
            }
            repeat(2) { http.read(page, headers) }
            assertEquals(2, requests)
        }
        for (headers in listOf(Headers.headersOf("Content-Type", "text/html", "Cache-Control", "no-store"),
            Headers.headersOf("Content-Type", "text/html", "Cache-Control", "no-cache"),
            Headers.headersOf("Content-Type", "text/html", "Set-Cookie", "session=private"),
            Headers.headersOf("Content-Type", "application/json"))) {
            var requests = 0
            val http = client(PlatformRequestPolicy(minimumIntervalMs = 0)) { requests++; response(it, body = html, headers = headers) }
            repeat(2) { http.read(page) }
            assertEquals(2, requests)
        }
    }

    @Test fun cachedPublicPagesRemainReadableDuringACooldown() {
        var requests = 0
        val http = client(PlatformRequestPolicy(minimumIntervalMs = 0)) {
            requests++
            if (it.url.toString() == page) response(it, body = html, headers = Headers.headersOf("Content-Type", "text/html"))
            else response(it, 429)
        }
        http.read(page)
        assertTrue(runCatching { http.read("https://api.xiaoyuzhoufm.com/list") }.isFailure)
        assertEquals(html, http.read(page))
        assertEquals(2, requests)
    }

    @Test fun publicPageCacheEvictsOldPagesAndDoesNotRetainOversizedOrChallengeHtml() {
        var requests = 0
        var body = html
        val http = client(PlatformRequestPolicy(minimumIntervalMs = 0)) {
            requests++; response(it, body = body, headers = Headers.headersOf("Content-Type", "text/html"))
        }
        for (index in 1..5) http.read("https://www.xiaoyuzhoufm.com/podcast/${index.toString().padStart(24, '0')}")
        http.read("https://www.xiaoyuzhoufm.com/podcast/${"1".padStart(24, '0')}")
        assertEquals(6, requests)
        for (uncacheable in listOf(html + "x".repeat(1024 * 1024), "<html>安全验证</html>")) {
            body = uncacheable
            repeat(2) { assertEquals(body, http.read(page)) }
        }
        assertEquals(10, requests)
    }

    @Test fun cancellationWhileQueuedNeverSendsTheWaitingRequest() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val waiting = CountDownLatch(1)
        val requests = AtomicInteger()
        val http = client(PlatformRequestPolicy(minimumIntervalMs = 0)) {
            requests.incrementAndGet()
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            response(it)
        }
        val pool = Executors.newFixedThreadPool(2)
        val second: Call = http.newCall(Request.Builder().url("https://app.bilibili.com/waiting").build())
        try {
            val first = pool.submit<String> { http.read("https://api.bilibili.com/first") }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val result = pool.submit<Throwable?> { waiting.countDown(); runCatching { second.execute().use { it.body!!.string() } }.exceptionOrNull() }
            assertTrue(waiting.await(3, TimeUnit.SECONDS))
            second.cancel()
            assertTrue(result.get(3, TimeUnit.SECONDS) is IOException)
            assertEquals(1, requests.get())
            release.countDown()
            first.get(3, TimeUnit.SECONDS)
        } finally { release.countDown(); pool.shutdownNow() }
    }

    @Test fun cdnMediaAndUnrelatedHostsDoNotConsumeTheApiBudget() {
        val clock = AtomicLong()
        val http = client(PlatformRequestPolicy(now = clock::get, pause = { clock.addAndGet(it) })) { response(it) }
        repeat(2) {
            http.read("https://dts-api.xiaoyuzhoufm.com/track/audio")
            http.read("https://media.xyzcdn.net/audio.mp3")
            http.read("https://primary.bilivideo.com/audio.m4s")
            http.read("https://example.org/feed.xml")
        }
        assertEquals(0L, clock.get())
    }

    @Test fun installingTheSharedPolicyTwiceDoesNotDoubleThrottle() {
        val http = OkHttpClient().withPlatformRequestPolicy().withPlatformRequestPolicy()
        assertEquals(1, http.interceptors.count { it is PlatformRequestPolicy })
        assertFalse(http.retryOnConnectionFailure)
    }

    @Test fun accountTransportPreservesCooldownForSmsAndContentInsteadOfReportingMissingData() = runBlocking {
        var requests = 0
        val http = client(PlatformRequestPolicy()) {
            requests++; response(it, 429, headers = Headers.headersOf("Retry-After", "120"))
        }
        val transport = OkHttpAccountTransport(http)
        val request = Request.Builder().url("https://web-api.xiaoyuzhoufm.com/v1/auth/send-code").build()
        val error = runCatching { transport.send(request) }.exceptionOrNull() as XiaoyuzhouAccountException
        assertEquals(XiaoyuzhouFailure.RATE_LIMITED, error.kind)
        assertEquals(120, error.retryAfterSeconds)
        assertEquals(AccountContentOutcome.RateLimited(120), accountContentOutcome { transport.send(request) })
        assertEquals(1, requests)
    }
}
