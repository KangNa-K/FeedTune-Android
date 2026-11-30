package cc.feedtune.android.text

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class TextDocumentSourceTest {
    @Test fun parsingPreservesOuterBomNewlinesWhitespaceAndMimeParameters() {
        val raw = "\uFEFF  [offset:250]\r\n[00:01.00]第一句\r\n[00:03.00]第二句  \r\n"
        val mime = "Text/LRC; charset=UTF-8"
        val result = TextDocumentParser.parse("lyrics.lrc", raw, mime)
        assertEquals(raw, result.originalContent)
        assertEquals(mime, result.originalContentType)
        assertEquals(250L, result.offsetMs)
        assertEquals(listOf("第一句", "第二句"), result.cues.map { it.text })
    }

    @Test fun iosEnvelopeIsStoredOutsideWhileInnerLyricsAndMimeDriveParsing() {
        val inner = "[offset:-300]\r\n[00:01]歌詞\r\n"
        val raw = JSONObject().put("_feedTuneOriginalLyrics", inner)
            .put("_feedTuneOriginalContentType", "text/lrc")
            .put("_feedTuneMusicMatch", JSONObject().put("title", "歌曲").put("artist", "歌手"))
            .toString(2)
        // Backups may retain an LRC filename even though the outer source is JSON.
        val result = TextDocumentParser.parse("old-name.lrc", raw, "application/json; charset=utf-8")
        assertEquals(raw, result.originalContent)
        assertEquals("application/json; charset=utf-8", result.originalContentType)
        assertEquals("歌詞", result.cues.single().text)
        assertEquals(-300L, result.offsetMs)
        assertNotEquals(inner, result.originalContent)
    }

    @Test fun selectedYrcStoresSongMetadataAndOriginalWordTimingTogether() {
        val transcript = LyricsTranscriptBuilder.build("", "[1000,1500](1000,500,0)Hello (1600,900,0)world")!!
        val selection = LyricsSelection(LyricsProvider.NETEASE, "42", "Song", "Artist", "Album",
            "https://p1.music.126.net/art.jpg", 180.0, transcript)
        val raw = selection.documentJson()
        val result = TextDocumentParser.parse(selection.filename, raw, "application/json")
        assertEquals(raw, result.originalContent)
        assertEquals("application/json", result.originalContentType)
        assertEquals(listOf(1000L, 1600L), result.cues.single().words.map { it.startMs })
        val saved = JSONObject(result.originalContent!!)
        assertEquals(transcript, saved.getString("_feedTuneOriginalLyrics"))
        assertEquals("Artist", saved.getJSONObject("_feedTuneMusicMatch").getString("artist"))
        assertEquals("Album", saved.getJSONObject("_feedTuneAndroidMusicMatch").getString("album"))
        assertEquals(180.0, saved.getJSONObject("_feedTuneAndroidMusicMatch").getDouble("durationSeconds"), 0.0)
    }

    @Test fun unknownSourceMimeRemainsUnknownEvenWhenFormatIsRecognized() {
        val raw = "[00:01]First\n[00:03]Next"
        val result = TextDocumentParser.parse("local.lrc", raw)
        assertNull(result.originalContentType)
        assertEquals(raw, result.originalContent)
        assertEquals(listOf(1000L, 3000L), result.cues.map { it.startMs })
    }

    @Test fun chapterJsonAlsoRetainsItsUnmodifiedSource() {
        val raw = """{ "version":"1.2.0", "chapters":[ {"startTime":1.25,"title":"Chapter"} ] }"""
        val result = TextDocumentParser.parse("chapters.json", raw, "application/chapters+json")
        assertEquals(raw, result.originalContent)
        assertEquals("application/chapters+json", result.originalContentType)
        assertEquals(1250L, result.chapters.single().startMs)
    }
}
