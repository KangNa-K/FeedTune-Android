package cc.feedtune.android.text

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI

/** A validated music match bound to the exact original lyrics, not reconstructed reader cues. */
data class MatchedMusicMetadata(
    val title: String,
    val artist: String,
    val artworkUrl: String?,
    val originalLyrics: String,
    val originalContentType: String?,
    val androidMatch: AndroidMatch?,
) {
    data class AndroidMatch(
        /** Opaque wire value; unknown future providers are preserved without guessing a provider. */
        val provider: String,
        val songId: String,
        val album: String,
        val durationSeconds: Double?,
    )

    companion object {
        /**
         * Parse an iOS envelope for lyric + metadata binding. Missing/null optional fields are
         * accepted; a present field with the wrong type invalidates the entire match. This does
         * not validate lyric syntax or authorize an artwork download. Keep the caller's outer
         * source unchanged for backup; inner lyrics and MIME are returned without normalization.
         */
        fun parse(envelope: String?): MatchedMusicMetadata? {
            if (envelope == null || envelope.length > MAX_DOCUMENT_BYTES ||
                envelope.toByteArray(Charsets.UTF_8).size > MAX_DOCUMENT_BYTES) return null
            return try {
                val input = envelope.removePrefix("\uFEFF").trim()
                checkJsonDepth(input)
                val tokener = JSONTokener(input)
                val root = tokener.nextValue() as? JSONObject ?: return null
                if (tokener.nextClean() != '\u0000') return null
                val metadata = root.opt("_feedTuneMusicMatch") as? JSONObject ?: return null
                val title = (metadata.opt("title") as? String)?.takeIf { it.isNotBlank() } ?: return null
                val artist = metadata.opt("artist") as? String ?: return null
                val original = root.opt("_feedTuneOriginalLyrics") as? String ?: return null

                val artwork = metadata.opt("artworkURLString").let {
                    if (it == null || it === JSONObject.NULL) null else it as? String ?: return null
                }
                if (artwork != null && !validArtwork(artwork)) return null
                val contentType = root.opt("_feedTuneOriginalContentType").let {
                    if (it == null || it === JSONObject.NULL) null else it as? String ?: return null
                }
                val android = root.opt("_feedTuneAndroidMusicMatch").let {
                    if (it == null || it === JSONObject.NULL) null else {
                        val match = it as? JSONObject ?: return null
                        val provider = (match.opt("provider") as? String)?.takeIf(String::isNotBlank) ?: return null
                        val songId = (match.opt("songId") as? String)?.takeIf(String::isNotBlank) ?: return null
                        val album = match.opt("album") as? String ?: return null
                        val duration = match.opt("durationSeconds").let { value ->
                            if (value == null || value === JSONObject.NULL) null
                            else (value as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 } ?: return null
                        }
                        AndroidMatch(provider, songId, album, duration)
                    }
                }
                MatchedMusicMetadata(title, artist, artwork, original, contentType, android)
            } catch (_: Exception) {
                null
            }
        }

        private fun validArtwork(value: String): Boolean {
            if (value.any { it.isWhitespace() || it.isISOControl() }) return false
            val uri = URI(value)
            if (uri.rawUserInfo != null || uri.rawAuthority?.contains('@') == true) return false
            val url = value.toHttpUrlOrNull() ?: return false
            return uri.isAbsolute && !uri.rawAuthority.isNullOrBlank() && url.username.isEmpty() && url.password.isEmpty()
        }
    }
}
