package cc.feedtune.android.transfer

import android.content.Context
import cc.feedtune.android.FeedTuneApplication
import cc.feedtune.android.automation.AutomationSettingsStore
import cc.feedtune.android.automation.LibraryAutomation
import cc.feedtune.android.backup.BackupAndroidSettings
import cc.feedtune.android.backup.DecodedBackup
import cc.feedtune.android.core.LibrarySnapshot
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.playback.PlaybackPreferenceStore
import cc.feedtune.android.settings.LibraryLayoutStore
import cc.feedtune.android.settings.SettingsCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** Store-owned codecs preserve validation; account and job stores are never read. */
internal class AndroidBackupSettings(private val context: Context) {
    suspend fun capture(): String? {
        val app = context.applicationContext as? FeedTuneApplication ?: return null
        val layouts = withContext(Dispatchers.Main.immediate) { LibraryLayoutStore.get(app).layouts.value }
        val automation = AutomationSettingsStore.get(app).loaded()
        return BackupAndroidSettings.sanitize(JSONObject()
            .put("appSettings.v1", JSONObject(SettingsCodec.encode(app.settings.awaitLoaded())))
            .put("playbackPreferences.v1", JSONObject(PlaybackPreferenceStore.encode(PlaybackPreferenceStore(app).read())))
            .put("libraryLayout.v1", JSONObject().apply { layouts.forEach { (mode, layout) -> put(mode.name,
                JSONObject().put("sections", JSONArray(layout.sections)).put("hidden", JSONArray(layout.hiddenSections.toList()))
                    .put("hiddenEntries", JSONArray(layout.hiddenEntries.toList())).put("sort", layout.feedSort)
                    .put("order", JSONArray(layout.feedOrder)).put("columns", layout.columns).put("customized", layout.customizedHome)) } })
            .put("automation.v1", JSONObject().put("refreshEnabled", automation.refreshEnabled)
                .put("notificationsEnabled", automation.notificationsEnabled).put("downloadsUnmeteredOnly", automation.downloadsUnmeteredOnly)
                .put("autoDownloadFeedIds", JSONArray(automation.autoDownloadFeedIds.toList())).put("downloadsPaused", automation.downloadsPaused))
            .toString())
    }

    /** Room has committed first. Preferences are opt-in and separate from its transaction. */
    suspend fun restore(content: DecodedBackup, currentLibrary: LibrarySnapshot) {
        val app = context.applicationContext as? FeedTuneApplication ?: throw IOException("设置存储不可用")
        // Room may merge a feed by URL under a different existing local ID.
        val byId = currentLibrary.feeds.associateBy { it.id }
        val byUrl = currentLibrary.feeds.associateBy { it.sourceUrl }
        val aliases = content.feeds.mapNotNull { incoming ->
            (byId[incoming.id] ?: byUrl[incoming.sourceUrl])?.id?.let { incoming.id to it }
        }.toMap()
        val values = JSONObject(BackupAndroidSettings.remap(content.androidSettingsJson, aliases) ?: "{}")
        values.optJSONObject("appSettings.v1")?.let { imported ->
            val current = app.settings.awaitLoaded()
            val merged = JSONObject(SettingsCodec.encode(current))
            for (key in imported.keys()) if (merged.has(key)) merged.put(key, imported.get(key))
            val restored = SettingsCodec.decode(merged.toString())
            app.settings.update { restored }
            withTimeout(10_000) { app.settings.settings.first { it == restored } }
        }
        values.optJSONObject("playbackPreferences.v1")?.let { imported ->
            PlaybackPreferenceStore(app).write(PlaybackPreferenceStore.decode(imported.toString()).copy(timers = emptyMap()))
        }
        values.optJSONObject("libraryLayout.v1")?.let { layouts ->
            withContext(Dispatchers.Main.immediate) {
                val store = LibraryLayoutStore.get(app)
                for (mode in PlaybackMode.entries) {
                    val row = layouts.optJSONObject(mode.name) ?: continue
                    store.update(mode) { old -> old.copy(
                        sections = row.strings("sections") ?: old.sections,
                        hiddenSections = row.strings("hidden")?.toSet() ?: old.hiddenSections,
                        hiddenEntries = row.strings("hiddenEntries")?.toSet() ?: old.hiddenEntries,
                        feedSort = row.optString("sort", old.feedSort).takeIf { it in setOf("title", "recent", "manual") } ?: old.feedSort,
                        feedOrder = row.strings("order")?.filter(byId::containsKey) ?: old.feedOrder,
                        columns = row.optInt("columns", old.columns).coerceIn(0, 3),
                        customizedHome = row.optBoolean("customized", old.customizedHome)) }
                }
            }
            // The UI store uses apply(); a commit barrier also confirms pending writes reached disk.
            withContext(Dispatchers.IO) {
                if (!app.getSharedPreferences("library_layout_v1", Context.MODE_PRIVATE).edit().commit()) throw IOException("首页设置保存失败")
            }
        }
        values.optJSONObject("automation.v1")?.let { imported ->
            val store = AutomationSettingsStore.get(app)
            val current = store.loaded()
            val enabledFeeds = imported.strings("autoDownloadFeedIds")?.toSet()?.intersect(byId.keys) ?: current.autoDownloadFeedIds
            // Seed current inventory before enabling automation, so imported history cannot become a backlog.
            for (id in current.autoDownloadFeedIds + enabledFeeds) store.setAutoDownload(id, id in enabledFeeds,
                currentLibrary.episodes.filter { it.feedId == id }.map { it.id }.toSet())
            store.update { it.copy(notificationsEnabled = imported.optBoolean("notificationsEnabled", it.notificationsEnabled),
                downloadsUnmeteredOnly = imported.optBoolean("downloadsUnmeteredOnly", it.downloadsUnmeteredOnly),
                downloadsPaused = imported.optBoolean("downloadsPaused", it.downloadsPaused)) }
            LibraryAutomation.setEnabled(app, imported.optBoolean("refreshEnabled", current.refreshEnabled))
        }
    }

    private fun JSONObject.strings(key: String): List<String>? = optJSONArray(key)?.let { array ->
        (0 until array.length()).map { array.getString(it) }.distinct()
    }
}
