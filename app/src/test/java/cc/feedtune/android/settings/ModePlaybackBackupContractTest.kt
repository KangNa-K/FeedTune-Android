package cc.feedtune.android.settings

import android.app.Application
import cc.feedtune.android.backup.BackupAndroidSettings
import cc.feedtune.android.core.PlaybackMode
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Runs the same capture sanitizer used by AndroidBackupSettings/BackupExporter. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class ModePlaybackBackupContractTest {
    @Test fun captureSanitizerPreservesBothOptionalFieldsAndEveryMode() {
        val settings = AppSettings(skipSilence = true, crossfadeSeconds = 8)
            .withAdvancedPlayback(PlaybackMode.MUSIC) { it.copy(transition = TrackTransition.SMART, normalizeVolume = true, skipSilence = false) }
            .withAdvancedPlayback(PlaybackMode.PODCAST) { it.copy(crossfadeSeconds = 4, skipSilence = true) }
            .withAdvancedPlayback(PlaybackMode.AUDIOBOOK) { it.copy(normalizeVolume = true) }
        val raw = JSONObject().put("appSettings.v1", JSONObject(SettingsCodec.encode(settings))).toString()
        val sanitized = JSONObject(requireNotNull(BackupAndroidSettings.sanitize(raw))).getJSONObject("appSettings.v1")
        assertTrue(sanitized.getBoolean("skipSilence"))
        assertEquals(3, sanitized.getJSONObject("modePlaybackSettings").length())
        assertEquals(settings, SettingsCodec.decode(sanitized.toString()))
    }

    @Test fun olderBackupWithoutOptionalFieldsKeepsLegacyGlobalDefaults() {
        val raw = """{"appSettings.v1":{"transition":"CROSSFADE","crossfadeSeconds":9,"normalizeVolume":true}}"""
        val row = JSONObject(requireNotNull(BackupAndroidSettings.sanitize(raw))).getJSONObject("appSettings.v1")
        assertFalse(row.has("modePlaybackSettings"))
        assertFalse(row.has("skipSilence"))
        val decoded = SettingsCodec.decode(row.toString())
        for (mode in PlaybackMode.entries) assertEquals(AdvancedPlaybackSettings(TrackTransition.CROSSFADE, 9, true), decoded.advancedPlayback(mode))
    }

    @Test fun nestedModeSettingsCannotSmuggleUnrelatedFieldsOrCredentials() {
        val raw = """{"appSettings.v1":{"skipSilence":false,"modePlaybackSettings":{
            "MUSIC":{"transition":"SMART","cookie":"private","accountToken":"private","crossfadeSeconds":7},
            "FUTURE":{"cookie":"private"}},"cookie":"private"}}"""
        val sanitized = requireNotNull(BackupAndroidSettings.sanitize(raw))
        assertFalse(sanitized.contains("private"))
        val modes = JSONObject(sanitized).getJSONObject("appSettings.v1").getJSONObject("modePlaybackSettings")
        assertFalse(modes.has("FUTURE"))
        assertEquals(2, modes.getJSONObject("MUSIC").length())
        assertEquals(TrackTransition.SMART, SettingsCodec.decode(JSONObject(sanitized).getJSONObject("appSettings.v1").toString())
            .advancedPlayback(PlaybackMode.MUSIC).transition)
    }

    @Test fun feedIdRemappingLeavesModeOnlySettingsIntact() {
        val raw = """{"appSettings.v1":{"modePlaybackSettings":{"MUSIC":{"transition":"SMART","skipSilence":true}}}}"""
        assertEquals(BackupAndroidSettings.sanitize(raw), BackupAndroidSettings.remap(raw, mapOf("old-feed" to "new-feed")))
    }
}
