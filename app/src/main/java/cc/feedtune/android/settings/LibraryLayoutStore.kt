package cc.feedtune.android.settings

import android.content.Context
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.PlaybackMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class EpisodePlaybackFilter(val label: String) {
    ALL("全部"), UNPLAYED("未播放"), PLAYED("已播放"),
}

data class LibraryLayout(
    val sections: List<String> = listOf("continue", "updates", "pending", "favorites", "statistics", "playlists"),
    val hiddenSections: Set<String> = emptySet(),
    val hiddenEntries: Set<String> = emptySet(),
    val feedSort: String = "title",
    val feedOrder: List<String> = emptyList(),
    val columns: Int = 0,
    val customizedHome: Boolean = false,
    val feedPlaybackFilters: Map<String, EpisodePlaybackFilter> = emptyMap(),
)

/** Small UI preferences; all mutations run on the UI thread and SharedPreferences applies atomically. */
class LibraryLayoutStore internal constructor(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("library_layout_v1", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(PlaybackMode.entries.associateWith(::read))
    val layouts = state.asStateFlow()

    fun update(mode: PlaybackMode, transform: (LibraryLayout) -> LibraryLayout) {
        val layout = transform(state.value.getValue(mode))
        val json = JSONObject().put("sections", JSONArray(layout.sections)).put("hidden", JSONArray(layout.hiddenSections.toList()))
            .put("hiddenEntries", JSONArray(layout.hiddenEntries.toList())).put("sort", layout.feedSort)
            .put("order", JSONArray(layout.feedOrder)).put("columns", layout.columns).put("customized", layout.customizedHome)
            .put("playbackFilters", JSONObject().apply {
                layout.feedPlaybackFilters.forEach { (feedId, filter) -> put(feedId, filter.name) }
            })
        preferences.edit().putString(mode.name, json.toString()).apply()
        state.value = state.value + (mode to layout)
    }

    private fun read(mode: PlaybackMode): LibraryLayout = runCatching {
        val json = JSONObject(preferences.getString(mode.name, "{}") ?: "{}")
        fun strings(key: String): List<String> = json.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
        val filters = json.optJSONObject("playbackFilters")
        val playbackFilters = filters?.keys()?.asSequence()?.mapNotNull { feedId ->
            EpisodePlaybackFilter.entries.firstOrNull { it.name == filters.optString(feedId) }?.let { feedId to it }
        }?.toMap().orEmpty()
        LibraryLayout(sections = strings("sections").ifEmpty { LibraryLayout().sections }, hiddenSections = strings("hidden").toSet(),
            hiddenEntries = strings("hiddenEntries").toSet(), feedSort = json.optString("sort", "title"), feedOrder = strings("order"),
            columns = json.optInt("columns").coerceIn(0, 3), customizedHome = json.optBoolean("customized"),
            feedPlaybackFilters = playbackFilters)
    }.getOrDefault(LibraryLayout())

    companion object {
        @Volatile private var instance: LibraryLayoutStore? = null
        fun get(context: Context): LibraryLayoutStore = instance ?: synchronized(this) {
            instance ?: LibraryLayoutStore(context).also { instance = it }
        }
    }
}

fun orderedFeeds(feeds: List<Feed>, layout: LibraryLayout): List<Feed> = when (layout.feedSort) {
    "recent" -> feeds.sortedWith(compareByDescending<Feed> { it.refreshedAt }.thenBy { it.id })
    "manual" -> {
        val positions = layout.feedOrder.withIndex().associate { it.value to it.index }
        feeds.sortedWith(compareBy<Feed> { positions[it.id] ?: Int.MAX_VALUE }.thenBy { it.title.lowercase() }.thenBy { it.id })
    }
    else -> feeds.sortedWith(compareBy<Feed> { it.title.lowercase() }.thenBy { it.id })
}
