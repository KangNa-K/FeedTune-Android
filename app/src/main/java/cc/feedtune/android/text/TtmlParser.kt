package cc.feedtune.android.text

import cc.feedtune.android.core.TextCue
import cc.feedtune.android.core.TimedWord
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import kotlin.math.roundToLong

/** Pull parsing never resolves entities. Reject declarations before constructing the XML parser as well. */
internal object TtmlParser {
    fun parse(input: String): ParsedDocument {
        if (Regex("<!\\s*(?:DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE).containsMatchIn(input)) {
            throw DocumentParseException("TTML 不允许 DTD 或实体声明，请移除声明后重试")
        }
        val xml = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }.newPullParser()
        try {
            xml.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        } catch (exception: org.xmlpull.v1.XmlPullParserException) {
            // Some JVM pull parsers don't implement this switch and already have it disabled.
            if (xml.getFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL)) throw exception
        }
        xml.setInput(StringReader(input))
        return Document(xml).read()
    }

    private data class Window(val start: Long = 0, val end: Long = -1)
    private data class Segment(val text: String, val words: List<TimedWord>)

    private class Document(private val xml: XmlPullParser) {
        private var frameRate = 30.0
        private var subFrameRate = 1.0
        private var tickRate = 1.0
        private var wordsRead = 0
        private fun attr(name: String): String? = xml.getAttributeValue(null, name)
        private fun next(): Int {
            val event = xml.nextToken()
            if (event == XmlPullParser.DOCDECL || event == XmlPullParser.ENTITY_REF && xml.text == null) {
                throw DocumentParseException("TTML 不允许 DTD、外部实体或未定义实体")
            }
            if (event == XmlPullParser.START_TAG && xml.depth > 64) throw DocumentParseException("TTML 嵌套层级超过 64")
            return event
        }

        fun read(): ParsedDocument {
            while (next() != XmlPullParser.START_TAG) {
                if (xml.eventType == XmlPullParser.END_DOCUMENT) throw DocumentParseException("TTML 内容为空")
            }
            if (xml.name != "tt" || xml.namespace.orEmpty() !in setOf("http://www.w3.org/ns/ttml", "http://www.w3.org/2006/10/ttaf1")) {
                throw DocumentParseException("XML 不是受支持的 TTML 文档")
            }
            val parameter = "http://www.w3.org/ns/ttml#parameter"
            val frameRateDeclared = xml.getAttributeValue(parameter, "frameRate") != null
            fun rate(name: String, default: Double): Double = xml.getAttributeValue(parameter, name)?.let {
                it.toDoubleOrNull()?.takeIf { number -> number.isFinite() && number > 0 && number <= 1_000_000 }
                    ?: throw DocumentParseException("TTML $name 无效")
            } ?: default
            frameRate = rate("frameRate", 30.0)
            xml.getAttributeValue(parameter, "frameRateMultiplier")?.let {
                val pair = it.trim().split(Regex("\\s+"))
                val numerator = pair.getOrNull(0)?.toDoubleOrNull()
                val denominator = pair.getOrNull(1)?.toDoubleOrNull()
                if (pair.size != 2 || numerator == null || denominator == null || !numerator.isFinite() ||
                    !denominator.isFinite() || numerator <= 0 || denominator <= 0) throw DocumentParseException("TTML frameRateMultiplier 无效")
                frameRate *= numerator / denominator
            }
            subFrameRate = rate("subFrameRate", 1.0)
            tickRate = rate("tickRate", if (frameRateDeclared) frameRate * subFrameRate else 1.0)
            if (!frameRate.isFinite() || frameRate <= 0 || !tickRate.isFinite() || tickRate <= 0) throw DocumentParseException("TTML 时间基准无效")
            val windows = mutableMapOf(1 to window(Window()))
            val cues = mutableListOf<TextCue>()
            while (true) {
                when (next()) {
                    XmlPullParser.END_DOCUMENT -> break
                    XmlPullParser.START_TAG -> {
                        val current = window(windows[xml.depth - 1] ?: Window())
                        windows[xml.depth] = current
                        if (xml.name == "p") {
                            val segment = segment(current)
                            if (segment.text.isNotBlank()) cues += TextCue(segment.text, current.start, current.end, segment.words)
                            if (cues.size > MAX_DOCUMENT_CUES) throw DocumentParseException("TTML 超过 20000 行")
                        }
                    }
                }
            }
            return ParsedDocument(cues = cues.sortedBy { it.startMs })
        }

        private fun window(parent: Window): Window {
            if (attr("timeContainer") == "seq") throw DocumentParseException("暂不支持 TTML seq 时间容器，请导出为 par、SRT 或 VTT")
            val begin = attr("begin")?.let(::time) ?: 0
            val start = checkedTime(parent.start + begin)
            val explicitEnd = attr("end")?.let { checkedTime(parent.start + time(it)) }
            val durationEnd = attr("dur")?.let { checkedTime(start + time(it)) }
            val end = listOfNotNull(explicitEnd, durationEnd, parent.end.takeIf { it >= 0 }).minOrNull() ?: -1
            if (end >= 0 && end <= start) throw DocumentParseException("TTML 结束时间必须晚于开始时间")
            return Window(start, end)
        }

        private fun segment(parent: Window): Segment {
            val depth = xml.depth
            val text = StringBuilder()
            val words = mutableListOf<TimedWord>()
            while (true) {
                when (next()) {
                    XmlPullParser.END_DOCUMENT -> throw DocumentParseException("TTML 文本未闭合")
                    XmlPullParser.END_TAG -> if (xml.depth == depth) return Segment(text.toString(), words)
                    XmlPullParser.START_TAG -> {
                        val name = xml.name
                        val timed = name == "span" && (attr("begin") != null || attr("end") != null || attr("dur") != null)
                        val childWindow = window(parent)
                        val child = segment(childWindow)
                        if (name == "br") text.append('\n') else text.append(child.text)
                        if (child.words.isNotEmpty()) words += child.words
                        else if (timed && child.text.isNotBlank()) {
                            words += TimedWord(child.text, childWindow.start, childWindow.end.takeIf { it >= 0 } ?: childWindow.start)
                            if (++wordsRead > MAX_DOCUMENT_WORDS) throw DocumentParseException("TTML 逐词时间戳超过限制")
                        }
                    }
                    XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.ENTITY_REF, XmlPullParser.IGNORABLE_WHITESPACE -> text.append(xml.text.orEmpty())
                }
            }
        }

        private fun time(value: String): Long {
            val input = value.trim()
            OFFSET.matchEntire(input)?.let {
                val amount = it.groupValues[1].toDoubleOrNull() ?: throw DocumentParseException("TTML 时间值无效")
                val seconds = amount * when (it.groupValues[2]) {
                    "h" -> 3600.0
                    "m" -> 60.0
                    "s" -> 1.0
                    "ms" -> 0.001
                    "f" -> 1 / frameRate
                    else -> 1 / tickRate
                }
                if (!seconds.isFinite() || seconds < 0 || seconds * 1000 > MAX_TIMELINE_MS) throw DocumentParseException("TTML 时间值超出范围")
                return checkedTime((seconds * 1000).roundToLong())
            }
            FRAME_CLOCK.matchEntire(input)?.let {
                val frames = it.groupValues[2].toDouble()
                val subframes = it.groupValues[3].takeIf(String::isNotEmpty)?.toDouble() ?: 0.0
                if (frames >= frameRate || subframes >= subFrameRate) throw DocumentParseException("TTML 帧编号超出时间基准")
                return checkedTime(clockMs(it.groupValues[1] + ".0") + ((frames + subframes / subFrameRate) * 1000 / frameRate).roundToLong())
            }
            if (!CLOCK.matches(input)) throw DocumentParseException("TTML 时间格式无效：$input")
            return clockMs(if ('.' in input) input else "$input.0")
        }
    }

    private val OFFSET = Regex("(\\d+(?:\\.\\d+)?)(h|ms|m|s|f|t)")
    private val CLOCK = Regex("\\d{2,6}:\\d{2}:\\d{2}(?:\\.\\d+)?")
    private val FRAME_CLOCK = Regex("(\\d{2,6}:\\d{2}:\\d{2}):(\\d+)(?:\\.(\\d+))?")
}
