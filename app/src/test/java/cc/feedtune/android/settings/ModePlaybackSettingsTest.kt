package cc.feedtune.android.settings

import android.app.Application
import cc.feedtune.android.core.PlaybackMode
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Policy/codec tests use Android JSON without starting the production Application. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class ModePlaybackSettingsTest {
    @Test fun legacyGlobalPreferencesStillApplyToEveryUnconfiguredMode() {
        val legacy = SettingsCodec.decode("""{"transition":"CROSSFADE","crossfadeSeconds":9,"normalizeVolume":true}""")
        assertTrue(legacy.modePlaybackSettings.isEmpty())
        for (mode in PlaybackMode.entries) {
            assertEquals(AdvancedPlaybackSettings(TrackTransition.CROSSFADE, 9, true, false), legacy.advancedPlayback(mode))
        }
        assertEquals(legacy, SettingsCodec.decode(SettingsCodec.encode(legacy)))
    }

    @Test fun editingOneModeLeavesGlobalDefaultsOtherModesAndSpeedSettingsAlone() {
        val original = AppSettings(transition = TrackTransition.CROSSFADE, crossfadeSeconds = 8, defaultSpeed = 1.25f)
        val changed = original.withAdvancedPlayback(PlaybackMode.PODCAST) {
            it.copy(transition = TrackTransition.GAPLESS, crossfadeSeconds = 4, normalizeVolume = true, skipSilence = true)
        }
        assertEquals(original.copy(modePlaybackSettings = changed.modePlaybackSettings), changed)
        assertEquals(original.advancedPlayback(PlaybackMode.MUSIC), changed.advancedPlayback(PlaybackMode.MUSIC))
        assertEquals(original.advancedPlayback(PlaybackMode.AUDIOBOOK), changed.advancedPlayback(PlaybackMode.AUDIOBOOK))
        assertEquals(AdvancedPlaybackSettings(TrackTransition.GAPLESS, 4, true, true), changed.advancedPlayback(PlaybackMode.PODCAST))
    }

    @Test fun switchingAndSerializingAllModesDoesNotLeakResolvedValues() {
        val settings = AppSettings(transition = TrackTransition.CROSSFADE, crossfadeSeconds = 7)
            .withAdvancedPlayback(PlaybackMode.MUSIC) { AdvancedPlaybackSettings(TrackTransition.SMART, 10, true, false) }
            .withAdvancedPlayback(PlaybackMode.PODCAST) { AdvancedPlaybackSettings(TrackTransition.GAPLESS, 2, false, true) }
            .withAdvancedPlayback(PlaybackMode.AUDIOBOOK) { AdvancedPlaybackSettings(TrackTransition.GAPLESS, 5, true, true) }
        val restored = SettingsCodec.decode(SettingsCodec.encode(settings))
        assertEquals(settings, restored)
        for (mode in listOf(PlaybackMode.MUSIC, PlaybackMode.PODCAST, PlaybackMode.AUDIOBOOK, PlaybackMode.MUSIC)) {
            val effective = restored.forPlaybackMode(mode)
            assertEquals(settings.advancedPlayback(mode), AdvancedPlaybackSettings(effective.transition,
                effective.crossfadeSeconds, effective.normalizeVolume, effective.skipSilence))
            assertTrue(effective.modePlaybackSettings.isEmpty())
        }
    }

    @Test fun explicitFalseAndGaplessWinAgainstTrueLegacyDefaults() {
        val settings = SettingsCodec.decode("""{"transition":"SMART","normalizeVolume":true,"skipSilence":true,
            "modePlaybackSettings":{"MUSIC":{"transition":"GAPLESS","normalizeVolume":false,"skipSilence":false}}}""")
        assertEquals(AdvancedPlaybackSettings(TrackTransition.GAPLESS, 6, false, false), settings.advancedPlayback(PlaybackMode.MUSIC))
        assertTrue(settings.advancedPlayback(PlaybackMode.PODCAST).skipSilence)
        assertTrue(settings.advancedPlayback(PlaybackMode.AUDIOBOOK).normalizeVolume)
    }

    @Test fun optionalAndUnknownBackupFieldsAreForwardCompatible() {
        val settings = SettingsCodec.decode("""{"transition":"CROSSFADE","crossfadeSeconds":8,"normalizeVolume":true,
            "modePlaybackSettings":{"PODCAST":{"skipSilence":true,"future":99},"FUTURE":{"skipSilence":true}}}""")
        assertEquals(setOf(PlaybackMode.PODCAST), settings.modePlaybackSettings.keys)
        assertEquals(AdvancedPlaybackSettings(TrackTransition.CROSSFADE, 8, true, true), settings.advancedPlayback(PlaybackMode.PODCAST))
        assertFalse(settings.advancedPlayback(PlaybackMode.MUSIC).skipSilence)
        val legacyReaderView = JSONObject(SettingsCodec.encode(settings)).apply { remove("modePlaybackSettings"); remove("skipSilence") }
        assertEquals(TrackTransition.CROSSFADE, SettingsCodec.decode(legacyReaderView.toString()).transition)
    }

    @Test fun invalidNestedValuesUseGlobalFallbackWithoutPoisoningValidModes() {
        val settings = SettingsCodec.decode("""{"transition":"CROSSFADE","crossfadeSeconds":8,"normalizeVolume":true,
            "modePlaybackSettings":{"MUSIC":{"transition":"FUTURE","crossfadeSeconds":999,"normalizeVolume":"false","skipSilence":1},
            "PODCAST":{"crossfadeSeconds":1.5},"AUDIOBOOK":false}}""")
        assertEquals(AdvancedPlaybackSettings(TrackTransition.CROSSFADE, 12, true, false), settings.advancedPlayback(PlaybackMode.MUSIC))
        assertEquals(8, settings.advancedPlayback(PlaybackMode.PODCAST).crossfadeSeconds)
        assertFalse(PlaybackMode.AUDIOBOOK in settings.modePlaybackSettings)
        assertTrue(SettingsCodec.decode("""{"modePlaybackSettings":false}""").modePlaybackSettings.isEmpty())
        assertEquals(AppSettings(), SettingsCodec.decode("corrupt"))
    }

    @Test fun globalChangesContinueToReachOnlyUnconfiguredModes() {
        val value = AppSettings().withAdvancedPlayback(PlaybackMode.PODCAST) { it.copy(skipSilence = true) }
            .copy(transition = TrackTransition.SMART, crossfadeSeconds = 11, normalizeVolume = true)
        assertEquals(AdvancedPlaybackSettings(TrackTransition.SMART, 11, true, false), value.advancedPlayback(PlaybackMode.MUSIC))
        assertEquals(AdvancedPlaybackSettings(skipSilence = true), value.advancedPlayback(PlaybackMode.PODCAST))
    }

    @Test fun invalidProgrammaticDurationIsBoundedBeforePlaybackAndPersistence() {
        val value = AppSettings().withAdvancedPlayback(PlaybackMode.PODCAST) { it.copy(crossfadeSeconds = -1) }
        assertEquals(1, value.forPlaybackMode(PlaybackMode.PODCAST).crossfadeSeconds)
        assertEquals(12, AppSettings(crossfadeSeconds = 100).advancedPlayback(PlaybackMode.MUSIC).crossfadeSeconds)
    }
}
