package cc.feedtune.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.feedtune.android.core.DownloadStatus
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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

/** Exercises the installed app with a real HTTP feed/audio and the real MediaSession service. */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class FirstPlaybackTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private lateinit var fixture: AudioFixture
    private val app get() = compose.activity.application as FeedTuneApplication
    private var originalDockPlayer: Boolean? = null

    @Before fun start() {
        originalDockPlayer = runBlocking { app.settings.awaitLoaded().dockPlayer }
        // Exercise the same MiniPlayer flow on tablets and phones, independently of
        // the user's wide-screen docking preference. StateFlow updates after the write.
        app.settings.update { it.copy(dockPlayer = false) }
        compose.waitUntil(10_000) { !app.settings.settings.value.dockPlayer }
        assertTrue("MiniPlayer setup must be persisted", !runBlocking { app.settings.awaitLoaded().dockPlayer })
        fixture = AudioFixture()
        // Remove only this harness's stale loopback feeds after an interrupted earlier run.
        runBlocking {
            app.repository.library.value.feeds.filter {
                it.title == "测试声音" && it.sourceUrl.startsWith("http://127.0.0.1:") && it.sourceUrl.endsWith("/feed.xml")
            }.forEach { app.repository.deleteFeed(it.id) }
        }
    }
    @After fun cleanUp() {
        try {
            compose.runOnIdle {
                app.playback.setSleepTimer(null)
                if (app.playback.state.value.isPlaying) app.playback.toggle()
                app.downloads.manager.requirements = androidx.media3.exoplayer.scheduler.Requirements(androidx.media3.exoplayer.scheduler.Requirements.NETWORK)
            }
            if (::fixture.isInitialized && InstrumentationRegistry.getArguments().getString("preserveFixture") != "true") {
                runBlocking {
                    app.repository.library.value.feeds.filter { it.sourceUrl.startsWith(fixture.baseUrl) }.forEach {
                        app.repository.deleteFeed(it.id)
                    }
                }
            }
        } finally {
            if (::fixture.isInitialized) fixture.close()
            originalDockPlayer?.let { original ->
                app.settings.update { it.copy(dockPlayer = original) }
                compose.waitUntil(10_000) { app.settings.settings.value.dockPlayer == original }
                assertEquals("Docking preference must be restored before force-stop", original,
                    runBlocking { app.settings.awaitLoaded().dockPlayer })
            }
        }
    }

    @Test fun importPlaySeekBackgroundDownloadAndRecreate() {
        compose.onNodeWithTag("library_menu").performClick()
        compose.onNodeWithTag("feed_url").performTextInput("${fixture.baseUrl}/feed.xml")
        compose.onNodeWithTag("confirm_import").performClick()
        compose.waitUntil(20_000) { app.repository.library.value.feeds.any { it.title == "测试声音" } }
        val feed = app.repository.library.value.feeds.first { it.sourceUrl == "${fixture.baseUrl}/feed.xml" }
        val firstId = app.repository.library.value.episodes.first { it.feedId == feed.id && it.title == "第1集 · 开始收听" }.id
        compose.onNodeWithText("资料库").performClick()
        compose.onNodeWithTag("library_grid").performScrollToNode(hasTestTag("feed:${feed.id}"))
        compose.onNodeWithTag("feed:${feed.id}").performClick()
        compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("episode:$firstId"))
        compose.onNodeWithTag("episode:$firstId").performClick()
        compose.waitUntil(20_000) { app.playback.state.value.isPlaying && app.playback.state.value.durationMs > 0 }
        compose.onNodeWithTag("mini_player").assertIsDisplayed()
        capture("episode-list")
        compose.onNodeWithTag("mini_player").performClick()
        compose.onNodeWithTag("player_toggle").assertIsDisplayed()
        capture("player")
        compose.onNodeWithContentDescription("收起播放器").performClick()
        val first = app.repository.library.value.episodes.first { it.id == firstId }
        compose.runOnIdle { app.playback.seekTo(20_000) }
        compose.waitUntil(10_000) { app.playback.state.value.positionMs >= 20_000 }
        // Opening the current item again must not reset its position or queue.
        val queue = app.playback.state.value.queueIds
        compose.runOnIdle { app.playback.play(first, listOf(first)) }
        compose.waitUntil(5000) { app.playback.state.value.positionMs >= 20_000 }
        assertEquals(queue, app.playback.state.value.queueIds)
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
        val before = app.playback.state.value.positionMs
        waitFor(12_000) { app.playback.state.value.isPlaying && app.playback.state.value.positionMs > before + 1500 }
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        compose.activityRule.scenario.recreate()
        compose.waitUntil(10_000) { app.playback.state.value.isPlaying }
        compose.onNodeWithTag("mini_player").assertIsDisplayed()
        compose.runOnIdle {
            // This test serves audio on loopback, so it needs no validated Internet connection.
            app.downloads.manager.requirements = androidx.media3.exoplayer.scheduler.Requirements(0)
            app.downloads.download(first)
        }
        compose.waitUntil(30_000) { app.downloads.downloads.value[first.id]?.status == DownloadStatus.COMPLETED }
        compose.waitUntil(10_000) { app.repository.library.value.episodes.first { it.id == first.id }.localPath != null }
        val downloaded = app.repository.library.value.episodes.first { it.id == first.id }
        assertTrue(java.io.File(downloaded.localPath!!).length() > 0)
        // Stop the server to prove replay uses the actual downloaded file.
        fixture.close()
        compose.runOnIdle {
            app.playback.play(app.repository.library.value.episodes.first { it.id != first.id }, app.repository.library.value.episodes)
            app.playback.play(downloaded, listOf(downloaded))
        }
        compose.waitUntil(15_000) { app.playback.state.value.episodeId == first.id && app.playback.state.value.isPlaying }
        compose.runOnIdle { app.playback.toggle() }
        compose.waitUntil(10_000) { app.repository.library.value.episodes.first { it.id == first.id }.positionMs >= 20_000 }
        assertTrue(app.playback.state.value.error == null)
    }

    private fun waitFor(timeout: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeout
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(100)
        assertTrue("等待实际播放状态超时", condition())
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        val image = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        java.io.File(compose.activity.getExternalFilesDir(null), "$name.png").outputStream().use {
            image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        image.recycle()
    }
}

private class AudioFixture : AutoCloseable {
    private val server = ServerSocket(0)
    private val executor = Executors.newCachedThreadPool()
    private val wav = wave(180)
    val baseUrl = "http://127.0.0.1:${server.localPort}"
    init {
        executor.execute {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                executor.execute { runCatching { serve(socket) }; socket.close() }
            }
        }
    }
    private fun serve(socket: Socket) {
        socket.soTimeout = 5000
        val input = socket.getInputStream().bufferedReader()
        val request = input.readLine() ?: return
        val path = request.split(' ').getOrNull(1).orEmpty()
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = input.readLine() ?: break
            if (line.isBlank()) break
            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
        }
        val body = if (path.startsWith("/feed")) """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel>
            <title>测试声音</title><description>用于验证导入、后台播放与离线。</description>
            <item><guid>test-1</guid><title>第1集 · 开始收听</title><itunes:duration>180</itunes:duration><pubDate>Thu, 26 Nov 2026 10:00:00 GMT</pubDate><enclosure url="$baseUrl/one.wav" type="audio/wav" length="${wav.size}"/></item>
            <item><guid>test-2</guid><title>第2集 · 继续前行</title><itunes:duration>180</itunes:duration><pubDate>Wed, 25 Nov 2026 10:00:00 GMT</pubDate><enclosure url="$baseUrl/two.wav" type="audio/wav" length="${wav.size}"/></item>
            </channel></rss>
        """.trimIndent().toByteArray() else wav
        val start = headers["range"]?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull()?.coerceIn(0, body.size - 1) ?: 0
        val range = headers.containsKey("range")
        val mime = if (path.startsWith("/feed")) "application/rss+xml; charset=utf-8" else "audio/wav"
        val response = buildString {
            append(if (range) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            append("Content-Type: $mime\r\nContent-Length: ${body.size - start}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n")
            if (range) append("Content-Range: bytes $start-${body.size - 1}/${body.size}\r\n")
            append("\r\n")
        }
        socket.getOutputStream().apply { write(response.toByteArray()); write(body, start, body.size - start); flush() }
    }
    override fun close() { server.close(); executor.shutdownNow() }

    private fun wave(seconds: Int): ByteArray {
        val samples = 16000 * seconds
        val buffer = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray())
        buffer.putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
        buffer.put("data".toByteArray()).putInt(samples * 2)
        repeat(samples) { buffer.putShort(0) }
        return buffer.array()
    }
}
