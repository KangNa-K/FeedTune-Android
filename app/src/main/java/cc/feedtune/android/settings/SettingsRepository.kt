package cc.feedtune.android.settings

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import cc.feedtune.android.core.PlaybackMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.json.JSONObject

private val Context.appSettingsStore by preferencesDataStore("app_settings")

class SettingsRepository(context: Context) {
    private val store = context.applicationContext.appSettingsStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val key = stringPreferencesKey("settings_v1")
    val settings = store.data.map { SettingsCodec.decode(it[key]) }.catch { emit(AppSettings()) }
        .stateIn(scope, SharingStarted.Eagerly, AppSettings())
    /** Startup decisions must read persisted settings instead of StateFlow's initial defaults. */
    suspend fun awaitLoaded(): AppSettings = store.data.map { SettingsCodec.decode(it[key]) }
        .catch { emit(AppSettings()) }.first()
    fun update(transform: (AppSettings) -> AppSettings) {
        scope.launch { store.edit { values -> values[key] = SettingsCodec.encode(transform(SettingsCodec.decode(values[key]))) } }
    }
    fun updateAdvancedPlayback(mode: PlaybackMode, transform: (AdvancedPlaybackSettings) -> AdvancedPlaybackSettings) {
        // Resolve inside the DataStore transaction so rapid controls/mode changes
        // never overwrite an unrelated field using a stale UI snapshot.
        update { it.withAdvancedPlayback(mode, transform) }
    }
}

internal object SettingsCodec {
    fun encode(s: AppSettings): String = JSONObject().apply {
        put("theme", s.theme.name); put("seedSource", s.seedSource.name); put("seedColor", s.seedColor)
        put("useMiSans", s.useMiSans); put("reducedMotion", s.reducedMotion)
        s.playerLyricsShown?.let { put("playerLyricsShown", it) }
        put("playerTheme", s.playerTheme.name); put("remainingTime", s.remainingTime)
        put("miniFavorite", s.miniFavorite); put("miniQueue", s.miniQueue); put("miniWave", s.miniWave); put("dockPlayer", s.dockPlayer)
        put("sidebarExpanded", s.sidebarExpanded)
        put("xiaoyuzhouLoginEnabled", s.xiaoyuzhouLoginEnabled)
        put("defaultSpeed", s.defaultSpeed.toDouble()); put("rewindSeconds", s.rewindSeconds); put("forwardSeconds", s.forwardSeconds)
        put("resumeOnStart", s.resumeOnStart); put("transition", s.transition.name); put("crossfadeSeconds", s.crossfadeSeconds)
        put("normalizeVolume", s.normalizeVolume); put("textSize", s.textSize.toDouble()); put("textLineHeight", s.textLineHeight.toDouble())
        put("skipSilence", s.skipSilence)
        // Optional extension: old packages/readers keep using the global fields.
        put("modePlaybackSettings", JSONObject().apply {
            s.modePlaybackSettings.forEach { (mode, value) -> put(mode.name, JSONObject().apply {
                put("transition", value.transition.name); put("crossfadeSeconds", value.crossfadeSeconds.coerceIn(1, 12))
                put("normalizeVolume", value.normalizeVolume); put("skipSilence", value.skipSilence)
            }) }
        })
        put("textBold", s.textBold); put("textCentered", s.textCentered); put("showTranslation", s.showTranslation)
        put("playerLyricSize", (s.playerLyricSize.takeIf(Float::isFinite)?.coerceIn(16f, 96f) ?: 40f).toDouble())
        put("playerLyricSpacing", (s.playerLyricSpacing.takeIf(Float::isFinite)?.coerceIn(0f, 20f) ?: 9f).toDouble())
        put("playerLyricWeight", s.playerLyricWeight.coerceIn(100, 900)); put("playerLyricAlign", s.playerLyricAlign.coerceIn(0, 2))
        put("playerLyricBlur", s.playerLyricBlur)
        put("showRomanization", s.showRomanization); put("wordHighlight", s.wordHighlight); put("cacheLimitMb", s.cacheLimitMb)
        put("shareTemplate", s.shareTemplate); put("diagnosticsUntil", s.diagnosticsUntil); put("lastProblemAt", s.lastProblemAt)
    }.toString()
    fun decode(raw: String?): AppSettings {
        val defaults = AppSettings()
        val j = runCatching { JSONObject(raw ?: "{}") }.getOrElse { JSONObject() }
        val global = defaults.copy(
            theme = enumValue(j.optString("theme"), defaults.theme), seedSource = enumValue(j.optString("seedSource"), defaults.seedSource),
            seedColor = j.optLong("seedColor", defaults.seedColor) and 0xFFFFFFFF,
            useMiSans = j.optBoolean("useMiSans", true), reducedMotion = j.optBoolean("reducedMotion"),
            playerLyricsShown = j.opt("playerLyricsShown") as? Boolean,
            playerTheme = enumValue(j.optString("playerTheme"), defaults.playerTheme),
            remainingTime = j.optBoolean("remainingTime"),
            miniFavorite = j.optBoolean("miniFavorite", true), miniQueue = j.optBoolean("miniQueue", true), miniWave = j.optBoolean("miniWave", true),
            dockPlayer = j.optBoolean("dockPlayer", true), defaultSpeed = j.finiteFloat("defaultSpeed", 1f, .5f, 3f),
            sidebarExpanded = j.optBoolean("sidebarExpanded", true),
            xiaoyuzhouLoginEnabled = j.optBoolean("xiaoyuzhouLoginEnabled", false),
            rewindSeconds = j.optInt("rewindSeconds", 10).coerceIn(5, 60), forwardSeconds = j.optInt("forwardSeconds", 30).coerceIn(5, 60),
            resumeOnStart = j.optBoolean("resumeOnStart"), transition = enumValue(j.optString("transition"), defaults.transition),
            crossfadeSeconds = j.optInt("crossfadeSeconds", 6).coerceIn(1, 12), normalizeVolume = j.optBoolean("normalizeVolume"),
            skipSilence = j.optBoolean("skipSilence", false),
            textSize = j.finiteFloat("textSize", 24f, 14f, 48f), textLineHeight = j.finiteFloat("textLineHeight", 1.5f, 1.1f, 2.5f),
            textBold = j.optBoolean("textBold"), textCentered = j.optBoolean("textCentered"), showTranslation = j.optBoolean("showTranslation", true),
            playerLyricSize = j.finiteFloat("playerLyricSize", defaults.playerLyricSize, 16f, 96f),
            playerLyricSpacing = j.finiteFloat("playerLyricSpacing", defaults.playerLyricSpacing, 0f, 20f),
            playerLyricWeight = j.finiteInt("playerLyricWeight", defaults.playerLyricWeight, 100, 900),
            playerLyricAlign = j.finiteInt("playerLyricAlign", defaults.playerLyricAlign, 0, 2),
            playerLyricBlur = j.optBoolean("playerLyricBlur", defaults.playerLyricBlur),
            showRomanization = j.optBoolean("showRomanization", true), wordHighlight = j.optBoolean("wordHighlight", true),
            cacheLimitMb = j.optInt("cacheLimitMb", 1024).coerceIn(512, 51200), shareTemplate = j.optString("shareTemplate", defaults.shareTemplate).take(4000),
            diagnosticsUntil = j.optLong("diagnosticsUntil"), lastProblemAt = j.optLong("lastProblemAt"),
        )
        val modeValues = j.optJSONObject("modePlaybackSettings")
        return global.copy(modePlaybackSettings = PlaybackMode.entries.mapNotNull { mode ->
            val row = modeValues?.optJSONObject(mode.name) ?: return@mapNotNull null
            val fallback = global.advancedPlayback(mode)
            val seconds = (row.opt("crossfadeSeconds") as? Number)?.toDouble()?.takeIf {
                it.isFinite() && it % 1.0 == 0.0
            }?.coerceIn(1.0, 12.0)?.toInt() ?: fallback.crossfadeSeconds
            mode to AdvancedPlaybackSettings(
                enumValue(row.optString("transition"), fallback.transition), seconds,
                row.opt("normalizeVolume") as? Boolean ?: fallback.normalizeVolume,
                row.opt("skipSilence") as? Boolean ?: fallback.skipSilence)
        }.toMap())
    }
    private inline fun <reified E : Enum<E>> enumValue(value: String, fallback: E): E = enumValues<E>().firstOrNull { it.name == value } ?: fallback
    private fun JSONObject.finiteFloat(key: String, default: Float, min: Float, max: Float): Float =
        optDouble(key, default.toDouble()).toFloat().takeIf(Float::isFinite)?.coerceIn(min, max) ?: default
    private fun JSONObject.finiteInt(key: String, default: Int, min: Int, max: Int): Int =
        optDouble(key, default.toDouble()).takeIf(Double::isFinite)?.coerceIn(min.toDouble(), max.toDouble())?.toInt() ?: default
}
