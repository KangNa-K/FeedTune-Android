package cc.feedtune.android.automation

import cc.feedtune.android.core.Episode

data class AutomationSettings(
    val refreshEnabled: Boolean = true,
    val notificationsEnabled: Boolean = true,
    val downloadsUnmeteredOnly: Boolean = true,
    val autoDownloadFeedIds: Set<String> = emptySet(),
    val lastRefreshAt: Long = 0,
    val lastRefreshSummary: String = "尚未执行后台刷新",
    val downloadsPaused: Boolean = false,
)

/** Persist the pre-refresh inventory so a killed worker can finish dispatching committed changes. */
internal data class FeedCheckpoint(
    val knownIds: Set<String>,
    val notificationIds: Set<String> = emptySet(),
    val downloadIds: Set<String> = emptySet(),
    val refreshing: Boolean = false,
    val lastAttemptAt: Long = 0,
) {
    fun preparing(existingIds: Set<String>): FeedCheckpoint = if (refreshing) this
        else copy(knownIds = knownIds + existingIds, refreshing = true)

    fun committed(ids: Set<String>, autoDownload: Boolean, notify: Boolean): FeedCheckpoint {
        val added = ids - knownIds
        return copy(
            knownIds = knownIds + ids,
            notificationIds = notificationIds + if (notify) added else emptySet(),
            downloadIds = downloadIds + if (autoDownload) added else emptySet(),
            refreshing = false,
        )
    }
}

internal object AutomationPolicy {
    const val PERIODIC_WORK = "feedtune.library.refresh.periodic.v1"
    const val MANUAL_WORK = "feedtune.library.refresh.manual.v1"
    const val WORK_TAG = "feedtune.library.refresh"

    /** A paid catalog entry or an item already available offline must never become an audio job. */
    fun downloadable(episode: Episode): Boolean = episode.localPath == null &&
        episode.audioUrl.startsWith("http", ignoreCase = true) &&
        runCatching { java.net.URI(episode.audioUrl).let { it.scheme in setOf("http", "https") && !it.host.isNullOrBlank() } }
            .getOrDefault(false)
}
