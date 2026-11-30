package cc.feedtune.android.backup

import org.json.JSONArray
import org.json.JSONObject

/** Portable preferences only. No generic SharedPreferences dump, account stores or worker state. */
object BackupAndroidSettings {
    private val modes = setOf("MUSIC", "PODCAST", "AUDIOBOOK")
    private val appKeys = setOf("theme", "seedSource", "seedColor", "useMiSans", "reducedMotion",
        "playerTheme", "playerLyricsShown", "remainingTime",
        "miniFavorite", "miniQueue", "miniWave", "dockPlayer", "sidebarExpanded", "defaultSpeed", "rewindSeconds",
        "forwardSeconds", "resumeOnStart", "transition", "crossfadeSeconds", "normalizeVolume", "skipSilence", "modePlaybackSettings", "textSize", "textLineHeight",
        "textBold", "textCentered", "playerLyricSize", "playerLyricSpacing", "playerLyricWeight", "playerLyricAlign", "playerLyricBlur",
        "showTranslation", "showRomanization", "wordHighlight", "cacheLimitMb", "shareTemplate")
    private val namespaces = mapOf("appSettings.v1" to appKeys,
        "playbackPreferences.v1" to setOf("modeSpeeds", "channelSpeeds", "modeDialogue", "channelDialogue"),
        "automation.v1" to setOf("refreshEnabled", "notificationsEnabled", "downloadsUnmeteredOnly", "autoDownloadFeedIds", "downloadsPaused"),
        "libraryLayout.v1" to modes)
    private val layoutKeys = setOf("sections", "hidden", "hiddenEntries", "sort", "order", "columns", "customized")
    private val advancedPlaybackKeys = setOf("transition", "crossfadeSeconds", "normalizeVolume", "skipSilence")

    /** String-valued namespaces from early Android packages remain readable. */
    fun sanitize(raw: String?): String? {
        if (raw == null) return null
        if (raw.toByteArray().size > 4 * 1024 * 1024) BackupValidation.fail("Android 设置扩展过大。")
        val source = BackupValidation.json(raw.toByteArray())
        val result = JSONObject()
        for ((namespace, keys) in namespaces) {
            val value = source.value(namespace) ?: continue
            val row = when (value) {
                is JSONObject -> value
                is String -> BackupValidation.json(value.toByteArray())
                else -> BackupValidation.fail("Android 设置扩展必须为对象。")
            }
            if (row.toString().toByteArray().size > 1024 * 1024) BackupValidation.fail("Android 设置扩展过大。")
            val filtered = subset(row, keys)
            if (namespace == "appSettings.v1" && filtered.has("modePlaybackSettings")) {
                val configured = filtered.optJSONObject("modePlaybackSettings") ?: BackupValidation.fail("按模式播放设置无效。")
                val portable = JSONObject()
                for (mode in modes) {
                    if (configured.value(mode) == null) continue
                    val playback = configured.optJSONObject(mode) ?: BackupValidation.fail("按模式播放设置无效。")
                    portable.put(mode, subset(playback, advancedPlaybackKeys))
                }
                filtered.put("modePlaybackSettings", portable)
            }
            if (namespace == "libraryLayout.v1") for (mode in filtered.keys()) {
                val layout = filtered.optJSONObject(mode) ?: BackupValidation.fail("首页布局设置无效。")
                filtered.put(mode, subset(layout, layoutKeys))
            }
            result.put(namespace, filtered)
        }
        return result.takeIf { it.length() > 0 }?.toString()
    }

    /** Called in both directions: Android IDs -> iOS IDs on export, aliases -> Android on decode. */
    fun remap(raw: String?, feeds: Map<String, String>): String? {
        val result = sanitize(raw)?.let(::JSONObject) ?: return null
        result.optJSONObject("playbackPreferences.v1")?.let { preferences ->
            for (field in listOf("channelSpeeds", "channelDialogue")) {
                val source = preferences.optJSONObject(field) ?: continue
                val mapped = JSONObject()
                for (key in source.keys()) {
                    val mode = key.substringBefore(':')
                    if (mode !in modes || ':' !in key) continue
                    val id = key.substringAfter(':')
                    mapped.put("$mode:${feeds[id] ?: id}", source.get(key))
                }
                preferences.put(field, mapped)
            }
        }
        result.optJSONObject("libraryLayout.v1")?.let { layouts -> for (mode in layouts.keys()) {
            val layout = layouts.getJSONObject(mode)
            layout.optJSONArray("order")?.let { layout.put("order", remapIds(it, feeds)) }
        } }
        result.optJSONObject("automation.v1")?.let { settings ->
            settings.optJSONArray("autoDownloadFeedIds")?.let { settings.put("autoDownloadFeedIds", remapIds(it, feeds)) }
        }
        return result.toString()
    }

    fun merge(first: String?, second: String?): String? {
        val result = JSONObject(sanitize(first) ?: "{}")
        val source = JSONObject(sanitize(second) ?: "{}")
        for (key in source.keys()) result.put(key, source.getJSONObject(key))
        return result.takeIf { it.length() > 0 }?.toString()
    }

    private fun subset(row: JSONObject, keys: Set<String>): JSONObject = JSONObject().apply {
        for (key in keys) if (row.value(key) != null) put(key, row.get(key))
    }
    private fun remapIds(array: JSONArray, feeds: Map<String, String>): JSONArray = JSONArray((0 until array.length()).map {
        val id = array.opt(it) as? String ?: BackupValidation.fail("设置关联 ID 必须为字符串。")
        feeds[id] ?: id
    }.distinct())
}
