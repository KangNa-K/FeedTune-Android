package cc.feedtune.android.text

import cc.feedtune.android.core.TextCue
import cc.feedtune.android.core.TimedWord
import org.json.JSONArray
import org.json.JSONObject
import java.util.TreeMap
import kotlin.math.abs

/** iOS ServerlessLyricsTranscriptBuilder wire format, including real YRC word timing. */
internal object LyricsTranscriptBuilder {
    private val timestamp = Regex("\\[(\\d{1,3}):(\\d{1,2}(?:[.:]\\d{1,3})?)\\]")
    private val yrcLine = Regex("^\\[(\\d+),(\\d+)\\](.*)$")
    private val yrcWord = Regex("\\((\\d+),(\\d+)(?:,\\d+)?\\)(.*?)(?=\\(\\d+,\\d+(?:,\\d+)?\\)|$)")
    private val metadata = Regex("^(?:词|曲|作词|作曲|编曲|制作|制作人|演唱|歌手|混音|录音|母带|吉他|贝斯|鼓|出品|监制|统筹|发行|作詞|編曲|製作|製作人|錄音|母帶|lyrics?|composer|arranger|producer|vocals?|written\\s+by)\\s*[:：]", RegexOption.IGNORE_CASE)
    private val instrumental = Regex("^(?:此歌曲为)?\\s*(?:没有填词的)?\\s*纯音乐\\s*(?:[，,、]\\s*)?(?:请您?欣赏)?[。.!！]*$|^(?:instrumental|music\\s+only|no\\s+lyrics?)\\b|^暂无歌词$", RegexOption.IGNORE_CASE)

    fun build(lrc: String, yrc: String = "", translation: String = "", durationSeconds: Double? = null): String? {
        for (text in listOf(lrc, yrc, translation)) require(text.toByteArray().size <= MAX_DOCUMENT_BYTES) { "歌词超过 4 MiB" }
        val segments = parseYrc(yrc).ifEmpty { parseLrc(lrc, durationSeconds) }.toMutableList()
        if (segments.isEmpty()) return null
        // Nearest unassigned timestamps avoid scanning the entire song for each translation.
        val untranslated = TreeMap<Long, MutableList<Int>>()
        segments.indices.forEach { index -> untranslated.getOrPut(segments[index].startMs) { mutableListOf() }.add(index) }
        // Ambiguous equal-distance translations must not be assigned to an arbitrary line.
        for (row in parseLrc(translation, null)) {
            val entries = listOfNotNull(untranslated.floorEntry(row.startMs), untranslated.ceilingEntry(row.startMs)).distinctBy { it.key }
            val distances = entries.map { it to abs(it.key - row.startMs) }.filter { it.second <= 150 }
            val min = distances.minOfOrNull { it.second } ?: continue
            val closest = distances.filter { it.second == min }
            if (closest.size == 1 && closest.single().first.value.size == 1) {
                val entry = closest.single().first
                val index = entry.value.single()
                segments[index] = segments[index].copy(translation = row.text)
                untranslated.remove(entry.key)
            }
        }
        val rows = JSONArray()
        segments.forEach { cue ->
            val row = JSONObject().put("startTime", cue.startMs / 1000.0).put("endTime", cue.endMs / 1000.0).put("body", cue.text)
            if (cue.translation.isNotEmpty()) row.put("translation", cue.translation)
            if (cue.words.isNotEmpty()) row.put("words", JSONArray().apply {
                cue.words.forEach { put(JSONObject().put("startTime", it.startMs / 1000.0).put("endTime", it.endMs / 1000.0).put("body", it.text)) }
            })
            rows.put(row)
        }
        return JSONObject().put("version", "1.0.0").put("segments", rows).toString().also {
            if (it.toByteArray().size > MAX_DOCUMENT_BYTES) throw DocumentParseException("转换后的歌词超过 4 MiB")
        }
    }

    private fun keep(body: String) = body.isNotBlank() && !metadata.containsMatchIn(body) && !instrumental.containsMatchIn(body)

    private fun parseLrc(text: String, duration: Double?): List<TextCue> {
        val rows = mutableListOf<TextCue>()
        for (line in text.lineSequence()) {
            val stamps = timestamp.findAll(line).toList()
            val last = stamps.lastOrNull() ?: continue
            val body = line.substring(last.range.last + 1).trim()
            if (!keep(body)) continue
            for (stamp in stamps) {
                val seconds = stamp.groupValues[2].replace(':', '.').toDoubleOrNull() ?: continue
                if (seconds >= 60) continue
                val start = secondsMs((stamp.groupValues[1].toDouble() * 60 + seconds).toString())
                rows += TextCue(body, start)
                if (rows.size > MAX_DOCUMENT_CUES) throw DocumentParseException("歌词条目过多")
            }
        }
        val sorted = rows.sortedBy { it.startMs }
        val next = sorted.map { it.startMs }.distinct().zipWithNext().toMap()
        return sorted.map { row ->
            val end = next[row.startMs] ?: duration?.takeIf { it.isFinite() && it * 1000 > row.startMs && it * 1000 - row.startMs <= 12000 }
                ?.let { secondsMs(it.toString()) } ?: checkedTime(row.startMs + 5000)
            row.copy(endMs = end)
        }
    }

    private fun parseYrc(text: String): List<TextCue> {
        val rows = mutableListOf<TextCue>()
        var wordCount = 0
        for (line in text.lineSequence()) {
            val match = yrcLine.matchEntire(line) ?: continue
            val start = match.groupValues[1].toLongOrNull()?.takeIf { it in 0..MAX_TIMELINE_MS } ?: continue
            val duration = match.groupValues[2].toLongOrNull()?.takeIf { it in 0..MAX_TIMELINE_MS - start } ?: continue
            val words = yrcWord.findAll(match.groupValues[3]).mapNotNull { word ->
                val at = word.groupValues[1].toLongOrNull()?.takeIf { it in start..MAX_TIMELINE_MS } ?: return@mapNotNull null
                val length = word.groupValues[2].toLongOrNull()?.coerceAtLeast(1)?.takeIf { it <= MAX_TIMELINE_MS - at } ?: return@mapNotNull null
                val body = word.groupValues[3].takeIf(String::isNotEmpty) ?: return@mapNotNull null
                if (++wordCount > MAX_DOCUMENT_WORDS) throw DocumentParseException("歌词逐词时间戳过多")
                TimedWord(body, at, at + length)
            }.toList()
            if (words.isEmpty() || words.zipWithNext().any { (a, b) -> b.startMs < a.startMs }) continue
            val body = words.joinToString("") { it.text }
            if (!keep(body)) continue
            rows += TextCue(body, start, maxOf(start + duration, words.maxOf { it.endMs }), words)
            if (rows.size > MAX_DOCUMENT_CUES) throw DocumentParseException("歌词条目过多")
        }
        return rows.sortedBy { it.startMs }
    }
}
