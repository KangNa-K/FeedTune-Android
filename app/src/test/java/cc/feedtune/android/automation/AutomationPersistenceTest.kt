package cc.feedtune.android.automation

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
// Preference/checkpoint persistence needs no native graphics runtime. SDK 28 also
// avoids the SDK 35 native-font zipfs loader conflicting across Robolectric sandboxes.
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class AutomationPersistenceTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val store get() = AutomationSettingsStore(context)

    @Before fun reset() = runBlocking {
        store.pruneFeeds(emptySet())
        store.update { AutomationSettings() }
    }

    @Test fun defaultPolicyDoesNotEnableAnyChannelAndProtectsMeteredData() = runBlocking {
        assertTrue(store.loaded().downloadsUnmeteredOnly)
        assertTrue(store.loaded().autoDownloadFeedIds.isEmpty())
    }

    @Test fun handledFailureBoundarySurvivesRestartAndDoesNotDownloadLaterImportedHistory() = runBlocking {
        store.setAutoDownload("feed", true, setOf("old"))
        store.prepareFeed("feed", setOf("old"))
        refreshAndCheckpoint(refresh = { throw java.io.IOException("network") },
            checkpoint = { store.committed("feed", setOf("old")) })
        val restarted = AutomationSettingsStore(context)
        assertFalse(restarted.checkpoints().getValue("feed").refreshing)
        restarted.prepareFeed("feed", setOf("old", "restored", "older-page"))
        restarted.committed("feed", setOf("old", "restored", "older-page", "fresh"))
        assertEquals(setOf("fresh"), restarted.checkpoints().getValue("feed").downloadIds)
        assertEquals(setOf("fresh"), restarted.claimNotifications("feed"))
    }

    @Test fun interruptedPostCommitCheckpointRecoversOnHandledNetworkFailureAfterRestart() = runBlocking {
        store.setAutoDownload("feed", true, setOf("old"))
        store.prepareFeed("feed", setOf("old"))
        // Room has committed "new"; the process ends before store.committed can run.
        val restarted = AutomationSettingsStore(context)
        restarted.prepareFeed("feed", setOf("old", "new"))
        refreshAndCheckpoint(refresh = { throw java.io.IOException("network") },
            checkpoint = { restarted.committed("feed", setOf("old", "new")) })
        val recovered = AutomationSettingsStore(context).checkpoints().getValue("feed")
        assertFalse(recovered.refreshing)
        assertEquals(setOf("new"), recovered.downloadIds)
        assertEquals(setOf("new"), recovered.notificationIds)
    }

    @Test fun acknowledgementsAndNotificationClaimsSurviveRecreatedOwner() = runBlocking {
        store.setAutoDownload("feed", true, setOf("history"))
        store.prepareFeed("feed", setOf("history"))
        store.committed("feed", setOf("history", "fresh"))
        val afterRestart = AutomationSettingsStore(context)
        assertEquals(setOf("fresh"), afterRestart.checkpoints().getValue("feed").downloadIds)
        assertEquals(setOf("fresh"), afterRestart.claimNotifications("feed"))
        assertTrue(AutomationSettingsStore(context).claimNotifications("feed").isEmpty())
        afterRestart.acknowledgeDownload("feed", "fresh")
        afterRestart.prepareFeed("feed", setOf("history", "fresh"))
        afterRestart.committed("feed", setOf("history", "fresh"))
        assertTrue(AutomationSettingsStore(context).checkpoints().getValue("feed").downloadIds.isEmpty())
        assertTrue(AutomationSettingsStore(context).claimNotifications("feed").isEmpty())
    }

    @Test fun disableAndCancelDoNotResurrectPreviouslyPendingDownloads() = runBlocking {
        store.setAutoDownload("feed", true, setOf("old"))
        store.prepareFeed("feed", setOf("old"))
        store.committed("feed", setOf("old", "cancelled"))
        store.cancelDownloads(setOf("cancelled"))
        assertTrue(AutomationSettingsStore(context).cancelledDownloads().contains("cancelled"))
        store.prepareFeed("feed", setOf("old", "cancelled"))
        store.committed("feed", setOf("old", "cancelled", "next"))
        assertEquals(setOf("next"), store.checkpoints().getValue("feed").downloadIds)
        store.setAutoDownload("feed", false, setOf("old", "cancelled", "next"))
        assertTrue(store.checkpoints().getValue("feed").downloadIds.isEmpty())
        assertTrue(store.loaded().autoDownloadFeedIds.isEmpty())
        // Explicitly requesting the episode again is the only action that clears cancellation.
        store.reviveDownload("cancelled")
        assertFalse(AutomationSettingsStore(context).cancelledDownloads().contains("cancelled"))
        // Removing a subscription also removes pending notices and its auto-download preference.
        store.pruneFeeds(emptySet())
        assertTrue(store.checkpoints().isEmpty())
    }
}
