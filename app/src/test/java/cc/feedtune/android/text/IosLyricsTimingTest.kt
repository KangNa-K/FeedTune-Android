package cc.feedtune.android.text

import org.junit.Assert.*
import org.junit.Test

class IosLyricsTimingTest {
    @Test fun fixedUtf8LengthFramingVectorsDistinguishNilEmptyAndRawNewlines() {
        assertEquals("2e7c6e72100ecae7767c0c2f7b043e245bd236852e93709ebcd7905449f2a3b5",
            IosLyricsTiming.sourceFingerprint("[00:01.00]第一句", "https://example.com/lyrics.lrc", "text/plain"))
        assertEquals("8440cdffd0f7dafb5803abaf0baef885745a60ddc7c03d51b540c14fd757fea8",
            IosLyricsTiming.sourceFingerprint("甲;乙\r\n", null, ""))
        assertEquals("37ad5392a0cc9ee3a9b5b8ac5d0cc854692206e436e69495f6ca8c5f7bc89df0",
            IosLyricsTiming.sourceFingerprint("甲;乙\r\n", "", ""))
        assertNull(IosLyricsTiming.sourceFingerprint(null, null, null))
        assertNull(IosLyricsTiming.sourceFingerprint(" \n", null, null))
    }

    @Test fun restoredCalibrationRequiresExactSourceAndConvertsSecondsOnlyOnce() {
        val raw = "[00:01.00]第一句"
        val url = "https://example.com/lyrics.lrc"
        val fingerprint = IosLyricsTiming.sourceFingerprint(raw, url, "text/plain")
        assertEquals(250L, IosLyricsTiming.compatibleOffsetMs(raw, url, "text/plain", .25, fingerprint))
        assertEquals(-250L, IosLyricsTiming.compatibleOffsetMs(raw, url, "text/plain", -.25, fingerprint))
        assertEquals(20000L, IosLyricsTiming.compatibleOffsetMs(raw, url, "text/plain", 25.0, fingerprint))
        assertEquals(0L, IosLyricsTiming.compatibleOffsetMs(raw + "x", url, "text/plain", .25, fingerprint))
        assertEquals(0L, IosLyricsTiming.compatibleOffsetMs(raw, url + "?v=2", "text/plain", .25, fingerprint))
        assertEquals(0L, IosLyricsTiming.compatibleOffsetMs(raw, url, "text/lrc", .25, fingerprint))
        assertEquals(0L, IosLyricsTiming.compatibleOffsetMs(raw, url, "text/plain", Double.NaN, fingerprint))
        assertEquals(0L, IosLyricsTiming.compatibleOffsetMs(raw, url, "text/plain", .25, null))
    }
}
