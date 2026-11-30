package cc.feedtune.android.settings

import android.content.Context
import android.app.Application
import cc.feedtune.android.core.PlaybackMode
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class ChannelPlaybackFilterPersistenceTest {
    @Test fun restoresEachChannelAfterStoreReloadWithoutChangingOtherLayoutChoices() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("library_layout_v1", Context.MODE_PRIVATE).edit().clear().commit()
        val store = LibraryLayoutStore(context)
        store.update(PlaybackMode.PODCAST) {
            it.copy(columns = 2, feedSort = "recent", feedPlaybackFilters = mapOf(
                "channel-a" to EpisodePlaybackFilter.UNPLAYED, "channel-b" to EpisodePlaybackFilter.PLAYED))
        }
        store.update(PlaybackMode.PODCAST) {
            it.copy(feedPlaybackFilters = it.feedPlaybackFilters + ("channel-b" to EpisodePlaybackFilter.ALL))
        }
        val reloaded = LibraryLayoutStore(context).layouts.value
        assertEquals(EpisodePlaybackFilter.UNPLAYED, reloaded.getValue(PlaybackMode.PODCAST).feedPlaybackFilters["channel-a"])
        assertEquals(EpisodePlaybackFilter.ALL, reloaded.getValue(PlaybackMode.PODCAST).feedPlaybackFilters["channel-b"])
        assertEquals(2, reloaded.getValue(PlaybackMode.PODCAST).columns)
        assertEquals("recent", reloaded.getValue(PlaybackMode.PODCAST).feedSort)
        assertEquals(emptyMap<String, EpisodePlaybackFilter>(), reloaded.getValue(PlaybackMode.MUSIC).feedPlaybackFilters)
    }

    @Test fun oldLayoutsAndUnknownFiltersKeepTheirExistingChoices() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("library_layout_v1", Context.MODE_PRIVATE).edit().clear()
            .putString("PODCAST", """{"columns":2,"sort":"recent","playbackFilters":{"old":"UNKNOWN","valid":"PLAYED"}}""")
            .putString("MUSIC", """{"columns":3,"sort":"manual"}""").commit()
        val layouts = LibraryLayoutStore(context).layouts.value
        assertEquals(mapOf("valid" to EpisodePlaybackFilter.PLAYED), layouts.getValue(PlaybackMode.PODCAST).feedPlaybackFilters)
        assertEquals(2, layouts.getValue(PlaybackMode.PODCAST).columns)
        assertEquals(emptyMap<String, EpisodePlaybackFilter>(), layouts.getValue(PlaybackMode.MUSIC).feedPlaybackFilters)
        assertEquals(3, layouts.getValue(PlaybackMode.MUSIC).columns)
    }
}
