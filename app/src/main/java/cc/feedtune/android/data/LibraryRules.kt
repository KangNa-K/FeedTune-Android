package cc.feedtune.android.data

import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.text.MatchedMusicMetadata
import java.io.File
import java.io.IOException

internal data class SavedProgress(val positionMs: Long, val durationSeconds: Double, val played: Boolean)

internal object ListeningRules {
    private const val MAX_RECORD_MS = 24L * 60 * 60 * 1000

    fun startedAt(startedAt: Long, listenedMs: Long, now: Long): Long {
        require(startedAt >= 0) { "收听开始时间不能早于 Unix 纪元" }
        require(listenedMs in 0..MAX_RECORD_MS) { "单条实际收听时长必须在 0 至 24 小时之间" }
        // Duration comes from the service's monotonic clock. A system-clock rollback/skew must
        // only move the wall-clock label, never discard or shorten actual listening time.
        val latestStart = (now.coerceAtLeast(0) - listenedMs).coerceAtLeast(0)
        return startedAt.coerceAtMost(latestStart)
    }
}

internal object ProgressRules {
    fun durationMs(seconds: Double): Long = if (seconds.isFinite() && seconds > 0) {
        (seconds * 1000).toLong().coerceAtLeast(1)
    } else 0

    fun save(positionMs: Long, reportedDurationMs: Long, knownDurationSeconds: Double): SavedProgress {
        val duration = reportedDurationMs.takeIf { it > 0 } ?: durationMs(knownDurationSeconds)
        val position = positionMs.coerceAtLeast(0).let { if (duration > 0) it.coerceAtMost(duration) else it }
        // At least 95% played, and at most 30 seconds remain. Seeking back clears completion.
        val tolerance = minOf(30_000L, duration / 20)
        val played = duration > 0 && position > 0 && position >= duration - tolerance
        return SavedProgress(position, duration / 1000.0, played)
    }
}

internal object EpisodeMergeRules {
    fun merge(incoming: Episode, previous: Episode?, mode: PlaybackMode = PlaybackMode.PODCAST): Episode {
        if (previous == null) return incoming
        require(incoming.id == previous.id && incoming.feedId == previous.feedId && incoming.guid == previous.guid)
        val duration = incoming.durationSeconds.takeIf { it.isFinite() && it > 0 } ?: previous.durationSeconds
        // An explicit completion can exist before the publisher provides a duration.
        val completedWithoutDuration = previous.played && ProgressRules.durationMs(previous.durationSeconds) == 0L
        val played = completedWithoutDuration || ProgressRules.save(previous.positionMs, 0, duration).played
        val video = BilibiliFeedResolver.videoIdentity(incoming.audioUrl)
        val match = if (mode == PlaybackMode.MUSIC) previous.compatibilityJson?.let { raw -> runCatching {
            val extra = org.json.JSONObject(raw).optJSONObject("_feedtuneBackup")
            // Earlier apply paths also wrote the full envelope. A legacy musicMatch marker
            // alone cannot prove a typed lyric binding and must never lock publisher fields.
            MatchedMusicMetadata.parse(extra?.optJSONObject("details")?.opt("lyricsText") as? String)
        }.getOrNull() } else null
        return incoming.copy(
            title = match?.title ?: incoming.title,
            author = match?.artist ?: incoming.author,
            artworkUrl = match?.artworkUrl ?: incoming.artworkUrl,
            description = if (incoming.description.isBlank() && video != null && video == BilibiliFeedResolver.videoIdentity(previous.audioUrl))
                previous.description else incoming.description,
            durationSeconds = duration,
            favorite = previous.favorite,
            positionMs = if (completedWithoutDuration) ProgressRules.durationMs(duration).takeIf { it > 0 } ?: previous.positionMs else previous.positionMs,
            played = played,
            localPath = previous.localPath,
            saved = previous.saved, playedAt = if (played) previous.playedAt else null,
            changedAt = previous.changedAt, compatibilityJson = previous.compatibilityJson,
            newEpisodesDismissedAt = previous.newEpisodesDismissedAt,
        )
    }
}

internal object DownloadedFiles {
    fun readablePath(path: String?): String? {
        if (path.isNullOrBlank()) return null
        return try {
            val file = File(path)
            if (file.isAbsolute && file.isFile && file.canRead() && file.length() > 0) file.path else null
        } catch (_: SecurityException) {
            null
        }
    }

    fun validate(path: String): String {
        val file = File(path)
        if (!file.isAbsolute) throw IOException("下载路径必须是绝对文件路径")
        val canonical = file.canonicalPath
        return readablePath(canonical) ?: throw IOException("下载文件不存在、为空或不可读")
    }
}
