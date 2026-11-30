package cc.feedtune.android.data

import cc.feedtune.android.text.DocumentResourceException
import cc.feedtune.android.text.MAX_DOCUMENT_BYTES
import cc.feedtune.android.text.OkHttpPublisherDocumentFetcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class PublisherDocumentFetcherTest {
    @Test fun resolvesRedirectsAndReturnsMimeCharsetAndFinalUrl(): Unit = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/final.vtt?token=current"))
            server.enqueue(MockResponse().addHeader("Content-Type", "text/vtt; charset=utf-8").setBody("WEBVTT\n\n00:01.000 --> 00:02.000\n中文"))
            val response = OkHttpPublisherDocumentFetcher().fetch(server.url("/resource").toString())
            assertEquals(server.url("/final.vtt?token=current").toString(), response.finalUrl)
            assertTrue(response.contentType!!.startsWith("text/vtt"))
            assertTrue(response.content.contains("中文"))
            assertTrue(server.takeRequest().getHeader("Accept")!!.contains("text/vtt"))
            assertEquals("/final.vtt?token=current", server.takeRequest().path)
        }
    }

    @Test fun httpFailuresEmptyResponsesAndInvalidAddressesGiveActionableErrors() {
        MockWebServer().use { server ->
            for (status in listOf(401, 404, 429, 503)) {
                server.enqueue(MockResponse().setResponseCode(status))
                val error = assertThrows(DocumentResourceException::class.java) { runBlocking { OkHttpPublisherDocumentFetcher().fetch(server.url("/x").toString()) } }
                assertTrue(error.message!!.contains("HTTP $status"))
            }
            server.enqueue(MockResponse().setBody(""))
            assertThrows(DocumentResourceException::class.java) { runBlocking { OkHttpPublisherDocumentFetcher().fetch(server.url("/empty").toString()) } }
        }
        listOf("file:///etc/passwd", "https://user:secret@example.com/x").forEach {
            assertThrows(DocumentResourceException::class.java) { runBlocking { OkHttpPublisherDocumentFetcher().fetch(it) } }
        }
    }

    @Test fun advertisedChunkedAndGzipExpandedOversizeBodiesAllFail() {
        MockWebServer().use { server ->
            val body = "x".repeat(MAX_DOCUMENT_BYTES + 1)
            val compressed = Buffer()
            GzipSink(compressed).buffer().use { it.writeUtf8(body) }
            val responses = listOf(MockResponse().setBody(body), MockResponse().setChunkedBody(body, 8192),
                MockResponse().addHeader("Content-Encoding", "gzip").setBody(compressed))
            for (response in responses) {
                server.enqueue(response)
                val error = assertThrows(DocumentResourceException::class.java) { runBlocking { OkHttpPublisherDocumentFetcher().fetch(server.url("/large").toString()) } }
                assertTrue(error.message!!.contains("4 MiB"))
            }
        }
    }

    @Test fun cancellationClosesAnInFlightHttpCall() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val fetch = async { OkHttpPublisherDocumentFetcher().fetch(server.url("/slow").toString()) }
            // Waiting is on IO so the child coroutine can dispatch its cancellable HTTP request.
            val received = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) }
            assertTrue(received != null)
            fetch.cancelAndJoin()
            assertTrue(fetch.isCancelled)
        }
    }
}
