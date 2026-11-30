package cc.feedtune.android.text

import cc.feedtune.android.core.Chapter
import cc.feedtune.android.data.FeedText

/** The iOS playback fallback: the first timestamp on each cleaned show-note line and its suffix. */
internal object DescriptionChapterParser {
    // Do not use clockMs: LRC interprets an unqualified hh:mm:ss as mm:ss:centiseconds.
    private val timestamp = Regex("(?<![\\d:])(?:\\d{1,3}:)?\\d{1,3}:\\d{2}(?![\\d:])")

    data class Timestamp(val range: IntRange, val startMs: Long)

    /** Also used by show-note links before the audio has supplied a duration. */
    fun timestamps(text: String, durationMs: Long = 0): List<Timestamp> = timestamp.findAll(text)
        .mapNotNull { match ->
            val parts = match.value.split(':').map(String::toLong)
            if (parts.drop(1).any { it >= 60 }) return@mapNotNull null
            val start = parts.fold(0L) { seconds, part -> seconds * 60 + part } * 1000
            if (durationMs > 0 && start >= durationMs) null else Timestamp(match.range, start)
        }.take(MAX_DOCUMENT_CUES).toList()

    fun parse(description: String, durationMs: Long): List<Chapter> {
        if (durationMs <= 0 || description.length > MAX_DOCUMENT_BYTES) return emptyList()
        val seen = HashSet<Long>()
        val chapters = FeedText.clean(description.replace("\r\n", "\n").replace('\r', '\n'))
            .lineSequence().mapNotNull { line ->
                val match = timestamp.find(line) ?: return@mapNotNull null
                val start = timestamps(match.value, durationMs).singleOrNull()?.startMs ?: return@mapNotNull null
                val title = line.substring(match.range.last + 1).trim()
                if (title.isEmpty() || start >= durationMs || !seen.add(start)) null
                else Chapter(title, start)
            }.take(MAX_DOCUMENT_CUES).sortedBy { it.startMs }.toList()
        return chapters.mapIndexed { index, chapter ->
            chapter.copy(endMs = chapters.getOrNull(index + 1)?.startMs ?: durationMs)
        }
    }
}
