package cc.feedtune.android.text

import org.json.JSONObject
import java.security.MessageDigest
import kotlin.math.roundToLong

/** Matches iOS LyricsTimingSource's UTF-8 length framing, including nil vs empty strings. */
object IosLyricsTiming {
    internal data class OriginalLyrics(val text: String, val contentType: String?)

    internal fun originalLyrics(text: String): OriginalLyrics? {
        if (!text.contains("\"_feedTuneOriginalLyrics\"")) return null
        val payload = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val metadata = payload.optJSONObject("_feedTuneMusicMatch") ?: return null
        if (metadata.opt("title") !is String || metadata.opt("artist") !is String) return null
        val original = payload.opt("_feedTuneOriginalLyrics") as? String ?: return null
        return OriginalLyrics(original, payload.opt("_feedTuneOriginalContentType") as? String)
    }

    fun sourceFingerprint(lyricsText: String?, sourceUrl: String?, loadedContentType: String?): String? {
        if (lyricsText == null) return null
        val original = originalLyrics(lyricsText)?.text ?: lyricsText
        if (original.isBlank()) return null
        val digest = MessageDigest.getInstance("SHA-256")
        for (value in listOf(original, sourceUrl, loadedContentType)) {
            if (value == null) digest.update("n;".toByteArray(Charsets.UTF_8)) else {
                val bytes = value.toByteArray(Charsets.UTF_8)
                digest.update("s${bytes.size}:".toByteArray(Charsets.UTF_8))
                digest.update(bytes)
            }
            digest.update(';'.code.toByte())
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** Backup offsets use seconds, not milliseconds. Never carry a calibration to changed text. */
    fun compatibleOffsetMs(
        lyricsText: String?, sourceUrl: String?, loadedContentType: String?,
        offsetSeconds: Double?, sourceFingerprint: String?,
    ): Long {
        val expected = IosLyricsTiming.sourceFingerprint(lyricsText, sourceUrl, loadedContentType) ?: return 0
        if (sourceFingerprint != expected || offsetSeconds == null || !offsetSeconds.isFinite()) return 0
        // Same +/-20-second user range as iOS LyricTiming.clampedUserOffset.
        return (offsetSeconds.coerceIn(-20.0, 20.0) * 1000).roundToLong()
    }
}
