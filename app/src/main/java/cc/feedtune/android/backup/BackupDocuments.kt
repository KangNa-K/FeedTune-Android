package cc.feedtune.android.backup

import cc.feedtune.android.core.Chapter
import cc.feedtune.android.core.EpisodeDocument
import cc.feedtune.android.core.TextCue
import cc.feedtune.android.core.TimedWord
import cc.feedtune.android.text.TextDocumentParser
import org.json.JSONArray
import org.json.JSONObject

internal object BackupDocuments {
    private const val MAX_TIME = 366L * 24 * 60 * 60 * 1000
    private const val MAX_OFFSET = 24L * 60 * 60 * 1000

    fun fromDetails(id: String, details: JSONObject, warnings: MutableSet<String>): EpisodeDocument? {
        val text = details.text("lyricsText")?.takeIf { it.isNotBlank() } ?: return null
        return try {
            val type = details.text("loadedLyricsContentType") ?: details.text("lyricsContentType")
            val parsed = parse(id, text, type, details.text("lyricsSource") ?: "iOS 备份")
            val fingerprint = BackupCompatibility.fingerprint(text, details.text("lyricsURLString"), type)
            val offset = details.number("lyricsTimingOffset") * 1000.0
            if (offset < -MAX_OFFSET || offset > MAX_OFFSET) BackupValidation.fail("歌词校准超过 24 小时。")
            val matches = fingerprint != null && fingerprint == details.text("lyricsTimingSourceFingerprint")
            if (!matches && offset != 0.0) warnings += "部分歌词校准与文本来源不一致，已保留原值用于往返，但未应用到阅读器。"
            parsed.copy(offsetMs = if (matches) offset.toLong() else parsed.offsetMs)
        } catch (error: java.io.InterruptedIOException) { throw error
        } catch (_: Exception) {
            warnings += "部分文本格式暂时无法阅读；原始文本已保留用于往返导出。"
            null
        }
    }

    fun parse(id: String, raw: String, type: String?, source: String): EpisodeDocument {
        if (raw.toByteArray().size > 4 * 1024 * 1024) BackupValidation.fail("备份文本超过 4 MiB。")
        val envelope = if (raw.trimStart().startsWith('{')) BackupValidation.json(raw.toByteArray()) else null
        val original = envelope?.text("_feedTuneOriginalLyrics") ?: raw
        val effectiveType = envelope?.text("_feedTuneOriginalContentType") ?: type
        // LRC also starts with '['. Transcript arrays contain objects, never a clock stamp.
        val json = original.trimStart().let { it.startsWith('{') || Regex("^\\[\\s*(?:\\{|\\[|\\])").containsMatchIn(it) }
        if (json) {
            val payload = BackupValidation.jsonValue(original.toByteArray())
            val rows = when (payload) {
                is JSONArray -> payload
                is JSONObject -> payload.optJSONArray("segments") ?: payload.optJSONArray("transcript") ?: payload.optJSONArray("lines")
                else -> null
            }
            if (rows != null) {
                if (rows.length() > 20_000) BackupValidation.fail("逐字稿行数过多。")
                var wordCount = 0
                val cues = rows.objects().map { row ->
                    val start = seconds(row, "startTime", "start_time", "start")
                    val end = seconds(row, "endTime", "end_time", "end")
                    val words = (row.optJSONArray("words") ?: row.optJSONArray("tokens") ?: row.optJSONArray("characters")
                        ?: row.optJSONArray("word_timings") ?: JSONArray()).objects().map { word ->
                        if (++wordCount > 100_000) BackupValidation.fail("逐字稿词数过多。")
                        TimedWord(word.text("body") ?: word.text("text") ?: word.text("word") ?: word.text("token") ?: word.text("character") ?: "",
                            seconds(word, "startTime", "start_time", "start"), seconds(word, "endTime", "end_time", "end"))
                    }
                    val text = row.text("body") ?: row.text("text") ?: words.joinToString("") { it.text }
                    val speaker = row.text("speaker") ?: row.text("speaker_name")
                    TextCue(text, start, end, words, translation = row.text("translation", "").orEmpty(), speaker = speaker.orEmpty())
                }
                return EpisodeDocument(id, cues = cues, source = source,
                    originalContent = raw, originalContentType = type)
            }
        }
        val parsed = TextDocumentParser.parse(if (json) "backup.json" else if (effectiveType.isNullOrBlank() &&
            !original.contains("-->") && !original.contains('[') && !original.trimStart().startsWith('<')) "backup.txt" else "backup", original, effectiveType)
        return EpisodeDocument(id, parsed.cues, parsed.chapters, parsed.offsetMs, source,
            originalContent = raw, originalContentType = type)
    }

    fun toAndroid(document: EpisodeDocument, exportedId: String = document.episodeId): JSONObject = JSONObject()
        .put("episodeId", exportedId).put("offsetMs", document.offsetMs).put("source", document.source)
        .put("originalContent", document.originalContent ?: JSONObject.NULL)
        .put("originalContentType", document.originalContentType ?: JSONObject.NULL)
        .put("cues", JSONArray(document.cues.map { cue -> JSONObject().put("text", cue.text)
            .put("startMs", cue.startMs).put("endMs", cue.endMs).put("speaker", cue.speaker).put("translation", cue.translation).put("romanization", cue.romanization)
            .put("words", JSONArray(cue.words.map { word -> JSONObject().put("text", word.text).put("startMs", word.startMs).put("endMs", word.endMs) })) }))
        .put("chapters", JSONArray(document.chapters.map { JSONObject().put("title", it.title).put("startMs", it.startMs).put("endMs", it.endMs) }))

    fun fromAndroid(id: String, row: JSONObject): EpisodeDocument {
        val rawCues = row.array("cues").objects()
        val rawChapters = row.array("chapters").objects()
        if (rawCues.size > 20_000 || rawChapters.size > 20_000) BackupValidation.fail("文本条目过多。")
        var wordCount = 0
        val cues = rawCues.map { cue ->
            val words = cue.array("words").objects().map { word ->
                if (++wordCount > 100_000) BackupValidation.fail("逐字稿词数过多。")
                TimedWord(word.text("text", "").orEmpty(), millis(word, "startMs"), millis(word, "endMs"))
            }
            TextCue(cue.text("text", "").orEmpty(), millis(cue, "startMs"), millis(cue, "endMs"), words,
                cue.text("translation", "").orEmpty(), cue.text("romanization", "").orEmpty(), cue.text("speaker", "").orEmpty())
        }
        val offset = row.integer("offsetMs", 0)
        if (offset !in -MAX_OFFSET..MAX_OFFSET) BackupValidation.fail("歌词校准超过 24 小时。")
        val originalContent = row.text("originalContent")?.also {
            if (it.toByteArray(Charsets.UTF_8).size > 4 * 1024 * 1024) BackupValidation.fail("备份原始文本超过 4 MiB。")
        }
        val originalContentType = row.text("originalContentType")?.takeIf { it.length <= 1024 }
            ?: row.text("originalContentType")?.let { BackupValidation.fail("原始文本 MIME 类型过长。") }
        return EpisodeDocument(id, cues, rawChapters.map { Chapter(it.requiredText("title"), millis(it, "startMs"), millis(it, "endMs")) },
            offset, row.text("source", "").orEmpty(), originalContent, originalContentType)
    }

    /** Podcasting JSON accepted by the unmodified iOS LyricsParser; word times are seconds. */
    fun iosText(document: EpisodeDocument): String = if (document.cues.all { it.startMs < 0 }) {
        document.cues.joinToString("\n") { it.text }
    } else JSONObject().put("version", "1.0").put("segments", JSONArray(document.cues.map { cue ->
        JSONObject().put("body", cue.text).put("speaker", cue.speaker).put("startTime", cue.startMs.coerceAtLeast(0) / 1000.0)
            .put("endTime", if (cue.endMs >= 0) cue.endMs / 1000.0 else JSONObject.NULL)
            .put("translation", cue.translation).put("words", JSONArray(cue.words.map { word ->
                JSONObject().put("body", word.text).put("startTime", word.startMs.coerceAtLeast(0) / 1000.0)
                    .put("endTime", if (word.endMs >= 0) word.endMs / 1000.0 else JSONObject.NULL)
            }))
    })).toString()

    private fun seconds(row: JSONObject, vararg keys: String): Long {
        val key = keys.firstOrNull { row.value(it) != null } ?: return -1
        val value = row.number(key)
        if (value < 0 || value * 1000 > MAX_TIME) BackupValidation.fail("逐字稿时间超出范围。")
        return (value * 1000).toLong()
    }
    private fun millis(row: JSONObject, key: String): Long = row.integer(key, -1).also {
        if (it !in -1..MAX_TIME) BackupValidation.fail("文本时间超出范围。")
    }
}
