package cc.feedtune.android.playback

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import cc.feedtune.android.core.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject

private val Context.scopedPlaybackPreferences by preferencesDataStore("scoped_playback_preferences")

internal data class PlaybackPreferences(
    val modeSpeeds: Map<PlaybackMode, Float> = emptyMap(),
    val channelSpeeds: Map<String, Float> = emptyMap(),
    val modeDialogue: Map<PlaybackMode, Boolean> = emptyMap(),
    val channelDialogue: Map<String, Boolean> = emptyMap(),
    val timers: Map<PlaybackMode, SleepTimerState> = emptyMap(),
) {
    fun channelKey(mode: PlaybackMode, feedId: String) = "${mode.name}:$feedId"
    fun speed(mode: PlaybackMode, feedId: String?, fallback: Float): Float =
        feedId?.let { channelSpeeds[channelKey(mode, it)] } ?: modeSpeeds[mode]
        ?: fallback.takeIf(Float::isFinite)?.coerceIn(.5f, 3f) ?: 1f
    fun dialogue(mode: PlaybackMode, feedId: String?): Boolean =
        feedId?.let { channelDialogue[channelKey(mode, it)] } ?: modeDialogue[mode] ?: false
    fun hasChannelSpeed(mode: PlaybackMode, feedId: String?) = feedId != null && channelKey(mode, feedId) in channelSpeeds
    fun hasChannelDialogue(mode: PlaybackMode, feedId: String?) = feedId != null && channelKey(mode, feedId) in channelDialogue

    fun withSpeed(mode: PlaybackMode, feedId: String?, speed: Float, channel: Boolean): PlaybackPreferences {
        if (!speed.isFinite()) return this
        val value = speed.coerceIn(.5f, 3f)
        val key = feedId?.let { channelKey(mode, it) }
        return if (channel && key != null) copy(channelSpeeds = channelSpeeds + (key to value))
        else copy(modeSpeeds = modeSpeeds + (mode to value), channelSpeeds = channelSpeeds - listOfNotNull(key).toSet())
    }
    fun withDialogue(mode: PlaybackMode, feedId: String?, enabled: Boolean, channel: Boolean): PlaybackPreferences {
        val key = feedId?.let { channelKey(mode, it) }
        return if (channel && key != null) copy(channelDialogue = channelDialogue + (key to enabled))
        else copy(modeDialogue = modeDialogue + (mode to enabled), channelDialogue = channelDialogue - listOfNotNull(key).toSet())
    }
}

/** Independent of SettingsRepository. Contains no account or library data. */
internal class PlaybackPreferenceStore(context: Context) {
    private val store = context.applicationContext.scopedPlaybackPreferences
    private val key = stringPreferencesKey("preferences_v1")
    suspend fun read(): PlaybackPreferences = decode(store.data.first()[key])
    suspend fun write(value: PlaybackPreferences) { store.edit { it[key] = encode(value) } }

    companion object {
        fun encode(value: PlaybackPreferences) = JSONObject().apply {
            put("modeSpeeds", JSONObject(value.modeSpeeds.mapKeys { it.key.name }))
            put("channelSpeeds", JSONObject(value.channelSpeeds))
            put("modeDialogue", JSONObject(value.modeDialogue.mapKeys { it.key.name }))
            put("channelDialogue", JSONObject(value.channelDialogue))
            put("timers", JSONObject().apply {
                value.timers.forEach { (mode, timer) -> put(mode.name, JSONObject().apply {
                    put("kind", timer.kind.name); put("endAt", timer.endAt); put("remaining", timer.remainingEpisodes)
                }) }
            })
        }.toString()

        fun decode(raw: String?): PlaybackPreferences = runCatching {
            if (raw == null) return@runCatching PlaybackPreferences()
            val root = JSONObject(raw)
            fun speeds(key: String): Map<String, Float> {
                val obj = root.optJSONObject(key) ?: return emptyMap()
                return obj.keys().asSequence().mapNotNull { name ->
                    val value = obj.optDouble(name, Double.NaN).toFloat()
                    value.takeIf { it.isFinite() && it in .5f..3f }?.let { name to it }
                }.toMap()
            }
            fun flags(key: String): Map<String, Boolean> {
                val obj = root.optJSONObject(key) ?: return emptyMap()
                return obj.keys().asSequence().mapNotNull { name -> (obj.opt(name) as? Boolean)?.let { name to it } }.toMap()
            }
            fun <T> modes(values: Map<String, T>) = values.mapNotNull { (key, value) ->
                runCatching { PlaybackMode.valueOf(key) }.getOrNull()?.let { it to value }
            }.toMap()
            val timers = root.optJSONObject("timers")
            PlaybackPreferences(modes(speeds("modeSpeeds")), speeds("channelSpeeds"), modes(flags("modeDialogue")), flags("channelDialogue"),
                PlaybackMode.entries.mapNotNull { mode ->
                    val timer = timers?.optJSONObject(mode.name) ?: return@mapNotNull null
                    val kind = runCatching { SleepTimerKind.valueOf(timer.optString("kind")) }.getOrNull() ?: return@mapNotNull null
                    mode to SleepTimerState(kind, timer.optLong("endAt").takeIf { it > 0 }, timer.optInt("remaining"))
                }.toMap())
        }.getOrDefault(PlaybackPreferences())
    }
}
