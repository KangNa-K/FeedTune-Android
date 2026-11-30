package cc.feedtune.android.playback

import android.app.Application
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LibrarySnapshot
import cc.feedtune.android.core.PlaybackMode
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class PlaybackModeResolverTest {
    @Test fun restoredModeWorksBeforeTheLibraryLoads() {
        val item = MediaItem.Builder().setMediaId("restored").setMediaMetadata(MediaMetadata.Builder()
            .setMediaType(MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE)
            .setExtras(Bundle().apply { putString(PLAYBACK_MODE, "MUSIC") }).build()).build()
        assertEquals(PlaybackMode.MUSIC, playbackMode(item, LibrarySnapshot()))
    }

    @Test fun libraryModeEditsOverrideStaleSessionMetadata() {
        val item = MediaItem.Builder().setMediaId("episode").setMediaMetadata(MediaMetadata.Builder()
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .setExtras(Bundle().apply { putString(PLAYBACK_MODE, "MUSIC") }).build()).build()
        val library = LibrarySnapshot(feeds = listOf(Feed("feed", "https://example.com/rss", "Book", mode = PlaybackMode.AUDIOBOOK)),
            episodes = listOf(Episode("episode", "feed", "guid", "Chapter", "https://example.com/audio")))
        assertEquals(PlaybackMode.AUDIOBOOK, playbackMode(item, library))
    }

    @Test fun invalidOrAbsentModeFallsBackToLegacyMediaType() {
        val item = MediaItem.Builder().setMediaMetadata(MediaMetadata.Builder()
            .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK_CHAPTER)
            .setExtras(Bundle().apply { putString(PLAYBACK_MODE, "FUTURE") }).build()).build()
        assertEquals(PlaybackMode.AUDIOBOOK, playbackMode(item, LibrarySnapshot()))
        assertEquals(PlaybackMode.PODCAST, playbackMode(null, LibrarySnapshot()))
    }
}
