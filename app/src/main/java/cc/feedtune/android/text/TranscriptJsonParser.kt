package cc.feedtune.android.text

import cc.feedtune.android.core.TextCue
import cc.feedtune.android.core.TimedWord
import org.json.JSONArray
import org.json.JSONObject

/** iOS LyricsParser/LocalTranscriptPayload contract. JSON time values are always seconds. */
internal object TranscriptJsonParser {
    private data class Word(val text: String?, val start: Long?, val end: Long?, val speaker: String)
    private data class Segment(
        val text: String?, val start: Long?, val end: Long?, val speaker: String,
        val translation: String, val words: List<Word>,
    )

    fun parse(root: Any, preserveSegmentBoundaries: Boolean): ParsedDocument {
        val array = when (root) {
            is JSONArray -> root
            is JSONObject -> listOf("segments", "transcript", "lines").firstNotNullOfOrNull(root::optJSONArray)
            else -> null
        } ?: throw DocumentParseException("逐字稿 JSON 缺少 segments、transcript 或 lines 数组")
        if (array.length() > MAX_DOCUMENT_CUES) throw DocumentParseException("逐字稿超过 20000 段")
        var wordCount = 0L
        val segments = (0 until array.length()).map { index ->
            val row = array.optJSONObject(index) ?: throw DocumentParseException("逐字稿段落必须是对象")
            val rawWords = listOf("words", "tokens", "characters", "word_timings").firstNotNullOfOrNull(row::optJSONArray)
            wordCount += rawWords?.length() ?: 0
            if (wordCount > MAX_DOCUMENT_WORDS) throw DocumentParseException("逐字稿逐词时间戳超过 100000 个")
            val words = if (rawWords == null) emptyList() else (0 until rawWords.length()).map { wordIndex ->
                val word = rawWords.optJSONObject(wordIndex) ?: throw DocumentParseException("逐字稿词条必须是对象")
                Word(word.string("body", "text", "word", "token", "character"), word.time("startTime", "start_time", "start"),
                    word.time("endTime", "end_time", "end"), word.speaker())
            }
            Segment(row.string("body", "text"), row.time("startTime", "start_time", "start"),
                row.time("endTime", "end_time", "end"), row.speaker(), row.string("translation").orEmpty().trim(), words)
        }
        val paragraphs = preserveSegmentBoundaries || (root as? JSONObject)?.optString("segmentGranularity") == "paragraph"
        // Only legacy flat word streams use a newline in one segment to terminate a row.
        val flatWords = !paragraphs && segments.none { it.words.isNotEmpty() } && segments.any { '\n' in it.text.orEmpty() }
        val cues = mutableListOf<TextCue>()
        val pending = mutableListOf<TimedWord>()
        var speaker = ""
        var translation = ""
        var end: Long? = null
        var textOverride: String? = null

        fun add(cue: TextCue) {
            if (cue.text.isNotBlank()) cues += cue
            if (cues.size > MAX_DOCUMENT_CUES) throw DocumentParseException("逐字稿显示行超过 20000 条")
        }
        fun flush(keepSpeaker: Boolean = false) {
            if (pending.isNotEmpty()) {
                add(TextCue(textOverride ?: joinWords(pending).trim(), pending.first().startMs,
                    end ?: pending.last().endMs, pending.toList(), translation, speaker = speaker))
            }
            pending.clear()
            if (!keepSpeaker) speaker = ""
            translation = ""
            end = null
            textOverride = null
        }
        fun append(text: String, start: Long, finish: Long?, translated: String) {
            val pieces = text.replace("\r\n", "\n").split('\n')
            for ((index, piece) in pieces.withIndex()) {
                if (piece.isNotBlank() || pending.isNotEmpty()) {
                    if (translation.isEmpty()) translation = translated
                    if (finish != null) end = maxOf(end ?: finish, finish)
                }
                if (piece.isNotBlank()) pending += TimedWord(piece, start, finish ?: -1)
                if (index < pieces.lastIndex) flush(keepSpeaker = true)
            }
        }
        for (segment in segments) {
            val words = normalizedWords(segment)
            if (words.isNotEmpty()) {
                // Exact paragraph text includes pauses, whitespace and embedded line breaks.
                if (paragraphs && segment.start != null && !segment.text.isNullOrEmpty() &&
                    words.all { it.start != null && it.start >= segment.start && !it.text.isNullOrEmpty() &&
                        (it.speaker.isEmpty() || it.speaker == segment.speaker) } && words.joinToString("") { it.text.orEmpty() } == segment.text) {
                    flush()
                    add(TextCue(segment.text, segment.start, validEnd(segment.end, segment.start) ?: -1,
                        words.map { TimedWord(it.text!!, it.start!!, validEnd(it.end, it.start) ?: -1) },
                        segment.translation, speaker = segment.speaker))
                    continue
                }
                var changedSpeaker = false
                for (word in words) {
                    val start = word.start ?: segment.start ?: continue
                    val body = word.text?.takeIf(String::isNotEmpty) ?: continue
                    val wordSpeaker = word.speaker.ifEmpty { segment.speaker }
                    if (pending.isNotEmpty() && speaker != wordSpeaker) {
                        flush()
                        changedSpeaker = true
                    }
                    speaker = wordSpeaker
                    append(body, start, validEnd(word.end ?: segment.end, start), segment.translation)
                }
                val segmentText = segment.text.orEmpty().trim()
                if (!changedSpeaker && segmentText.isNotEmpty() && '\n' !in segmentText && pending.isNotEmpty()) {
                    textOverride = segmentText
                }
                if (pending.isNotEmpty()) validEnd(segment.end, pending.first().startMs)?.let { end = maxOf(end ?: it, it) }
                flush()
                continue
            }
            val start = segment.start ?: continue
            val body = segment.text?.takeIf(String::isNotBlank) ?: continue
            val finish = validEnd(segment.end, start)
            if (!flatWords) {
                flush()
                val text = body.replace("\r\n", "\n").trim()
                add(TextCue(text, start, finish ?: -1, listOf(TimedWord(text, start, finish ?: -1)),
                    segment.translation, speaker = segment.speaker))
            } else {
                if (segment.speaker.isNotEmpty()) {
                    if (pending.isNotEmpty() && speaker != segment.speaker) flush()
                    speaker = segment.speaker
                }
                append(body, start, finish, segment.translation)
            }
        }
        flush()
        return ParsedDocument(cues = normalizeEnds(cues.sortedBy { it.startMs }))
    }

    private fun normalizedWords(segment: Segment): List<Word> {
        val start = segment.start ?: return segment.words
        val maximum = segment.words.mapNotNull { it.start }.maxOrNull() ?: return segment.words
        if (start <= 0 || maximum >= start || segment.end?.let { maximum > maxOf(0, it - start) } == true) return segment.words
        return segment.words.map { word -> word.copy(start = word.start?.let { checkedTime(it + start) },
            end = word.end?.let { checkedTime(it + start) }) }
    }

    private fun normalizeEnds(cues: List<TextCue>): List<TextCue> {
        val nextStarts = cues.map { it.startMs }.distinct().zipWithNext().toMap()
        return cues.map { cue ->
            val end = validEnd(cue.endMs, cue.startMs) ?: nextStarts[cue.startMs] ?: -1
            // Bad token order must not make the highlighter move backwards. Keep the full text.
            val words = if (cue.words.zipWithNext().any { (a, b) -> b.startMs < a.startMs }) emptyList() else {
                val nextWords = cue.words.map { it.startMs }.distinct().zipWithNext().toMap()
                cue.words.map { word ->
                    val next = nextWords[word.startMs]
                    val finish = listOfNotNull(validEnd(word.endMs, word.startMs), next,
                        end.takeIf { it > word.startMs }).minOrNull() ?: -1
                    word.copy(endMs = finish)
                }
            }
            cue.copy(endMs = end, words = words)
        }
    }

    private fun validEnd(end: Long?, start: Long): Long? = end?.takeIf { it > start }
    private fun JSONObject.string(vararg keys: String): String? = keys.firstNotNullOfOrNull { opt(it) as? String }
    private fun JSONObject.speaker(): String = string("speaker", "speaker_name").orEmpty().trim()
    private fun JSONObject.time(vararg keys: String): Long? {
        for (key in keys) {
            val value = opt(key)
            if (value !is String && value !is Number) continue
            try { return secondsMs(value.toString()) } catch (_: DocumentParseException) { /* Try a supported alias. */ }
        }
        return null
    }

    private fun joinWords(words: List<TimedWord>): String = buildString {
        for (word in words) {
            if (isAsciiWord(lastOrNull()) && isAsciiWord(word.text.firstOrNull())) append(' ')
            append(word.text)
        }
    }
    private fun isAsciiWord(char: Char?): Boolean = char != null && (char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' || char == '\'')
}
