package cc.feedtune.android.updates

import android.content.Context
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class UpdateClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: UpdateClient
    private lateinit var context: Context
    private fun manifest(bytes: ByteArray = "fake apk".toByteArray()) = UpdateManifest(3, "0.3.0", server.url("/update.apk").toString(),
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }, bytes.size.toLong())

    @Before fun prepare() {
        context = RuntimeEnvironment.getApplication()
        File(context.cacheDir, "updates").deleteRecursively()
        val cert = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        val serverCertificates = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val trusted = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        server = MockWebServer().apply { useHttps(serverCertificates.sslSocketFactory(), false); start() }
        client = UpdateClient(context, OkHttpClient.Builder().sslSocketFactory(trusted.sslSocketFactory(), trusted.trustManager)
            .followSslRedirects(false).readTimeout(3, TimeUnit.SECONDS).build())
    }
    @After fun clean() { server.shutdown(); File(context.cacheDir, "updates").deleteRecursively() }

    @Test fun readsManifestOverHttpsWithoutCookiesOrCredentials() = runBlocking {
        val expected = manifest()
        server.enqueue(MockResponse().setBody(expected.toJson()))
        assertEquals(expected, client.check(server.url("/update.json").toString()))
        val request = server.takeRequest(3, TimeUnit.SECONDS)!!
        assertEquals("no-cache", request.getHeader("Cache-Control"))
        assertNull(request.getHeader("Cookie")); assertNull(request.getHeader("Authorization"))
    }

    @Test fun supportsHttpsAssetRedirectsButRejectsDowngradesAndServerErrors() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/manifest")))
        server.enqueue(MockResponse().setBody(manifest().toJson()))
        assertEquals(3L, client.check(server.url("/redirect").toString()).versionCode)
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://localhost/plain"))
        assertTrue(runCatching { client.check(server.url("/downgrade").toString()) }.isFailure)
        server.enqueue(MockResponse().setResponseCode(503))
        assertTrue(runCatching { client.check(server.url("/error").toString()) }.isFailure)
    }

    @Test fun boundsManifestBodiesIncludingChunkedResponses() = runBlocking {
        server.enqueue(MockResponse().setBody(" ".repeat(128 * 1024 + 1)))
        assertTrue(runCatching { client.check(server.url("/too-large").toString()) }.isFailure)
        server.enqueue(MockResponse().setChunkedBody(" ".repeat(128 * 1024 + 1), 4096))
        assertTrue(runCatching { client.check(server.url("/chunked").toString()) }.isFailure)
    }

    @Test fun refusesHashMismatchAndRemovesPartialFile() = runBlocking {
        server.enqueue(MockResponse().setBody("BAD DATA"))
        val error = runCatching { client.download(manifest()) {} }.exceptionOrNull()
        assertTrue(error?.message.orEmpty(), error?.message?.contains("校验失败") == true)
        assertTrue(File(context.cacheDir, "updates").listFiles().orEmpty().isEmpty())
    }

    @Test fun refusesNonApkEvenIfSizeAndHashAreCorrect() = runBlocking {
        server.enqueue(MockResponse().setBody("fake apk"))
        assertTrue(runCatching { client.download(manifest()) {} }.isFailure)
        assertTrue(File(context.cacheDir, "updates").listFiles().orEmpty().isEmpty())
    }

    @Test fun boundsChunkedDownloadsAndRejectsTruncatedFiles() = runBlocking {
        server.enqueue(MockResponse().setChunkedBody("much larger than expected", 3))
        assertTrue(runCatching { client.download(manifest()) {} }.exceptionOrNull()?.message?.contains("超出") == true)
        server.enqueue(MockResponse().setBody("fake apk").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        assertTrue(runCatching { client.download(manifest()) {} }.isFailure)
        assertTrue(File(context.cacheDir, "updates").listFiles().orEmpty().isEmpty())
    }

    @Test fun cancellingDownloadInterruptsNetworkAndCleansPartialData() = runBlocking {
        val bytes = ByteArray(128 * 1024)
        server.enqueue(MockResponse().setBody(Buffer().write(bytes)).throttleBody(1024, 100, TimeUnit.MILLISECONDS))
        val job = launch(Dispatchers.IO) { client.download(manifest(bytes)) {} }
        withContext(Dispatchers.IO) { assertNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
        job.cancelAndJoin()
        withTimeout(5000) {
            while (File(context.cacheDir, "updates").listFiles().orEmpty().isNotEmpty()) delay(25)
        }
        assertTrue(job.isCancelled)
    }
}
