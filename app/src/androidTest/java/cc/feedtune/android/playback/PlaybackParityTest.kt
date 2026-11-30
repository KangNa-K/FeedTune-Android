package cc.feedtune.android.playback

import android.content.ComponentName
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.feedtune.android.FeedTuneApplication
import cc.feedtune.android.MainActivity
import cc.feedtune.android.core.*
import cc.feedtune.android.settings.SettingsRepository
import cc.feedtune.android.settings.TrackTransition
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin

/** Real service/controller and generated local PCM, with no external account or CDN.
 * Run separately from FirstPlaybackTest's force-stop/restore fixture.
 */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackParityTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application as FeedTuneApplication
    private lateinit var fixture: ParityFixture
    private lateinit var controller: MediaController
    private lateinit var episodes: List<Episode>
    private val files = mutableListOf<File>()

    @Before fun prepare() {
        fixture = ParityFixture()
        runBlocking { app.repository.importFeed("${fixture.url}/feed.xml", PlaybackMode.PODCAST) }
        waitFor { app.repository.library.value.episodes.count { it.audioUrl.startsWith(fixture.url) } == 3 }
        episodes = app.repository.library.value.episodes.filter { it.audioUrl.startsWith(fixture.url) }.sortedBy { it.title }
        runBlocking {
            episodes.forEachIndexed { index, episode ->
                val file = File(app.cacheDir, "parity-${fixture.port}-$index.wav")
                file.writeBytes(fixture.wave); files += file
                app.repository.setDownloadedFile(episode.id, file.absolutePath)
            }
        }
        waitFor { app.repository.library.value.episodes.filter { it.audioUrl.startsWith(fixture.url) }.all { it.localPath != null } }
        episodes = episodes.map { episode -> app.repository.library.value.episodes.first { it.id == episode.id } }
        lateinit var future: com.google.common.util.concurrent.ListenableFuture<MediaController>
        onMain { future = MediaController.Builder(compose.activity, SessionToken(compose.activity,
            ComponentName(compose.activity, PlaybackService::class.java))).buildAsync() }
        controller = future.get(15, TimeUnit.SECONDS)
        onMain { app.playback.play(episodes[0], episodes) }
        waitFor { app.playback.state.value.durationMs > 0 && app.playback.state.value.episodeId == episodes[0].id }
        onMain {
            controller.pause(); app.playback.setRepeatMode(Player.REPEAT_MODE_OFF); app.playback.setShuffle(false)
            app.playback.seekTo(0); app.playback.setSleepTimer(null); app.playback.setSpeed(1f)
        }
        waitFor { !app.playback.state.value.isPlaying && app.playback.state.value.sleepTimer.kind == SleepTimerKind.OFF && app.playback.state.value.speed == 1f }
    }

    @After fun cleanUp() {
        if (::controller.isInitialized) onMain {
            app.playback.setSleepTimer(null)
            controller.pause(); controller.clearMediaItems(); controller.release()
        }
        if (::fixture.isInitialized) {
            runBlocking { app.repository.library.value.feeds.filter { it.sourceUrl.startsWith(fixture.url) }.forEach { app.repository.deleteFeed(it.id) } }
            fixture.close()
        }
        files.forEach(File::delete)
    }

    @Test fun endCurrentStopsBeforeRepeatOrNextItem() {
        onMain { app.playback.setRepeatMode(Player.REPEAT_MODE_ONE); app.playback.setSleepTimerSelection(SleepTimerSelection.EndCurrent) }
        waitFor { app.playback.state.value.sleepTimer.kind == SleepTimerKind.END_CURRENT }
        onMain { controller.play() }
        waitFor(12_000) { app.playback.state.value.sleepTimer.kind == SleepTimerKind.OFF && !app.playback.state.value.isPlaying }
        assertEquals(episodes[0].id, app.playback.state.value.episodeId)
        assertTrue(app.playback.state.value.positionMs >= app.playback.state.value.durationMs - 100)
    }

    @Test fun afterTwoIgnoresManualSkipAndCountsRepeatOnePasses() {
        onMain { app.playback.setSleepTimerSelection(SleepTimerSelection.afterEpisodes(2)) }
        waitFor { app.playback.state.value.sleepTimer.remainingEpisodes == 2 }
        onMain { app.playback.next() }
        waitFor { app.playback.state.value.episodeId == episodes[1].id }
        assertEquals(2, app.playback.state.value.sleepTimer.remainingEpisodes)
        onMain { app.playback.setRepeatMode(Player.REPEAT_MODE_ONE); app.playback.seekTo(500); controller.play() }
        waitFor(10_000) { app.playback.state.value.sleepTimer.remainingEpisodes == 1 }
        waitFor(10_000) { app.playback.state.value.sleepTimer.kind == SleepTimerKind.OFF && !app.playback.state.value.isPlaying }
        assertEquals(episodes[1].id, app.playback.state.value.episodeId)
    }

    @Test fun manualSeekToEofDoesNotCountAsNaturalCompletion() {
        onMain { app.playback.setSleepTimerSelection(SleepTimerSelection.afterEpisodes(2)) }
        waitFor { app.playback.state.value.sleepTimer.remainingEpisodes == 2 }
        onMain { controller.play(); app.playback.seekTo(app.playback.state.value.durationMs) }
        waitFor { app.playback.state.value.episodeId == episodes[1].id }
        assertEquals(2, app.playback.state.value.sleepTimer.remainingEpisodes)
    }

    @Test fun controllerSeekToAnotherItemsEofDoesNotCountAsNaturalCompletion() {
        onMain { app.playback.setSleepTimerSelection(SleepTimerSelection.afterEpisodes(2)) }
        waitFor { app.playback.state.value.sleepTimer.remainingEpisodes == 2 }
        onMain { controller.play(); controller.seekTo(1, app.playback.state.value.durationMs) }
        waitFor { app.playback.state.value.episodeId == episodes[2].id }
        assertEquals(2, app.playback.state.value.sleepTimer.remainingEpisodes)
    }

    @Test fun legacyMinuteCommandAndChannelPreferencesUseServiceSnapshot() {
        onMain {
            app.playback.setSleepTimer(15)
            app.playback.setSpeed(1.75f, rememberChannel = true)
            app.playback.setDialogueEnhancement(true, rememberChannel = true)
        }
        waitFor { app.playback.state.value.sleepTimer.kind == SleepTimerKind.DURATION && app.playback.state.value.speed == 1.75f && app.playback.state.value.dialogueEnhancement }
        assertNotNull(app.playback.state.value.sleepEndAt)
        assertTrue(app.playback.state.value.speedIsChannelOverride)
        assertTrue(app.playback.state.value.dialogueIsChannelOverride)
        onMain { app.playback.play(episodes[1], episodes); app.playback.setSleepTimer(null) }
        waitFor { app.playback.state.value.episodeId == episodes[1].id && app.playback.state.value.sleepTimer.kind == SleepTimerKind.OFF }
        assertEquals(1.75f, app.playback.state.value.speed, 0f)
        assertTrue(app.playback.state.value.dialogueEnhancement)
        waitFor { runBlocking { PlaybackPreferenceStore(app).read() }.speed(PlaybackMode.PODCAST, episodes[1].feedId, 1f) == 1.75f }
        val stored = runBlocking { PlaybackPreferenceStore(app).read() }
        assertEquals(1.75f, stored.speed(PlaybackMode.PODCAST, episodes[1].feedId, 1f), 0f)
        assertTrue(stored.dialogue(PlaybackMode.PODCAST, episodes[1].feedId))
    }

    @Test fun standardControllerSpeedCommandAlsoPersistsForCurrentChannel() {
        onMain { app.playback.setSpeed(1.25f, rememberChannel = false) }
        waitFor { app.playback.state.value.speed == 1.25f && !app.playback.state.value.speedIsChannelOverride }
        onMain { controller.setPlaybackSpeed(1.75f) }
        waitFor { app.playback.state.value.speed == 1.75f && app.playback.state.value.speedIsChannelOverride }
        waitFor { runBlocking { PlaybackPreferenceStore(app).read() }.speed(PlaybackMode.PODCAST, episodes[0].feedId, 1f) == 1.75f }
        onMain { app.playback.play(episodes[1], episodes) }
        waitFor { app.playback.state.value.episodeId == episodes[1].id }
        assertEquals(1.75f, app.playback.state.value.speed, 0f)
    }

    @Test fun advancedSettingsSwitchByContentModeAndRestoreFromPersistedSettings() {
        val original = runBlocking { app.settings.awaitLoaded() }
        fun extras(): android.os.Bundle {
            lateinit var value: android.os.Bundle
            onMain { value = controller.sessionExtras }
            return value
        }
        try {
            app.settings.update { it.copy(transition = TrackTransition.GAPLESS, crossfadeSeconds = 6,
                normalizeVolume = false, skipSilence = false, modePlaybackSettings = emptyMap())
                .withAdvancedPlayback(PlaybackMode.MUSIC) { value -> value.copy(transition = TrackTransition.CROSSFADE,
                    crossfadeSeconds = 9, normalizeVolume = true, skipSilence = false) }
                .withAdvancedPlayback(PlaybackMode.PODCAST) { value -> value.copy(transition = TrackTransition.GAPLESS,
                    crossfadeSeconds = 3, normalizeVolume = false, skipSilence = true) } }
            waitFor { app.settings.settings.value.modePlaybackSettings.size == 2 }
            val persisted = runBlocking { SettingsRepository(app).awaitLoaded() }
            assertEquals(9, persisted.advancedPlayback(PlaybackMode.MUSIC).crossfadeSeconds)
            assertTrue(persisted.advancedPlayback(PlaybackMode.PODCAST).skipSilence)
            val items = PlaybackMode.entries.map { mode ->
                episodes[0].copy(id = "mode-${fixture.port}-${mode.name}", feedId = "mode-${mode.name}").mediaItem(mode = mode)
            }
            // These local items intentionally precede library availability, like
            // a process-restored session; original metadata supplies the mode.
            runBlocking { PlaybackSessionStore(app).write(items, 0, 0, 1f) }
            val restored = requireNotNull(runBlocking { PlaybackSessionStore(app).read() })
            onMain { controller.setMediaItems(restored.items, 0, 0); controller.prepare(); controller.pause() }
            for ((index, mode) in PlaybackMode.entries.withIndex()) {
                onMain { controller.seekTo(index, 0) }
                val expected = persisted.advancedPlayback(mode)
                waitFor {
                    extras().let { extras -> extras.getString("advanced_mode") == mode.name &&
                        extras.getString("advanced_transition") == expected.transition.name &&
                        extras.getInt("advanced_crossfade_seconds") == expected.crossfadeSeconds &&
                        extras.getBoolean("advanced_normalize_volume") == expected.normalizeVolume &&
                        extras.getBoolean("advanced_skip_silence") == expected.skipSilence }
                }
            }
            // Editing an inactive mode must not change the current audiobook.
            app.settings.updateAdvancedPlayback(PlaybackMode.PODCAST) { it.copy(skipSilence = false) }
            waitFor { !app.settings.settings.value.advancedPlayback(PlaybackMode.PODCAST).skipSilence }
            assertEquals(PlaybackMode.AUDIOBOOK.name, extras().getString("advanced_mode"))
            assertFalse(extras().getBoolean("advanced_skip_silence"))
            onMain { controller.seekTo(PlaybackMode.PODCAST.ordinal, 0) }
            waitFor { extras().let { it.getString("advanced_mode") == PlaybackMode.PODCAST.name &&
                !it.getBoolean("advanced_skip_silence") } }
        } finally {
            app.settings.update { original }
            waitFor { app.settings.settings.value == original }
        }
    }

    private fun onMain(action: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(action)
    private fun waitFor(timeout: Long = 8_000, condition: () -> Boolean) {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeout
        while (android.os.SystemClock.elapsedRealtime() < deadline) { if (condition()) return; Thread.sleep(50) }
        assertTrue("Timed out: ${app.playback.state.value}", condition())
    }
}

private class ParityFixture : AutoCloseable {
    private val server = ServerSocket(0)
    private val workers = Executors.newCachedThreadPool()
    val port get() = server.localPort
    val url = "http://127.0.0.1:$port"
    val wave: ByteArray = run {
        val rate = 22050; val frames = rate * 3
        val data = ByteBuffer.allocate(44 + frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(36 + frames * 4).put("WAVEfmt ".toByteArray())
        data.putInt(16).putShort(1).putShort(2).putInt(rate).putInt(rate * 4).putShort(4).putShort(16)
        data.put("data".toByteArray()).putInt(frames * 4)
        repeat(frames) { index ->
            val value = (sin(2 * PI * 330 * index / rate) * 4000).toInt().toShort()
            data.putShort(value).putShort(value)
        }
        data.array()
    }
    init { workers.execute {
        while (!server.isClosed) {
            val socket = runCatching { server.accept() }.getOrNull() ?: break
            workers.execute { socket.use { runCatching { serve(it) } } }
        }
    } }
    private fun serve(socket: Socket) {
        socket.soTimeout = 5000
        val input = socket.getInputStream().bufferedReader()
        val path = input.readLine()?.split(' ')?.getOrNull(1) ?: return
        while (true) { if (input.readLine()?.isNotBlank() != true) break }
        val body = if (path.endsWith(".xml")) ("""<?xml version="1.0"?><rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel><title>Playback parity $port</title><description>Local fixture</description>""" +
            (0..2).joinToString("") { """<item><guid>parity-$port-$it</guid><title>Episode $it</title><itunes:duration>3</itunes:duration><enclosure url="$url/$it.wav" type="audio/wav" length="${wave.size}"/></item>""" } +
            "</channel></rss>").toByteArray() else wave
        socket.getOutputStream().apply {
            write("HTTP/1.1 200 OK\r\nContent-Type: ${if (path.endsWith(".xml")) "application/rss+xml" else "audio/wav"}\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(body); flush()
        }
    }
    override fun close() { server.close(); workers.shutdownNow() }
}
