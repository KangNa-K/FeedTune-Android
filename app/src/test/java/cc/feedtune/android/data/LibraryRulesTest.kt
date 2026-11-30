package cc.feedtune.android.data

import cc.feedtune.android.core.Episode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class LibraryRulesTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun episode() = Episode("episode", "feed", "guid", "Old", "https://example.com/old.mp3", durationSeconds = 100.0)

    @Test fun metadataRefreshPreservesUserStateAndUnknownIncomingDuration() {
        val old = episode().copy(favorite = true, positionMs = 98_000, played = true, localPath = "/offline/one.mp3")
        val incoming = episode().copy(title = "New", audioUrl = "https://example.com/new.mp3", durationSeconds = 0.0)
        val merged = EpisodeMergeRules.merge(incoming, old)
        assertEquals("New", merged.title)
        assertEquals(incoming.audioUrl, merged.audioUrl)
        assertTrue(merged.favorite)
        assertEquals(98_000, merged.positionMs)
        assertTrue(merged.played)
        assertEquals(100.0, merged.durationSeconds, 0.0)
        assertEquals(old.localPath, merged.localPath)
    }

    @Test fun mergeCannotTransferStateAcrossSourcesOrGuids() {
        assertThrows(IllegalArgumentException::class.java) { EpisodeMergeRules.merge(episode().copy(feedId = "other"), episode()) }
        assertThrows(IllegalArgumentException::class.java) { EpisodeMergeRules.merge(episode().copy(guid = "other"), episode()) }
    }

    @Test fun failedBilibiliEnrichmentKeepsExistingDescriptionOnlyForSameVideo() {
        val old = episode().copy(audioUrl = "https://www.bilibili.com/video/BV1xx411c7mD?cid=22", description = "00:00 已有完整简介")
        assertEquals(old.description, EpisodeMergeRules.merge(old.copy(description = ""), old).description)
        assertEquals("新简介", EpisodeMergeRules.merge(old.copy(description = "新简介"), old).description)
        assertEquals("", EpisodeMergeRules.merge(old.copy(audioUrl = "https://example.com/new.mp3", description = ""), old).description)
    }

    @Test fun completionUsesBothFractionAndRemainingTimeAndRewindClearsIt() {
        assertFalse(ProgressRules.save(94_999, 100_000, 0.0).played)
        assertTrue(ProgressRules.save(95_000, 100_000, 0.0).played)
        assertFalse(ProgressRules.save(3_420_000, 3_600_000, 0.0).played)
        assertTrue(ProgressRules.save(3_570_000, 3_600_000, 0.0).played)
        assertFalse(ProgressRules.save(10_000, 0, 100.0).played)
        assertFalse(ProgressRules.save(Long.MAX_VALUE, 0, Double.NaN).played)
        assertEquals(0L, ProgressRules.save(-1, 0, 100.0).positionMs)
        assertEquals(100_000L, ProgressRules.save(200_000, 0, 100.0).positionMs)
    }

    @Test fun changedRemoteDurationRecomputesCompletionWithoutLosingProgress() {
        val old = episode().copy(positionMs = 98_000, played = true)
        val merged = EpisodeMergeRules.merge(episode().copy(durationSeconds = 200.0), old)
        assertEquals(98_000L, merged.positionMs)
        assertFalse(merged.played)
    }

    @Test fun downloadedPathRequiresReadableNonemptyRealFile() {
        val empty = temporary.newFile("empty")
        val audio = temporary.newFile("audio.mp3").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertEquals(audio.canonicalPath, DownloadedFiles.validate(audio.absolutePath))
        assertThrows(IOException::class.java) { DownloadedFiles.validate(empty.absolutePath) }
        assertThrows(IOException::class.java) { DownloadedFiles.validate("relative.mp3") }
        assertNull(DownloadedFiles.readablePath(temporary.root.absolutePath))
        assertTrue(audio.delete())
        assertNull(DownloadedFiles.readablePath(audio.absolutePath))
    }
}
