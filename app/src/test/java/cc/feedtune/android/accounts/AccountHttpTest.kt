package cc.feedtune.android.accounts

import kotlinx.coroutines.*
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AccountHttpTest {
    @Test fun accountTransportCarriesWebAuthCookiesToTheNextAuthRequest() = runBlocking {
        val seenCookie = AtomicReference<String?>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().url.encodedPath == "/first") {
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(400).message("Bad Request")
                    .headers(Headers.headersOf("Set-Cookie", "challenge=one; Path=/"))
                    .body(ResponseBody.create(null, "{}" )).build()
            } else {
                seenCookie.set(chain.request().header("Cookie"))
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(ResponseBody.create(null, "{}" )).build()
            }
        }.build()
        try {
            val transport = OkHttpAccountTransport(client)
            transport.send(Request.Builder().url("https://web-api.xiaoyuzhoufm.com/first").build())
            transport.send(Request.Builder().url("https://web-api.xiaoyuzhoufm.com/second").build())
            assertEquals("challenge=one", seenCookie.get())
            transport.clearWebAuthCookies()
            transport.send(Request.Builder().url("https://web-api.xiaoyuzhoufm.com/third").build())
            assertNull(seenCookie.get())
        } finally { client.dispatcher.executorService.shutdown(); client.connectionPool.evictAll() }
    }

    @Test fun webAuthCookiesRoundTripOnlyToTheWebAuthHost() {
        val jar = XiaoyuzhouAuthCookieJar()
        val authUrl = "https://web-api.xiaoyuzhoufm.com/v1/auth/send-code".toHttpUrl()
        jar.save(authUrl, Headers.headersOf(
            "Set-Cookie", "challenge=one; Path=/; Secure",
            "Set-Cookie", "wide=two; Domain=.xiaoyuzhoufm.com; Path=/; Secure",
        ))

        val authRequest = jar.request(Request.Builder().url(authUrl).build())
        assertEquals("challenge=one; wide=two", authRequest.header("Cookie"))

        val appRequest = jar.request(Request.Builder().url("https://api.xiaoyuzhoufm.com/v1/subscription/list").build())
        assertNull(appRequest.header("Cookie"))
    }

    @Test fun expiredWebAuthCookiesAreRemovedBeforeTheNextRequest() {
        val jar = XiaoyuzhouAuthCookieJar()
        val authUrl = "https://web-api.xiaoyuzhoufm.com/v1/auth/send-code".toHttpUrl()
        jar.save(authUrl, Headers.headersOf("Set-Cookie", "challenge=one; Path=/; Max-Age=0; Secure"))
        assertNull(jar.request(Request.Builder().url(authUrl).build()).header("Cookie"))
    }

    @Test fun responseBodiesAreConsumedOnTheNetworkWorker() = runBlocking {
        val caller = Thread.currentThread()
        val bodyThread = AtomicReference<Thread>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val body = object : ResponseBody() {
                override fun contentType(): MediaType? = null
                override fun contentLength() = -1L
                private val stream = object : ForwardingSource(Buffer().writeUtf8("{\"success\":true}")) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        bodyThread.set(Thread.currentThread())
                        return super.read(sink, byteCount)
                    }
                }.buffer()
                override fun source(): BufferedSource = stream
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body).build()
        }.build()
        try {
            val result = OkHttpAccountTransport(client).send(Request.Builder().url("https://example.test/").build())
            assertTrue(result.json.getBoolean("success"))
            assertNotSame(caller, bodyThread.get())
        } finally { client.dispatcher.executorService.shutdown(); client.connectionPool.evictAll() }
    }

    @Test fun cancellingAnAccountRequestCancelsTheUnderlyingCall() = runBlocking {
        val server = MockWebServer().apply { enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)); start() }
        val client = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()
        try {
            val pending = async { OkHttpAccountTransport(client).send(Request.Builder().url(server.url("/login")).build()) }
            withContext(Dispatchers.IO) { assertNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
            pending.cancelAndJoin()
            withTimeout(5000) {
                while (client.dispatcher.runningCallsCount() > 0) delay(10)
            }
        } finally { client.dispatcher.executorService.shutdown(); client.connectionPool.evictAll(); server.shutdown() }
    }

    @Test fun accountTransportDoesNotFollowRedirectsAndPreservesNonJsonRejections() = runBlocking {
        val server = MockWebServer().apply {
            enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/other").setBody("redirect"))
            enqueue(MockResponse().setResponseCode(403).setBody("Forbidden")); start()
        }
        try {
            val transport = OkHttpAccountTransport()
            assertEquals(302, transport.send(Request.Builder().url(server.url("/login")).build()).status)
            assertEquals(1, server.requestCount)
            assertEquals(403, transport.send(Request.Builder().url(server.url("/check")).build()).status)
            assertEquals(2, server.requestCount)
        } finally { server.shutdown() }
    }
}
