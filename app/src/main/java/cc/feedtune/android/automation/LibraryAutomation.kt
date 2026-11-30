package cc.feedtune.android.automation

import android.content.Context
import android.os.SystemClock
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import cc.feedtune.android.FeedTuneApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.TimeUnit

object LibraryAutomation {
    private val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /** KEEP preserves the hourly schedule when the app process is recreated. */
    fun initialize(context: Context) {
        val app = context.applicationContext as FeedTuneApplication
        app.applicationScope.launch {
            if (AutomationSettingsStore.get(context).loaded().refreshEnabled) schedule(context)
            else WorkManager.getInstance(context).cancelUniqueWork(AutomationPolicy.PERIODIC_WORK)
            cc.feedtune.android.downloads.DownloadRecoveryWorker.schedule(context)
        }
    }

    fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<LibraryRefreshWorker>(1, TimeUnit.HOURS)
            .setInitialDelay(1, TimeUnit.HOURS).setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .addTag(AutomationPolicy.WORK_TAG).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(AutomationPolicy.PERIODIC_WORK,
            ExistingPeriodicWorkPolicy.KEEP, request)
    }

    suspend fun setEnabled(context: Context, enabled: Boolean) {
        AutomationSettingsStore.get(context).update { it.copy(refreshEnabled = enabled) }
        if (enabled) schedule(context) else WorkManager.getInstance(context).cancelUniqueWork(AutomationPolicy.PERIODIC_WORK)
    }

    fun refreshNow(context: Context) {
        val request = OneTimeWorkRequestBuilder<LibraryRefreshWorker>().setConstraints(constraints)
            .addTag(AutomationPolicy.WORK_TAG).build()
        WorkManager.getInstance(context).enqueueUniqueWork(AutomationPolicy.MANUAL_WORK, ExistingWorkPolicy.KEEP, request)
    }

    fun cancelRefresh(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(AutomationPolicy.MANUAL_WORK)
    }
}

class LibraryRefreshWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = refreshMutex.withLock {
        val app = applicationContext as FeedTuneApplication
        val store = AutomationSettingsStore.get(app)
        val reader = CommittedLibraryReader(app)
        var failures = 0
        var refreshed = 0
        var added = 0
        var unfinished = false
        // Construct the existing repository before reading; its lazy Room database may not exist yet.
        val repository = app.repository
        try {
            val initial = reader.snapshot()
            store.pruneFeeds(initial.feeds.map { it.id }.toSet())
            val checkpoints = store.checkpoints()
            val deadline = SystemClock.elapsedRealtime() + 7 * 60_000
            for (feed in initial.feeds.sortedBy { checkpoints[it.id]?.lastAttemptAt ?: 0 }) {
                currentCoroutineContext().ensureActive()
                if (SystemClock.elapsedRealtime() >= deadline) { unfinished = true; break }
                if (feed.sourceUrl.startsWith("feedtune-backup:")) continue
                val before = reader.snapshot(feed.id).episodes.map { it.id }.toSet()
                store.prepareFeed(feed.id, before)
                val attempt = refreshAndCheckpoint(
                    refresh = { withTimeout(90_000) { repository.refreshFeed(feed.id) } },
                    checkpoint = {
                        reader.snapshot(feed.id).also { after ->
                            if (after.feeds.any { it.id == feed.id }) store.committed(feed.id,
                                after.episodes.filter { it.feedId == feed.id }.map { it.id }.toSet())
                        }
                    },
                )
                if (!attempt.succeeded) failures++
                val after = attempt.committed
                if (after.feeds.none { it.id == feed.id }) continue
                if (attempt.succeeded) {
                    refreshed++
                    added += after.episodes.count { it.feedId == feed.id && it.id !in before }
                }
                dispatchNotice(store, reader, feed.id)
            }
            // Finish outboxes left by a killed process even if the next network request failed.
            store.checkpoints().keys.forEach { dispatchNotice(store, reader, it) }
            cc.feedtune.android.downloads.DownloadRecoveryWorker.schedule(app)
            store.update { it.copy(lastRefreshAt = System.currentTimeMillis(),
                lastRefreshSummary = "已刷新 $refreshed 个订阅，新增 $added 条" + if (failures > 0) "；$failures 个稍后重试" else "") }
            if (unfinished || failures > 0 && runAttemptCount < 3) Result.retry() else Result.success()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { Result.retry() }
    }

    private suspend fun dispatchNotice(store: AutomationSettingsStore, reader: CommittedLibraryReader, feedId: String) {
        val ids = store.claimNotifications(feedId)
        if (ids.isEmpty() || !store.loaded().notificationsEnabled) return
        val snapshot = reader.snapshot(feedId)
        val feed = snapshot.feeds.firstOrNull { it.id == feedId } ?: return
        RefreshNotifications(applicationContext).post(feed, snapshot.episodes.filter { it.id in ids })
    }

    companion object { private val refreshMutex = Mutex() }
}
