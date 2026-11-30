package cc.feedtune.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class FeedDocumentMetadataTest {
    @Test fun resolvesPodcastMetadataAgainstItemXmlBaseAndPrefersTimedText() {
        val feed = XmlFeedParser().parse("""
            <rss xmlns:podcast="https://podcastindex.org/namespace/1.0" xmlns:wrong="urn:wrong"><channel><title>Test</title>
              <item xml:base="https://cdn.example/season/"><guid>one</guid><enclosure url="audio.mp3"/>
                <podcast:transcript url="plain.txt" type="text/plain"/>
                <podcast:transcript url="../timed.vtt?signature=a%2Fb" type="text/vtt"/>
                <podcast:transcript url="ignore.html" type="text/html"/>
                <podcast:chapters xml:base="chapters/" url="one.json" type="application/json+chapters"/>
                <wrong:transcript url="https://wrong.example/no.vtt"/>
              </item>
              <item><guid>two</guid><enclosure url="two.mp3"/>
                <podcast:transcript url="https://user:secret@example.com/private.vtt"/>
                <podcast:chapters url="file:///etc/passwd"/>
              </item>
            </channel></rss>
        """.trimIndent().byteInputStream(), "https://example.com/rss")
        assertEquals("https://cdn.example/timed.vtt?signature=a%2Fb", feed.episodes.first().transcriptUrl)
        assertEquals("https://cdn.example/season/chapters/one.json", feed.episodes.first().chaptersUrl)
        assertNull(feed.episodes[1].transcriptUrl)
        assertNull(feed.episodes[1].chaptersUrl)
    }
}
