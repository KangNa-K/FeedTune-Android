package cc.feedtune.android.downloads

import android.app.Notification
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadNotificationHelper
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.scheduler.Scheduler
import androidx.media3.exoplayer.scheduler.PlatformScheduler
import cc.feedtune.android.FeedTuneApplication
import cc.feedtune.android.R

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class AudioDownloadService : DownloadService(2, DEFAULT_FOREGROUND_NOTIFICATION_UPDATE_INTERVAL,
    "feedtune_downloads", R.string.download_channel_name, 0) {
    private val helper by lazy { DownloadNotificationHelper(this, "feedtune_downloads") }
    override fun getDownloadManager(): DownloadManager = (application as FeedTuneApplication).downloads.manager
    override fun getScheduler(): Scheduler = PlatformScheduler(this, 20814)
    override fun getForegroundNotification(downloads: MutableList<Download>, notMetRequirements: Int): Notification =
        helper.buildProgressNotification(this, R.drawable.ic_notification, null, "正在下载音频", downloads, notMetRequirements)
}
