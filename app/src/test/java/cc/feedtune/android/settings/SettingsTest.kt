package cc.feedtune.android.settings

import cc.feedtune.android.backup.BackupAndroidSettings
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SettingsTest {
    @Test fun settingsSurviveSerializationWithAllPreferences() {
        val value = AppSettings(theme = ThemeMode.DARK, seedSource = SeedSource.FIXED, seedColor = 0xFF49658B,
            useMiSans = false, reducedMotion = true,
            playerTheme = ThemeMode.LIGHT, remainingTime = true,
            miniFavorite = false, miniQueue = false, miniWave = false, dockPlayer = false, sidebarExpanded = false, xiaoyuzhouLoginEnabled = true, defaultSpeed = 1.25f,
            rewindSeconds = 15, forwardSeconds = 45, resumeOnStart = true, transition = TrackTransition.SMART,
            crossfadeSeconds = 9, normalizeVolume = true, textSize = 30f, textLineHeight = 2f, textBold = true,
            textCentered = true, showTranslation = false, showRomanization = false, wordHighlight = false,
            cacheLimitMb = 4096, shareTemplate = "{title}\n{link}", diagnosticsUntil = 12345, lastProblemAt = 54321,
            playerLyricSize = 56.5f, playerLyricSpacing = 12.5f, playerLyricWeight = 550,
            playerLyricAlign = 2, playerLyricBlur = false)
        assertEquals(value, SettingsCodec.decode(SettingsCodec.encode(value)))
    }
    @Test fun corruptAndFutureSettingsKeepSafeDefaults() {
        assertEquals(AppSettings(), SettingsCodec.decode("broken"))
        val value = SettingsCodec.decode("""{"theme":"NEW_THEME","crossfadeSeconds":999,"defaultSpeed":-4,"cacheLimitMb":0}""")
        assertEquals(ThemeMode.SYSTEM, value.theme)
        assertEquals(12, value.crossfadeSeconds)
        assertEquals(.5f, value.defaultSpeed)
        assertEquals(512, value.cacheLimitMb)
        assertFalse(value.resumeOnStart)
    }
    @Test fun legacyPlayerStylesKeepSharedPreferencesAndDropRetiredOptions() {
        val retiredKeys = listOf("playerStyle", "playerBackground", "flowSpeed", "controlsAtBottom", "autoHideSeconds")
        val expected = AppSettings(playerTheme = ThemeMode.DARK, playerLyricsShown = true, remainingTime = true,
            textSize = 32f, textLineHeight = 2f, playerLyricSize = 56f, defaultSpeed = 1.25f, miniWave = false)
        for (style in listOf("FLOW", "MATERIAL", "UNKNOWN")) {
            val raw = JSONObject(SettingsCodec.encode(expected)).apply {
                put("playerStyle", style); put("playerBackground", "FLOW"); put("flowSpeed", 1.8)
                put("controlsAtBottom", true); put("autoHideSeconds", 30)
            }
            val restored = SettingsCodec.decode(raw.toString())
            assertEquals(expected, restored)
            val saved = JSONObject(SettingsCodec.encode(restored))
            retiredKeys.forEach { assertFalse("Retired option $it must not be persisted", saved.has(it)) }
        }
    }
    @Test fun oldBackupsDiscardFlowOptionsAndKeepPlayerAndReaderPreferences() {
        val raw = JSONObject().apply {
            put("playerStyle", "FLOW"); put("playerBackground", "BLURRED"); put("flowSpeed", 1.5)
            put("controlsAtBottom", true); put("autoHideSeconds", 10)
            put("playerTheme", "LIGHT"); put("playerLyricsShown", false); put("textSize", 36)
            put("playerLyricSize", 60); put("remainingTime", true)
        }
        for (namespace in listOf<Any>(raw, raw.toString())) {
            val sanitized = requireNotNull(BackupAndroidSettings.sanitize(JSONObject().put("appSettings.v1", namespace).toString()))
            val restored = JSONObject(sanitized).getJSONObject("appSettings.v1")
            assertEquals(setOf("playerTheme", "playerLyricsShown", "textSize", "playerLyricSize", "remainingTime"), restored.keys().asSequence().toSet())
            assertEquals(AppSettings(playerTheme = ThemeMode.LIGHT, playerLyricsShown = false, textSize = 36f,
                playerLyricSize = 60f, remainingTime = true), SettingsCodec.decode(restored.toString()))
        }
    }
    @Test fun materialPlayerViewRemembersExplicitChoiceWithoutGuessingOldSettings() {
        assertNull(SettingsCodec.decode("{}").playerLyricsShown)
        for (shown in listOf(false, true)) {
            val saved = AppSettings(playerLyricsShown = shown)
            assertEquals(saved, SettingsCodec.decode(SettingsCodec.encode(saved)))
        }
        assertNull(SettingsCodec.decode("""{"playerLyricsShown":"invalid"}""").playerLyricsShown)
    }
    @Test fun materialLyricDefaultsAreIndependentOfLegacyTextPreferences() {
        val value = SettingsCodec.decode("""{"textSize":48,"textLineHeight":2.5,"textBold":true,"textCentered":true}""")
        assertEquals(40f, value.playerLyricSize, 0f)
        assertEquals(9f, value.playerLyricSpacing, 0f)
        assertEquals(700, value.playerLyricWeight)
        assertEquals(0, value.playerLyricAlign)
        assertTrue(value.playerLyricBlur)
        assertEquals(AppSettings(textSize = 48f, textLineHeight = 2.5f, textBold = true, textCentered = true), value)
        assertEquals(AppSettings(), SettingsCodec.decode("{}"))
    }
    @Test fun materialLyricDecodeClampsOutOfRangeValues() {
        assertEquals(
            AppSettings(playerLyricSize = 16f, playerLyricSpacing = 0f, playerLyricWeight = 100, playerLyricAlign = 0, playerLyricBlur = false),
            SettingsCodec.decode("""{"playerLyricSize":-1,"playerLyricSpacing":-1,"playerLyricWeight":-2147483648,"playerLyricAlign":-2147483648,"playerLyricBlur":false}"""),
        )
        assertEquals(
            AppSettings(playerLyricSize = 96f, playerLyricSpacing = 20f, playerLyricWeight = 900, playerLyricAlign = 2),
            SettingsCodec.decode("""{"playerLyricSize":999,"playerLyricSpacing":999,"playerLyricWeight":2147483647,"playerLyricAlign":2147483647}"""),
        )
    }
    @Test fun materialLyricInclusiveBoundsAndAllAlignmentsRoundTrip() {
        val bounds = listOf(
            AppSettings(playerLyricSize = 16f, playerLyricSpacing = 0f, playerLyricWeight = 100),
            AppSettings(playerLyricSize = 96f, playerLyricSpacing = 20f, playerLyricWeight = 900),
        )
        for (bound in bounds) for (align in 0..2) for (blur in listOf(false, true)) {
            val value = bound.copy(playerLyricAlign = align, playerLyricBlur = blur)
            assertEquals(value, SettingsCodec.decode(SettingsCodec.encode(value)))
        }
    }
    @Test fun materialLyricEncodeClampsBeforePersisting() {
        val cases = listOf(
            AppSettings(playerLyricSize = -1f, playerLyricSpacing = -1f, playerLyricWeight = Int.MIN_VALUE, playerLyricAlign = Int.MIN_VALUE) to
                AppSettings(playerLyricSize = 16f, playerLyricSpacing = 0f, playerLyricWeight = 100),
            AppSettings(playerLyricSize = 999f, playerLyricSpacing = 999f, playerLyricWeight = Int.MAX_VALUE, playerLyricAlign = Int.MAX_VALUE, playerLyricBlur = false) to
                AppSettings(playerLyricSize = 96f, playerLyricSpacing = 20f, playerLyricWeight = 900, playerLyricAlign = 2, playerLyricBlur = false),
        )
        for ((input, expected) in cases) {
            val encoded = SettingsCodec.encode(input)
            val json = JSONObject(encoded)
            assertEquals(expected.playerLyricSize.toDouble(), json.getDouble("playerLyricSize"), 0.0)
            assertEquals(expected.playerLyricSpacing.toDouble(), json.getDouble("playerLyricSpacing"), 0.0)
            assertEquals(expected.playerLyricWeight, json.getInt("playerLyricWeight"))
            assertEquals(expected.playerLyricAlign, json.getInt("playerLyricAlign"))
            assertEquals(expected.playerLyricBlur, json.getBoolean("playerLyricBlur"))
            assertEquals(expected, SettingsCodec.decode(encoded))
        }
    }
    @Test fun materialLyricInvalidAndNonFiniteValuesFallBackSafely() {
        for (literal in listOf("null", "true", "{}", "[]", "\"invalid\"", "\"NaN\"", "\"Infinity\"", "\"-Infinity\"")) {
            val raw = """{"playerLyricSize":$literal,"playerLyricSpacing":$literal,"playerLyricWeight":$literal,"playerLyricAlign":$literal,"playerLyricBlur":"invalid"}"""
            assertEquals(literal, AppSettings(), SettingsCodec.decode(raw))
        }
        for (nonFinite in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            val encoded = SettingsCodec.encode(AppSettings(playerLyricSize = nonFinite, playerLyricSpacing = nonFinite))
            val json = JSONObject(encoded)
            assertEquals(40.0, json.getDouble("playerLyricSize"), 0.0)
            assertEquals(9.0, json.getDouble("playerLyricSpacing"), 0.0)
            assertEquals(AppSettings(), SettingsCodec.decode(encoded))
        }
    }
    @Test fun materialLyricSettingsSurvivePortableBackupFiltering() {
        val value = AppSettings(playerLyricSize = 53.5f, playerLyricSpacing = 4.5f, playerLyricWeight = 450,
            playerLyricAlign = 2, playerLyricBlur = false)
        val encoded = SettingsCodec.encode(value)
        // Both object and legacy string namespaces are supported by Android backups.
        for (namespace in listOf<Any>(JSONObject(encoded), encoded)) {
            val raw = JSONObject().put("appSettings.v1", namespace).toString()
            val sanitized = requireNotNull(BackupAndroidSettings.sanitize(raw))
            val restored = JSONObject(sanitized).getJSONObject("appSettings.v1")
            assertEquals(value, SettingsCodec.decode(restored.toString()))
        }
    }
    @Test fun shareTemplatePreservesLiteralUserTextAndDoesNotInterpretValuesAsTemplate() {
        assertEquals("a $5 \\ b\nhttps://example.com/x", ShareText.render("{title}\n{author}\n{link}", "a $5 \\ b", "", "音乐", "https://example.com/x"))
        assertEquals("{author}", ShareText.render("{title}", "{author}", "unchanged", "", ""))
    }
}
