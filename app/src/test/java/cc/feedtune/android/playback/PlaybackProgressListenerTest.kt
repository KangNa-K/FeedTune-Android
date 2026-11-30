package cc.feedtune.android.playback

import android.app.Application
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Timeline
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.BaseMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.upstream.Allocator
import cc.feedtune.android.data.ProgressRules
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real Media3 discontinuities and batched events; no prepare, network, codec or audio output. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackProgressListenerTest {
    private data class Saved(val id: String, val position: Long, val duration: Long, val manualSeek: Boolean)
    private val saved = mutableListOf<Saved>()
    private lateinit var player: ExoPlayer

    @Before fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        player = ExoPlayer.Builder(app).build()
        player.addListener(PlaybackProgressListener { id, position, duration, manual ->
            saved += Saved(id, position, duration, manual)
        })
    }

    @After fun tearDown() { if (::player.isInitialized) player.release() }

    @Test fun skippingAnUnresolvedEpisodeUsesItsOwnMetadataAfterEventsAreFlushed() {
        assertUnresolvedSkip(metadataDuration = 1_800_000, flushBetweenSkips = true)
    }

    @Test fun rapidSkipsBeforeBatchedEventsDoNotReuseTheMeasuredDurationOfAnotherEpisode() {
        assertUnresolvedSkip(metadataDuration = 1_800_000, flushBetweenSkips = false)
    }

    @Test fun unknownDurationDefersToRepositoryMetadataInsteadOfClampingProgressToPreviousEpisode() {
        val outgoing = assertUnresolvedSkip(metadataDuration = 0, flushBetweenSkips = true)
        val persisted = ProgressRules.save(outgoing.position, outgoing.duration, 1800.0)
        assertEquals(600_000L, persisted.positionMs)
        assertEquals(1800.0, persisted.durationSeconds, 0.0)
        assertFalse(persisted.played)
    }

    @Test fun sameEpisodeSeekUsesMeasuredDurationAndTheNewPosition() {
        setQueue(metadataDuration = 1_800_000)

        player.seekTo(10_000)

        val outgoing = saved.single()
        assertEquals("A", outgoing.id)
        assertEquals(10_000L, outgoing.position)
        assertEquals(60_000L, outgoing.duration) // Measured A wins over its stale 120s RSS duration.
        assertTrue(outgoing.manualSeek)
    }

    private fun assertUnresolvedSkip(metadataDuration: Long, flushBetweenSkips: Boolean): Saved {
        setQueue(metadataDuration)
        player.seekTo(1, 600_000)
        assertEquals(C.TIME_UNSET, player.duration)
        if (flushBetweenSkips) shadowOf(Looper.getMainLooper()).idle()

        player.seekTo(2, 0)

        val outgoing = saved.single { it.id == "B" }
        assertEquals(600_000L, outgoing.position)
        assertEquals(metadataDuration, outgoing.duration)
        assertFalse(outgoing.manualSeek)
        if (metadataDuration > 0) {
            val persisted = ProgressRules.save(outgoing.position, outgoing.duration, 1800.0)
            assertEquals(600_000L, persisted.positionMs)
            assertEquals(1800.0, persisted.durationSeconds, 0.0)
            assertFalse(persisted.played)
        }
        assertEquals(60_000L, saved.first { it.id == "A" }.duration)
        return outgoing
    }

    private fun setQueue(metadataDuration: Long) {
        val factory = DefaultMediaSourceFactory(RuntimeEnvironment.getApplication())
        player.setMediaSources(listOf(
            KnownDurationSource(item("A", 120_000), 60_000),
            factory.createMediaSource(item("B", metadataDuration)),
            factory.createMediaSource(item("C", 90_000)),
        ), 0, 1000)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(60_000L, player.duration)
        saved.clear()
    }

    private fun item(id: String, durationMs: Long) = MediaItem.Builder().setMediaId(id)
        .setUri("https://example.invalid/$id.mp3")
        .setMediaMetadata(MediaMetadata.Builder().setExtras(Bundle().apply {
            putLong(DURATION, durationMs)
        }).build()).build()

    /** Publish a measured timeline without running any media loading or playback threads. */
    private class KnownDurationSource(private val item: MediaItem, durationMs: Long) : BaseMediaSource() {
        private val timeline = SinglePeriodTimeline(durationMs * 1000, true, false, false, null, item)
        override fun getMediaItem(): MediaItem = item
        override fun getInitialTimeline(): Timeline = timeline
        override fun prepareSourceInternal(mediaTransferListener: TransferListener?) = refreshSourceInfo(timeline)
        override fun maybeThrowSourceInfoRefreshError() = Unit
        override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
            error("This fixture must not prepare playback")
        override fun releasePeriod(mediaPeriod: MediaPeriod) = Unit
        override fun releaseSourceInternal() = Unit
    }
}
