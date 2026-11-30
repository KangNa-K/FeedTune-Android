package cc.feedtune.android.core

import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.StateFlow

/** Dates are seconds since Apple's 2001 reference date, preserving iOS sub-millisecond precision. */
data class OrganizationTag(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val modeRaw: String,
    val itemIDs: Set<String> = emptySet(),
    val isPinned: Boolean = false,
    val modifiedAt: Double = 0.0,
    val deletedAt: Double? = null,
)

enum class OrganizationPlayback(val wire: String, val label: String) {
    ANY("any", "不限"), UNPLAYED("unplayed", "未播放"), IN_PROGRESS("inProgress", "进行中"), COMPLETED("completed", "已完成")
}

data class OrganizationRules(
    val sourceFeedIDs: Set<String> = emptySet(),
    val favoritesOnly: Boolean = false,
    val downloadedOnly: Boolean = false,
    val playback: OrganizationPlayback = OrganizationPlayback.ANY,
    val maxDurationSeconds: Double? = null,
    val publishedWithinDays: Int? = null,
) {
    fun summary(): String = buildList {
        if (sourceFeedIDs.isNotEmpty()) add("${sourceFeedIDs.size} 个来源（任选）")
        if (favoritesOnly) add("已收藏")
        if (downloadedOnly) add("已下载")
        if (playback != OrganizationPlayback.ANY) add(playback.label)
        maxDurationSeconds?.let { add("不超过 ${"%.1f".format(java.util.Locale.ROOT, it / 60)} 分钟") }
        publishedWithinDays?.let { add("最近 $it 天") }
    }.joinToString(" · ").ifEmpty { "全部内容" }
}

data class OrganizationSmartList(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val modeRaw: String,
    val rules: OrganizationRules = OrganizationRules(),
    val modifiedAt: Double = 0.0,
    val deletedAt: Double? = null,
)

data class OrganizationSnapshot(
    val version: Int = 1,
    val tags: List<OrganizationTag> = emptyList(),
    val smartLists: List<OrganizationSmartList> = emptyList(),
) {
    fun tags(mode: PlaybackMode): List<OrganizationTag> = tags.filter { it.modeRaw == mode.organizationRaw && it.deletedAt == null }
        .sortedWith(compareByDescending<OrganizationTag> { it.isPinned }.thenBy { it.name }.thenBy { it.id })
    fun smartLists(mode: PlaybackMode): List<OrganizationSmartList> = smartLists.filter { it.modeRaw == mode.organizationRaw && it.deletedAt == null }
        .sortedWith(compareBy<OrganizationSmartList> { it.name }.thenBy { it.id })
}

val PlaybackMode.organizationRaw: String get() = name.lowercase(java.util.Locale.ROOT)
fun organizationFeedID(id: String): String = "feed:$id"
fun organizationEpisodeID(id: String): String = "episode:$id"

interface OrganizationActions {
    val snapshot: StateFlow<OrganizationSnapshot>
    suspend fun createTag(name: String, mode: PlaybackMode): String
    suspend fun renameTag(id: String, name: String)
    suspend fun deleteTag(id: String)
    suspend fun setTagPinned(id: String, pinned: Boolean)
    /** All changes commit together. Untouched mixed memberships remain unchanged. IDs include feed:/episode:. */
    suspend fun applyTags(mode: PlaybackMode, itemIDs: Set<String>, changes: Map<String, Boolean>)
    suspend fun saveSmartList(list: OrganizationSmartList)
    suspend fun deleteSmartList(id: String)
    suspend fun exportJson(): String
    /** Add missing UUIDs only; existing records, including tombstones, always win. */
    suspend fun restoreJson(json: String, feedAliases: Map<String, String> = emptyMap(), episodeAliases: Map<String, String> = emptyMap())
}

fun organizationTemplate(mode: PlaybackMode): OrganizationSmartList = when (mode) {
    PlaybackMode.PODCAST -> OrganizationSmartList(name = "近期未听", modeRaw = mode.organizationRaw,
        rules = OrganizationRules(playback = OrganizationPlayback.UNPLAYED, publishedWithinDays = 7))
    PlaybackMode.MUSIC -> OrganizationSmartList(name = "已下载的收藏", modeRaw = mode.organizationRaw,
        rules = OrganizationRules(favoritesOnly = true, downloadedOnly = true))
    PlaybackMode.AUDIOBOOK -> OrganizationSmartList(name = "正在收听", modeRaw = mode.organizationRaw,
        rules = OrganizationRules(playback = OrganizationPlayback.IN_PROGRESS))
}

data class OrganizationQuery(
    val mode: PlaybackMode,
    val catalog: Boolean = false,
    val tagIDs: Set<String> = emptySet(),
    val unclassifiedOnly: Boolean = false,
    val rules: OrganizationRules = OrganizationRules(),
    val search: String = "",
    val offset: Int = 0,
)
data class OrganizationItem(val id: String, val tagItemID: String, val feed: Feed, val episode: Episode? = null)
data class OrganizationPage(val items: List<OrganizationItem>, val totalCount: Int)

/** Query the full mode before applying the fixed 60-item page, never a prefiltered page of candidates. */
fun queryOrganization(
    library: LibrarySnapshot,
    organization: OrganizationSnapshot,
    query: OrganizationQuery,
    downloadedIDs: Set<String>,
    nowMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): OrganizationPage {
    val rules = query.rules
    validateOrganizationRules(rules)
    val tags = organization.tags(query.mode)
    val selectedTags = query.tagIDs.map { id -> tags.firstOrNull { it.id == id } ?: return OrganizationPage(emptyList(), 0) }
    fun tagsMatch(id: String): Boolean = (!query.unclassifiedOnly || tags.none { id in it.itemIDs }) && selectedTags.all { id in it.itemIDs }
    val feeds = library.feeds.filter { it.mode == query.mode }.distinctBy { it.id }
    val feedByID = feeds.associateBy { it.id }
    val chapters = library.episodes.filter { it.feedId in feedByID }.distinctBy { it.id }.groupBy { it.feedId }
    val cutoff = rules.publishedWithinDays?.let { Instant.ofEpochMilli(nowMs).atZone(zone).minusDays(it.toLong()).toInstant().toEpochMilli() }
    val search = query.search.trim()
    fun searchMatch(vararg fields: String) = search.isEmpty() || fields.any { it.contains(search, ignoreCase = true) }
    fun sourceMatch(id: String) = rules.sourceFeedIDs.isEmpty() || id in rules.sourceFeedIDs
    fun durationMatch(episodes: List<Episode>): Boolean = rules.maxDurationSeconds?.let { max ->
        episodes.isNotEmpty() && episodes.all { it.durationSeconds.isFinite() && it.durationSeconds > 0 } &&
            episodes.sumOf { it.durationSeconds }.let { it.isFinite() && it <= max }
    } ?: true
    fun publicationMatch(episodes: List<Episode>) = cutoff == null || episodes.any { it.publishedAt > 0 && it.publishedAt >= cutoff }
    fun progressMatch(episodes: List<Episode>): Boolean {
        val completed = episodes.count { it.played }
        val started = episodes.any { it.played || it.positionMs > 0 }
        return when (rules.playback) {
            OrganizationPlayback.ANY -> true
            OrganizationPlayback.UNPLAYED -> episodes.isNotEmpty() && !started
            OrganizationPlayback.IN_PROGRESS -> started && completed < episodes.size
            OrganizationPlayback.COMPLETED -> episodes.isNotEmpty() && completed == episodes.size
        }
    }
    val matches = if (query.mode == PlaybackMode.AUDIOBOOK || query.mode == PlaybackMode.PODCAST && query.catalog) {
        feeds.asSequence().filter { feed ->
            val episodes = chapters[feed.id].orEmpty()
            tagsMatch(organizationFeedID(feed.id)) && sourceMatch(feed.id) && searchMatch(feed.title, feed.author) &&
                progressMatch(episodes) && (!rules.favoritesOnly || episodes.any { it.favorite || it.saved }) &&
                (!rules.downloadedOnly || episodes.any { it.id in downloadedIDs }) && durationMatch(episodes) && publicationMatch(episodes)
        }.sortedWith(compareBy<Feed> { it.title }.thenBy { it.id })
            .map { OrganizationItem(organizationFeedID(it.id), organizationFeedID(it.id), it) }.toList()
    } else {
        chapters.values.asSequence().flatten().filter { episode ->
            val feed = feedByID.getValue(episode.feedId)
            val tagID = if (query.mode == PlaybackMode.MUSIC) organizationEpisodeID(episode.id) else organizationFeedID(feed.id)
            tagsMatch(tagID) && sourceMatch(feed.id) && searchMatch(episode.title, episode.author, feed.title) &&
                progressMatch(listOf(episode)) && (!rules.favoritesOnly || episode.favorite || episode.saved) &&
                (!rules.downloadedOnly || episode.id in downloadedIDs) && durationMatch(listOf(episode)) && publicationMatch(listOf(episode))
        }.sortedWith(compareByDescending<Episode> { it.publishedAt }.thenBy { it.id }).map { episode ->
            val feed = feedByID.getValue(episode.feedId)
            OrganizationItem(organizationEpisodeID(episode.id), if (query.mode == PlaybackMode.MUSIC) organizationEpisodeID(episode.id) else organizationFeedID(feed.id), feed, episode)
        }.toList()
    }
    return OrganizationPage(matches.drop(query.offset.coerceAtLeast(0)).take(60), matches.size)
}

fun validateOrganizationRules(rules: OrganizationRules) {
    require(rules.maxDurationSeconds == null || rules.maxDurationSeconds.isFinite() && rules.maxDurationSeconds > 0) { "时长上限必须是有限正数" }
    require(rules.publishedWithinDays == null || rules.publishedWithinDays > 0) { "发布天数必须是正整数" }
    require(rules.sourceFeedIDs.none { it.isBlank() }) { "来源 ID 不能为空" }
}
