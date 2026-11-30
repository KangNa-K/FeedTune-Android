package cc.feedtune.android.automation

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import cc.feedtune.android.MainActivity
import cc.feedtune.android.R
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed

/** MainActivity can consume this contract in onCreate and onNewIntent without parsing titles. */
object NotificationRoute {
    const val ACTION = "cc.feedtune.android.action.OPEN_LIBRARY_ITEM"
    const val EXTRA_FEED_ID = "cc.feedtune.android.extra.FEED_ID"
    const val EXTRA_EPISODE_ID = "cc.feedtune.android.extra.EPISODE_ID"
    data class Target(val feedId: String, val episodeId: String?)

    fun read(intent: Intent?): Target? {
        if (intent?.action != ACTION) return null
        val feed = intent.getStringExtra(EXTRA_FEED_ID)?.takeIf(String::isNotBlank) ?: return null
        return Target(feed, intent.getStringExtra(EXTRA_EPISODE_ID)?.takeIf(String::isNotBlank))
    }

    internal fun intent(context: Context, feedId: String, episodeId: String?): Intent =
        Intent(context, MainActivity::class.java).setAction(ACTION)
            .setData(Uri.Builder().scheme("feedtune").authority("library").appendPath(feedId)
                .apply { episodeId?.let { appendPath(it) } }.build())
            .putExtra(EXTRA_FEED_ID, feedId).putExtra(EXTRA_EPISODE_ID, episodeId)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
}

internal class RefreshNotifications(private val context: Context) {
    fun post(feed: Feed, episodes: List<Episode>) {
        if (episodes.isEmpty()) return
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context,
                Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "订阅更新", NotificationManager.IMPORTANCE_DEFAULT))
        val episode = episodes.singleOrNull()
        val pendingIntent = PendingIntent.getActivity(context, 0,
            NotificationRoute.intent(context, feed.id, episode?.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val text = episode?.title ?: "${episodes.size} 条新内容：${episodes.take(3).joinToString("、") { it.title }}"
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification).setContentTitle(feed.title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setAutoCancel(true)
            .setContentIntent(pendingIntent).setCategory(NotificationCompat.CATEGORY_RECOMMENDATION).build()
        // Feed-specific tags avoid hash collisions and replace an older unhandled update notice.
        try { manager.notify("refresh:${feed.id}", 0, notification) }
        catch (_: SecurityException) { /* Permission may have been revoked between the check and notify. */ }
    }

    companion object { const val CHANNEL = "feedtune_subscription_updates" }
}
