package cc.feedtune.android.transfer

import android.graphics.Bitmap
import cc.feedtune.android.backup.BackupExportSnapshot
import cc.feedtune.android.backup.BackupExporter
import cc.feedtune.android.backup.BackupPackageReader
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LibraryPlaylist
import cc.feedtune.android.core.LibrarySnapshot
import cc.feedtune.android.core.LocalFeatures
import cc.feedtune.android.core.LocalPlaylist
import cc.feedtune.android.core.PlaybackMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Authenticator
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackupArtworkCollectorTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var server: MockWebServer
    private lateinit var staging: File
    private lateinit var png: ByteArray

    @Before fun setup() {
        server = MockWebServer().apply { start() }
        // macOS /var is a symlink; production also uses app-owned canonical staging.
        staging = File(temporary.root.canonicalFile, "staging").apply { mkdirs() }
        val bitmap = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xff316a91.toInt())
        png = ByteArrayOutputStream().use { output ->
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            output.toByteArray()
        }
        bitmap.recycle()
    }
    @After fun teardown() { server.shutdown() }

    private fun snapshot(vararg urls: String) = BackupExportSnapshot(
        LibrarySnapshot(feeds = urls.mapIndexed { index, url -> Feed("feed-$index", "https://publisher.example/$index/rss", "节目 $index",
            artworkUrl = url, customArtworkUrl = url) }), LocalFeatures(), androidSettingsJson = "{\"version\":1}")

    private fun image(bytes: ByteArray = png) = MockResponse().setHeader("Content-Type", "application/octet-stream")
        .setBody(Buffer().write(bytes))

    private fun collector(file: Long = BackupArtworkCollector.MAX_FILE_BYTES, total: Long = BackupArtworkCollector.MAX_TOTAL_BYTES,
        client: OkHttpClient = OkHttpClient()) = BackupArtworkCollector(client, file, total)

    private suspend fun failure(problem: BackupArtworkProblem, block: suspend () -> Unit): BackupArtworkException {
        try { block(); fail("Expected $problem") } catch (error: BackupArtworkException) {
            assertEquals(problem, error.problem)
            assertNull(error.cause)
            return error
        }
        throw AssertionError("Expected $problem")
    }

    @Test fun customCoversAreSnapshotOnlyDeduplicatedAndWrittenAsIosArtworkResources() = runBlocking {
        val first = server.url("/custom.unknown?signature=private").toString()
        val second = server.url("/list.jpg").toString() // Actual PNG bytes, filename/MIME are not trusted.
        server.enqueue(image()); server.enqueue(image())
        val publisher = Feed("publisher", "https://example.invalid/rss", "发布者", artworkUrl = "https://unrequested.invalid/cover.jpg")
        val base = snapshot(first)
        val original = base.copy(library = base.library.copy(feeds = base.library.feeds + publisher,
            playlists = listOf(LibraryPlaylist("imported", "迁入列表", PlaybackMode.PODCAST, feedIds = listOf("feed-0"), artworkUrl = second))),
            features = LocalFeatures(playlists = listOf(LocalPlaylist("local", "本机列表", PlaybackMode.PODCAST,
                feedIds = listOf("feed-0"), artworkUrl = first))))
        val prepared = collector().prepare(original, staging)
        assertEquals(2, server.requestCount)
        val feedPath = prepared.library.feeds.first().customArtworkUrl!!
        assertEquals(feedPath, prepared.library.feeds.first().artworkUrl)
        assertEquals(feedPath, prepared.features.playlists.single().artworkUrl)
        for (path in listOf(feedPath, prepared.library.playlists.single().artworkUrl!!)) {
            val file = File(path)
            assertTrue(file.toPath().startsWith(staging.toPath()))
            assertEquals("png", file.extension)
            assertArrayEquals(png, file.readBytes())
        }
        assertEquals(publisher, prepared.library.feeds.last())
        assertEquals(first, original.library.feeds.first().customArtworkUrl)
        assertEquals(second, original.library.playlists.single().artworkUrl)
        assertEquals(first, original.features.playlists.single().artworkUrl)
        assertEquals(original.androidSettingsJson, prepared.androidSettingsJson)

        val output = File(staging, "covers.feedtunebackup")
        BackupExporter.writeDirectory(prepared, output)
        val manifest = JSONObject(File(output, "manifest.json").readText())
        assertTrue(manifest.getJSONArray("feedCustomizations").getJSONObject(0).has("artworkFilename"))
        assertEquals(2, manifest.getJSONArray("playlistCustomizations").length())
        val decoded = BackupPackageReader.validateDirectory(output).content
        assertEquals(1, decoded.feedArtwork.size)
        assertEquals(2, decoded.playlistArtwork.size)
        // This verifies archive resources/decoding, not application restore acceptance on iOS.
    }

    @Test fun existingLocalPathsAndOtherSnapshotFieldsStayUnchangedWithoutNetwork() = runBlocking {
        val local = File(staging, "existing.png").apply { writeBytes(png) }
        val sentinel = File(staging, "caller-owned.txt").apply { writeText("keep") }
        val original = snapshot(local.absolutePath).copy(features = LocalFeatures(playlists = listOf(
            LocalPlaylist("local", "列表", PlaybackMode.MUSIC, artworkUrl = local.toURI().toString()))))
        assertSame(original, collector().prepare(original, staging))
        assertEquals(0, server.requestCount)
        assertArrayEquals(png, local.readBytes())
        assertEquals("keep", sentinel.readText())
        assertEquals(2, staging.listFiles()!!.size)
    }

    @Test fun localPlaylistOverrideSkipsAnObsoleteImportedRemoteCover() = runBlocking {
        val local = File(staging, "existing.png").apply { writeBytes(png) }
        val original = BackupExportSnapshot(LibrarySnapshot(playlists = listOf(
            LibraryPlaylist("same", "旧列表", PlaybackMode.MUSIC, artworkUrl = "https://unused.invalid/no.jpg"))),
            LocalFeatures(playlists = listOf(LocalPlaylist("same", "新列表", PlaybackMode.MUSIC, artworkUrl = local.absolutePath))))
        assertSame(original, collector().prepare(original, staging))
        assertEquals(0, server.requestCount)
    }

    @Test fun injectedCookiesAuthAndInterceptorsNeverReachAnyRedirectHop() = runBlocking {
        val auth = AtomicInteger()
        val cookies = object : CookieJar {
            override fun loadForRequest(url: HttpUrl) = listOf(Cookie.Builder().name("session").value("private").hostOnlyDomain(url.host).build())
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) { fail("Must not save artwork cookies") }
        }
        val client = OkHttpClient.Builder().cookieJar(cookies).authenticator(Authenticator { _, _ -> auth.incrementAndGet(); null })
            .addInterceptor { chain -> chain.proceed(chain.request().newBuilder().header("Authorization", "Bearer private").build()) }
            .addNetworkInterceptor { chain -> chain.proceed(chain.request().newBuilder().header("X-Account", "private").build()) }.build()
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/real.png").addHeader("Set-Cookie", "fromRedirect=private; Path=/"))
        server.enqueue(image())
        collector(client = client).prepare(snapshot(server.url("/redirect").toString()), staging)
        repeat(2) {
            val request = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertNull(request.getHeader("Cookie")); assertNull(request.getHeader("Authorization"))
            assertNull(request.getHeader("Proxy-Authorization")); assertNull(request.getHeader("X-Account"))
        }
        server.enqueue(MockResponse().setResponseCode(401).setHeader("WWW-Authenticate", "Basic realm=cover"))
        val error = failure(BackupArtworkProblem.HTTP_STATUS) {
            collector(client = client).prepare(snapshot(server.url("/private?token=secret").toString()), staging)
        }
        assertEquals(401, error.statusCode)
        assertFalse(error.message!!.contains("token"))
        assertEquals(0, auth.get())
    }

    @Test fun userInfoAndNonHttpUrlsAreRejectedBeforeAnyRequestAndRedirectsAreRevalidated() = runBlocking {
        for (url in listOf("https://user:secret@example.invalid/cover.png", "ftp://example.invalid/a.png", "https://example.invalid/a.png#secret")) {
            val error = failure(BackupArtworkProblem.INVALID_URL) { collector().prepare(snapshot(url), staging) }
            assertFalse(error.message!!.contains("secret"))
        }
        assertEquals(0, server.requestCount)
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "https://user:secret@example.invalid/cover.png"))
        failure(BackupArtworkProblem.INVALID_URL) { collector().prepare(snapshot(server.url("/start").toString()), staging) }
        assertEquals(1, server.requestCount)
        assertTrue(staging.listFiles()!!.isEmpty())
    }

    @Test fun actualBytesMustDecodeAndAFailureRemovesAllCollectedFilesOnly() = runBlocking {
        val sentinel = File(staging, "caller.txt").apply { writeText("keep") }
        server.enqueue(image())
        server.enqueue(MockResponse().setHeader("Content-Type", "image/png").setBody("<html>login required</html>"))
        val original = snapshot(server.url("/valid").toString(), server.url("/html?token=private").toString())
        failure(BackupArtworkProblem.INVALID_IMAGE) { collector().prepare(original, staging) }
        assertEquals(listOf(sentinel), staging.listFiles()!!.toList())
        assertTrue(original.library.feeds.all { it.customArtworkUrl!!.startsWith("http") })
        server.enqueue(image(png.copyOf(24)))
        failure(BackupArtworkProblem.INVALID_IMAGE) { collector().prepare(snapshot(server.url("/truncated").toString()), staging) }
        assertEquals(listOf(sentinel), staging.listFiles()!!.toList())
    }

    @Test fun perFileAndAggregateLimitsApplyToDeclaredAndChunkedBodiesAndAllowExactBoundary() = runBlocking {
        assertEquals(8L * 1024 * 1024, BackupArtworkCollector.MAX_FILE_BYTES)
        assertEquals(64L * 1024 * 1024, BackupArtworkCollector.MAX_TOTAL_BYTES)
        val size = png.size.toLong()
        server.enqueue(image())
        failure(BackupArtworkProblem.FILE_TOO_LARGE) {
            collector(file = size - 1).prepare(snapshot(server.url("/declared").toString()), staging)
        }
        server.enqueue(MockResponse().setChunkedBody(Buffer().write(png), 11))
        failure(BackupArtworkProblem.FILE_TOO_LARGE) {
            collector(file = size - 1).prepare(snapshot(server.url("/chunked").toString()), staging)
        }
        server.enqueue(image()); server.enqueue(MockResponse().setChunkedBody(Buffer().write(png), 13))
        failure(BackupArtworkProblem.TOTAL_TOO_LARGE) {
            collector(total = size * 2 - 1).prepare(snapshot(server.url("/one").toString(), server.url("/two").toString()), staging)
        }
        assertTrue(staging.listFiles()!!.isEmpty())
        server.enqueue(image()); server.enqueue(image())
        val prepared = collector(file = size, total = size * 2).prepare(
            snapshot(server.url("/exact-one").toString(), server.url("/exact-two").toString()), staging)
        assertTrue(prepared.library.feeds.all { File(it.customArtworkUrl!!).isFile })
    }

    @Test fun cancellationDuringBodyReadPropagatesAndCleansUpPromptly() = runBlocking {
        val sentinel = File(staging, "caller.txt").apply { writeText("keep") }
        server.enqueue(image().throttleBody(1, 1, TimeUnit.SECONDS))
        val pending = async(Dispatchers.IO) { collector().prepare(snapshot(server.url("/slow").toString()), staging) }
        withContext(Dispatchers.IO) { assertNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
        withTimeout(3_000) { pending.cancelAndJoin() }
        assertTrue(pending.isCancelled)
        assertEquals(listOf(sentinel), staging.listFiles()!!.toList())
    }

    @Test fun disconnectedNetworkAndRedirectLoopHaveSafeErrorsAndDoNotLeaveStagingFiles() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        val network = failure(BackupArtworkProblem.NETWORK) {
            collector().prepare(snapshot(server.url("/cover?access_token=private").toString()), staging)
        }
        assertFalse(network.message!!.contains("private"))
        assertTrue(staging.listFiles()!!.isEmpty())
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/loop"))
        failure(BackupArtworkProblem.NETWORK) { collector().prepare(snapshot(server.url("/loop").toString()), staging) }
        assertTrue(staging.listFiles()!!.isEmpty())
    }

    @Test fun cancellationWaitingForHeadersAlsoCancelsWithoutBecomingNetworkFailure() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val pending = async(Dispatchers.IO) { collector().prepare(snapshot(server.url("/no-headers").toString()), staging) }
        withContext(Dispatchers.IO) { assertNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
        withTimeout(3_000) { pending.cancelAndJoin() }
        assertTrue(pending.isCancelled)
        assertTrue(staging.listFiles()!!.isEmpty())
    }

    @Test fun symlinkStagingIsRejectedWithoutFetchingOrChangingItsTarget() = runBlocking {
        val target = File(staging, "real").apply { mkdirs() }
        val sentinel = File(target, "caller.txt").apply { writeText("keep") }
        val link = File(staging, "linked")
        Files.createSymbolicLink(link.toPath(), target.toPath())
        failure(BackupArtworkProblem.STORAGE) {
            collector().prepare(snapshot(server.url("/unused").toString()), link)
        }
        assertEquals(0, server.requestCount)
        assertEquals("keep", sentinel.readText())
    }
}
