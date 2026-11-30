package cc.feedtune.android.playback

import android.app.Application
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.SilenceMediaSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/**
 * Exercises the connection's queue mutations against an actual ExoPlayer playlist.
 * In-memory silence sources avoid HTTP, files and codecs. These tests cover synchronous
 * playlist/state changes, not audio rendering, MediaController transport or Compose UI.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class QueueEditingTest {
    private lateinit var player: ExoPlayer

    @Before fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        shadowOf(application).grantPermissions("${application.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        player = ExoPlayer.Builder(application)
            .setAudioAttributes(AudioAttributes.DEFAULT, /* handleAudioFocus = */ false)
            .setHandleAudioBecomingNoisy(false)
            .build()
    }

    @After fun tearDown() {
        if (::player.isInitialized) player.release()
    }

    @Test fun defaultRemovalProtectsCurrentItemAndItsPosition() {
        setQueue(listOf("history", "current", "next"), current = 1, positionMs = 4321)
        player.play()

        PlaybackQueueEditing.remove(player, 1)

        assertEquals(listOf("history", "current", "next"), queueIds())
        assertEquals("current", player.currentMediaItem?.mediaId)
        assertEquals(4321L, player.currentPosition)
        assertTrue(player.playWhenReady)
    }

    @Test fun explicitCurrentRemovalSelectsSuccessorAndRetainsPlayIntent() {
        setQueue(listOf("history", "current", "next"), current = 1, positionMs = 4321)
        player.play()

        PlaybackQueueEditing.remove(player, 1, allowCurrent = true)

        assertEquals(listOf("history", "next"), queueIds())
        assertEquals(1, player.currentMediaItemIndex)
        assertEquals("next", player.currentMediaItem?.mediaId)
        assertEquals(0L, player.currentPosition)
        assertTrue(player.playWhenReady)
    }

    @Test fun explicitRemovalOfTheOnlyCurrentItemLeavesAnEmptyTimeline() {
        setQueue(listOf("current"), current = 0, positionMs = 4321)

        PlaybackQueueEditing.remove(player, 0, allowCurrent = true)

        assertEquals(0, player.mediaItemCount)
        assertTrue(player.currentTimeline.isEmpty)
        assertNull(player.currentMediaItem)
        assertFalse(player.playWhenReady)
    }

    @Test fun clearStopsAPreparedPlayerAndRemovesHistoryCurrentAndUpcoming() {
        setQueue(listOf("history", "current", "next"), current = 1, positionMs = 4321)
        player.prepare()
        player.play()
        // A non-idle precondition makes this detect a missing stop(), rather than
        // merely clearing an already-idle playlist. No renderer clock is advanced.
        assertNotEquals(Player.STATE_IDLE, player.playbackState)
        assertTrue(player.playWhenReady)

        PlaybackQueueEditing.clear(player)

        assertEquals(Player.STATE_IDLE, player.playbackState)
        assertEquals(0, player.mediaItemCount)
        assertTrue(player.currentTimeline.isEmpty)
        assertNull(player.currentMediaItem)
        assertFalse(player.playWhenReady)
        assertFalse(player.isPlaying)
        PlaybackQueueEditing.clear(player)
        assertEquals(Player.STATE_IDLE, player.playbackState)
        assertEquals(0, player.mediaItemCount)
    }

    @Test fun clearDisarmsPlayIntentForASubsequentlyPreparedQueue() {
        setQueue(listOf("current"), current = 0)
        player.prepare()
        player.play()
        assertTrue(player.playWhenReady)

        PlaybackQueueEditing.clear(player)
        setQueue(listOf("replacement"), current = 0)
        player.prepare()

        assertEquals(listOf("replacement"), queueIds())
        assertFalse(player.playWhenReady)
        assertFalse(player.isPlaying)
    }

    private fun setQueue(ids: List<String>, current: Int, positionMs: Long = 0) {
        val sources = ids.map { id ->
            SilenceMediaSource(30_000_000L).apply {
                updateMediaItem(MediaItem.Builder().setMediaId(id).build())
            }
        }
        player.setMediaSources(sources, current, positionMs)
    }

    private fun queueIds() = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
}
