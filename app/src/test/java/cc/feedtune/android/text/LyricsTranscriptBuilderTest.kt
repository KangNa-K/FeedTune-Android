package cc.feedtune.android.text

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LyricsTranscriptBuilderTest {
    @Test fun repeatedTimestampsAndDistinctLineEndsMatchIosContract() {
        val text = LyricsTranscriptBuilder.build("[00:01][00:02]Repeat\n[00:04]Final", durationSeconds = 60.0)!!
        val rows = JSONObject(text).getJSONArray("segments")
        assertEquals(3, rows.length())
        assertEquals(2.0, rows.getJSONObject(0).getDouble("endTime"), 0.0)
        assertEquals(4.0, rows.getJSONObject(1).getDouble("endTime"), 0.0)
        assertEquals(9.0, rows.getJSONObject(2).getDouble("endTime"), 0.0)
        assertFalse(rows.getJSONObject(0).has("words"))
    }

    @Test fun ambiguousTranslationIsNotAssignedArbitrarily() {
        val text = LyricsTranscriptBuilder.build("[00:01]One\n[00:01]Two", translation = "[00:01]译文")!!
        val rows = JSONObject(text).getJSONArray("segments")
        assertFalse(rows.getJSONObject(0).has("translation"))
        assertFalse(rows.getJSONObject(1).has("translation"))
    }

    @Test fun invalidYrcFallsBackToLrcWithoutFabricatingWordTimes() {
        val text = LyricsTranscriptBuilder.build("[00:01]Fallback", "[1000,2000](2000,500,0)late(1000,100,0)early")!!
        val row = JSONObject(text).getJSONArray("segments").getJSONObject(0)
        assertEquals("Fallback", row.getString("body"))
        assertFalse(row.has("words"))
    }

    @Test fun finalLineUsesNearbyTrackEndAndCreditOnlyLyricsAreAbsent() {
        val text = LyricsTranscriptBuilder.build("[00:10]Last", durationSeconds = 14.0)!!
        assertEquals(14.0, JSONObject(text).getJSONArray("segments").getJSONObject(0).getDouble("endTime"), 0.0)
        assertNull(LyricsTranscriptBuilder.build("[00:01]Composer: Someone\n[00:02]Instrumental"))
    }
}
