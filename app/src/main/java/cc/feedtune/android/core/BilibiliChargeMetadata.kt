package cc.feedtune.android.core

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** Portable list metadata; playback permissions are still resolved with the current account. */
object BilibiliChargeMetadata {
    const val KEY = "bilibili_charge_exclusive"
    private val videoPath = Regex("/video/BV[0-9A-Za-z]{10}/?")

    /** A missing source value leaves all raw DTO fields intact, including an explicit false. */
    fun merge(compatibilityJson: String?, exclusive: Boolean?): String? {
        if (exclusive == null) return compatibilityJson
        val raw = JSONObject(compatibilityJson ?: "{}")
        if (raw.opt(KEY) == exclusive) return compatibilityJson
        return raw.put(KEY, exclusive).toString()
    }

    fun isChargeExclusive(audioUrl: String, compatibilityJson: String?): Boolean {
        if (compatibilityJson == null || audioUrl != audioUrl.trim() || audioUrl.any { it.isISOControl() || it == '\\' }) return false
        val url = audioUrl.toHttpUrlOrNull() ?: return false
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.port != (if (url.isHttps) 443 else 80) ||
            (url.host != "bilibili.com" && !url.host.endsWith(".bilibili.com")) || !videoPath.matches(url.encodedPath)) return false
        return runCatching { JSONObject(compatibilityJson).opt(KEY) == true }.getOrDefault(false)
    }
}

val Episode.isBilibiliChargeExclusive: Boolean
    get() = BilibiliChargeMetadata.isChargeExclusive(audioUrl, compatibilityJson)
