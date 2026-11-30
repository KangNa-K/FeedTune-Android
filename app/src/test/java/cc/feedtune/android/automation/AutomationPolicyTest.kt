package cc.feedtune.android.automation

import cc.feedtune.android.core.Episode
import org.junit.Assert.*
import org.junit.Test

class AutomationPolicyTest {
    @Test fun firstEnableIgnoresBackCatalogAndNextRefreshIncludesOnlyNewIdentity() {
        val history = setOf("old-a", "old-b")
        val checkpoint = FeedCheckpoint(history).preparing(history)
            .committed(history + "new", autoDownload = true, notify = true)
        assertEquals(setOf("new"), checkpoint.downloadIds)
        assertEquals(setOf("new"), checkpoint.notificationIds)
        val duplicate = checkpoint.preparing(history + "new")
            .committed(history + "new", autoDownload = true, notify = true)
        assertEquals(setOf("new"), duplicate.downloadIds)
    }

    @Test fun recoveryAfterCommitBeforeCheckpointDoesNotSwallowNewEpisode() {
        val beforeCrash = FeedCheckpoint(setOf("old")).preparing(setOf("old"))
        // Room committed "new", but the worker died before persisting its post-refresh checkpoint.
        val afterReboot = beforeCrash.preparing(setOf("old", "new"))
            .committed(setOf("old", "new"), autoDownload = true, notify = true)
        assertEquals(setOf("new"), afterReboot.downloadIds)
        assertEquals(setOf("new"), afterReboot.notificationIds)
    }

    @Test fun manuallyImportedAndPaginatedItemsAreNotRetrospectiveAutoDownloads() {
        val idle = FeedCheckpoint(setOf("old"))
        val checkpoint = idle.preparing(setOf("old", "restored", "older-page"))
            .committed(setOf("old", "restored", "older-page", "fresh"), autoDownload = true, notify = true)
        assertEquals(setOf("fresh"), checkpoint.downloadIds)
    }

    @Test fun savedFilesAndNonAudioCatalogEntriesAreNotDownloadCandidates() {
        fun episode(url: String, path: String? = null) = Episode("id", "feed", "guid", "title", url, localPath = path)
        assertTrue(AutomationPolicy.downloadable(episode("https://cdn.example/audio.mp3")))
        assertFalse(AutomationPolicy.downloadable(episode("https://cdn.example/audio.mp3", "/offline/audio")))
        assertFalse(AutomationPolicy.downloadable(episode("")))
        assertFalse(AutomationPolicy.downloadable(episode("file:///private/audio.mp3")))
        assertFalse(AutomationPolicy.downloadable(episode("https:///invalid")))
    }
}
