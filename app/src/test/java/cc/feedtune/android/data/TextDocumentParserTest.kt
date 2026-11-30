package cc.feedtune.android.data

import cc.feedtune.android.text.DocumentParseException
import cc.feedtune.android.text.MAX_DOCUMENT_BYTES
import cc.feedtune.android.text.MAX_DOCUMENT_CUES
import cc.feedtune.android.text.TextDocumentParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class TextDocumentParserTest {
    @Test fun enhancedLrcKeepsWordTimesRepeatedLinesOffsetsAndUnknownFinalEnd() {
        val parsed = TextDocumentParser.parse("lyrics.lrc", """
            [ar:Artist]
            [offset:-250]
            [00:01.00][00:05.00]<00:01.00>Hello <00:01.50>world<00:02.00>
            [00:03.00]Next line
            [00:07.00]Last line
        """.trimIndent())
        assertEquals(-250L, parsed.offsetMs)
        assertEquals(listOf(1000L, 3000L, 5000L, 7000L), parsed.cues.map { it.startMs })
        assertEquals("Hello world", parsed.cues.first().text)
        assertEquals(listOf(1000L, 1500L), parsed.cues.first().words.map { it.startMs })
        assertEquals(listOf(1500L, 2000L), parsed.cues.first().words.map { it.endMs })
        assertEquals(listOf(5500L, 6000L), parsed.cues[2].words.map { it.endMs })
        assertEquals(-1L, parsed.cues.last().endMs)
        // Metadata before the first timestamp must not misclassify an extensionless response as JSON.
        assertEquals(4, TextDocumentParser.parse("https://cdn.example/transcript", "[ar:A]\n" + "[00:01]x\n".repeat(4)).cues.size)
    }

    @Test fun srtAndVttKeepOverlapsMultilineTextAndIgnoreVttMetadata() {
        val srt = TextDocumentParser.parse("sub.srt", "\uFEFF1\r\n00:00:01,125 --> 00:00:03,500\r\n<b>甲</b>\r\n乙\r\n\r\n2\r\n00:00:02,000 --> 00:00:04,000\r\n丙")
        assertEquals(1125L, srt.cues[0].startMs)
        assertEquals(3500L, srt.cues[0].endMs)
        assertEquals("甲\n乙", srt.cues[0].text)
        val vtt = TextDocumentParser.parse("signed-resource", """
            WEBVTT

            NOTE ignored
            publisher metadata

            STYLE
            ::cue { color: red; }

            identifier
            00:01.010 --> 00:02.020 align:start
            <v Speaker>Hello &amp; world</v>
        """.trimIndent(), "text/vtt; charset=utf-8")
        assertEquals(1010L, vtt.cues.single().startMs)
        assertEquals(2020L, vtt.cues.single().endMs)
        assertEquals("Hello & world", vtt.cues.single().text)
    }

    @Test fun ttmlInheritsContainerTimesParsesFrameAndTickTimesAndTimedSpans() {
        val document = TextDocumentParser.parse("words.ttml", """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttp="http://www.w3.org/ns/ttml#parameter" ttp:frameRate="25" ttp:tickRate="100">
              <body begin="1s"><div begin="2s" end="20s">
                <p begin="1s" dur="2s"><span begin="0s" dur="500ms">甲</span><span begin="50t" dur="25f">乙</span></p>
                <p begin="00:00:05:12" end="00:00:07.000">后续<br/>第二行</p>
              </div></body>
            </tt>
        """.trimIndent())
        val cue = document.cues.first()
        assertEquals(4000L, cue.startMs)
        assertEquals(6000L, cue.endMs)
        assertEquals("甲乙", cue.text)
        assertEquals(listOf(4000L, 4500L), cue.words.map { it.startMs })
        assertEquals(listOf(4500L, 5500L), cue.words.map { it.endMs })
        assertEquals(8480L, document.cues[1].startMs)
        assertEquals(10_000L, document.cues[1].endMs)
        assertEquals("后续\n第二行", document.cues[1].text)
    }

    @Test fun ttmlRejectsEveryDoctypeAndExternalEntitiesAndExcessiveDepth() {
        val valid = "<tt xmlns='http://www.w3.org/ns/ttml'><body><p begin='0s' end='1s'>safe</p></body></tt>"
        listOf("<!DOCTYPE tt>", "<!DOCTYPE tt SYSTEM 'http://127.0.0.1:9/never'>",
            "<!DOCTYPE tt [<!ENTITY secret SYSTEM 'file:///etc/passwd'>]>",
            "<!DOCTYPE tt [<!ENTITY a 'x'><!ENTITY b '&a;&a;'>]>").forEach { declaration ->
            assertThrows(DocumentParseException::class.java) { TextDocumentParser.parse("x.ttml", declaration + valid) }
        }
        assertThrows(DocumentParseException::class.java) {
            TextDocumentParser.parse("x.ttml", valid.replace("safe", "&undefined;"))
        }
        assertThrows(DocumentParseException::class.java) {
            TextDocumentParser.parse("x.ttml", valid.replace("safe", "<span>".repeat(65) + "x" + "</span>".repeat(65)))
        }
        assertThrows(DocumentParseException::class.java) {
            TextDocumentParser.parse("x.ttml", valid.replace("<body>", "<body timeContainer='seq'>"))
        }
    }

    @Test fun chapterJsonSortsSecondsAndInfersEndsWithoutInventingLastDuration() {
        val parsed = TextDocumentParser.parse("chapters.json", """{"version":"1.2.0","chapters":[
            {"startTime":12.125,"title":"第二章"},{"startTime":0,"title":"开篇"},{"startTime":30,"title":"结尾","endTime":40.5}]}""")
        assertEquals(listOf(0L, 12125L, 30000L), parsed.chapters.map { it.startMs })
        assertEquals(listOf(12125L, 30000L, 40500L), parsed.chapters.map { it.endMs })
        assertEquals(-1L, TextDocumentParser.parse("x.json", """[{"startTime":1,"title":"A"}]""").chapters.single().endMs)
        assertEquals(0L, TextDocumentParser.parse("x.json", """[{"startTime":"1e-2147483647"}]""").chapters.single().startMs)
        listOf("""{"chapters":[{"startTime":-1}]}""", """{"chapters":[{"startTime":"NaN"}]}""",
            """{"chapters":[{"startTime":0},{"startTime":0}]}""", """{"chapters":[{"startTime":0,"endTime":5},{"startTime":2}]}""").forEach {
            assertThrows(DocumentParseException::class.java) { TextDocumentParser.parse("x.json", it) }
        }
    }

    @Test fun byteCountEntryDepthAndTimingLimitsRejectWithoutTruncation() {
        assertEquals(MAX_DOCUMENT_BYTES, TextDocumentParser.parse("x.txt", "a".repeat(MAX_DOCUMENT_BYTES)).cues.single().text.length)
        assertThrows(DocumentParseException::class.java) { TextDocumentParser.parse("x.txt", "a".repeat(MAX_DOCUMENT_BYTES + 1)) }
        assertThrows(DocumentParseException::class.java) { TextDocumentParser.parse("x.txt", "中".repeat(MAX_DOCUMENT_BYTES / 3 + 1)) }
        assertThrows(DocumentParseException::class.java) { TextDocumentParser.parse("x.lrc", "[00:01]x\n".repeat(MAX_DOCUMENT_CUES + 1)) }
        assertThrows(DocumentParseException::class.java) { TextDocumentParser.parse("x.json", "[".repeat(65) + "0" + "]".repeat(65)) }
        listOf("[00:61]bad", "[offset:999999999999999999999]\n[00:01]x", "[00:01]<00:02>x<00:01>y").forEach {
            assertThrows(DocumentParseException::class.java) { TextDocumentParser.parse("x.lrc", it) }
        }
        assertThrows(DocumentParseException::class.java) { TextDocumentParser.parse("x.srt", "1\n00:00:02,000 --> 00:00:01,000\nx") }
        assertThrows(DocumentParseException::class.java) { TextDocumentParser.parse("endpoint", "<html>Login</html>", "text/html") }
        assertTrue(TextDocumentParser.parse("notes.txt", "这是本地文本").cues.single().startMs < 0)
    }
}
