package cc.feedtune.android.transfer

import cc.feedtune.android.data.FeedIdentity
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.ext.DefaultHandler2
import java.io.IOException
import java.io.InputStream
import javax.xml.parsers.ParserConfigurationException
import javax.xml.parsers.SAXParserFactory

data class OpmlSubscription(val url: String, val title: String?)

data class OpmlDocument(
    val subscriptions: List<OpmlSubscription>,
    val duplicateCount: Int = 0,
    val invalidCount: Int = 0,
) {
    val urls: List<String> get() = subscriptions.map(OpmlSubscription::url)
}

class OpmlParseException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Parses the whole document before returning; the caller owns [InputStream] and must close it.
 * URLs retain the first source's request path/query; only identity is normalized for deduplication.
 * The 500-item limit includes duplicate/invalid xmlUrl outlines, but excludes folders without xmlUrl.
 */
class OpmlParser {
    @Throws(OpmlParseException::class)
    fun parse(input: InputStream): OpmlDocument {
        try {
            val handler = DocumentHandler()
            val xml = SAXParserFactory.newInstance().apply {
                isNamespaceAware = true
                isValidating = false
            }.newSAXParser().xmlReader
            xml.contentHandler = handler
            xml.errorHandler = handler
            xml.entityResolver = handler
            // Mandatory, supported by JDK SAX and Android Expat: reject even an unused DTD.
            xml.setProperty("http://xml.org/sax/properties/lexical-handler", handler)
            xml.parse(InputSource(SizeLimitedStream(input)))
            return handler.document()
        } catch (exception: OpmlParseException) {
            throw exception
        } catch (exception: SAXException) {
            val cause = exception.cause
            if (cause is OpmlParseException) throw cause
            throw OpmlParseException("OPML 文件为空或 XML 格式不正确", exception)
        } catch (exception: ParserConfigurationException) {
            throw OpmlParseException("无法初始化安全的 OPML XML 解析器", exception)
        } catch (exception: IOException) {
            throw OpmlParseException("无法读取 OPML 文件", exception)
        }
    }

    private class DocumentHandler : DefaultHandler2() {
        private val subscriptions = linkedMapOf<String, OpmlSubscription>()
        private var depth = 0
        private var bodyDepth: Int? = null
        private var candidateCount = 0
        private var duplicateCount = 0
        private var invalidCount = 0

        override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
            depth++
            if (depth > MAX_DEPTH) throw OpmlParseException("OPML 的 XML 嵌套层级不能超过 64 层")
            val name = localName.ifEmpty { qName }
            if (depth == 1 && name != "opml") {
                throw OpmlParseException("文件不是有效的 OPML：根节点必须是 opml")
            }
            if (depth == 2 && name == "body") bodyDepth = depth
            val body = bodyDepth ?: return
            if (depth <= body || name != "outline") return
            val attribute = (0 until attributes.length).firstOrNull {
                attributes.getURI(it).isNullOrEmpty() &&
                    attributes.getLocalName(it).equals("xmlUrl", ignoreCase = true)
            } ?: return
            if (++candidateCount > MAX_SUBSCRIPTIONS) {
                throw OpmlParseException("单个 OPML 最多支持 500 条订阅（包含重复和无效地址）")
            }
            val raw = attributes.getValue(attribute).trim()
            val source: String
            val identity: String
            try {
                // OkHttp tolerates missing authorities such as https:///example.com; OPML must not.
                require(raw.substringAfter("://", "").takeWhile { it !in "/?#" }.isNotEmpty())
                source = FeedIdentity.canonicalSubscriptionSource(raw)
                identity = FeedIdentity.feedId(source)
            } catch (_: IllegalArgumentException) {
                invalidCount++
                return
            }
            if (subscriptions.containsKey(identity)) duplicateCount++ else {
                val title = sequenceOf("title", "text").mapNotNull { key ->
                    (0 until attributes.length).firstOrNull {
                        attributes.getURI(it).isNullOrEmpty() && attributes.getLocalName(it).equals(key, ignoreCase = true)
                    }?.let(attributes::getValue)?.trim()?.takeIf(String::isNotEmpty)
                }.firstOrNull()
                subscriptions[identity] = OpmlSubscription(source, title)
            }
        }

        override fun endElement(uri: String, localName: String, qName: String) {
            if (depth == bodyDepth) bodyDepth = null
            depth--
        }

        override fun startDTD(name: String?, publicId: String?, systemId: String?) {
            throw OpmlParseException("OPML 不支持 DTD 或自定义 XML 实体")
        }

        override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
            throw OpmlParseException("OPML 不支持外部 XML 实体")

        override fun resolveEntity(name: String?, publicId: String?, baseURI: String?, systemId: String?): InputSource =
            throw OpmlParseException("OPML 不支持外部 XML 实体")

        override fun skippedEntity(name: String) {
            throw OpmlParseException("OPML 不支持未定义的 XML 实体")
        }

        override fun error(exception: SAXParseException) { throw exception }
        override fun fatalError(exception: SAXParseException) { throw exception }

        fun document(): OpmlDocument {
            if (subscriptions.isEmpty()) {
                val detail = if (invalidCount > 0) "，发现 $invalidCount 个无效 xmlUrl" else "，需要 outline 的 xmlUrl 属性"
                throw OpmlParseException("OPML 中没有有效的 HTTP(S) 订阅地址$detail")
            }
            return OpmlDocument(subscriptions.values.toList(), duplicateCount, invalidCount)
        }
    }

    /** Bounds raw bytes for every XML encoding, without closing or buffering the caller's stream. */
    private class SizeLimitedStream(private val source: InputStream) : InputStream() {
        private var count = 0

        override fun read(): Int {
            val value = source.read()
            if (value >= 0) record(1)
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val read = source.read(buffer, offset, minOf(length, MAX_BYTES - count + 1))
            if (read > 0) record(read)
            return read
        }

        private fun record(bytes: Int) {
            count += bytes
            if (count > MAX_BYTES) throw OpmlParseException("OPML 文件不能超过 4 MiB")
        }
    }

    private companion object {
        const val MAX_BYTES = 4 * 1024 * 1024
        const val MAX_DEPTH = 64
        const val MAX_SUBSCRIPTIONS = 500
    }
}
