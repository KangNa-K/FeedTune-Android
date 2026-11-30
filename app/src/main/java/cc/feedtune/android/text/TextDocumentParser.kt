package cc.feedtune.android.text

import cc.feedtune.android.core.Chapter
import cc.feedtune.android.core.TextCue
import cc.feedtune.android.core.TimedWord
import cc.feedtune.android.data.FeedText
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

const val MAX_DOCUMENT_BYTES = 4 * 1024 * 1024
const val MAX_DOCUMENT_CUES = 20_000
const val MAX_DOCUMENT_WORDS = 100_000
internal const val MAX_TIMELINE_MS = 366L * 24 * 60 * 60 * 1000
internal const val MAX_OFFSET_MS = 24L * 60 * 60 * 1000

class DocumentParseException(message: String, cause: Throwable? = null) : IOException(message, cause)

data class ParsedDocument(
    val cues: List<TextCue> = emptyList(),
    val chapters: List<Chapter> = emptyList(),
    val offsetMs: Long = 0,
    /** Exact outer source string, before BOM, newline normalization or metadata unwrapping. */
    val originalContent: String? = null,
    /** Caller's outer source MIME, including parameters; unknown stays null. */
    val originalContentType: String? = null,
)

/** No Android Context or networking; imported and HTTP resources go through the same bounded parser. */
object TextDocumentParser {
    fun parse(filename: String, content: String, contentType: String? = null, preserveSegmentBoundaries: Boolean = false): ParsedDocument =
        parseContent(filename, content, contentType, preserveSegmentBoundaries, 0)
            .copy(originalContent = content, originalContentType = contentType)

    private fun parseContent(filename: String, content: String, contentType: String?, preserveSegmentBoundaries: Boolean, envelopeDepth: Int): ParsedDocument {
        if (content.length > MAX_DOCUMENT_BYTES || content.toByteArray(Charsets.UTF_8).size > MAX_DOCUMENT_BYTES) {
            throw DocumentParseException("文本超过 4 MiB，请拆分后导入")
        }
        val input = content.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').trim()
        if (input.isEmpty() || '\u0000' in input) throw DocumentParseException("文本为空或编码无效，请使用 UTF-8 文本")
        // iOS music matches wrap the untouched original lyrics and MIME type in JSON.
        // Unwrap before extension detection: a backup can retain its original .lrc name.
        if (input.startsWith('{')) {
            checkJsonDepth(input)
            val original = IosLyricsTiming.originalLyrics(input)
            if (original != null) {
                if (envelopeDepth >= 4) throw DocumentParseException("歌词封装层级过多")
                return parseContent("original", original.text, original.contentType, preserveSegmentBoundaries, envelopeDepth + 1)
            }
        }
        val extension = filename.substringBefore('?').substringBefore('#').substringAfterLast('.', "").lowercase(Locale.ROOT)
        val mime = contentType.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
        val format = when {
            extension in setOf("lrc", "srt", "vtt", "ttml", "dfxp", "json") -> extension
            mime in setOf("text/html", "application/xhtml+xml") -> throw DocumentParseException("服务器返回了网页，请检查字幕资源地址或登录状态")
            mime == "application/ttml+xml" -> "ttml"
            mime in setOf("application/x-subrip", "application/srt", "text/srt") -> "srt"
            mime == "text/vtt" -> "vtt"
            mime in setOf("text/lrc", "application/x-lrc") -> "lrc"
            mime == "application/json" || mime == "application/chapters+json" -> "json"
            input.startsWith("WEBVTT") -> "vtt"
            input.startsWith('<') -> "ttml"
            input.lineSequence().any { "-->" in it } -> "srt"
            input.lineSequence().any { LRC_TIME.containsMatchIn(it) } -> "lrc"
            input.startsWith('{') || input.startsWith('[') -> "json"
            extension == "txt" || mime == "text/plain" -> "txt"
            else -> throw DocumentParseException("不支持的文本格式；请选择 LRC、SRT、VTT、TTML、TXT 或逐字稿/章节 JSON")
        }
        try {
            val result = when (format) {
                "lrc" -> lrc(input)
                "srt", "vtt" -> subtitles(input, format == "vtt")
                "ttml", "dfxp" -> TtmlParser.parse(input)
                "json" -> jsonDocument(input, preserveSegmentBoundaries)
                else -> ParsedDocument(cues = input.lineSequence().filter { it.isNotBlank() }.map { TextCue(it) }.toList())
            }
            if (result.cues.size > MAX_DOCUMENT_CUES || result.chapters.size > MAX_DOCUMENT_CUES ||
                result.cues.sumOf { it.words.size.toLong() } > MAX_DOCUMENT_WORDS) {
                throw DocumentParseException("文本条目过多（最多 20000 行、100000 个逐词时间戳）")
            }
            if (result.cues.isEmpty() && result.chapters.isEmpty()) throw DocumentParseException("没有找到可用的文本或章节，请检查文件格式")
            return result
        } catch (exception: DocumentParseException) {
            throw exception
        } catch (exception: Exception) {
            throw DocumentParseException("无法解析 $format 文本，请检查时间戳与文件格式", exception)
        }
    }

    private fun jsonDocument(input: String, preserveSegmentBoundaries: Boolean): ParsedDocument {
        checkJsonDepth(input)
        val root = if (input.startsWith('[')) JSONArray(input) else JSONObject(input)
        val isTranscript = when (root) {
            is JSONObject -> listOf("segments", "transcript", "lines").any { root.optJSONArray(it) != null }
            is JSONArray -> (0 until root.length()).any { index -> root.optJSONObject(index)?.let { row ->
                listOf("body", "text", "words", "tokens", "characters", "word_timings").any(row::has)
            } == true }
            else -> false
        }
        return if (isTranscript) TranscriptJsonParser.parse(root, preserveSegmentBoundaries) else chapterJson(input)
    }

    private fun lrc(input: String): ParsedDocument {
        val cues = mutableListOf<TextCue>()
        var offset = 0L
        var wordCount = 0
        for (line in input.lineSequence()) {
            val offsetMatch = OFFSET.matchEntire(line.trim())
            if (offsetMatch != null) {
                offset = offsetMatch.groupValues[1].toLongOrNull() ?: throw DocumentParseException("LRC 偏移量无效")
                if (offset !in -MAX_OFFSET_MS..MAX_OFFSET_MS) throw DocumentParseException("LRC 偏移量不能超过 24 小时")
                continue
            }
            val stamps = LRC_TIME.findAll(line).toList()
            if (stamps.isEmpty()) {
                if (line.isNotBlank() && !METADATA.matches(line.trim())) throw DocumentParseException("LRC 行缺少有效时间戳")
                continue
            }
            var cursor = 0
            for (stamp in stamps) {
                if (line.substring(cursor, stamp.range.first).isNotBlank()) throw DocumentParseException("LRC 行时间戳必须位于行首")
                cursor = stamp.range.last + 1
            }
            val body = line.substring(cursor)
            val times = stamps.map { clockMs(it.groupValues[1]) }
            val tags = WORD_TIME.findAll(body).toList()
            val rawWords = mutableListOf<TimedWord>()
            val prefix = body.substring(0, tags.firstOrNull()?.range?.first ?: body.length)
            if (tags.isNotEmpty() && prefix.isNotEmpty()) rawWords += TimedWord(prefix, times.first(), clockMs(tags.first().groupValues[1]))
            for ((index, tag) in tags.withIndex()) {
                val start = clockMs(tag.groupValues[1])
                val next = tags.getOrNull(index + 1)
                val end = next?.let { clockMs(it.groupValues[1]) } ?: -1
                if (start < times.first() || end != -1L && end < start) throw DocumentParseException("LRC 逐词时间戳必须递增且不早于行时间")
                val text = body.substring(tag.range.last + 1, next?.range?.first ?: body.length)
                if (text.isNotEmpty()) rawWords += TimedWord(text, start, end)
            }
            val plain = if (tags.isEmpty()) body else prefix + rawWords.drop(if (prefix.isNotEmpty()) 1 else 0).joinToString("") { it.text }
            for (time in times) {
                val delta = time - times.first()
                val shifted = rawWords.map { it.copy(startMs = checkedTime(it.startMs + delta),
                    endMs = if (it.endMs < 0) -1 else checkedTime(it.endMs + delta)) }
                cues += TextCue(plain, time, words = shifted)
                wordCount += shifted.size
                if (cues.size > MAX_DOCUMENT_CUES || wordCount > MAX_DOCUMENT_WORDS) throw DocumentParseException("LRC 时间戳数量超过限制")
            }
        }
        val sorted = cues.sortedBy { it.startMs }
        val starts = sorted.map { it.startMs }.distinct()
        val nextStarts = starts.zipWithNext().toMap()
        return ParsedDocument(cues = sorted.map { cue ->
            val end = nextStarts[cue.startMs] ?: cue.words.lastOrNull()?.endMs?.takeIf { it >= 0 } ?: -1
            val words = cue.words.map { word ->
                val wordEnd = word.endMs.takeIf { it >= 0 } ?: end.takeIf { it >= word.startMs } ?: word.startMs
                if (end >= 0 && wordEnd > end) throw DocumentParseException("LRC 逐词时间超出该行结束时间")
                word.copy(endMs = wordEnd)
            }
            cue.copy(endMs = end, words = words)
        }.filter { it.text.isNotBlank() }, offsetMs = offset)
    }

    private fun subtitles(input: String, vtt: Boolean): ParsedDocument {
        if (vtt && !input.lineSequence().first().matches(Regex("WEBVTT(?:[ \\t].*)?"))) throw DocumentParseException("VTT 缺少 WEBVTT 文件头")
        val cues = mutableListOf<TextCue>()
        for ((blockIndex, block) in input.split(Regex("\n[ \\t]*\n+")).withIndex()) {
            val lines = block.lines()
            if (vtt && (blockIndex == 0 || lines.first().let { it == "NOTE" || it.startsWith("NOTE ") || it in setOf("STYLE", "REGION") })) continue
            val timingIndex = if ("-->" in lines.first()) 0 else 1
            val timing = lines.getOrNull(timingIndex) ?: throw DocumentParseException("字幕段缺少时间范围")
            val match = SUBTITLE_TIME.matchEntire(timing.trim()) ?: throw DocumentParseException("字幕时间范围无效：$timing")
            val start = clockMs(match.groupValues[1])
            val end = clockMs(match.groupValues[2])
            if (end <= start) throw DocumentParseException("字幕结束时间必须晚于开始时间")
            val text = FeedText.clean(lines.drop(timingIndex + 1).joinToString("\n"))
            if (text.isNotBlank()) cues += TextCue(text, start, end)
            if (cues.size > MAX_DOCUMENT_CUES) throw DocumentParseException("字幕段超过 20000 条")
        }
        return ParsedDocument(cues = cues.sortedBy { it.startMs })
    }

    private fun chapterJson(input: String): ParsedDocument {
        checkJsonDepth(input)
        val array = if (input.startsWith('[')) JSONArray(input) else JSONObject(input).optJSONArray("chapters")
            ?: throw DocumentParseException("章节 JSON 缺少 chapters 数组")
        if (array.length() > MAX_DOCUMENT_CUES) throw DocumentParseException("章节超过 20000 条")
        val chapters = (0 until array.length()).map { index ->
            val chapter = array.getJSONObject(index)
            val start = secondsMs(chapter.get("startTime").toString())
            val end = if (chapter.has("endTime") && !chapter.isNull("endTime")) secondsMs(chapter.get("endTime").toString()) else -1
            if (end != -1L && end <= start) throw DocumentParseException("章节结束时间必须晚于开始时间")
            Chapter(chapter.optString("title").trim().ifBlank { "章节 ${index + 1}" }, start, end)
        }.sortedBy { it.startMs }
        if (chapters.zipWithNext().any { (a, b) -> a.startMs == b.startMs }) throw DocumentParseException("章节开始时间重复")
        return ParsedDocument(chapters = chapters.mapIndexed { index, chapter ->
            val next = chapters.getOrNull(index + 1)?.startMs
            if (next != null && chapter.endMs > next) throw DocumentParseException("章节时间范围重叠")
            chapter.copy(endMs = chapter.endMs.takeIf { it >= 0 } ?: next ?: -1)
        })
    }

    private val LRC_TIME = Regex("\\[(\\d{1,6}:\\d{2}(?:[.:]\\d{1,3})?)\\]")
    private val WORD_TIME = Regex("<(\\d{1,6}:\\d{2}(?:[.:]\\d{1,3})?)>")
    private val OFFSET = Regex("\\[offset:([+-]?\\d+)\\]", RegexOption.IGNORE_CASE)
    private val METADATA = Regex("\\[[A-Za-z][A-Za-z0-9_-]*:.*]")
    private val SUBTITLE_TIME = Regex("(\\d{1,6}:\\d{2}(?::\\d{2})?[.,]\\d{1,3})[ \\t]+-->[ \\t]+(\\d{1,6}:\\d{2}(?::\\d{2})?[.,]\\d{1,3})(?:[ \\t]+.*)?")
}

internal fun checkedTime(value: Long): Long {
    if (value !in 0..MAX_TIMELINE_MS) throw DocumentParseException("时间戳超出支持范围（0 至 366 天）")
    return value
}

internal fun secondsMs(value: String): Long = try {
    if (value.length > 64) throw DocumentParseException("时间戳数字过长")
    val number = BigDecimal(value)
    if (number.signum() < 0 || number > BigDecimal(MAX_TIMELINE_MS).movePointLeft(3)) throw DocumentParseException("时间戳超出支持范围")
    // Avoid constructing enormous powers of ten for hostile JSON exponents.
    if (number < BigDecimal("0.0005")) 0L
    else checkedTime(number.movePointRight(3).setScale(0, RoundingMode.HALF_UP).longValueExact())
} catch (exception: NumberFormatException) {
    throw DocumentParseException("时间戳必须是有效数字", exception)
} catch (exception: ArithmeticException) {
    throw DocumentParseException("时间戳超出支持范围", exception)
}

internal fun clockMs(value: String): Long {
    // LRC also commonly uses mm:ss:cc, while SRT uses hh:mm:ss,mmm.
    val normalized = if (value.count { it == ':' } == 2 && '.' !in value && ',' !in value) {
        value.substringBeforeLast(':') + "." + value.substringAfterLast(':')
    } else value.replace(',', '.')
    val parts = normalized.split(':')
    if (parts.size !in 2..3 || parts.dropLast(1).any { !it.matches(Regex("\\d+")) }) throw DocumentParseException("时间戳格式无效")
    val seconds = parts.last().toBigDecimalOrNull() ?: throw DocumentParseException("秒数无效")
    if (seconds < BigDecimal.ZERO || seconds >= BigDecimal(60)) throw DocumentParseException("秒数必须小于 60")
    if (parts.size == 3 && parts[1].toLong() >= 60) throw DocumentParseException("分钟数必须小于 60")
    var total = BigDecimal.ZERO
    parts.forEach { total = total * BigDecimal(60) + it.toBigDecimal() }
    return secondsMs(total.toPlainString())
}

/** Guard before org.json builds recursive containers, including malicious arrays inside unused properties. */
internal fun checkJsonDepth(input: String) {
    var depth = 0
    var quoted = false
    var escaped = false
    for (char in input) {
        if (quoted) {
            if (escaped) escaped = false else if (char == '\\') escaped = true else if (char == '"') quoted = false
        } else when (char) {
            '"' -> quoted = true
            '[', '{' -> if (++depth > 64) throw DocumentParseException("JSON 嵌套层级超过 64")
            ']', '}' -> if (--depth < 0) throw DocumentParseException("JSON 括号不匹配")
        }
    }
    if (depth != 0 || quoted) throw DocumentParseException("JSON 未闭合")
}
