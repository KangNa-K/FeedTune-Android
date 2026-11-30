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
class MatchedMusicMetadataTest {
    private fun envelope(): JSONObject = JSONObject()
        .put("_feedTuneOriginalLyrics", "\uFEFF[00:01]原文\r\n ")
        .put("_feedTuneOriginalContentType", "Text/LRC; charset=UTF-8")
        .put("_feedTuneMusicMatch", JSONObject().put("title", " Song ").put("artist", ""))

    private fun extension(): JSONObject = JSONObject().put("provider", "qq_music")
        .put("songId", "MID01").put("album", "Album").put("durationSeconds", 123.5)

    @Test fun iosMatchAllowsEmptyArtistAndRetainsExactOriginalAndMime() {
        val root = envelope()
        val result = MatchedMusicMetadata.parse("\uFEFF  ${root}\r\n")!!
        assertEquals(" Song ", result.title)
        assertEquals("", result.artist)
        assertEquals(root.getString("_feedTuneOriginalLyrics"), result.originalLyrics)
        assertEquals("Text/LRC; charset=UTF-8", result.originalContentType)
        assertNull(result.artworkUrl)
        assertNull(result.androidMatch)
    }

    @Test fun requiredFieldsRejectMissingNullAndCoercedValues() {
        val invalid = listOf(JSONObject.NULL, 1, false, JSONArray(), JSONObject())
        for (key in listOf("title", "artist")) {
            for (value in invalid) {
                val root = envelope()
                root.getJSONObject("_feedTuneMusicMatch").put(key, value)
                assertNull("$key=$value", MatchedMusicMetadata.parse(root.toString()))
            }
            val root = envelope()
            root.getJSONObject("_feedTuneMusicMatch").remove(key)
            assertNull(MatchedMusicMetadata.parse(root.toString()))
        }
        for (title in listOf("", " \t\r\n")) {
            val root = envelope()
            root.getJSONObject("_feedTuneMusicMatch").put("title", title)
            assertNull(MatchedMusicMetadata.parse(root.toString()))
        }
    }

    @Test fun lyricBindingRequiresOriginalStringButDoesNotReparseIt() {
        for (value in listOf(JSONObject.NULL, 1, true, JSONArray(), JSONObject())) {
            assertNull(MatchedMusicMetadata.parse(envelope().put("_feedTuneOriginalLyrics", value).toString()))
        }
        val missing = envelope().apply { remove("_feedTuneOriginalLyrics") }
        assertNull(MatchedMusicMetadata.parse(missing.toString()))
        // Parsing/binding metadata must not rewrite or infer the original lyric format.
        assertEquals("", MatchedMusicMetadata.parse(envelope().put("_feedTuneOriginalLyrics", "").toString())!!.originalLyrics)
    }

    @Test fun optionalFieldsAllowMissingOrNullAndRejectNonStringValues() {
        val root = envelope().put("_feedTuneOriginalContentType", JSONObject.NULL)
            .put("_feedTuneAndroidMusicMatch", JSONObject.NULL)
        root.getJSONObject("_feedTuneMusicMatch").put("artworkURLString", JSONObject.NULL)
        val parsed = MatchedMusicMetadata.parse(root.toString())!!
        assertNull(parsed.originalContentType)
        assertNull(parsed.artworkUrl)
        assertNull(parsed.androidMatch)
        root.remove("_feedTuneOriginalContentType")
        assertNotNull(MatchedMusicMetadata.parse(root.toString()))
        for (value in listOf(3, false, JSONArray(), JSONObject())) {
            assertNull(MatchedMusicMetadata.parse(envelope().put("_feedTuneOriginalContentType", value).toString()))
            val badCover = envelope()
            badCover.getJSONObject("_feedTuneMusicMatch").put("artworkURLString", value)
            assertNull(MatchedMusicMetadata.parse(badCover.toString()))
        }
    }

    @Test fun artworkAllowsOnlyAbsoluteCredentialFreeHttpUrls() {
        for (url in listOf("https://cdn.example.com/a.jpg?size=100#cover", "http://cdn.example.com:8080/a.jpg")) {
            val root = envelope()
            root.getJSONObject("_feedTuneMusicMatch").put("artworkURLString", url)
            assertEquals(url, MatchedMusicMetadata.parse(root.toString())!!.artworkUrl)
        }
        for (url in listOf("", "//cdn.example.com/a", "/cover.jpg", "file:///cover.jpg", "javascript:alert(1)",
            "ftp://cdn.example.com/a", "https:cdn.example.com/a", "https:///cdn.example.com/a",
            "https://user:secret@cdn.example.com/a", "https://user@cdn.example.com/a",
            "https://@cdn.example.com/a", "https://%75ser@cdn.example.com/a", "https://cdn.example.com/a\n", "https://cdn.example.com/a b")) {
            val root = envelope()
            root.getJSONObject("_feedTuneMusicMatch").put("artworkURLString", url)
            assertNull(url, MatchedMusicMetadata.parse(root.toString()))
        }
    }

    @Test fun androidMatchPreservesTypedFieldsAndOptionalDuration() {
        val root = envelope().put("_feedTuneAndroidMusicMatch", extension())
        val match = MatchedMusicMetadata.parse(root.toString())!!.androidMatch!!
        assertEquals("qq_music", match.provider)
        assertEquals("MID01", match.songId)
        assertEquals("Album", match.album)
        assertEquals(123.5, match.durationSeconds!!, 0.0)
        for (value in listOf(null, JSONObject.NULL)) {
            root.getJSONObject("_feedTuneAndroidMusicMatch").put("durationSeconds", value)
            assertNull(MatchedMusicMetadata.parse(root.toString())!!.androidMatch!!.durationSeconds)
        }
        // Future provider identifiers remain opaque; import must not guess an existing provider.
        root.getJSONObject("_feedTuneAndroidMusicMatch").put("provider", "future_provider").put("album", "")
        assertEquals("future_provider", MatchedMusicMetadata.parse(root.toString())!!.androidMatch!!.provider)
    }

    @Test fun malformedAndroidExtensionInvalidatesWholeMatch() {
        for (value in listOf(1, "qq_music", JSONArray())) {
            assertNull(MatchedMusicMetadata.parse(envelope().put("_feedTuneAndroidMusicMatch", value).toString()))
        }
        for (key in listOf("provider", "songId", "album")) {
            for (value in listOf(null, JSONObject.NULL, 1, false)) {
                val root = envelope().put("_feedTuneAndroidMusicMatch", extension().put(key, value))
                assertNull("$key=$value", MatchedMusicMetadata.parse(root.toString()))
            }
        }
        for (key in listOf("provider", "songId")) {
            assertNull(MatchedMusicMetadata.parse(envelope().put("_feedTuneAndroidMusicMatch", extension().put(key, " ")).toString()))
        }
        for (value in listOf("123.5", false, -1, JSONObject(), JSONArray())) {
            assertNull(MatchedMusicMetadata.parse(envelope().put("_feedTuneAndroidMusicMatch", extension().put("durationSeconds", value)).toString()))
        }
        assertNull(MatchedMusicMetadata.parse(envelope().put("_feedTuneAndroidMusicMatch", extension()).toString()
            .replace("123.5", "1e999")))
    }

    @Test fun handlesMalformedNonEnvelopeAndBoundedInputsWithoutThrowing() {
        for (raw in listOf(null, "", "not json", "[]", "{}", "{", envelope().toString() + " trailing")) {
            assertNull(MatchedMusicMetadata.parse(raw))
        }
        assertNull(MatchedMusicMetadata.parse(envelope().put("_feedTuneMusicMatch", "wrong type").toString()))
        val deeplyNested = envelope().toString().dropLast(1) + ",\"ignored\":" + "[".repeat(65) + "]".repeat(65) + "}"
        assertNull(MatchedMusicMetadata.parse(deeplyNested))
        assertNull(MatchedMusicMetadata.parse(envelope().put("_feedTuneOriginalLyrics", "字".repeat(MAX_DOCUMENT_BYTES / 3 + 1)).toString()))
    }
}
