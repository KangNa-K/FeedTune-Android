package cc.feedtune.android.playback

import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.PlaybackMode
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LibraryMetadataTest {
    @Test fun matchedMetadataKeepsPlaybackSourceAndQueueProvenance() {
        val old = Episode("song", "feed", "guid", "上传标题", "https://audio.example/song.mp3", author = "上传者")
        val queued = old.mediaItem(manual = true, mode = PlaybackMode.MUSIC)
        val matched = old.copy(title = "歌曲名称", author = "歌手", artworkUrl = "https://image.example/song.jpg")
        val updated = queued.withLibraryMetadata(mapOf(old.id to matched))
        assertEquals("歌曲名称", updated.mediaMetadata.title)
        assertEquals("歌手", updated.mediaMetadata.artist)
        assertEquals(matched.artworkUrl, updated.mediaMetadata.artworkUri.toString())
        assertEquals(queued.localConfiguration, updated.localConfiguration)
        assertEquals(queued.mediaId, updated.mediaId)
        assertTrue(updated.mediaMetadata.extras!!.getBoolean(MANUAL))
        assertEquals(PlaybackMode.MUSIC.name, updated.mediaMetadata.extras!!.getString(PLAYBACK_MODE))
        assertSame(updated, updated.withLibraryMetadata(mapOf(old.id to matched)))
    }
}
