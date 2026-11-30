package cc.feedtune.android

import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.accounts.*
import cc.feedtune.android.ui.EpisodeDetailsDialog
import cc.feedtune.android.ui.FeedTuneTheme
import cc.feedtune.android.ui.LocalContentRepository
import cc.feedtune.android.ui.LocalEpisodePlayback
import cc.feedtune.android.settings.AppSettings
import cc.feedtune.android.settings.ThemeMode
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.Headers
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Real RSS -> playback service -> chapter repository -> player UI -> MediaController seek. */
@RunWith(AndroidJUnit4::class)
class DescriptionChaptersPlaybackTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application as FeedTuneApplication
    private lateinit var fixture: DescriptionChaptersFixture
    private var originalSettings: AppSettings? = null

    @Before fun prepare() {
        originalSettings = runBlocking { app.settings.awaitLoaded() }
        app.settings.update {
            it.copy(reducedMotion = true, dockPlayer = true, sidebarExpanded = false, theme = ThemeMode.LIGHT)
                .withAdvancedPlayback(PlaybackMode.PODCAST) { playback -> playback.copy(skipSilence = false) }
        }
        compose.waitUntil(10_000) {
            val settings = app.settings.settings.value
            settings.reducedMotion && settings.dockPlayer && !settings.sidebarExpanded && settings.theme == ThemeMode.LIGHT
        }
        fixture = DescriptionChaptersFixture()
    }

    @After fun cleanUp() {
        try {
            compose.activity.runOnUiThread {
                app.playback.setSleepTimer(null)
                if (app.playback.state.value.isPlaying) app.playback.toggle()
            }
            if (::fixture.isInitialized) runBlocking {
                app.repository.library.value.feeds.filter { it.sourceUrl == fixture.feedUrl }
                    .forEach { app.repository.deleteFeed(it.id) }
            }
        } finally {
            if (::fixture.isInitialized) fixture.close()
            originalSettings?.let { original ->
                app.settings.update { original }
                compose.waitUntil(10_000) { app.settings.settings.value == original }
            }
        }
    }

    @Test fun descriptionChaptersAppearAutomaticallyAndSeek() {
        runBlocking { app.repository.importFeed(fixture.feedUrl, PlaybackMode.PODCAST) }
        compose.waitUntil(15_000) {
            val feedId = app.repository.library.value.feeds.firstOrNull { it.sourceUrl == fixture.feedUrl }?.id
            feedId != null && app.repository.library.value.episodes.any { it.feedId == feedId }
        }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl == fixture.feedUrl }
        val episode = app.repository.library.value.episodes.first { it.feedId == feed.id }
        assertNull("This episode offers no remote chapter resource", episode.chaptersUrl)
        assertNull("Chapter loading must not depend on a transcript", episode.transcriptUrl)
        assertEquals("Duration must come from actual playback", 0.0, episode.durationSeconds, 0.0)
        assertTrue(app.repository.features.value.documents[episode.id]?.chapters.isNullOrEmpty())

        // Deliberately never call loadChapters/loadPublisherDocument/importDocument here.
        // The service must load chapters even before the user opens the chapter tab.
        compose.runOnIdle {
            app.playback.setSleepTimer(null)
            app.playback.play(episode, listOf(episode))
        }
        compose.waitUntil(20_000) {
            val state = app.playback.state.value
            state.episodeId == episode.id && state.durationMs > 0 && state.isPlaying
        }
        compose.activity.runOnUiThread { if (app.playback.state.value.isPlaying) app.playback.toggle() }
        compose.waitUntil(10_000) { !app.playback.state.value.isPlaying }
        compose.waitUntil(10_000) {
            app.repository.features.value.documents[episode.id]?.chapters?.size == 3
        }
        val document = requireNotNull(app.repository.features.value.documents[episode.id])
        assertEquals(listOf("开场", "今日话题", "主题 & 章节"), document.chapters.map { it.title })
        assertEquals(listOf(0L, 30_000L, 60_000L), document.chapters.map { it.startMs })
        assertTrue("Description chapters must not masquerade as a transcript", document.cues.isEmpty())

        compose.waitForIdle()
        if (compose.activity.resources.configuration.screenWidthDp >= 1240) {
            compose.onNodeWithTag("side_player").assertIsDisplayed()
            verifyDescriptionAndSeek()
            compose.onNodeWithTag("side_chapters_tab").performClick().assertIsSelected()
        } else if (compose.onAllNodesWithTag("side_player").fetchSemanticsNodes().isNotEmpty()) {
            verifyDescriptionAndSeek()
            compose.onNodeWithTag("side_chapters_tab").performClick().assertIsSelected()
        } else {
            // Keep the regression executable on phones as well as the wide screenshot viewport.
            compose.onNodeWithTag("mini_player").performClick()
            compose.onNodeWithTag("cirrus_player").assertIsDisplayed()
            if (compose.activity.resources.configuration.screenWidthDp < 600)
                compose.onNodeWithTag("wide_player_more").performClick()
            compose.onNodeWithTag("player_description_tab").performClick()
            verifyDescriptionAndSeek()
            if (compose.activity.resources.configuration.screenWidthDp < 600)
                compose.onNodeWithTag("wide_player_more").performClick()
            compose.onNodeWithTag("player_chapters_tab").performClick()
        }
        compose.onNodeWithTag("player_chapters").performScrollToNode(hasText("主题 & 章节"))
        compose.onNodeWithText("主题 & 章节").assertIsDisplayed().performClick()
        compose.waitUntil(10_000) { app.playback.state.value.positionMs in 59_000L..61_000L }
        assertEquals(episode.id, app.playback.state.value.episodeId)
        assertNull(app.playback.state.value.error)
    }

    @Test fun xiaoyuzhouTranscriptLoadsAfterLoginWithoutOpeningTextPanel() {
        // Account/CDN responses are synthetic; RSS, audio, service and Room are real.
        fixture.close()
        val eid = "0123456789abcdef01234567"
        fixture = DescriptionChaptersFixture("xiaoyuzhou:$eid")
        runBlocking { app.accounts.awaitLoaded() }
        val originalAccount = app.accounts.state.value.xiaoyuzhou
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val downloads = AtomicInteger()
        val account = XiaoyuzhouAccount("synthetic-access", "synthetic-refresh", "playback-test-device")
        val transport = AccountTransport { request ->
            assertEquals(account.accessToken, request.header("x-jike-access-token"))
            val body = when (request.url.encodedPath) {
                "/v1/episode/get" -> """{"data":{"eid":"$eid","transcriptMediaId":"test-media"}}"""
                "/v1/episode-transcript/get" -> """{"data":{"transcriptUrl":"https://media.xyzcdn.net/test-transcript.json"}}"""
                else -> error("Unexpected account endpoint: ${request.url.encodedPath}")
            }
            AccountResponse(200, Headers.headersOf(), JSONObject(body))
        }
        val storage = object : AccountStorage {
            private var value: String? = null
            override fun read() = value
            override fun write(value: String) { this.value = value }
        }
        val accounts = PlatformAccountStore(storage, scope, xiaoyuzhouClient = XiaoyuzhouLoginClient(transport),
            transcriptClient = AccountTranscriptClient(transport, PlatformContentTransport { request ->
                assertNull(request.header("Cookie"))
                assertNull(request.header("x-jike-access-token"))
                downloads.incrementAndGet()
                PlatformContentResponse(200, """[{"text":"小宇宙自动逐字稿","startMs":1000}]""".toByteArray())
            }, XiaoyuzhouContentBudget(0)))
        var episodeId: String? = null
        try {
            runBlocking {
                accounts.saveXiaoyuzhou(account)
                app.accounts.logoutXiaoyuzhou()
                app.repository.configurePlatformAccounts(accounts)
                app.repository.importFeed(fixture.feedUrl, PlaybackMode.PODCAST)
            }
            compose.waitUntil(15_000) { app.repository.library.value.feeds.any { it.sourceUrl == fixture.feedUrl } }
            val feed = app.repository.library.value.feeds.single { it.sourceUrl == fixture.feedUrl }
            val episode = app.repository.library.value.episodes.single { it.feedId == feed.id }
            episodeId = episode.id
            compose.activity.runOnUiThread { app.playback.play(episode, listOf(episode)) }
            compose.waitUntil(20_000) {
                app.playback.state.value.episodeId == episode.id && app.playback.state.value.durationMs > 0 &&
                    app.repository.features.value.documents[episode.id]?.chapters?.size == 3
            }
            assertEquals("Chapters must appear while logged out", 0, downloads.get())
            runBlocking { app.accounts.saveXiaoyuzhou(account) }
            compose.waitUntil(15_000) {
                app.repository.features.value.documents[episode.id]?.cues?.singleOrNull()?.text == "小宇宙自动逐字稿"
            }
            assertEquals(1, downloads.get())
            assertEquals(3, app.repository.features.value.documents.getValue(episode.id).chapters.size)
            runBlocking { app.repository.matchXiaoyuzhouTranscript(episode.id) }
            assertEquals("Manual retry must make a fresh CDN request", 2, downloads.get())
        } finally {
            compose.activity.runOnUiThread { if (app.playback.state.value.isPlaying) app.playback.toggle() }
            runBlocking {
                app.repository.library.value.feeds.filter { it.sourceUrl == fixture.feedUrl }.forEach { app.repository.deleteFeed(it.id) }
            }
            episodeId?.let { removed -> compose.waitUntil(10_000) { app.playback.state.value.episodeId != removed } }
            app.repository.configurePlatformAccounts(app.accounts)
            runBlocking {
                if (originalAccount == null) app.accounts.logoutXiaoyuzhou() else app.accounts.saveXiaoyuzhou(originalAccount)
            }
            scope.cancel()
        }
    }

    @Test fun episodeDetailsShowNotesAndTimestampStartsTheSelectedEpisode() {
        runBlocking { app.repository.importFeed(fixture.feedUrl, PlaybackMode.PODCAST) }
        compose.waitUntil(15_000) { app.repository.library.value.feeds.any { it.sourceUrl == fixture.feedUrl } }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl == fixture.feedUrl }
        val episode = app.repository.library.value.episodes.first { it.feedId == feed.id }
        compose.activity.runOnUiThread {
            compose.activity.setContent {
                CompositionLocalProvider(LocalContentRepository provides app.repository, LocalEpisodePlayback provides app.playback) {
                    FeedTuneTheme {
                        EpisodeDetailsDialog(episode, feed, onPlay = { app.playback.play(episode, listOf(episode)) }, onDismiss = {})
                    }
                }
            }
        }
        compose.onNodeWithTag("episode_details").assertIsDisplayed()
        verifyDescriptionAndSeek()
        compose.waitUntil(15_000) { app.playback.state.value.episodeId == episode.id && app.playback.state.value.durationMs > 0 }
        compose.waitUntil(10_000) { app.repository.features.value.documents[episode.id]?.chapters?.size == 3 }
        compose.waitUntil(10_000) { app.playback.state.value.isPlaying }
        assertNull(app.playback.state.value.error)
    }

    @Test fun episodeRowDetailsMenuShowsFullSummaryWithoutStartingAudio() {
        runBlocking { app.repository.importFeed(fixture.feedUrl, PlaybackMode.PODCAST) }
        compose.waitUntil(15_000) { app.repository.library.value.feeds.any { it.sourceUrl == fixture.feedUrl } }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl == fixture.feedUrl }
        val episode = app.repository.library.value.episodes.first { it.feedId == feed.id }
        val playingBefore = app.playback.state.value.episodeId
        compose.onNodeWithTag("navigation_library").performClick()
        compose.onNodeWithTag("library_grid").performScrollToNode(hasTestTag("feed:${feed.id}"))
        compose.onNodeWithTag("feed:${feed.id}").performClick()
        compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("episode:${episode.id}"))
        compose.onNodeWithContentDescription("${episode.title}的更多操作").performClick()
        compose.onNodeWithTag("episode_details:${episode.id}").performClick()
        compose.onNodeWithTag("episode_details").assertIsDisplayed()
        compose.onNodeWithTag("episode_description").assertIsDisplayed()
        compose.onNodeWithText("刷新简介").assertIsDisplayed()
        compose.onNodeWithText("章节 · 3").assertIsDisplayed()
        assertEquals(playingBefore, app.playback.state.value.episodeId)
        saveScreenshot("episode-details")
        compose.onNodeWithText("关闭", substring = false).performClick()
    }

    private fun verifyDescriptionAndSeek() {
        val description = compose.onNodeWithTag("episode_description")
        description.assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        description.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertTrue("Show-note paragraphs must survive rendering", layout.layoutInput.text.text.contains("\n"))
        saveScreenshot("description")
        val offset = layout.layoutInput.text.text.indexOf("00:30")
        assertTrue(offset >= 0)
        val point = layout.getBoundingBox(offset + 2).center
        description.performTouchInput { click(point) }
        try {
            compose.waitUntil(15_000) { app.playback.state.value.positionMs in 29_000L..32_000L }
        } catch (error: Exception) {
            throw AssertionError("Timestamp did not seek: ${app.playback.state.value}", error)
        }
    }

    private fun saveScreenshot(name: String) {
        val bitmap = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        java.io.File(app.filesDir, "description-parity-$name.png").outputStream().use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }
}

/** No publisher chapters, subtitles or duration metadata: only an HTML description and seekable audio. */
private class DescriptionChaptersFixture(private val guid: String? = null) : AutoCloseable {
    private val server = ServerSocket(0)
    private val executor = Executors.newCachedThreadPool()
    private val wav = silentWave(90)
    private val baseUrl = "http://127.0.0.1:${server.localPort}"
    val feedUrl = "$baseUrl/feed.xml"

    init {
        executor.execute {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                executor.execute { socket.use { runCatching { serve(it) } } }
            }
        }
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 5_000
        val input = socket.getInputStream().bufferedReader()
        val request = input.readLine()?.split(' ') ?: return
        val path = request.getOrNull(1)
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = input.readLine() ?: break
            if (line.isBlank()) break
            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
        }
        val body: ByteArray
        val mime: String
        when (path) {
            "/feed.xml" -> {
                mime = "application/rss+xml; charset=utf-8"
                body = """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel>
                    <title>简介章节回归测试</title><description>仅用于本地集成测试。</description>
                    <item><guid>${guid ?: "$baseUrl/description-only"}</guid><title>只有简介时间轴的一集</title>
                    <description>只有一行的简短摘要</description>
                    <itunes:summary><![CDATA[<p>本期时间轴</p><p>00:00 开场<br/>00:30 今日话题</p><ul><li>01:00 主题 &amp; 章节</li></ul>]]></itunes:summary>
                    <enclosure url="$baseUrl/episode.wav" type="audio/wav" length="${wav.size}"/>
                    </item></channel></rss>
                """.trimIndent().toByteArray(Charsets.UTF_8)
            }
            "/episode.wav" -> { mime = "audio/wav"; body = wav }
            else -> {
                socket.getOutputStream().apply {
                    write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    flush()
                }
                return
            }
        }
        val range = headers["range"]?.removePrefix("bytes=")?.substringBefore(',')
        val start = range?.substringBefore('-')?.toIntOrNull()?.coerceIn(0, body.lastIndex) ?: 0
        val end = range?.substringAfter('-', "")?.toIntOrNull()?.coerceIn(start, body.lastIndex) ?: body.lastIndex
        val response = buildString {
            append(if (range != null) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            append("Content-Type: $mime\r\nContent-Length: ${end - start + 1}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n")
            if (range != null) append("Content-Range: bytes $start-$end/${body.size}\r\n")
            append("\r\n")
        }
        socket.getOutputStream().apply {
            write(response.toByteArray(Charsets.US_ASCII))
            if (request.firstOrNull() != "HEAD") write(body, start, end - start + 1)
            flush()
        }
    }

    override fun close() { server.close(); executor.shutdownNow() }

    private fun silentWave(seconds: Int): ByteArray {
        val sampleRate = 8_000
        val dataSize = sampleRate * seconds * 2
        return ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII)); putInt(36 + dataSize)
            put("WAVEfmt ".toByteArray(Charsets.US_ASCII)); putInt(16)
            putShort(1); putShort(1); putInt(sampleRate); putInt(sampleRate * 2); putShort(2); putShort(16)
            put("data".toByteArray(Charsets.US_ASCII)); putInt(dataSize)
        }.array()
    }
}
