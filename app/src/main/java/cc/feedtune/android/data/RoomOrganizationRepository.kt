package cc.feedtune.android.data

import androidx.room.withTransaction
import cc.feedtune.android.core.*
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Wire contract matches LibraryOrganization.swift, including tombstones and reference-date seconds. */
object OrganizationJson {
    fun encode(snapshot: OrganizationSnapshot): String {
        validate(snapshot)
        return JSONObject().put("version", 1)
            .put("tags", JSONArray(snapshot.tags.map { tag -> JSONObject().put("id", tag.id).put("name", tag.name)
                .put("modeRaw", tag.modeRaw).put("itemIDs", JSONArray(tag.itemIDs.sorted())).put("isPinned", tag.isPinned)
                .put("modifiedAt", tag.modifiedAt).apply { tag.deletedAt?.let { put("deletedAt", it) } } }))
            .put("smartLists", JSONArray(snapshot.smartLists.map { list -> JSONObject().put("id", list.id).put("name", list.name)
                .put("modeRaw", list.modeRaw).put("rules", rulesObject(list.rules)).put("modifiedAt", list.modifiedAt)
                .apply { list.deletedAt?.let { put("deletedAt", it) } } })).toString()
    }

    fun decode(json: String): OrganizationSnapshot {
        val root = JSONObject(json)
        val version = number(root, "version").also { require(it == 1.0) { "不支持的资料库整理版本" } }.toInt()
        val tags = root.getJSONArray("tags").objects().map { value -> OrganizationTag(
            id = canonicalID(text(value, "id")), name = text(value, "name"), modeRaw = text(value, "modeRaw"),
            itemIDs = strings(value.getJSONArray("itemIDs")), isPinned = boolean(value, "isPinned"),
            modifiedAt = number(value, "modifiedAt"), deletedAt = optionalNumber(value, "deletedAt"),
        ) }
        val lists = root.getJSONArray("smartLists").objects().map { value -> OrganizationSmartList(
            id = canonicalID(text(value, "id")), name = text(value, "name"), modeRaw = text(value, "modeRaw"),
            rules = decodeRules(value.getJSONObject("rules")), modifiedAt = number(value, "modifiedAt"), deletedAt = optionalNumber(value, "deletedAt"),
        ) }
        return OrganizationSnapshot(version, tags, lists).also(::validate)
    }

    fun remap(snapshot: OrganizationSnapshot, feedAliases: Map<String, String>, episodeAliases: Map<String, String>): OrganizationSnapshot {
        fun item(id: String): String = when {
            id.startsWith("feed:") -> "feed:" + (feedAliases[id.removePrefix("feed:")] ?: id.removePrefix("feed:"))
            id.startsWith("episode:") -> "episode:" + (episodeAliases[id.removePrefix("episode:")] ?: id.removePrefix("episode:"))
            else -> id // Preserve future/unknown identities rather than silently discard them.
        }
        return snapshot.copy(tags = snapshot.tags.map { it.copy(itemIDs = it.itemIDs.map(::item).toSet()) },
            smartLists = snapshot.smartLists.map { list -> list.copy(rules = list.rules.copy(
                sourceFeedIDs = list.rules.sourceFeedIDs.map { feedAliases[it] ?: it }.toSet())) })
    }

    fun validate(snapshot: OrganizationSnapshot) {
        require(snapshot.version == 1) { "不支持的资料库整理版本" }
        require(snapshot.tags.map { canonicalID(it.id) }.distinct().size == snapshot.tags.size) { "重复的标签 ID" }
        require(snapshot.smartLists.map { canonicalID(it.id) }.distinct().size == snapshot.smartLists.size) { "重复的智能列表 ID" }
        snapshot.tags.forEach { validateRecord(it.id, it.name, it.modifiedAt, it.deletedAt) }
        snapshot.smartLists.forEach { validateRecord(it.id, it.name, it.modifiedAt, it.deletedAt); validateOrganizationRules(it.rules) }
    }

    internal fun rulesObject(rules: OrganizationRules): JSONObject = JSONObject()
        .put("sourceFeedIDs", JSONArray(rules.sourceFeedIDs.sorted())).put("favoritesOnly", rules.favoritesOnly)
        .put("downloadedOnly", rules.downloadedOnly).put("playback", rules.playback.wire).apply {
            rules.maxDurationSeconds?.let { put("maxDurationSeconds", it) }
            rules.publishedWithinDays?.let { put("publishedWithinDays", it) }
        }
    internal fun decodeRules(value: JSONObject): OrganizationRules = OrganizationRules(
        sourceFeedIDs = strings(value.getJSONArray("sourceFeedIDs")), favoritesOnly = boolean(value, "favoritesOnly"),
        downloadedOnly = boolean(value, "downloadedOnly"),
        playback = OrganizationPlayback.entries.firstOrNull { it.wire == text(value, "playback") }
            ?: throw IllegalArgumentException("无效的播放状态规则"),
        maxDurationSeconds = optionalNumber(value, "maxDurationSeconds"),
        publishedWithinDays = optionalNumber(value, "publishedWithinDays")?.let {
            require(it > 0 && it <= Int.MAX_VALUE && it == it.toInt().toDouble()) { "发布天数必须是正整数" }; it.toInt()
        },
    ).also(::validateOrganizationRules)
    internal fun strings(values: JSONArray): Set<String> = (0 until values.length()).map { index ->
        val value = values.get(index); require(value is String) { "关联 ID 必须是字符串" }; value
    }.toSet()
    internal fun canonicalID(id: String): String {
        require(id.matches(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))) { "无效的整理记录 UUID" }
        return UUID.fromString(id).toString().uppercase(Locale.ROOT)
    }
    private fun JSONArray.objects() = (0 until length()).map(::getJSONObject)
    private fun text(value: JSONObject, key: String): String = (value.get(key) as? String)
        ?: throw IllegalArgumentException("$key 必须是字符串")
    private fun boolean(value: JSONObject, key: String): Boolean = (value.get(key) as? Boolean)
        ?: throw IllegalArgumentException("$key 必须是布尔值")
    private fun optionalNumber(value: JSONObject, key: String): Double? = if (!value.has(key) || value.isNull(key)) null else number(value, key)
    private fun number(value: JSONObject, key: String): Double {
        val raw = value.get(key); require(raw is Number) { "$key 必须是数字" }
        return raw.toDouble().also { require(it.isFinite()) { "无效的时间或数值" } }
    }
    private fun validateRecord(id: String, name: String, modifiedAt: Double, deletedAt: Double?) {
        canonicalID(id)
        require(name.isNotBlank()) { "名称不能为空" }
        require(modifiedAt.isFinite() && (deletedAt == null || deletedAt.isFinite())) { "无效的整理记录时间" }
    }
}

internal class RoomOrganizationRepository(
    private val database: LibraryDatabase,
    scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
) : OrganizationActions {
    private val dao = database.organizationDao()
    private val state = MutableStateFlow(OrganizationSnapshot())
    override val snapshot: StateFlow<OrganizationSnapshot> = state.asStateFlow()
    private val publicationLock = Mutex()

    init {
        scope.launch {
            database.invalidationTracker.createFlow("organization_tags", "organization_smart_lists", emitInitialState = true).collect {
                publicationLock.withLock { state.value = database.withTransaction { read() } }
            }
        }
    }

    override suspend fun createTag(name: String, mode: PlaybackMode): String {
        val tag = OrganizationTag(name = editableName(name), modeRaw = mode.organizationRaw, id = UUID.randomUUID().toString().uppercase(Locale.ROOT))
        mutate { it.copy(tags = it.tags + tag.copy(modifiedAt = nextDate(tag.modifiedAt))) }
        return tag.id
    }
    override suspend fun renameTag(id: String, name: String) { val title = editableName(name); updateTag(id) { it.copy(name = title) } }
    override suspend fun setTagPinned(id: String, pinned: Boolean) { updateTag(id) { it.copy(isPinned = pinned) } }
    override suspend fun deleteTag(id: String) = mutate { snapshot -> snapshot.copy(tags = snapshot.tags.map { tag ->
        if (tag.id != OrganizationJson.canonicalID(id) || tag.deletedAt != null) tag else nextDate(tag.modifiedAt).let { tag.copy(modifiedAt = it, deletedAt = it) }
    }) }

    override suspend fun applyTags(mode: PlaybackMode, itemIDs: Set<String>, changes: Map<String, Boolean>) = mutate { snapshot ->
        val libraryDao = database.libraryDao()
        val valid = if (mode == PlaybackMode.MUSIC) {
            val feeds = libraryDao.allFeeds().filter { it.mode == mode.name }.map { it.id }.toSet()
            libraryDao.allEpisodes().filter { it.feedId in feeds }.map { organizationEpisodeID(it.id) }.toSet()
        } else libraryDao.allFeeds().filter { it.mode == mode.name }.map { organizationFeedID(it.id) }.toSet()
        require(itemIDs.all { it in valid }) { "部分内容已被删除或属于其他模式，请刷新后重试" }
        val canonical = changes.mapKeys { OrganizationJson.canonicalID(it.key) }
        require(canonical.size == changes.size) { "重复的标签变更" }
        canonical.keys.forEach { id ->
            require(snapshot.tags.any { it.id == id && it.modeRaw == mode.organizationRaw && it.deletedAt == null }) { "标签已被删除或属于其他模式" }
        }
        snapshot.copy(tags = snapshot.tags.map { tag ->
            val include = canonical[tag.id] ?: return@map tag
            val ids = if (include) tag.itemIDs + itemIDs else tag.itemIDs - itemIDs
            if (ids == tag.itemIDs) tag else tag.copy(itemIDs = ids, modifiedAt = nextDate(tag.modifiedAt))
        })
    }

    override suspend fun saveSmartList(list: OrganizationSmartList) {
        val normalized = list.copy(id = OrganizationJson.canonicalID(list.id), name = editableName(list.name))
        require(PlaybackMode.entries.any { it.organizationRaw == normalized.modeRaw }) { "无效的内容模式" }
        OrganizationJson.validate(OrganizationSnapshot(smartLists = listOf(normalized)))
        mutate { snapshot ->
            val previous = snapshot.smartLists.firstOrNull { it.id == normalized.id }
            require(previous?.deletedAt == null && normalized.deletedAt == null) { "此智能列表已被删除" }
            require(previous == null || previous.modeRaw == normalized.modeRaw) { "不能更改智能列表所属模式" }
            val comparable = normalized.copy(modifiedAt = previous?.modifiedAt ?: normalized.modifiedAt)
            if (comparable == previous) snapshot else snapshot.copy(smartLists = snapshot.smartLists.filterNot { it.id == normalized.id } +
                normalized.copy(modifiedAt = nextDate(maxOf(previous?.modifiedAt ?: 0.0, normalized.modifiedAt))))
        }
    }
    override suspend fun deleteSmartList(id: String) = mutate { snapshot -> snapshot.copy(smartLists = snapshot.smartLists.map { list ->
        if (list.id != OrganizationJson.canonicalID(id) || list.deletedAt != null) list else nextDate(list.modifiedAt).let { list.copy(modifiedAt = it, deletedAt = it) }
    }) }
    override suspend fun exportJson(): String = withContext(Dispatchers.IO) {
        publicationLock.withLock { OrganizationJson.encode(database.withTransaction { read() }) }
    }
    override suspend fun restoreJson(json: String, feedAliases: Map<String, String>, episodeAliases: Map<String, String>) {
        val incoming = OrganizationJson.remap(OrganizationJson.decode(json), feedAliases, episodeAliases)
        mutate { local ->
            val tagIDs = local.tags.map { it.id }.toSet()
            val listIDs = local.smartLists.map { it.id }.toSet()
            local.copy(tags = local.tags + incoming.tags.filterNot { it.id in tagIDs },
                smartLists = local.smartLists + incoming.smartLists.filterNot { it.id in listIDs })
        }
    }

    private suspend fun updateTag(id: String, update: (OrganizationTag) -> OrganizationTag) = mutate { snapshot ->
        val key = OrganizationJson.canonicalID(id)
        require(snapshot.tags.any { it.id == key && it.deletedAt == null }) { "此标签已被删除" }
        snapshot.copy(tags = snapshot.tags.map { tag ->
            if (tag.id != key) tag else update(tag).let { candidate ->
                if (candidate == tag) tag else candidate.copy(modifiedAt = nextDate(tag.modifiedAt))
            }
        })
    }
    /** All writes and publication are serialized; a failed transaction leaves the previous snapshot intact. */
    private suspend fun mutate(transform: suspend (OrganizationSnapshot) -> OrganizationSnapshot): Unit = withContext(Dispatchers.IO) {
        publicationLock.withLock {
            val committed = database.withTransaction {
                val before = read()
                val after = transform(before)
                OrganizationJson.validate(after)
                if (before != after) {
                    dao.saveTags(after.tags.map { OrganizationTagEntity(it.id, it.name, it.modeRaw, JSONArray(it.itemIDs.sorted()).toString(), it.isPinned, it.modifiedAt, it.deletedAt) })
                    dao.saveSmartLists(after.smartLists.map { OrganizationSmartListEntity(it.id, it.name, it.modeRaw, OrganizationJson.rulesObject(it.rules).toString(), it.modifiedAt, it.deletedAt) })
                }
                after
            }
            state.value = committed
        }
    }
    private suspend fun read() = OrganizationSnapshot(
        tags = dao.tags().map { OrganizationTag(it.id, it.name, it.modeRaw, OrganizationJson.strings(JSONArray(it.itemIDs)), it.isPinned, it.modifiedAt, it.deletedAt) },
        smartLists = dao.smartLists().map { OrganizationSmartList(it.id, it.name, it.modeRaw, OrganizationJson.decodeRules(JSONObject(it.rules)), it.modifiedAt, it.deletedAt) },
    ).also(OrganizationJson::validate)
    private fun nextDate(previous: Double): Double = maxOf(now() / 1000.0 - 978307200.0, Math.nextUp(previous))
    private fun editableName(name: String): String = name.trim().also {
        require(it.isNotBlank() && it.length <= 200 && it.none(Char::isISOControl)) { "名称不能为空、包含控制字符或超过 200 字符" }
    }
}
