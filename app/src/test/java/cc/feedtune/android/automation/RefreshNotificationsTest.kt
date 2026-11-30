package cc.feedtune.android.automation

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
// Permission and routing assertions need neither native graphics nor SQLite.
// Avoid loading the native font ZIP alongside another SDK's native runtime.
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class RefreshNotificationsTest {
    @Test fun deniedNotificationPermissionLeavesRefreshResultsUsable() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val feed = Feed("feed", "https://example.com/rss", "A show")
        RefreshNotifications(app).post(feed, listOf(Episode("new", "feed", "guid", "New episode", "https://example.com/audio.mp3")))
        assertTrue(shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.isEmpty())
    }

    @Test fun notificationTargetKeepsEpisodeAndFeedIdentityAcrossIntentCopy() {
        val app = RuntimeEnvironment.getApplication()
        val feed = "feed:with / separators"
        val episode = "episode:#?你好"
        val copied = Intent(NotificationRoute.intent(app, feed, episode))
        assertEquals(NotificationRoute.Target(feed, episode), NotificationRoute.read(copied))
        assertEquals(NotificationRoute.Target(feed, null), NotificationRoute.read(NotificationRoute.intent(app, feed, null)))
        assertNull(NotificationRoute.read(Intent().putExtra(NotificationRoute.EXTRA_FEED_ID, feed)))
        assertNotEquals(NotificationRoute.intent(app, feed, episode).data, NotificationRoute.intent(app, feed, "other").data)
    }
}
