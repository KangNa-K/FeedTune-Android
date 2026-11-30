package cc.feedtune.android.accounts

import cc.feedtune.android.network.PlatformRequestBlockedException
import cc.feedtune.android.network.PlatformRequestPolicy
import cc.feedtune.android.network.PlatformRestrictionReason
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.Closeable
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class OkHttpAccountTransportRestrictionTest {
    private val smsUrl = "https://web-api.xiaoyuzhoufm.com/v1/auth/send-code"

    private data class Reply(val status: Int, val body: String, val retryAfter: String = "120")

    private class Scenario(initial: Reply) : Closeable {
        val clock = AtomicLong()
        val requests = AtomicInteger()
        val reply = AtomicReference(initial)
        // The policy must precede the synthetic responder so these exercise the real async failure path.
        private val client = OkHttpClient.Builder()
            .addInterceptor(PlatformRequestPolicy(minimumIntervalMs = 0, now = clock::get))
            .addInterceptor { chain ->
                requests.incrementAndGet()
                val current = reply.get()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(current.status).message("test")
                    .header("Content-Type", "application/json").header("Retry-After", current.retryAfter)
                    .body(current.body.toResponseBody("application/json".toMediaType())).build()
            }.build()
        val transport = OkHttpAccountTransport(client)

        override fun close() {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private suspend fun failure(transport: AccountTransport, url: String = smsUrl): XiaoyuzhouAccountException {
        val error = runCatching { transport.send(Request.Builder().url(url).build()) }.exceptionOrNull()
        assertTrue("Expected a typed account failure, got $error", error is XiaoyuzhouAccountException)
        return error as XiaoyuzhouAccountException
    }

    private fun cause(error: XiaoyuzhouAccountException): PlatformRequestBlockedException {
        assertTrue("The policy metadata must remain available to the caller", error.cause is PlatformRequestBlockedException)
        return error.cause as PlatformRequestBlockedException
    }

    @Test fun captchaBusinessCodesReachTheRealTransportFor200And400AcrossAllEnvelopes() = runBlocking {
        for (status in listOf(200, 400)) for (code in listOf(1003, 1037)) {
            for (body in listOf(
                "{\"code\":$code}",
                "{\"error\":{\"code\":\"$code\"}}",
                "{\"data\":{\"errorCode\":$code}}",
                "{\"data\":{\"error\":{\"code\":$code}}}",
            )) Scenario(Reply(status, body)).use { scenario ->
                val first = failure(scenario.transport)
                assertEquals("HTTP $status: $body", XiaoyuzhouFailure.CAPTCHA, first.kind)
                assertEquals(120, first.retryAfterSeconds)
                assertEquals(if (status == 200) null else status, cause(first).status)
                assertEquals(PlatformRestrictionReason.CAPTCHA, cause(first).reason)
                assertEquals(code.toString(), cause(first).businessCode)
                assertFalse(cause(first).isCooldown)

                scenario.clock.set(1_001)
                val second = failure(scenario.transport)
                assertEquals(XiaoyuzhouFailure.CAPTCHA, second.kind)
                assertEquals(119, second.retryAfterSeconds)
                assertEquals(cause(first).status, cause(second).status)
                assertEquals(cause(first).reason, cause(second).reason)
                assertEquals(cause(first).businessCode, cause(second).businessCode)
                assertTrue(cause(second).isCooldown)
                assertEquals(1, scenario.requests.get())
            }
        }
    }

    @Test fun http429AndExplicitRateLimitSignalsTakePrecedenceOverCaptchaCodes() = runBlocking {
        val replies = listOf(
            Reply(200, "{\"code\":1013,\"message\":\"请求过于频繁\"}"),
            Reply(400, "{\"code\":1013,\"toast\":\"短信发送次数已达上限\"}"),
            Reply(200, "{\"code\":1037,\"data\":{\"error\":{\"reason\":\"too many requests\"}}}"),
            Reply(400, "{\"error\":{\"code\":1003,\"errorMessage\":\"rate limit\"}}"),
            Reply(403, "{\"code\":1037,\"msg\":\"请求过于频繁\"}"),
            Reply(412, "{\"code\":1003,\"error_message\":\"短信次数达到上限\"}"),
            Reply(429, "{\"code\":1003}"),
            Reply(429, "{\"code\":1037}"),
            Reply(429, "{}"),
        )
        for (reply in replies) Scenario(reply.copy(retryAfter = "180")).use { scenario ->
            val first = failure(scenario.transport)
            assertEquals("HTTP ${reply.status}: ${reply.body}", XiaoyuzhouFailure.RATE_LIMITED, first.kind)
            assertEquals(180, first.retryAfterSeconds)
            assertEquals(PlatformRestrictionReason.RATE_LIMITED, cause(first).reason)
            val second = failure(scenario.transport, "https://api.xiaoyuzhoufm.com/v1/subscription/list")
            assertEquals(XiaoyuzhouFailure.RATE_LIMITED, second.kind)
            assertEquals(180, second.retryAfterSeconds)
            assertEquals(cause(first).businessCode, cause(second).businessCode)
            assertTrue(cause(second).isCooldown)
            assertEquals(1, scenario.requests.get())
        }
    }

    @Test fun http403418And412KeepTheirExistingMeaningAndMinimumCooldown() = runBlocking {
        for ((status, kind) in listOf(
            403 to XiaoyuzhouFailure.RESTRICTED,
            418 to XiaoyuzhouFailure.RESTRICTED,
            412 to XiaoyuzhouFailure.CAPTCHA,
        )) for (body in listOf("{}", "{\"code\":1037}")) {
            Scenario(Reply(status, body, retryAfter = "0")).use { scenario ->
                val first = failure(scenario.transport)
                assertEquals("HTTP $status: $body", kind, first.kind)
                assertEquals(status, cause(first).status)
                assertEquals(60, first.retryAfterSeconds)
                val second = failure(scenario.transport)
                assertEquals(kind, second.kind)
                assertEquals(60, second.retryAfterSeconds)
                assertTrue(cause(second).isCooldown)
                assertEquals(1, scenario.requests.get())
            }
        }
    }

    @Test fun anUnrelatedRateLimitCannotBeReclassifiedAsCaptchaUntilANewResponseIsReceived() = runBlocking {
        Scenario(Reply(429, "{\"code\":1013}")).use { scenario ->
            val first = failure(scenario.transport, "https://api.xiaoyuzhoufm.com/v1/episode/get")
            assertEquals(XiaoyuzhouFailure.RATE_LIMITED, first.kind)
            scenario.reply.set(Reply(400, "{\"code\":1037}"))

            val blockedSms = failure(scenario.transport)
            assertEquals(XiaoyuzhouFailure.RATE_LIMITED, blockedSms.kind)
            assertEquals(429, cause(blockedSms).status)
            assertEquals("1013", cause(blockedSms).businessCode)
            assertTrue(cause(blockedSms).isCooldown)
            assertEquals(1, scenario.requests.get())

            scenario.clock.set(120_000)
            val captcha = failure(scenario.transport)
            assertEquals(XiaoyuzhouFailure.CAPTCHA, captcha.kind)
            assertEquals(400, cause(captcha).status)
            assertEquals("1037", cause(captcha).businessCode)
            assertFalse(cause(captcha).isCooldown)
            assertEquals(2, scenario.requests.get())
            val cooldown = failure(scenario.transport)
            assertEquals(XiaoyuzhouFailure.CAPTCHA, cooldown.kind)
            assertEquals("1037", cause(cooldown).businessCode)
            assertTrue(cause(cooldown).isCooldown)
            assertEquals(2, scenario.requests.get())
        }
    }

    @Test fun anotherProvidersRestrictionStaysTypedAndDoesNotBlockXiaoyuzhou() = runBlocking {
        Scenario(Reply(403, "{}")).use { scenario ->
            val request = Request.Builder().url("https://api.bilibili.com/list").build()
            val first = runCatching { scenario.transport.send(request) }.exceptionOrNull()
            assertTrue(first is PlatformRequestBlockedException)
            scenario.reply.set(Reply(400, "{\"code\":1003}"))
            val cooldown = runCatching { scenario.transport.send(request) }.exceptionOrNull() as PlatformRequestBlockedException
            assertEquals(PlatformRestrictionReason.RESTRICTED, cooldown.reason)
            assertNull(cooldown.businessCode)
            assertTrue(cooldown.isCooldown)
            assertEquals(1, scenario.requests.get())

            assertEquals(XiaoyuzhouFailure.CAPTCHA, failure(scenario.transport).kind)
            assertEquals(2, scenario.requests.get())
        }
    }
}
