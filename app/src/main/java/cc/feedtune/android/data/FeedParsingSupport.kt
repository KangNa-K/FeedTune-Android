package cc.feedtune.android.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

internal const val MAX_FEED_BYTES = 16L * 1024 * 1024
internal const val MAX_FEED_ENTRIES = 10_000

class FeedParseException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Counts bytes after HTTP decompression too; never buffers a whole response. */
internal class FeedSizeLimitedStream(input: InputStream) : FilterInputStream(input) {
    private var count = 0L

    override fun read(): Int {
        val value = `in`.read()
        if (value >= 0) record(1)
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val remainingWithProbe = (MAX_FEED_BYTES - count + 1).coerceAtLeast(1)
        val read = `in`.read(buffer, offset, minOf(length.toLong(), remainingWithProbe).toInt())
        if (read > 0) record(read)
        return read
    }

    override fun skip(n: Long): Long {
        if (n <= 0) return 0
        val buffer = ByteArray(8192)
        var skipped = 0L
        while (skipped < n) {
            val read = read(buffer, 0, minOf(buffer.size.toLong(), n - skipped).toInt())
            if (read < 0) break
            skipped += read
        }
        return skipped
    }

    private fun record(bytes: Int) {
        count += bytes
        if (count > MAX_FEED_BYTES) throw FeedParseException("订阅响应超过 16 MiB")
    }
}

internal object FeedValues {
    private val fractionalDate = Regex("(T\\d{2}:\\d{2}:\\d{2})\\.(\\d+)(?=Z|[+-]\\d{2}:?\\d{2}$)")
    fun url(value: String?, base: String): String? = value?.trim()?.takeIf { it.isNotEmpty() }
        ?.let { base.toHttpUrlOrNull()?.resolve(it)?.toString() }
        ?.let { runCatching { FeedIdentity.canonicalSource(it) }.getOrNull() }

    fun duration(value: String): Double {
        val pieces = value.trim().split(':')
        if (pieces.size !in 1..3) return 0.0
        val values = pieces.map { it.toDoubleOrNull() ?: return 0.0 }
        if (values.any { !it.isFinite() || it < 0 }) return 0.0
        if (values.size > 1 && values.drop(1).any { it >= 60 }) return 0.0
        return values.fold(0.0) { result, part -> result * 60 + part }
            .takeIf { it.isFinite() } ?: 0.0
    }

    fun date(value: String): Long {
        val date = fractionalDate.replace(value.trim()) {
            it.groupValues[1] + "." + it.groupValues[2].padEnd(3, '0').take(3)
        }
        if (date.isEmpty()) return 0
        // SimpleDateFormat works without java.time/core-library desugaring.
        val formats = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX", "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mmXXX", "yyyy-MM-dd'T'HH:mm:ss.SSSZ", "yyyy-MM-dd'T'HH:mm:ssZ",
            "EEE, dd MMM yyyy HH:mm:ss Z", "EEE, dd MMM yyyy HH:mm Z",
            "dd MMM yyyy HH:mm:ss Z", "dd MMM yyyy HH:mm Z",
            "EEE, dd MMM yy HH:mm:ss Z", "yyyy-MM-dd",
        )
        for (pattern in formats) {
            val formatter = SimpleDateFormat(pattern, Locale.US).apply {
                isLenient = false
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val position = ParsePosition(0)
            val parsed = formatter.parse(date, position)
            if (parsed != null && position.index == date.length) return parsed.time
        }
        return 0
    }
}

/** Plain text only. Block breaks survive; script/style content and attributes never do. */
internal object FeedText {
    private val blockTags = setOf("p", "div", "br", "hr", "li", "ul", "ol", "h1", "h2", "h3", "h4", "h5", "h6", "blockquote", "section", "article", "pre", "tr")
    private val horizontalSpace = Regex("[\\t\\x0B\\f\\r ]+")
    private val blankLines = Regex("\n{3,}")
    private val entities = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|[A-Za-z]+);")
    private val named = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'",
        "nbsp" to " ", "copy" to "©", "reg" to "®", "hellip" to "…",
        "ndash" to "–", "mdash" to "—", "lsquo" to "‘", "rsquo" to "’",
        "ldquo" to "“", "rdquo" to "”", "bull" to "•", "middot" to "·",
    )

    fun clean(html: String): String {
        // Scan once rather than repeatedly backtracking over malformed/unterminated HTML.
        val stripped = StringBuilder()
        var offset = 0
        while (offset < html.length) {
            if (html[offset] != '<') {
                stripped.append(html[offset++])
                continue
            }
            if (html.startsWith("<!--", offset)) {
                val end = html.indexOf("-->", offset + 4)
                if (end < 0) break
                offset = end + 3
                continue
            }
            var nameStart = offset + 1
            if (nameStart < html.length && html[nameStart] == '/') nameStart++
            var nameEnd = nameStart
            while (nameEnd < html.length && html[nameEnd].isLetterOrDigit()) nameEnd++
            if (nameEnd == nameStart) {
                stripped.append(html[offset++])
                continue
            }
            val tagEndIndex = tagEnd(html, nameEnd)
            if (tagEndIndex < 0) {
                stripped.append(html, offset, html.length)
                break
            }
            val name = html.substring(nameStart, nameEnd).lowercase()
            if ((name == "script" || name == "style" || name == "noscript") && html[offset + 1] != '/') {
                val closing = html.indexOf("</$name", tagEndIndex + 1, ignoreCase = true)
                if (closing < 0) break
                val closingEnd = tagEnd(html, closing + name.length + 2)
                if (closingEnd < 0) break
                offset = closingEnd + 1
                continue
            }
            if (name in blockTags) stripped.append('\n')
            offset = tagEndIndex + 1
        }
        return entities.replace(stripped) { match ->
            val entity = match.groupValues[1]
            val codePoint = when {
                entity.startsWith("#x", ignoreCase = true) -> entity.drop(2).toIntOrNull(16)
                entity.startsWith('#') -> entity.drop(1).toIntOrNull()
                else -> null
            }
            when {
                codePoint != null && Character.isValidCodePoint(codePoint) &&
                    codePoint !in 0xD800..0xDFFF && codePoint != 0 -> String(Character.toChars(codePoint))
                else -> named[entity] ?: match.value
            }
        }.replace("\r\n", "\n").replace('\r', '\n').replace('\u00a0', ' ').lineSequence()
            .map { it.replace(horizontalSpace, " ").trim() }
            .joinToString("\n").replace(blankLines, "\n\n").trim()
    }

    private fun tagEnd(html: String, start: Int): Int {
        var quote: Char? = null
        for (index in start until html.length) {
            val char = html[index]
            if (quote != null) {
                if (char == quote) quote = null
            } else if (char == '\'' || char == '"') {
                quote = char
            } else if (char == '>') {
                return index
            }
        }
        return -1
    }
}
