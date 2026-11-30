package cc.feedtune.android.data

import cc.feedtune.android.core.BilibiliChargeMetadata
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.XiaoyuzhouPaidAudio
import cc.feedtune.android.core.isBilibiliChargeExclusive
import cc.feedtune.android.core.isPaid
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class BilibiliChargeMetadataTest {
    private val video = "https://www.bilibili.com/video/BV1xx411c7mD?p=2&cid=123"
    private fun episode(audio: String = video, raw: String? = BilibiliChargeMetadata.merge(null, true)) =
        Episode("episode", "feed", "BV1xx411c7mD:p2", "视频", audio, compatibilityJson = raw)

    @Test fun explicitValuesUpdateOnlyTheirKeyAndMissingValuesPreserveTheRawDto() {
        val original = JSONObject().put("id", "portable-episode")
            .put("future_metadata", JSONObject().put("revision", 7).put("items", JSONArray().put("keep")))
            .put("_feedtuneBackup", JSONObject().put("details", JSONObject().put("lyricsText", "preserve"))).toString()
        assertNull(BilibiliChargeMetadata.merge(null, null))
        assertEquals(original, BilibiliChargeMetadata.merge(original, null))
        val charged = BilibiliChargeMetadata.merge(original, true)!!
        assertTrue(episode(raw = charged).isBilibiliChargeExclusive)
        val ordinary = BilibiliChargeMetadata.merge(charged, false)!!
        assertFalse(episode(raw = ordinary).isBilibiliChargeExclusive)
        assertEquals(ordinary, BilibiliChargeMetadata.merge(ordinary, null))
        for (raw in listOf(charged, ordinary)) {
            val actual = JSONObject(raw)
            assertTrue(actual.get(BilibiliChargeMetadata.KEY) is Boolean)
            actual.remove(BilibiliChargeMetadata.KEY)
            assertEquals(original, actual.toString())
        }
    }

    @Test fun onlyStableBilibiliVideoPagesWithABooleanTrueAreMarked() {
        for (url in listOf(video, "https://bilibili.com/video/BV1xx411c7mD/", "http://m.bilibili.com/video/BV1xx411c7mD"))
            assertTrue(url, episode(audio = url).isBilibiliChargeExclusive)
        for (url in listOf(
            "https://example.invalid/video/BV1xx411c7mD", "https://bilibili.com.example.invalid/video/BV1xx411c7mD",
            "https://www.bilibili.com/video/BV1xx411c7mD/extra", "https://www.bilibili.com/video/invalid",
            "https://www.bilibili.com/audio/123", "https://space.bilibili.com/123", "https://b23.tv/short",
            "https://cdn.bilivideo.com/full.m4a", "https://user:secret@www.bilibili.com/video/BV1xx411c7mD",
            "https://www.bilibili.com:8443/video/BV1xx411c7mD", "file:///video/BV1xx411c7mD", "$video\n",
            XiaoyuzhouPaidAudio.locator("0123456789abcdef01234567"),
        )) assertFalse(url, episode(audio = url).isBilibiliChargeExclusive)
        for (value in listOf(false, "true", 1, JSONObject.NULL, JSONObject(), JSONArray()))
            assertFalse(episode(raw = JSONObject().put(BilibiliChargeMetadata.KEY, value).toString()).isBilibiliChargeExclusive)
        for (raw in listOf(null, "{}", "invalid JSON")) assertFalse(episode(raw = raw).isBilibiliChargeExclusive)
    }

    @Test fun chargeExclusiveDoesNotChangeXiaoyuzhouPaidClassification() {
        assertFalse(episode().isPaid)
        val paid = episode(audio = XiaoyuzhouPaidAudio.locator("0123456789abcdef01234567"))
        assertTrue(paid.isPaid)
        assertFalse(paid.isBilibiliChargeExclusive)
    }
}
