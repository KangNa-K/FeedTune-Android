package cc.feedtune.android.playback

import cc.feedtune.android.core.Episode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadedSourceChangesTest {
    private val a = Episode("a", "feed", "a", "A", "https://example.com/a")
    private val b = Episode("b", "feed", "b", "B", "https://example.com/b", localPath = "/offline/b.wav")

    @Test fun progressFavoritesMetadataAndLibraryOrderDoNotTriggerFileRefreshes() {
        val sources = DownloadedSourceChanges()
        assertTrue(sources.hasChanged(listOf(a, b)))
        assertFalse(sources.hasChanged(listOf(a.copy(positionMs = 1234), b.copy(favorite = true))))
        assertFalse(sources.hasChanged(listOf(b.copy(title = "Renamed"), a.copy(played = true))))
        assertFalse(sources.hasChanged(listOf(a, b)))
    }

    @Test fun downloadCompletionRemovalPathChangesAndEpisodeIdentityChangesTriggerRefreshes() {
        val sources = DownloadedSourceChanges()
        assertTrue(sources.hasChanged(emptyList()))
        assertFalse(sources.hasChanged(emptyList()))
        assertTrue(sources.hasChanged(listOf(a)))
        assertTrue(sources.hasChanged(listOf(a.copy(localPath = "/offline/a.wav"))))
        assertFalse(sources.hasChanged(listOf(a.copy(localPath = "/offline/a.wav", positionMs = 5000))))
        assertTrue(sources.hasChanged(listOf(a.copy(localPath = "/offline/a-renamed.wav"))))
        assertTrue(sources.hasChanged(listOf(a)))
        assertTrue(sources.hasChanged(listOf(a.copy(id = "replacement"))))
        assertTrue(sources.hasChanged(emptyList()))
    }
}
