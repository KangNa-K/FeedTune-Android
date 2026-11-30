package cc.feedtune.android.playback

import androidx.media3.common.Metadata
import androidx.media3.extractor.metadata.vorbis.VorbisComment
import androidx.media3.extractor.metadata.id3.CommentFrame
import androidx.media3.extractor.metadata.id3.InternalFrame
import androidx.media3.extractor.metadata.id3.TextInformationFrame

/** Require a matching track gain AND track peak, never infer loudness from a title/RMS. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class ReplayGainMetadata {
    private val fields = mutableMapOf<String,String>()
    fun add(metadata: Metadata) {
        for (i in 0 until metadata.length()) when(val entry = metadata[i]) {
            is VorbisComment -> put(entry.key,entry.value)
            is TextInformationFrame -> if (entry.id == "TXXX") put(entry.description.orEmpty(), entry.values.firstOrNull().orEmpty())
            is InternalFrame -> put(entry.description,entry.text)
            is CommentFrame -> put(entry.description,entry.text)
        }
    }
    private fun put(key: String,value: String) { fields[key.trim().uppercase(java.util.Locale.ROOT)] = value.trim() }
    val gain: Float? get() {
        val db = fields["REPLAYGAIN_TRACK_GAIN"]?.removeSuffix("dB")?.removeSuffix("db")?.trim()?.toFloatOrNull() ?: return null
        val peak = fields["REPLAYGAIN_TRACK_PEAK"]?.toFloatOrNull() ?: return null
        return AudioPolicy.replayGain(db,peak)
    }
    val peak: Float? get() = fields["REPLAYGAIN_TRACK_PEAK"]?.toFloatOrNull()?.takeIf { it.isFinite() && it>0 }
    fun clear() = fields.clear()
}
