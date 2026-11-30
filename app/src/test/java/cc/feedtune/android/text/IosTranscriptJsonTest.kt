package cc.feedtune.android.text

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class IosTranscriptJsonTest {
    private fun parse(json: String, paragraphs: Boolean = false) =
        TextDocumentParser.parse("transcript.json", json, "application/json", paragraphs)

    @Test fun iosLocalTranscriptUsesSecondsAndPreservesParagraphTimingTextAndWords() {
        val parsed = parse("""{"version":"1.0","segments":[
            {"startTime":1.125,"endTime":4,"body":"Hello world","words":[
                {"startTime":1.5,"endTime":2,"body":"Hello "},{"startTime":2.5,"endTime":4,"body":"world"}]},
            {"startTime":4,"endTime":8,"body":"下一段。","words":[]}
        ]}""", paragraphs = true)
        assertEquals(listOf(1125L, 4000L), parsed.cues.map { it.startMs })
        assertEquals("Hello world", parsed.cues.first().text)
        assertEquals(listOf(1500L, 2500L), parsed.cues.first().words.map { it.startMs })
        assertEquals(listOf(2000L, 4000L), parsed.cues.first().words.map { it.endMs })
        assertEquals(0L, parsed.offsetMs)
    }

    @Test fun snakeCaseRelativeCharacterTimingsAndSpeakerAreNormalized() {
        val cue = parse("""{"transcript":[{"start_time":"12","end_time":"15","text":"逐字稿","speaker_name":" 主持 ","translation":"Transcript","word_timings":[
            {"start_time":"0","end_time":1,"character":"逐"},
            {"start":1,"end":2,"token":"字"},{"startTime":2,"endTime":3,"text":"稿"}
        ]}]}""").cues.single()
        assertEquals("主持", cue.speaker)
        assertEquals("Transcript", cue.translation)
        assertEquals(listOf(12000L, 13000L, 14000L), cue.words.map { it.startMs })
        assertEquals(listOf(13000L, 14000L, 15000L), cue.words.map { it.endMs })
    }

    @Test fun absoluteTimingsAreNotShiftedAndSpeakerSwitchWithinParagraphSplitsRows() {
        val parsed = parse("""{"lines":[{"start":10,"end":14,"body":"甲乙丙","speaker":"主持","tokens":[
            {"start":10,"end":11,"word":"甲"},{"start":11,"end":12,"word":"乙","speaker":"嘉宾"},
            {"start":12,"end":14,"word":"丙","speaker_name":"主持"}]}]}""")
        assertEquals(listOf("甲", "乙", "丙"), parsed.cues.map { it.text })
        assertEquals(listOf("主持", "嘉宾", "主持"), parsed.cues.map { it.speaker })
        assertEquals(listOf(10000L, 11000L, 12000L), parsed.cues.map { it.startMs })
    }

    @Test fun paragraphGranularityKeepsNewlinesWhitespaceAndLanguageSwitches() {
        val parsed = parse("""{"segmentGranularity":"paragraph","segments":[
            {"startTime":0,"endTime":2,"body":"[Music]\n"},
            {"startTime":2,"endTime":5,"body":"The CEO speaks.","speaker":"主持"},
            {"startTime":5,"endTime":8,"body":"第一段。\n\n第二段。","speaker":"嘉宾","translation":"Commentary"}
        ]}""")
        assertEquals(listOf("[Music]", "The CEO speaks.", "第一段。\n\n第二段。"), parsed.cues.map { it.text })
        assertEquals(listOf("", "主持", "嘉宾"), parsed.cues.map { it.speaker })
        assertEquals("Commentary", parsed.cues.last().translation)
    }

    @Test fun legacyFlatWordStreamUsesNewlinesAndSpeakerChangesAsBoundaries() {
        val parsed = parse("""[{"startTime":0.5,"endTime":0.75,"body":"我","speaker":"甲"},
            {"startTime":0.75,"endTime":1.25,"body":"要\n","speaker":"甲"},
            {"startTime":1.5,"endTime":2,"body":"你\n","speaker":"乙"}]""")
        assertEquals(listOf("我要", "你"), parsed.cues.map { it.text })
        assertEquals(listOf("甲", "乙"), parsed.cues.map { it.speaker })
        assertEquals(listOf(500L, 750L), parsed.cues.first().words.map { it.startMs })
    }

    @Test fun mixedParagraphsAndWordRowsNeverMergeIndependentSegments() {
        val parsed = parse("""{"segments":[
            {"start":0,"end":2,"text":"开场\n","characters":[{"start":0,"end":1,"body":"开"},{"start":1,"end":2,"body":"场"}]},
            {"start":2,"end":5,"body":"正文一。","speaker":"主持"},
            {"start":5,"end":8,"body":"正文二。","speaker":"主持"}
        ]}""")
        assertEquals(listOf("开场", "正文一。", "正文二。"), parsed.cues.map { it.text })
        assertEquals(listOf(0L, 2000L, 5000L), parsed.cues.map { it.startMs })
    }

    @Test fun tokenOnlyEnglishGetsSpacesButCjkIsUnspacedAndUnknownFinalEndStaysUnknown() {
        val parsed = parse("""{"segments":[{"start":1,"end":3,"words":[{"start":1,"text":"The"},{"start":2,"text":"city"}]},
            {"start":4,"words":[{"start":4,"text":"中"},{"start":5,"text":"文"}]}]}""")
        assertEquals(listOf("The city", "中文"), parsed.cues.map { it.text })
        assertEquals(listOf(2000L, 3000L), parsed.cues.first().words.map { it.endMs })
        assertEquals(-1L, parsed.cues.last().endMs)
        assertEquals(-1L, parsed.cues.last().words.last().endMs)
    }

    @Test fun invalidTimingCannotOverflowOrCreateFabricatedWordHighlights() {
        val parsed = parse("""{"segments":[
            {"start":"NaN","body":"bad"},{"start":-1,"text":"bad"},{"start":"1e99999999","body":"bad"},
            {"start":2,"end":1,"body":"正文"},
            {"start":4,"end":7,"body":"甲乙","words":[{"start":6,"body":"甲"},{"start":5,"body":"乙"}]}
        ]}""")
        assertEquals(listOf("正文", "甲乙"), parsed.cues.map { it.text })
        assertEquals(6000L, parsed.cues.first().endMs)
        assertTrue(parsed.cues.last().words.isEmpty())
        assertThrows(DocumentParseException::class.java) { parse("""{"segments":[{"start":"NaN","body":"bad"}]}""") }
    }

    @Test fun unmarkedCachedParagraphsCanOptOutOfLegacyFlatWordGrouping() {
        val json = """{"segments":[{"start":0,"end":2,"text":"开场\n"},{"start":2,"end":5,"text":"介绍。"},{"start":5,"end":8,"text":"歌词。"}]}"""
        assertEquals(listOf("开场", "介绍。歌词。"), parse(json).cues.map { it.text })
        assertEquals(listOf("开场", "介绍。", "歌词。"), parse(json, paragraphs = true).cues.map { it.text })
    }

    @Test fun matchedMusicEnvelopeParsesOriginalLyricsWithoutLosingLrcOffset() {
        val wrapped = JSONObject().put("_feedTuneMusicMatch", JSONObject().put("title", "Song").put("artist", "Artist"))
            .put("_feedTuneOriginalLyrics", "[offset:250]\n[00:01]第一句")
            .put("_feedTuneOriginalContentType", "text/lrc").toString()
        val parsed = TextDocumentParser.parse("lyrics.lrc", wrapped)
        assertEquals("第一句", parsed.cues.single().text)
        assertEquals(1000L, parsed.cues.single().startMs)
        assertEquals(250L, parsed.offsetMs)
        val fingerprint = IosLyricsTiming.sourceFingerprint("[offset:250]\n[00:01]第一句", null, "text/lrc")
        assertEquals(fingerprint, IosLyricsTiming.sourceFingerprint(wrapped, null, "text/lrc"))
    }

    @Test fun transcriptLimitsAndBrokenJsonAreRejectedBeforePersistence() {
        assertThrows(DocumentParseException::class.java) { parse("""{"segments":[3]}""") }
        assertThrows(DocumentParseException::class.java) { parse("{" + "\"segments\":" + "[".repeat(65) + "0" + "]".repeat(65) + "}") }
        val words = JSONArray()
        repeat(MAX_DOCUMENT_WORDS + 1) { words.put(JSONObject()) }
        val payload = JSONObject().put("segments", JSONArray().put(JSONObject().put("words", words)))
        assertThrows(DocumentParseException::class.java) { parse(payload.toString()) }
        val chapters = TextDocumentParser.parse("chapters.json", """{"chapters":[{"startTime":0,"title":"章节"}]}""")
        assertEquals("章节", chapters.chapters.single().title)
        assertTrue(chapters.cues.isEmpty())
    }
}
