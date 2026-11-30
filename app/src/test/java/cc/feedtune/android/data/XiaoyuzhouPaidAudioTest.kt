package cc.feedtune.android.data

import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.XiaoyuzhouPaidAudio
import cc.feedtune.android.core.isPaid
import org.junit.Assert.*
import org.junit.Test

class XiaoyuzhouPaidAudioTest {
    private val eid = "0123456789abcdef01234567"

    @Test fun locatorRoundTripsOnlyTheStableCredentialFreeIdentity() {
        val locator = XiaoyuzhouPaidAudio.locator(eid)
        assertEquals("xiaoyuzhou-paid://episode/$eid", locator)
        assertEquals(eid, XiaoyuzhouPaidAudio.episodeId(locator))
        val episode = Episode("local", "feed", "xiaoyuzhou:$eid", "付费", locator)
        assertTrue(episode.isPaid)
        assertFalse(episode.copy(audioUrl = "https://audio.example/preview.mp3").isPaid)
        assertFalse(episode.copy(audioUrl = "https://audio.example/full.mp3?token=private").isPaid)
    }

    @Test fun invalidIdsAndCredentialBearingOrAmbiguousLocatorsAreRejected() {
        for (id in listOf("", eid.dropLast(1), eid + "0", eid.uppercase(), "g".repeat(24), "$eid?token=private")) {
            assertThrows(IllegalArgumentException::class.java) { XiaoyuzhouPaidAudio.locator(id) }
        }
        for (url in listOf(
            "https://www.xiaoyuzhoufm.com/episode/$eid",
            "xiaoyuzhou-paid://episode/${eid.uppercase()}",
            "xiaoyuzhou-paid://user:password@episode/$eid",
            "xiaoyuzhou-paid://episode:443/$eid",
            "xiaoyuzhou-paid://episode/$eid?token=private",
            "xiaoyuzhou-paid://episode/$eid#fragment",
            "xiaoyuzhou-paid://episode/$eid/",
            "xiaoyuzhou-paid://episode/%30${eid.drop(1)}",
            " xiaoyuzhou-paid://episode/$eid",
            "xiaoyuzhou-paid://episode/$eid\n",
            "xiaoyuzhou-paid://episode/${eid.dropLast(1)}",
        )) assertNull(url, XiaoyuzhouPaidAudio.episodeId(url))
    }
}
