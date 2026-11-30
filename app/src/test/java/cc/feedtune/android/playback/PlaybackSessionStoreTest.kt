package cc.feedtune.android.playback

import android.app.Application
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],application=Application::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackSessionStoreTest {
    @Test fun restoresManualChoicesSeparatelyFromAutomaticContinuation(): Unit = runBlocking {
        val store = PlaybackSessionStore(RuntimeEnvironment.getApplication())
        val items = listOf(false, true, false).mapIndexed { index, manual ->
            MediaItem.Builder().setMediaId("item-$index").setUri("file:///item-$index.wav")
                .setMediaMetadata(androidx.media3.common.MediaMetadata.Builder().setExtras(android.os.Bundle().apply {
                    putBoolean(MANUAL, manual)
                }).build()).build()
        }
        store.write(items, 0, 0, 1f)
        val restored = store.read()!!
        assertEquals(listOf(false, true, false), restored.items.map { it.mediaMetadata.extras?.getBoolean(MANUAL) == true })
        store.write(emptyList(), 0, 0, 1f)
    }
    @Test fun checkpointRetainsChannelAndModeBeforeLibraryIsLoaded(): Unit = runBlocking {
        val store = PlaybackSessionStore(RuntimeEnvironment.getApplication())
        val item = MediaItem.Builder().setMediaId("scoped").setUri("file:///scoped.wav")
            .setMediaMetadata(androidx.media3.common.MediaMetadata.Builder().setExtras(android.os.Bundle().apply {
                putString(FEED_ID, "book-id"); putString(PLAYBACK_MODE, "AUDIOBOOK")
            }).build()).build()
        store.write(listOf(item), 0, 1234, 1.5f)
        val restored = store.read()!!.items.single().mediaMetadata.extras!!
        assertEquals("book-id", restored.getString(FEED_ID))
        assertEquals("AUDIOBOOK", restored.getString(PLAYBACK_MODE))
        store.write(emptyList(), 0, 0, 1f)
    }
    @Test fun restoresSelectionSpeedShuffleRepeatWithoutImplicitPlay(): Unit = runBlocking {
        val store=PlaybackSessionStore(RuntimeEnvironment.getApplication())
        val a=MediaItem.Builder().setMediaId("a").setUri("file:///music/a.wav").build()
        val b=MediaItem.Builder().setMediaId("b").setUri("https://example.com/b.mp3").build()
        store.write(listOf(a,b),1,23456,1.75f,true,Player.REPEAT_MODE_ALL,false)
        val saved=store.read()!!
        assertEquals(listOf("a","b"),saved.items.map { it.mediaId })
        assertEquals(1,saved.index);assertEquals(23456L,saved.position)
        assertEquals(1.75f,saved.speed,0f);assertTrue(saved.shuffle)
        assertEquals(Player.REPEAT_MODE_ALL,saved.repeatMode);assertFalse(saved.wasPlaying)
    }
    @Test fun oldCallSignatureKeepsSafeRestoreDefaults(): Unit = runBlocking {
        val store=PlaybackSessionStore(RuntimeEnvironment.getApplication())
        val item=MediaItem.Builder().setMediaId("legacy").setUri("file:///legacy.wav").build()
        store.write(listOf(item),0,10000,1.25f)
        val saved=store.read()!!
        assertFalse(saved.shuffle);assertEquals(Player.REPEAT_MODE_OFF,saved.repeatMode)
        assertFalse(saved.wasPlaying);assertEquals(1.25f,saved.speed,0f)
        store.write(emptyList(),0,0,1f)
        assertNull(store.read())
    }
}
