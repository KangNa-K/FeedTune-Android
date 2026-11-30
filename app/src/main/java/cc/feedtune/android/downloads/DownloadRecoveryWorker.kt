package cc.feedtune.android.downloads

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import cc.feedtune.android.FeedTuneApplication
import cc.feedtune.android.R
import cc.feedtune.android.automation.AutomationSettingsStore
import cc.feedtune.android.automation.CommittedLibraryReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

/** WorkManager owns background execution; Media3 owns the durable transfer queue and cache. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class DownloadRecoveryWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val app = applicationContext as FeedTuneApplication
        val settings = AutomationSettingsStore.get(app)
        val coordinator = withContext(Dispatchers.Main.immediate) { app.downloads }
        return try {
            coordinator.awaitInitialized()
            val policy = settings.loaded()
            if (policy.downloadsPaused) return Result.success()
            val network = app.getSystemService(ConnectivityManager::class.java)
            if (policy.downloadsUnmeteredOnly && network.isActiveNetworkMetered) return Result.retry()
            val snapshot = CommittedLibraryReader(app).snapshot()
            val episodes = snapshot.episodes.associateBy { it.id }
            val pending = settings.checkpoints()
            val hasActive = withContext(Dispatchers.Main.immediate) { coordinator.manager.currentDownloads.any {
                it.state == androidx.media3.exoplayer.offline.Download.STATE_QUEUED ||
                    it.state == androidx.media3.exoplayer.offline.Download.STATE_DOWNLOADING } }
            if (!hasActive && pending.values.none { it.downloadIds.isNotEmpty() }) return Result.success()
            setForeground(getForegroundInfo())
            for ((feedId, checkpoint) in pending) {
                for (id in checkpoint.downloadIds) {
                    currentCoroutineContext().ensureActive()
                    val episode = episodes[id]
                    if (feedId in settings.loaded().autoDownloadFeedIds && episode != null) coordinator.enqueueAutomatic(episode)
                    settings.acknowledgeDownload(feedId, id)
                }
            }
            // Wait for asynchronous index writes / manager callbacks before deciding the queue is idle.
            delay(200)
            while (true) {
                currentCoroutineContext().ensureActive()
                val active = withContext(Dispatchers.Main.immediate) {
                    coordinator.manager.currentDownloads.any { it.state == androidx.media3.exoplayer.offline.Download.STATE_QUEUED ||
                        it.state == androidx.media3.exoplayer.offline.Download.STATE_DOWNLOADING }
                }
                if (!active || settings.loaded().downloadsPaused) break
                // Return without holding a long-running foreground worker on a forbidden network.
                if (settings.loaded().downloadsUnmeteredOnly && network.isActiveNetworkMetered) return Result.retry()
                delay(1_000)
            }
            Result.success()
        } catch (_: TimeoutCancellationException) { Result.retry() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { Result.retry() }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "后台下载", NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification).setContentTitle("FeedTune 下载")
            .setContentText("正在保存离线音频，可在自动化与下载设置中暂停或取消")
            .setOngoing(true).setOnlyAlertOnce(true).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(8, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(8, notification)
    }

    companion object {
        private const val CHANNEL = "feedtune_background_downloads"
        private const val WORK = "feedtune.download.recovery.v1"
        private val scheduleMutex = Mutex()

        fun schedule(context: Context, replaceConstraints: Boolean = false) {
            val app = context.applicationContext as FeedTuneApplication
            app.applicationScope.launch {
                scheduleMutex.withLock {
                    val settings = AutomationSettingsStore.get(app)
                    val manager = WorkManager.getInstance(app)
                    val policy = settings.loaded()
                    val constraints = Constraints.Builder()
                        .setRequiredNetworkType(if (policy.downloadsUnmeteredOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                        .setRequiresStorageNotLow(true)
                        .build()
                    val active = withContext(Dispatchers.IO) {
                        manager.getWorkInfosForUniqueWork(WORK).get()
                            .filter { it.state == androidx.work.WorkInfo.State.ENQUEUED ||
                                it.state == androidx.work.WorkInfo.State.BLOCKED ||
                                it.state == androidx.work.WorkInfo.State.RUNNING }
                            .map { RecoveryWorkSnapshot(it.state, it.constraints == constraints) }
                    }
                    if (recoveryScheduleDecision(active, replaceConstraints) == RecoveryScheduleDecision.COALESCE) {
                        return@withLock
                    }

                    val request = OneTimeWorkRequestBuilder<DownloadRecoveryWorker>()
                        .setConstraints(constraints)
                        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                        .build()
                    // Outbox entries are durable until Media3 confirms the request is indexed.
                    // Replacing a running scanner therefore cannot lose work, and keeping one
                    // unique request avoids an unbounded chain of blocked successor scans.
                    withContext(Dispatchers.IO) {
                        manager.enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE, request).result.get()
                    }
                }
            }
        }
    }
}
