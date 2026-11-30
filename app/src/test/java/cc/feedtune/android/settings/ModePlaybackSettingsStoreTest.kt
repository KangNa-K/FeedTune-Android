package cc.feedtune.android.settings

import android.app.Application
import cc.feedtune.android.core.PlaybackMode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class ModePlaybackSettingsStoreTest {
    @Test fun rapidModeWritesMergeAndANewRepositoryRestoresTheSameValues(): Unit = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val repository = SettingsRepository(context)
        val original = repository.awaitLoaded()
        try {
            repository.update { AppSettings(transition = TrackTransition.CROSSFADE, crossfadeSeconds = 9) }
            withTimeout(5000) { repository.settings.first { it.transition == TrackTransition.CROSSFADE && it.modePlaybackSettings.isEmpty() } }
            repository.updateAdvancedPlayback(PlaybackMode.PODCAST) { it.copy(skipSilence = true) }
            repository.updateAdvancedPlayback(PlaybackMode.MUSIC) { it.copy(transition = TrackTransition.SMART) }
            repository.updateAdvancedPlayback(PlaybackMode.PODCAST) { it.copy(normalizeVolume = true) }
            val saved = withTimeout(5000) { repository.settings.first {
                it.advancedPlayback(PlaybackMode.MUSIC).transition == TrackTransition.SMART &&
                    it.advancedPlayback(PlaybackMode.PODCAST).skipSilence && it.advancedPlayback(PlaybackMode.PODCAST).normalizeVolume
            } }
            assertEquals(saved, SettingsRepository(context).awaitLoaded())
            assertEquals(9, saved.advancedPlayback(PlaybackMode.PODCAST).crossfadeSeconds)
            assertEquals(AdvancedPlaybackSettings(TrackTransition.CROSSFADE, 9), saved.advancedPlayback(PlaybackMode.AUDIOBOOK))
        } finally {
            repository.update { original }
            withTimeout(5000) { repository.settings.first { it == original } }
        }
    }
}
