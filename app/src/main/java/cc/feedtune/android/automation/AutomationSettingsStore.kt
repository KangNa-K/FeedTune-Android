package cc.feedtune.android.automation

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.json.JSONArray
import org.json.JSONObject

private val Context.automationDataStore by preferencesDataStore("library_automation_v1")

/** Separate from product preferences and Room; settings and dispatch acknowledgements are atomic. */
class AutomationSettingsStore internal constructor(context: Context) {
    private val store = context.applicationContext.automationDataStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val changes = store.data.map { decodeSettings(it[SETTINGS]) }
    val settings = changes
        .stateIn(scope, SharingStarted.Eagerly, AutomationSettings())

    suspend fun loaded(): AutomationSettings = decodeSettings(store.data.first()[SETTINGS])

    suspend fun update(change: (AutomationSettings) -> AutomationSettings) {
        store.edit { it[SETTINGS] = encodeSettings(change(decodeSettings(it[SETTINGS]))) }
    }

    suspend fun setAutoDownload(feedId: String, enabled: Boolean, existingIds: Set<String>) {
        store.edit { values ->
            val old = decodeSettings(values[SETTINGS])
            values[SETTINGS] = encodeSettings(old.copy(autoDownloadFeedIds =
                if (enabled) old.autoDownloadFeedIds + feedId else old.autoDownloadFeedIds - feedId))
            val checkpoints = decodeCheckpoints(values[CHECKPOINTS]).toMutableMap()
            // Enabling a channel is a boundary, never a request to fetch its back catalog.
            val checkpoint = checkpoints[feedId] ?: FeedCheckpoint(emptySet())
            checkpoints[feedId] = checkpoint.copy(knownIds = checkpoint.knownIds + existingIds, downloadIds = emptySet())
            values[CHECKPOINTS] = encodeCheckpoints(checkpoints)
        }
    }

    internal suspend fun prepareFeed(feedId: String, existingIds: Set<String>) {
        changeCheckpoints { it[feedId] = (it[feedId] ?: FeedCheckpoint(existingIds)).preparing(existingIds)
            .copy(lastAttemptAt = System.currentTimeMillis()) }
    }

    internal suspend fun committed(feedId: String, ids: Set<String>) {
        store.edit { values ->
            val settings = decodeSettings(values[SETTINGS])
            val checkpoints = decodeCheckpoints(values[CHECKPOINTS]).toMutableMap()
            val before = checkpoints[feedId] ?: FeedCheckpoint(ids)
            checkpoints[feedId] = before.committed(ids, feedId in settings.autoDownloadFeedIds, settings.notificationsEnabled)
            values[CHECKPOINTS] = encodeCheckpoints(checkpoints)
        }
    }

    internal suspend fun checkpoints(): Map<String, FeedCheckpoint> = decodeCheckpoints(store.data.first()[CHECKPOINTS])

    internal suspend fun acknowledgeDownload(feedId: String, episodeId: String) = changeCheckpoints { values ->
        values[feedId]?.let { values[feedId] = it.copy(downloadIds = it.downloadIds - episodeId) }
    }

    internal suspend fun discardPendingDownloads(episodeIds: Set<String>? = null) = changeCheckpoints { values ->
        values.replaceAll { _, state -> state.copy(downloadIds =
            if (episodeIds == null) emptySet() else state.downloadIds - episodeIds) }
    }

    internal suspend fun cancelledDownloads(): Set<String> = stringSet(store.data.first()[CANCELLED])

    internal suspend fun reviveDownload(episodeId: String) {
        store.edit { values -> values[CANCELLED] = JSONArray((stringSet(values[CANCELLED]) - episodeId).toList()).toString() }
    }

    /** Durable removal intent closes the crash gap between cancelling an outbox and Media3's index. */
    internal suspend fun cancelDownloads(episodeIds: Set<String>, includePending: Boolean = false): Set<String> {
        var cancelled = emptySet<String>()
        store.edit { values ->
            val checkpoints = decodeCheckpoints(values[CHECKPOINTS]).toMutableMap()
            cancelled = episodeIds + if (includePending) checkpoints.values.flatMap { it.downloadIds }.toSet() else emptySet()
            checkpoints.replaceAll { _, state -> state.copy(downloadIds = state.downloadIds - cancelled) }
            values[CHECKPOINTS] = encodeCheckpoints(checkpoints)
            values[CANCELLED] = JSONArray((stringSet(values[CANCELLED]) + cancelled).toList()).toString()
        }
        return cancelled
    }

    /** Claim before posting: a process restart may omit a notice, but will never post it twice. */
    internal suspend fun claimNotifications(feedId: String): Set<String> {
        var claimed = emptySet<String>()
        changeCheckpoints { values ->
            values[feedId]?.let {
                claimed = it.notificationIds
                values[feedId] = it.copy(notificationIds = emptySet())
            }
        }
        return claimed
    }

    internal suspend fun pruneFeeds(activeIds: Set<String>) {
        store.edit { values ->
            val checkpoints = decodeCheckpoints(values[CHECKPOINTS]).filterKeys(activeIds::contains)
            values[CHECKPOINTS] = encodeCheckpoints(checkpoints)
            val old = decodeSettings(values[SETTINGS])
            values[SETTINGS] = encodeSettings(old.copy(autoDownloadFeedIds = old.autoDownloadFeedIds.intersect(activeIds)))
        }
    }

    private suspend fun changeCheckpoints(change: (MutableMap<String, FeedCheckpoint>) -> Unit) {
        store.edit { values ->
            val checkpoints = decodeCheckpoints(values[CHECKPOINTS]).toMutableMap()
            change(checkpoints)
            values[CHECKPOINTS] = encodeCheckpoints(checkpoints)
        }
    }

    companion object {
        private val SETTINGS = stringPreferencesKey("settings")
        private val CHECKPOINTS = stringPreferencesKey("feed_checkpoints")
        private val CANCELLED = stringPreferencesKey("cancelled_downloads")
        @Volatile private var instance: AutomationSettingsStore? = null
        fun get(context: Context): AutomationSettingsStore = instance ?: synchronized(this) {
            instance ?: AutomationSettingsStore(context).also { instance = it }
        }
    }
}

private fun stringSet(raw: String?): Set<String> = JSONArray(raw ?: "[]").let { values ->
    (0 until values.length()).map(values::getString).toSet()
}

private fun JSONObject.stringSet(key: String): Set<String> = optJSONArray(key)?.let { a ->
    (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotBlank) }.toSet()
} ?: emptySet()

internal fun decodeSettings(raw: String?): AutomationSettings {
    val j = JSONObject(raw ?: "{}")
    return AutomationSettings(j.optBoolean("refreshEnabled", true), j.optBoolean("notificationsEnabled", true),
        j.optBoolean("downloadsUnmeteredOnly", true), j.stringSet("autoDownloadFeedIds"),
        j.optLong("lastRefreshAt"), j.optString("lastRefreshSummary", "尚未执行后台刷新"), j.optBoolean("downloadsPaused"))
}

private fun encodeSettings(s: AutomationSettings): String = JSONObject().apply {
    put("refreshEnabled", s.refreshEnabled); put("notificationsEnabled", s.notificationsEnabled)
    put("downloadsUnmeteredOnly", s.downloadsUnmeteredOnly); put("autoDownloadFeedIds", JSONArray(s.autoDownloadFeedIds.toList()))
    put("lastRefreshAt", s.lastRefreshAt); put("lastRefreshSummary", s.lastRefreshSummary)
    put("downloadsPaused", s.downloadsPaused)
}.toString()

internal fun decodeCheckpoints(raw: String?): Map<String, FeedCheckpoint> {
    val root = JSONObject(raw ?: "{}")
    return root.keys().asSequence().associateWith { id ->
        val j = root.getJSONObject(id)
        FeedCheckpoint(j.stringSet("known"), j.stringSet("notify"), j.stringSet("download"), j.optBoolean("refreshing"), j.optLong("lastAttemptAt"))
    }
}

private fun encodeCheckpoints(values: Map<String, FeedCheckpoint>): String = JSONObject().apply {
    values.forEach { (id, state) -> put(id, JSONObject().apply {
        put("known", JSONArray(state.knownIds.toList())); put("notify", JSONArray(state.notificationIds.toList()))
        put("download", JSONArray(state.downloadIds.toList()))
        put("refreshing", state.refreshing)
        put("lastAttemptAt", state.lastAttemptAt)
    }) }
}.toString()
