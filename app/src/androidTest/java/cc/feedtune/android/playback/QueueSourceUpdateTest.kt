package cc.feedtune.android.playback

import android.content.ComponentName
import android.net.Uri
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.feedtune.android.FeedTuneApplication
import cc.feedtune.android.MainActivity
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.text.LyricsProvider
import cc.feedtune.android.text.LyricsSelection
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** Library source and metadata emissions must update the running service's existing playlist. */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class QueueSourceUpdateTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application as FeedTuneApplication
    private lateinit var fixture: QueueSourceFixture
    private lateinit var controller: MediaController
    private lateinit var sessionPlayer: Player
    private lateinit var episodes: List<Episode>
    private val files = mutableListOf<File>()

    @Before fun setUp() {
        fixture = QueueSourceFixture()
        runBlocking { app.repository.importFeed("${fixture.url}/feed.xml", PlaybackMode.PODCAST) }
        waitFor { app.repository.library.value.episodes.count { it.audioUrl.startsWith(fixture.url) } == 4 }
        episodes = app.repository.library.value.episodes.filter { it.audioUrl.startsWith(fixture.url) }.sortedBy { it.title }
        lateinit var future: com.google.common.util.concurrent.ListenableFuture<MediaController>
        onMain {
            future = MediaController.Builder(compose.activity, SessionToken(compose.activity,
                ComponentName(compose.activity, PlaybackService::class.java))).buildAsync()
        }
        controller = future.get(15, TimeUnit.SECONDS)
        onMain {
            sessionPlayer = connectedSessionPlayer()
            // A service reused from another test may still be prepared while
            // paused. Stop it so the queued HTTP items below cannot prebuffer.
            controller.stop(); controller.clearMediaItems()
            controller.shuffleModeEnabled = false; controller.repeatMode = Player.REPEAT_MODE_OFF
            app.playback.setSleepTimer(null)
        }
        waitFor { onMainValue { sessionPlayer.mediaItemCount == 0 && sessionPlayer.playbackState == Player.STATE_IDLE } }
    }

    @After fun tearDown() {
        if (::controller.isInitialized) onMain {
            app.playback.setSleepTimer(null)
            controller.pause(); controller.clearMediaItems(); controller.release()
        }
        if (::fixture.isInitialized) {
            runBlocking {
                app.repository.library.value.feeds.filter { it.sourceUrl.startsWith(fixture.url) }
                    .forEach { app.repository.deleteFeed(it.id) }
            }
            fixture.close()
        }
        files.forEach(File::delete)
    }

    @Test fun completedDownloadsUpdateCurrentAndUpcomingManualItemsThenPlayOffline() {
        val original = episodes.mapIndexed { index, episode -> episode.mediaItem(manual = index in 1..2, mode = PlaybackMode.PODCAST) }
        onMain { controller.setMediaItems(original, 1, 4321) }
        waitFor { onMainValue { sessionPlayer.mediaItemCount == 4 && sessionPlayer.currentMediaItemIndex == 1 &&
            sessionPlayer.currentPosition == 4321L && controller.currentMediaItemIndex == 1 && controller.currentPosition == 4321L } }
        assertTrue(serviceQueue().all { it.localConfiguration!!.uri.scheme == "http" })
        onMain { assertEquals(Player.STATE_IDLE, sessionPlayer.playbackState) }
        onMain {
            controller.shuffleModeEnabled = true; controller.repeatMode = Player.REPEAT_MODE_ALL
            app.playback.setSpeed(1.5f, rememberChannel = false)
        }
        waitFor { onMainValue { controller.playbackParameters.speed == 1.5f } }
        val current = completeDownload(episodes[1])
        val upcoming = completeDownload(episodes[2])

        waitFor { serviceQueue().let { it[1].localConfiguration!!.uri == Uri.fromFile(current) &&
            it[2].localConfiguration!!.uri == Uri.fromFile(upcoming) } }

        assertEquals(original.map { it.mediaId }, queue().map { it.mediaId })
        assertEquals(original.map { it.mediaId }, serviceQueue().map { it.mediaId })
        onMain {
            assertEquals(1, controller.currentMediaItemIndex)
            assertEquals(4321L, controller.currentPosition)
            assertFalse(controller.playWhenReady)
            assertTrue(controller.shuffleModeEnabled)
            assertEquals(Player.REPEAT_MODE_ALL, controller.repeatMode)
            assertEquals(1.5f, controller.playbackParameters.speed, 0f)
            assertEquals(1, sessionPlayer.currentMediaItemIndex)
            assertEquals(4321L, sessionPlayer.currentPosition)
            assertFalse(sessionPlayer.playWhenReady)
            assertTrue(sessionPlayer.shuffleModeEnabled)
            assertEquals(Player.REPEAT_MODE_ALL, sessionPlayer.repeatMode)
            assertEquals(1.5f, sessionPlayer.playbackParameters.speed, 0f)
        }
        original.zip(serviceQueue()).forEach { (before, after) ->
            assertEquals(before.mediaMetadata.extras!!.getBoolean(MANUAL), after.mediaMetadata.extras!!.getBoolean(MANUAL))
            assertEquals(before.mediaMetadata.extras!!.getString(REMOTE_URL), after.mediaMetadata.extras!!.getString(REMOTE_URL))
            assertEquals(before.localConfiguration!!.customCacheKey, after.localConfiguration!!.customCacheKey)
        }
        // Neither item was ever prepared over HTTP, so an old transfer/playback
        // cache cannot make this offline assertion succeed with the stale URI.
        fixture.close()
        onMain { controller.shuffleModeEnabled = false; controller.repeatMode = Player.REPEAT_MODE_OFF }
        onMain { app.playback.play(latest(episodes[1]), episodes.map(::latest)) }
        waitFor { onMainValue { controller.isPlaying && controller.currentPosition > 4900 && controller.playerError == null } }
        onMain { app.playback.next() }
        waitFor { onMainValue { controller.currentMediaItem?.mediaId == episodes[2].id && controller.isPlaying && controller.currentPosition > 300 } }
        assertEquals(Uri.fromFile(upcoming), serviceQueue()[2].localConfiguration!!.uri)
    }

    @Test fun currentDownloadWhilePlayingKeepsPositionAndContinuesFromLocalFile() {
        onMain { app.playback.play(episodes[0], episodes) }
        waitFor { onMainValue { controller.currentMediaItem?.mediaId == episodes[0].id && controller.isPlaying &&
            sessionPlayer.isPlaying && sessionPlayer.currentPosition > 700 } }
        // Controller positions are extrapolated between asynchronous session
        // updates. Compare the service clock on both sides of a source change.
        val position = onMainValue { sessionPlayer.currentPosition }

        val current = completeDownload(episodes[0])

        waitFor { onMainValue { sessionPlayer.currentMediaItem?.localConfiguration?.uri == Uri.fromFile(current) &&
            sessionPlayer.isPlaying && controller.isPlaying } }
        onMain {
            assertEquals(episodes[0].id, controller.currentMediaItem!!.mediaId)
            assertTrue(controller.playWhenReady)
            val detail = "before=$position, controller=${controller.currentPosition}, service=${sessionPlayer.currentPosition}"
            assertTrue("Source replacement reset position: $detail", sessionPlayer.currentPosition >= position - 100)
            assertTrue("Source replacement jumped ahead: $detail", abs(sessionPlayer.currentPosition - position) < 5000)
        }
        fixture.close()
        val switchedAt = onMainValue { sessionPlayer.currentPosition }
        // Reopen the same queued source after HTTP stops, discarding the old
        // decoder's buffer. The first test separately proves uncached next-item
        // playback; this also verifies the current item can reopen its local file.
        onMain { controller.stop(); controller.prepare(); controller.play() }
        waitFor { onMainValue { controller.isPlaying && controller.currentPosition > switchedAt + 300 && controller.playerError == null } }
        onMain {
            assertEquals(episodes[0].id, sessionPlayer.currentMediaItem!!.mediaId)
            assertEquals(Uri.fromFile(current), sessionPlayer.currentMediaItem!!.localConfiguration!!.uri)
        }
    }

    @Test fun manualMusicMatchWhilePlayingUpdatesControllerAndSessionWithoutResettingQueueOrPosition() {
        val feed = app.repository.library.value.feeds.single { it.id == episodes[0].feedId }
        assertEquals(PlaybackMode.PODCAST, feed.mode)
        // Import while still a podcast: every row has a local document before
        // MUSIC can trigger either browsing or playback's automatic matcher.
        // A title unlikely to match would still issue real provider requests.
        runBlocking {
            episodes.forEach { app.repository.importDocument(it.id, "queue-lyrics.lrc", "[00:01]Existing local lyrics") }
        }
        waitFor { episodes.all { app.repository.features.value.documents[it.id]?.source == "local:queue-lyrics.lrc" } }
        runBlocking {
            app.repository.editFeed(feed.id, feed.customTitle, feed.customDescription, feed.customArtworkUrl,
                feed.sourceUrl, PlaybackMode.MUSIC)
        }
        waitFor { app.repository.library.value.feeds.single { it.id == feed.id }.mode == PlaybackMode.MUSIC }
        episodes.forEach(::completeDownload)
        waitFor { episodes.all { latest(it).localPath != null } }
        // Exercise both manual and ordinary queue entries, including a manual
        // current item, without changing sources during the metadata assertion.
        val original = episodes.mapIndexed { index, episode ->
            latest(episode).mediaItem(manual = index in 1..2, mode = PlaybackMode.MUSIC)
        }
        onMain {
            controller.setMediaItems(original, 1, 4321)
            app.playback.setSpeed(1f, rememberChannel = false)
            controller.prepare(); controller.play()
        }
        waitFor { onMainValue { controller.currentMediaItem?.mediaId == episodes[1].id &&
            sessionPlayer.currentMediaItem?.mediaId == episodes[1].id &&
            controller.isPlaying && sessionPlayer.isPlaying && sessionPlayer.currentPosition > 4500 } }
        val beforeController = queue()
        val beforeService = serviceQueue()
        val selection = LyricsSelection(
            provider = LyricsProvider.QQ_MUSIC,
            songId = "QUEUE${fixture.port}",
            title = "Manually matched queue song",
            artist = "Manual queue artist",
            album = "Queue fixture album",
            artworkUrl = "${fixture.url}/matched-cover.jpg",
            durationSeconds = 20.0,
            transcriptJson = """{"version":"1.0.0","segments":[{"startTime":1,"endTime":19,"body":"New manually selected lyrics"}]}""",
        )
        val artwork = Uri.parse(selection.artworkUrl!!)
        onMain {
            assertNotEquals(selection.title, sessionPlayer.mediaMetadata.title?.toString())
            assertNotEquals(selection.artist, sessionPlayer.mediaMetadata.artist?.toString())
            assertNotEquals(artwork, sessionPlayer.mediaMetadata.artworkUri)
        }
        val position = onMainValue { sessionPlayer.currentPosition }

        runBlocking { app.repository.applyLyricsSelection(episodes[1].id, selection) }

        waitFor { onMainValue { listOf<Player>(controller, sessionPlayer).all { player ->
            player.isPlaying && listOf(player.mediaMetadata, player.currentMediaItem?.mediaMetadata).all { metadata ->
                metadata != null && metadata.title?.toString() == selection.title &&
                    metadata.artist?.toString() == selection.artist && metadata.artworkUri == artwork
            }
        } } }
        listOf(beforeController to queue(), beforeService to serviceQueue()).forEach { (before, after) ->
            assertEquals(before.map { it.mediaId }, after.map { it.mediaId })
            before.zip(after).forEach { (old, updated) ->
                val oldExtras = requireNotNull(old.mediaMetadata.extras)
                val newExtras = requireNotNull(updated.mediaMetadata.extras)
                assertEquals(oldExtras.keySet(), newExtras.keySet())
                assertEquals(oldExtras.getBoolean(MANUAL), newExtras.getBoolean(MANUAL))
                assertEquals(oldExtras.getString(REMOTE_URL), newExtras.getString(REMOTE_URL))
                assertEquals(oldExtras.getString(FEED_ID), newExtras.getString(FEED_ID))
                assertEquals(oldExtras.getString(PLAYBACK_MODE), newExtras.getString(PLAYBACK_MODE))
                assertEquals(oldExtras.getLong(DURATION), newExtras.getLong(DURATION))
            }
        }
        beforeService.zip(serviceQueue()).forEach { (before, after) ->
            assertEquals(before.localConfiguration!!.uri, after.localConfiguration!!.uri)
            assertEquals(before.localConfiguration!!.customCacheKey, after.localConfiguration!!.customCacheKey)
        }
        onMain {
            listOf<Player>(controller, sessionPlayer).forEach { player ->
                assertEquals(1, player.currentMediaItemIndex)
                assertEquals(episodes[1].id, player.currentMediaItem!!.mediaId)
                assertTrue(player.playWhenReady)
                assertTrue(player.isPlaying)
                assertNull(player.playerError)
                val detail = "before=$position, after=${player.currentPosition}"
                assertTrue("Music match reset position: $detail", player.currentPosition >= position - 100)
                assertTrue("Music match jumped ahead: $detail", abs(player.currentPosition - position) < 5000)
            }
        }
        val updatedAt = onMainValue { sessionPlayer.currentPosition }
        waitFor { onMainValue { controller.isPlaying && sessionPlayer.isPlaying &&
            sessionPlayer.currentPosition > updatedAt + 300 && controller.currentPosition > updatedAt + 200 } }
    }

    @Test fun selectingM2FromPendingSuffixSkipsM1WithoutReinsertingIt() {
        episodes.forEach(::completeDownload)
        waitFor { episodes.all { latest(it).localPath != null } }
        val (a, m1, m2, c) = episodes.map(::latest)
        onMain { app.playback.play(a, listOf(a, c)) }
        waitFor { queue().map { it.mediaId } == listOf(a.id, c.id) }
        onMain { app.playback.enqueue(m1) }
        waitFor { queue().map { it.mediaId } == listOf(a.id, m1.id, c.id) }
        onMain { app.playback.enqueue(m2) }
        val expected = listOf(a.id, m1.id, m2.id, c.id)
        waitFor { queue().map { it.mediaId } == expected }
        onMain { controller.pause() }

        onMain { app.playback.play(m2, listOf(m1, m2, c)) }

        waitFor { onMainValue { controller.currentMediaItem?.mediaId == m2.id } }
        assertEquals(expected, queue().map { it.mediaId })
        assertTrue(queue()[1].mediaMetadata.extras!!.getBoolean(MANUAL))
        assertTrue(queue()[2].mediaMetadata.extras!!.getBoolean(MANUAL))
        onMain { app.playback.next() }
        waitFor { onMainValue { controller.currentMediaItem?.mediaId == c.id } }
        assertEquals(expected, queue().map { it.mediaId })
    }

    private fun completeDownload(episode: Episode): File {
        val file = File(app.cacheDir, "queue-${fixture.port}-${episode.guid.hashCode()}.wav").canonicalFile
        file.writeBytes(fixture.wave); files += file
        runBlocking { app.repository.setDownloadedFile(episode.id, file.absolutePath) }
        return file
    }
    private fun latest(episode: Episode) = app.repository.library.value.episodes.first { it.id == episode.id }
    private fun queue(): List<MediaItem> = onMainValue { (0 until controller.mediaItemCount).map(controller::getMediaItemAt) }
    private fun serviceQueue(): List<MediaItem> = onMainValue { (0 until sessionPlayer.mediaItemCount).map(sessionPlayer::getMediaItemAt) }
    private fun connectedSessionPlayer(): Player {
        // Timeline.Window.toBundle uses MediaItem.toBundle, which deliberately
        // excludes localConfiguration. A controller can retain its own masked
        // HTTP item even after the real service switches to a local file.
        // Read Media3 1.11.1's same-process registry only in this fixture; match the
        // connected token so a different/test-created session cannot be observed.
        val lock = requireNotNull(MediaSession::class.java.getDeclaredField("STATIC_LOCK").run {
            isAccessible = true; get(null)
        })
        val registry = requireNotNull(MediaSession::class.java.getDeclaredField("SESSION_ID_TO_SESSION_MAP").run {
            isAccessible = true; get(null)
        }) as Map<*, *>
        return synchronized(lock) {
            registry.values.filterIsInstance<MediaSession>().single { it.token == controller.connectedToken }.player
        }
    }
    private fun onMain(action: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(action)
    private fun <T> onMainValue(action: () -> T): T {
        var result: T? = null
        onMain { result = action() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }
    private fun waitFor(timeout: Long = 10_000, condition: () -> Boolean) {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeout
        while (android.os.SystemClock.elapsedRealtime() < deadline) { if (condition()) return; Thread.sleep(50) }
        val actualSources = if (::sessionPlayer.isInitialized) serviceQueue().map { it.mediaId to it.localConfiguration?.uri } else emptyList()
        assertTrue("Timed out: ${app.playback.state.value}; service sources=$actualSources", condition())
    }
}

private class QueueSourceFixture : AutoCloseable {
    private val server = ServerSocket(0)
    private val workers = Executors.newCachedThreadPool()
    val port = server.localPort
    val url = "http://127.0.0.1:$port"
    val wave: ByteArray = run {
        val rate = 22050; val frames = rate * 20
        val data = ByteBuffer.allocate(44 + frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(36 + frames * 4).put("WAVEfmt ".toByteArray())
        data.putInt(16).putShort(1).putShort(2).putInt(rate).putInt(rate * 4).putShort(4).putShort(16)
        data.put("data".toByteArray()).putInt(frames * 4)
        repeat(frames) { index ->
            val sample = (sin(2 * PI * 330 * index / rate) * 4000).toInt().toShort()
            data.putShort(sample).putShort(sample)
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
        while (input.readLine()?.isNotBlank() == true) { /* headers */ }
        val feed = path.endsWith(".xml")
        val body = if (feed) ("""<?xml version="1.0"?><rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel><title>Queue source $port</title><description>Local fixture</description>""" +
            (0..3).joinToString("") { """<item><guid>queue-$port-$it</guid><title>Episode $it</title><itunes:duration>20</itunes:duration><enclosure url="$url/$it.wav" type="audio/wav" length="${wave.size}"/></item>""" } +
            "</channel></rss>").toByteArray() else wave
        socket.getOutputStream().apply {
            write("HTTP/1.1 200 OK\r\nContent-Type: ${if (feed) "application/rss+xml" else "audio/wav"}\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(body); flush()
        }
    }
    override fun close() { if (!server.isClosed) server.close(); workers.shutdownNow() }
}
