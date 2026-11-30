package cc.feedtune.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class FeedXmlParserTest {
    private fun parse(xml: String): ParsedFeed = XmlFeedParser().parse(
        ByteArrayInputStream(xml.toByteArray()), "https://example.com/catalog/feed.xml",
    )

    @Test fun rssParsesEnclosureNamespacesArtworkDurationAndPlainDescriptions() {
        val feed = parse("""
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"
                xmlns:content="http://purl.org/rss/1.0/modules/content/">
              <channel><title>中文 &amp; Podcast</title><description><![CDATA[<p>简介&nbsp;内容</p>]]></description>
                <itunes:author>作者</itunes:author><itunes:image href="../cover.jpg"/>
                <item><guid isPermaLink="false">opaque&amp;guid</guid><title>第一集</title>
                  <enclosure url="../audio/1.mp3?token=a%2Fb" type="audio/mpeg"/>
                  <itunes:duration>01:02:03.5</itunes:duration>
                  <pubDate>Tue, 14 Nov 2023 22:13:20 +0000</pubDate>
                  <description>简短摘要</description>
                  <content:encoded><![CDATA[<p>Hello &amp; world</p><script>bad()</script><p>你好&#33;</p>]]></content:encoded>
                  <itunes:image href="episode.jpg"/>
                </item>
              </channel>
            </rss>
        """.trimIndent())
        assertEquals("中文 & Podcast", feed.title)
        assertEquals("简介 内容", feed.description)
        assertEquals("作者", feed.author)
        assertEquals("https://example.com/cover.jpg", feed.artworkUrl)
        val episode = feed.episodes.single()
        assertEquals("opaque&guid", episode.guid)
        assertEquals("https://example.com/audio/1.mp3?token=a%2Fb", episode.audioUrl)
        assertEquals(3723.5, episode.durationSeconds, 0.0)
        assertEquals(1_700_000_000_000, episode.publishedAt)
        assertEquals("https://example.com/catalog/episode.jpg", episode.artworkUrl)
        assertTrue(episode.description.contains("Hello & world"))
        assertTrue(episode.description.contains("你好!"))
        assertFalse(episode.description.contains("bad"))
        assertFalse(episode.description.contains('<'))
    }

    @Test fun fullItunesShowNotesSurviveShortRssDescriptionInEitherOrder() {
        val short = "<description>本期摘要</description>"
        val full = "<itunes:summary><![CDATA[<p>节目完整简介</p><p>00:00 开场<br/>00:30 深入话题</p>]]></itunes:summary>"
        for (fields in listOf(short + full, full + short)) {
            val episode = parse("""<rss xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel>
                <item><guid>notes</guid>$fields<enclosure url="episode.mp3"/><itunes:duration>60</itunes:duration></item>
                </channel></rss>""").episodes.single()
            assertTrue(episode.description.startsWith("节目完整简介"))
            assertEquals(listOf("开场", "深入话题"), cc.feedtune.android.text.DescriptionChapterParser
                .parse(episode.description, 60_000).map { it.title })
        }
    }

    @Test fun atomResolvesInheritedXmlBaseAndXhtmlAuthorAndDateOffsets() {
        val feed = parse("""
            <feed xmlns="http://www.w3.org/2005/Atom" xml:base="https://cdn.example/podcasts/">
              <title>Atom 节目</title><author><name>Atom 作者</name></author><logo>cover.png</logo>
              <entry xml:base="season-1/">
                <id>urn:episode:1</id><title>第一章</title><author><name>嘉宾</name></author>
                <link rel="alternate" href="page.html"/>
                <link rel="enclosure" type="image/jpeg" href="ignore.jpg"/>
                <link rel="enclosure" type="audio/mp4" href="../one.m4a"/>
                <published>2023-11-15T06:13:20+08:00</published>
                <updated>2024-01-01T00:00:00Z</updated>
                <content type="xhtml"><div xmlns="http://www.w3.org/1999/xhtml"><p>甲</p><p>乙</p></div></content>
              </entry>
            </feed>
        """.trimIndent())
        assertEquals("Atom 作者", feed.author)
        assertEquals("https://cdn.example/podcasts/cover.png", feed.artworkUrl)
        val entry = feed.episodes.single()
        assertEquals("嘉宾", entry.author)
        assertEquals("https://cdn.example/podcasts/one.m4a", entry.audioUrl)
        assertEquals(1_700_000_000_000, entry.publishedAt)
        assertEquals("甲\n\n乙", entry.description)
    }

    @Test fun urlFallbackDoesNotDependOnTitleAndDuplicateGuidsKeepFirst() {
        val feed = parse("""
            <rss><channel><title>Test</title>
              <item><title>Old</title><enclosure url="one.mp3"/></item>
              <item><title>New</title><enclosure url="one.mp3"/></item>
              <item><guid>same</guid><title>A</title><enclosure url="two.mp3"/></item>
              <item><guid>same</guid><title>B</title><enclosure url="three.mp3"/></item>
              <item><guid>no-audio</guid><enclosure type="image/png" url="cover.png"/></item>
              <item><enclosure url="file:///tmp/audio.mp3"/></item>
            </channel></rss>
        """.trimIndent())
        assertEquals(2, feed.episodes.size)
        assertEquals("https://example.com/catalog/one.mp3", feed.episodes.first().guid)
        assertEquals("A", feed.episodes.last().title)
    }

    @Test fun emptyValidFeedIsAcceptedButHtmlMalformedAndMissingChannelAreRejected() {
        assertTrue(parse("<rss><channel><title>Empty</title></channel></rss>").episodes.isEmpty())
        listOf("<html><body>login</body></html>", "<rss/>", "<rss><channel><item>").forEach { input ->
            assertThrows(FeedParseException::class.java) { parse(input) }
        }
    }

    @Test fun rejectsAllDoctypesIncludingExternalInternalAndUnusedDeclarations() {
        listOf(
            "<!DOCTYPE rss SYSTEM 'http://127.0.0.1:9/never-fetch'>",
            "<!DOCTYPE rss [<!ENTITY secret SYSTEM 'file:///etc/passwd'>]>",
            "<!DOCTYPE rss [<!ENTITY a '123'><!ENTITY b '&a;&a;'>]>",
            "<!DOCTYPE rss>",
        ).forEach { doctype ->
            assertThrows(FeedParseException::class.java) {
                parse("$doctype<rss><channel><title>safe</title></channel></rss>")
            }
        }
        assertThrows(FeedParseException::class.java) { parse("<rss><channel><title>&undefined;</title></channel></rss>") }
    }

    @Test fun byteEntryAndDepthLimitsRejectRatherThanSilentlyTruncate() {
        val start = "<rss><channel><title>"
        val end = "</title></channel></rss>"
        val exact = start + "a".repeat(MAX_FEED_BYTES.toInt() - start.length - end.length) + end
        assertEquals(MAX_FEED_BYTES, exact.toByteArray().size.toLong())
        assertTrue(parse(exact).title.isNotEmpty())
        assertThrows(FeedParseException::class.java) { parse(exact.replace("</title>", "a</title>")) }
        val entries = "<item><guid>x</guid><enclosure url='x.mp3'/></item>".repeat(MAX_FEED_ENTRIES)
        assertEquals(1, parse("<rss><channel>$entries</channel></rss>").episodes.size)
        assertThrows(FeedParseException::class.java) { parse("<rss><channel>$entries<item/></channel></rss>") }
        assertThrows(FeedParseException::class.java) {
            parse("<rss><channel>" + "<x>".repeat(65) + "</x>".repeat(65) + "</channel></rss>")
        }
    }

    @Test fun durationAndDateParsingRejectInvalidNumbersAndUseUtcWithoutOffset() {
        assertEquals(90.25, FeedValues.duration("90.25"), 0.0)
        assertEquals(90.0, FeedValues.duration("1:30"), 0.0)
        listOf("NaN", "Infinity", "-2", "1:99", "x", "1:2:3:4").forEach {
            assertEquals(0.0, FeedValues.duration(it), 0.0)
        }
        assertEquals(0L, FeedValues.date("not a date"))
        assertEquals(0L, FeedValues.date("2023-02-31"))
        assertEquals(1_699_920_000_000, FeedValues.date("2023-11-14"))
        assertEquals(1_700_000_000_123, FeedValues.date("2023-11-14T22:13:20.123456Z"))
        assertEquals(1_700_000_000_100, FeedValues.date("2023-11-14T22:13:20.1Z"))
    }

    @Test fun itunesArtworkWinsOverLegacyRssImageRegardlessOfElementOrder() {
        val feed = parse("""
            <rss xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel><title>Art</title>
              <itunes:image href="itunes.jpg"/><image><url>legacy.jpg</url></image>
            </channel></rss>
        """.trimIndent())
        assertEquals("https://example.com/catalog/itunes.jpg", feed.artworkUrl)
    }

    @Test fun htmlCleanerDropsUnterminatedScriptsAndPreservesQuotedTagBoundaries() {
        assertEquals("Before", FeedText.clean("<p title='1 > 0'>Before</p><script>never show"))
        assertEquals("A & B © 🙂", FeedText.clean("A &amp; B &copy; &#x1F642;"))
        assertEquals("1 < 2", FeedText.clean("1 < 2"))
    }

    @Test fun resourceUrlsWithCredentialsAreRejectedAndNeverStored() {
        val feed = parse("""
            <rss xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel><title>Test</title>
              <itunes:image href="https://user:secret@example.com/cover.jpg"/>
              <item><guid>bad</guid><enclosure url="https://user:secret@example.com/audio.mp3"/></item>
              <item><guid>good</guid><enclosure url="good.mp3"/></item>
            </channel></rss>
        """.trimIndent())
        assertEquals(null, feed.artworkUrl)
        assertEquals("good", feed.episodes.single().guid)
        assertThrows(IllegalArgumentException::class.java) {
            XmlFeedParser().parse(ByteArrayInputStream("<rss/>".toByteArray()), "https://user:secret@example.com/feed")
        }
    }
}
