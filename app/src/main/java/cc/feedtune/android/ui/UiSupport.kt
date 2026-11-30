package cc.feedtune.android.ui

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import cc.feedtune.android.core.DownloadStatus
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LibraryRepository
import cc.feedtune.android.core.PlaybackActions
import cc.feedtune.android.core.PlaybackMode
import java.io.File
import java.net.URI
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class LibraryPage(val label: String) {
    HOME("首页"), LIBRARY("资料库"), FAVORITES("收藏"), DOWNLOADS("已下载"), RECENT("最近播放"), PLAYLISTS("播放列表"), STATISTICS("收听统计"), SETTINGS("设置")
}

/** Only http(s) sources are handed to the repository; NetEase uses a supported fragment route. */
internal fun validatedFeedUrl(value: String): String? {
    val candidate = value.trim()
    return runCatching {
        val uri = URI(candidate)
        candidate.takeIf {
            uri.scheme?.lowercase(Locale.ROOT) in setOf("https", "http") &&
                !uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
                (uri.port == -1 || uri.port in 1..65535) &&
                (uri.rawFragment == null || cc.feedtune.android.data.FeedIdentity.neteaseRoute(candidate)
                    ?.id?.all { char -> char in '0'..'9' } == true)
        }
    }.getOrNull()
}

private val NaturalParts = Regex("[0-9]+|[^0-9]+")

/** Compare arbitrary-length chapter numbers without parsing them into a bounded integer. */
private fun compareChapterTitles(left: String, right: String): Int {
    val a = NaturalParts.findAll(left).map { it.value }.toList()
    val b = NaturalParts.findAll(right).map { it.value }.toList()
    for (index in 0 until minOf(a.size, b.size)) {
        val x = a[index]
        val y = b[index]
        val order = if (x.first().isDigit() && y.first().isDigit()) {
            val nx = x.trimStart('0').ifEmpty { "0" }
            val ny = y.trimStart('0').ifEmpty { "0" }
            nx.length.compareTo(ny.length).takeIf { it != 0 } ?: nx.compareTo(ny)
        } else {
            x.compareTo(y, ignoreCase = true)
        }
        if (order != 0) return order
    }
    return a.size.compareTo(b.size)
}

internal fun orderedEpisodes(episodes: List<Episode>, mode: PlaybackMode): List<Episode> =
    if (mode == PlaybackMode.AUDIOBOOK) {
        episodes.sortedWith { a, b -> compareChapterTitles(a.title, b.title) }
    } else episodes

internal fun playFromList(
    playback: PlaybackActions,
    episode: Episode,
    visibleSource: List<Episode>,
    mode: PlaybackMode,
) {
    val source = orderedEpisodes(visibleSource, mode)
    val selectedIndex = source.indexOfFirst { it.id == episode.id }
    val continuation = if (mode == PlaybackMode.MUSIC && selectedIndex >= 0) {
        source.drop(selectedIndex)
    } else source
    playback.play(episode, continuation)
}

internal fun Episode.matches(query: String, feed: Feed?): Boolean = query.isBlank() ||
    listOf(title, author, description, feed?.title.orEmpty())
        .any { it.contains(query.trim(), ignoreCase = true) }

internal fun Feed.matches(query: String): Boolean = query.isBlank() ||
    listOf(title, author, description).any { it.contains(query.trim(), ignoreCase = true) }

internal fun plainText(value: String): String = value
    .replace(Regex("<[^>]*>"), " ")
    .replace("&nbsp;", " ")
    .replace("&amp;", "&")
    .replace("&lt;", "<")
    .replace("&gt;", ">")
    .replace("&quot;", "\"")
    .replace(Regex("\\s+"), " ").trim()

internal fun durationLabel(milliseconds: Long): String {
    val seconds = milliseconds.coerceAtLeast(0) / 1000
    return if (seconds >= 3600) {
        String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    } else String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
}

internal fun episodeDuration(episode: Episode): Long =
    if (episode.durationSeconds.isFinite() && episode.durationSeconds > 0) {
        (episode.durationSeconds * 1000).toLong().coerceAtLeast(0)
    } else 0

internal fun shortDate(timestamp: Long): String = if (timestamp > 0) {
    DateFormat.getDateInstance(DateFormat.MEDIUM, Locale.SIMPLIFIED_CHINESE).format(Date(timestamp))
} else ""

internal fun bytesLabel(bytes: Long): String = when {
    bytes >= 1024 * 1024 * 1024 -> String.format(Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024 * 1024))
    bytes >= 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024))
    else -> "${bytes.coerceAtLeast(0) / 1024} KB"
}

@Composable
internal fun rememberOfflineEpisodes(
    episodes: List<Episode>,
    downloadStatuses: Map<String, DownloadStatus>,
): State<Set<String>> {
    // Saved playback progress does not require another file-system scan.
    val paths = remember(episodes) { episodes.map { it.id to it.localPath } }
    var resumeGeneration by remember { mutableStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumeGeneration++ }
    return produceState<Set<String>>(emptySet(), paths, downloadStatuses, resumeGeneration) {
        value = withContext(Dispatchers.IO) {
            paths.asSequence().filter { (_, path) ->
                path?.takeIf { it.isNotBlank() }?.let {
                    runCatching {
                        val file = if (it.startsWith("file:")) File(URI(it)) else File(it)
                        file.isFile && file.canRead() && file.length() > 0
                    }.getOrDefault(false)
                } == true
            }.map { it.first }.toSet()
        }
    }
}

internal class LibraryUiController(
    private val repository: LibraryRepository,
    private val scope: CoroutineScope,
    private val snackbar: SnackbarHostState,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val channelRefreshAttempts = mutableMapOf<Pair<String, String>, Long>()
    var importing by mutableStateOf(false)
        private set
    var refreshingIds by mutableStateOf(emptySet<String>())
        private set
    var loadingMoreIds by mutableStateOf(emptySet<String>())
        private set
    var deletingId by mutableStateOf<String?>(null)
        private set

    fun favorite(episode: Episode) {
        scope.launch {
            try {
                repository.setFavorite(episode.id, !episode.favorite)
            } catch (error: Exception) {
                reportFailure("收藏更新失败", error)
            }
        }
    }

    fun autoMatchMusicMetadata(episodes: List<Episode>) {
        scope.launch {
            try { repository.autoMatchMusicMetadata(episodes) }
            catch (error: Exception) { reportFailure("歌曲信息匹配失败", error) }
        }
    }

    fun setPlayed(episode: Episode, played: Boolean) {
        scope.launch {
            try {
                repository.setPlayed(episode.id, played)
            } catch (error: Exception) {
                reportFailure("播放状态更新失败", error)
            }
        }
    }

    fun dismissNew(episode: Episode, dismissed: Boolean) {
        scope.launch {
            try { repository.setNewEpisodeDismissed(episode.id, dismissed) }
            catch (error: Exception) { reportFailure("新单集状态更新失败", error) }
        }
    }

    fun importFeed(url: String, mode: PlaybackMode) {
        val validated = validatedFeedUrl(url) ?: return
        if (importing) return
        importing = true
        scope.launch {
            val progress = launch {
                snackbar.showSnackbar("正在添加${mode.label}订阅…", duration = SnackbarDuration.Indefinite)
            }
            val resultMessage = try {
                val result = repository.importFeed(validated, mode)
                if (result.alreadyExists) "已订阅「${result.title}」" else
                    "已导入「${result.title}」，载入 ${result.episodeCount} 集"
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                "导入失败：${error.message?.take(180) ?: "请检查地址和网络后重试"}"
            } finally {
                importing = false
                progress.cancelAndJoin()
            }
            snackbar.showSnackbar(resultMessage, withDismissAction = true, duration = SnackbarDuration.Long)
        }
    }

    /** Like iOS, entering a channel updates stale newest episodes without blocking its saved list. */
    fun refreshIfNeeded(feed: Feed) {
        val host = runCatching { cc.feedtune.android.data.FeedIdentity.checkedUrl(feed.sourceUrl).host }.getOrNull()
        val shortBilibiliLink = host != null && listOf("b23.tv", "bili2233.cn").any { host == it || host.endsWith(".$it") }
        if (host !in cc.feedtune.android.data.XIAOYUZHOU_HOSTS &&
            !shortBilibiliLink && cc.feedtune.android.data.BilibiliFeedResolver.historyStart(feed.sourceUrl) == null) return
        val timestamp = now()
        if (feed.sourceEpisodeCount != null && feed.refreshedAt > 0 && timestamp - feed.refreshedAt < 15 * 60_000) return
        val lastAttempt = channelRefreshAttempts[feed.id to feed.sourceUrl]
        if (lastAttempt != null && timestamp - lastAttempt in 0 until 5 * 60_000) return
        refresh(feed, automatic = true)
    }

    fun refresh(feed: Feed, automatic: Boolean = false) {
        if (feed.id in refreshingIds) return
        channelRefreshAttempts[feed.id to feed.sourceUrl] = now()
        refreshingIds = refreshingIds + feed.id
        scope.launch {
            val message = try {
                repository.refreshFeed(feed.id)
                if (automatic) null else "「${feed.title}」已刷新"
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                "刷新失败：${error.message?.take(180) ?: "请稍后重试"}"
            } finally {
                refreshingIds = refreshingIds - feed.id
            }
            if (message != null) snackbar.showSnackbar(message, withDismissAction = true)
        }
    }

    fun loadMore(feed: Feed, automatic: Boolean = false) {
        if (feed.id in loadingMoreIds || feed.nextPage == null) return
        loadingMoreIds = loadingMoreIds + feed.id
        scope.launch {
            val message = try {
                val added = repository.loadMore(feed.id)
                if (automatic) null else if (added > 0) "「${feed.title}」已加载 $added 集历史内容" else "「${feed.title}」没有更多内容了"
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                "加载历史内容失败：${error.message?.take(160) ?: "请稍后重试"}"
            } finally {
                loadingMoreIds = loadingMoreIds - feed.id
            }
            if (message != null) snackbar.showSnackbar(message, withDismissAction = true)
        }
    }

    fun delete(feed: Feed, onDeleted: () -> Unit) {
        if (deletingId != null) return
        deletingId = feed.id
        scope.launch {
            val message = try {
                repository.deleteFeed(feed.id)
                onDeleted()
                "已删除订阅「${feed.title}」"
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                "删除失败：${error.message?.take(180) ?: "请稍后重试"}"
            } finally {
                deletingId = null
            }
            snackbar.showSnackbar(message, withDismissAction = true)
        }
    }

    private suspend fun reportFailure(prefix: String, error: Exception) {
        if (error is CancellationException) throw error
        snackbar.showSnackbar("$prefix：${error.message?.take(180) ?: "请稍后重试"}", withDismissAction = true)
    }
}
