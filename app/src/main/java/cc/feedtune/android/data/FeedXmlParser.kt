package cc.feedtune.android.data

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.InputStream

data class ParsedFeed(
    val title: String,
    val description: String = "",
    val author: String = "",
    val artworkUrl: String? = null,
    val episodes: List<ParsedEpisode> = emptyList(),
    val nextPage: String? = null,
    val sourceEpisodeCount: Int? = null,
    /** Metadata only; Room turns paid entries into stable locators without persisting their media URLs. */
    val xiaoyuzhouCatalogue: cc.feedtune.android.accounts.XiaoyuzhouCatalogue? = null,
    /** The source enumerated the whole catalogue, so absence can establish removal. */
    val isCompleteSnapshot: Boolean = false,
)

data class ParsedEpisode(
    val guid: String,
    val title: String,
    val audioUrl: String,
    val description: String = "",
    val author: String = "",
    val artworkUrl: String? = null,
    val publishedAt: Long = 0,
    val durationSeconds: Double = 0.0,
    val transcriptUrl: String? = null,
    val chaptersUrl: String? = null,
    /** Null when the source omitted an exclusive marker; false only for an explicit negative flag. */
    val bilibiliChargeExclusive: Boolean? = null,
)

/** Input ownership stays with the caller. baseUrl is the final HTTP response URL. */
fun interface FeedParser {
    fun parse(input: InputStream, baseUrl: String): ParsedFeed

    fun parse(input: InputStream, baseUrl: String, completeSnapshot: Boolean): ParsedFeed = parse(input, baseUrl)
}

/** A fresh, namespace-aware pull parser per call; no Context, Room, or HTTP dependency. */
class XmlFeedParser : FeedParser {
    override fun parse(input: InputStream, baseUrl: String): ParsedFeed = parse(input, baseUrl, false)

    override fun parse(input: InputStream, baseUrl: String, completeSnapshot: Boolean): ParsedFeed {
        val base = FeedIdentity.canonicalSource(baseUrl)
        try {
            val xml = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }.newPullParser()
            try {
                xml.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            } catch (exception: org.xmlpull.v1.XmlPullParserException) {
                if (xml.getFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL)) throw exception
            }
            xml.setInput(FeedSizeLimitedStream(input), null)
            return Document(xml, base).read(completeSnapshot)
        } catch (exception: FeedParseException) {
            throw exception
        } catch (exception: Exception) {
            throw FeedParseException("无法解析 RSS/Atom 订阅", exception)
        }
    }

    private class Document(private val xml: XmlPullParser, private val source: String) {
        private val bases = mutableMapOf<Int, String>()

        private fun next(): Int {
            val event = xml.nextToken()
            if (event == XmlPullParser.DOCDECL) throw FeedParseException("不支持 DTD 或外部实体")
            if (event == XmlPullParser.ENTITY_REF && xml.text == null) {
                throw FeedParseException("不支持未定义的 XML 实体")
            }
            if (event == XmlPullParser.START_TAG) {
                if (xml.depth > 64) throw FeedParseException("XML 嵌套层级过深")
                val inherited = bases[xml.depth - 1] ?: source
                val own = xml.getAttributeValue(XML, "base")
                bases[xml.depth] = FeedValues.url(own, inherited) ?: inherited
            }
            return event
        }

        private fun base(): String = bases[xml.depth] ?: source
        private fun attr(name: String): String? = xml.getAttributeValue(null, name)
        private fun isElement(name: String, namespace: String = ""): Boolean =
            xml.name == name && xml.namespace.orEmpty() == namespace

        fun read(completeSnapshot: Boolean): ParsedFeed {
            while (next() != XmlPullParser.START_TAG) {
                if (xml.eventType == XmlPullParser.END_DOCUMENT) throw FeedParseException("订阅内容为空")
            }
            val atom = isElement("feed", ATOM)
            if (!atom && !isElement("rss")) throw FeedParseException("仅支持 RSS 2.0 和 Atom 订阅")
            val rootDepth = xml.depth
            val metadataDepth = if (atom) rootDepth + 1 else rootDepth + 2
            var hasChannel = atom
            var title = ""
            var description = ""
            var author = ""
            var artwork: String? = null
            var itunesArtwork: String? = null
            var entryCount = 0
            var declaredComplete = completeSnapshot
            var hasOtherPages = false
            val episodes = linkedMapOf<String, ParsedEpisode>()
            while (true) {
                when (next()) {
                    XmlPullParser.END_DOCUMENT -> break
                    XmlPullParser.START_TAG -> {
                        if (!atom && xml.depth == rootDepth + 1 && isElement("channel")) hasChannel = true
                        if (xml.depth != metadataDepth || !hasChannel) continue
                        when {
                            (atom && isElement("entry", ATOM)) || (!atom && isElement("item")) -> {
                                if (++entryCount > MAX_FEED_ENTRIES) throw FeedParseException("单次订阅最多支持 10000 个单集")
                                readEpisode(atom)?.let { episodes.putIfAbsent(it.guid, it) }
                            }
                            isElement("complete", FEED_HISTORY) -> declaredComplete = true
                            isElement("link", ATOM) && attr("rel") in HISTORY_LINKS -> hasOtherPages = true
                            isElement("title", if (atom) ATOM else "") -> title = text()
                            isElement(if (atom) "subtitle" else "description", if (atom) ATOM else "") -> description = text()
                            isElement("author", ITUNES) || isElement("managingEditor") || isElement("creator", DC) -> author = text()
                            atom && isElement("author", ATOM) -> author = atomAuthor()
                            isElement("image", ITUNES) -> itunesArtwork = FeedValues.url(attr("href"), base()) ?: itunesArtwork
                            !atom && isElement("image") -> artwork = rssImage() ?: artwork
                            atom && (isElement("logo", ATOM) || isElement("icon", ATOM)) -> {
                                val imageBase = base()
                                val candidate = FeedValues.url(text(), imageBase)
                                if (artwork == null || xml.name == "logo") artwork = candidate ?: artwork
                            }
                        }
                    }
                }
            }
            if (!hasChannel) throw FeedParseException("RSS 缺少 channel")
            return ParsedFeed(title.ifBlank { source }, description, author, itunesArtwork ?: artwork, episodes.values.toList(),
                isCompleteSnapshot = declaredComplete && !hasOtherPages && entryCount == episodes.size)
        }

        private fun readEpisode(atom: Boolean): ParsedEpisode? {
            val depth = xml.depth
            var guid = ""
            var title = ""
            var summary = ""
            var itunesSummary = ""
            var content = ""
            var author = ""
            var artwork: String? = null
            var audio: String? = null
            var published = 0L
            var updated = 0L
            var duration = 0.0
            var transcript: String? = null
            var transcriptRank = -1
            var chapters: String? = null
            while (true) {
                val event = next()
                if (event == XmlPullParser.END_DOCUMENT) throw FeedParseException("单集 XML 未闭合")
                if (event == XmlPullParser.END_TAG && xml.depth == depth) break
                if (event != XmlPullParser.START_TAG || xml.depth != depth + 1) continue
                when {
                    isElement("transcript", PODCAST) -> {
                        val candidate = FeedValues.url(attr("url"), base())
                        val type = attr("type").orEmpty().substringBefore(';').trim().lowercase()
                        val rank = when (type) {
                            "text/vtt", "application/x-subrip", "application/ttml+xml", "application/srt",
                            "text/srt", "text/lrc", "application/x-lrc" -> 2
                            "text/plain" -> 1
                            else -> 0
                        }
                        if (candidate != null && rank > transcriptRank) {
                            transcript = candidate
                            transcriptRank = rank
                        }
                    }
                    isElement("chapters", PODCAST) -> chapters = FeedValues.url(attr("url"), base()) ?: chapters
                    isElement(if (atom) "id" else "guid", if (atom) ATOM else "") -> guid = rawText().trim()
                    isElement("title", if (atom) ATOM else "") -> title = text()
                    isElement(if (atom) "summary" else "description", if (atom) ATOM else "") -> summary = text()
                    isElement("summary", ITUNES) -> itunesSummary = text()
                    isElement("encoded", CONTENT) || (atom && isElement("content", ATOM)) -> content = text()
                    isElement("author", ITUNES) || isElement("author") || isElement("creator", DC) -> author = text()
                    atom && isElement("author", ATOM) -> author = atomAuthor()
                    isElement("image", ITUNES) -> artwork = FeedValues.url(attr("href"), base()) ?: artwork
                    isElement("duration", ITUNES) -> duration = FeedValues.duration(rawText())
                    isElement("pubDate") || (atom && isElement("published", ATOM)) || isElement("date", DC) -> published = FeedValues.date(rawText())
                    atom && isElement("updated", ATOM) -> updated = FeedValues.date(rawText())
                    (!atom && isElement("enclosure")) ||
                        (atom && isElement("link", ATOM) && attr("rel") == "enclosure") -> {
                        val type = attr("type").orEmpty().substringBefore(';').trim().lowercase()
                        val candidate = FeedValues.url(attr(if (atom) "href" else "url"), base())
                        if (audio == null && (type.isEmpty() || type.startsWith("audio/") || type in AUDIO_TYPES)) audio = candidate
                    }
                }
            }
            val audioUrl = audio ?: return null
            return ParsedEpisode(
                // Never derive identity from mutable title/date; URL is the last-resort RSS key.
                guid.ifBlank { audioUrl }, title.ifBlank { guid.ifBlank { audioUrl.substringAfterLast('/') } },
                audioUrl, content.ifBlank { if (itunesSummary.length > summary.length) itunesSummary else summary }, author, artwork,
                published.takeIf { it != 0L } ?: updated, duration,
                transcript, chapters,
            )
        }

        private fun atomAuthor(): String {
            val depth = xml.depth
            var name = ""
            while (true) {
                val event = next()
                if (event == XmlPullParser.END_DOCUMENT) throw FeedParseException("author XML 未闭合")
                if (event == XmlPullParser.END_TAG && xml.depth == depth) return name
                if (event == XmlPullParser.START_TAG && xml.depth == depth + 1 && isElement("name", ATOM)) name = text()
            }
        }

        private fun rssImage(): String? {
            val depth = xml.depth
            var image: String? = null
            while (true) {
                val event = next()
                if (event == XmlPullParser.END_DOCUMENT) throw FeedParseException("image XML 未闭合")
                if (event == XmlPullParser.END_TAG && xml.depth == depth) return image
                if (event == XmlPullParser.START_TAG && xml.depth == depth + 1 && isElement("url")) {
                    val imageBase = base()
                    image = FeedValues.url(rawText(), imageBase)
                }
            }
        }

        private fun skip() { rawText() }
        private fun text(): String = FeedText.clean(rawText())

        private fun rawText(): String {
            val depth = xml.depth
            val result = StringBuilder()
            while (true) {
                when (next()) {
                    XmlPullParser.END_DOCUMENT -> throw FeedParseException("文本 XML 未闭合")
                    XmlPullParser.END_TAG -> {
                        if (xml.depth == depth) return result.toString()
                        result.append("</").append(xml.name).append('>')
                    }
                    XmlPullParser.START_TAG -> result.append('<').append(xml.name).append('>')
                    XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.ENTITY_REF,
                    XmlPullParser.IGNORABLE_WHITESPACE -> result.append(xml.text.orEmpty())
                }
            }
        }
    }

    private companion object {
        const val ATOM = "http://www.w3.org/2005/Atom"
        const val FEED_HISTORY = "http://purl.org/syndication/history/1.0"
        val HISTORY_LINKS = setOf("next", "previous", "prev-archive", "next-archive")
        const val ITUNES = "http://www.itunes.com/dtds/podcast-1.0.dtd"
        const val CONTENT = "http://purl.org/rss/1.0/modules/content/"
        const val DC = "http://purl.org/dc/elements/1.1/"
        const val XML = "http://www.w3.org/XML/1998/namespace"
        const val PODCAST = "https://podcastindex.org/namespace/1.0"
        val AUDIO_TYPES = setOf("application/octet-stream", "application/ogg", "application/vnd.apple.mpegurl", "application/x-mpegurl")
    }
}
