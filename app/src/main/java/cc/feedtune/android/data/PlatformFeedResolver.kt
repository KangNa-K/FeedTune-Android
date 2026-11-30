package cc.feedtune.android.data

import cc.feedtune.android.network.withPlatformRequestPolicy
import kotlinx.coroutines.delay
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlin.random.Random

internal class PlatformFeedException(message: String, cause: Throwable? = null) : IOException(message, cause)

internal val XIAOYUZHOU_HOSTS = setOf("www.xiaoyuzhoufm.com", "xiaoyuzhoufm.com")

internal data class PlatformHttpResponse(val code: Int, val finalUrl: String, val body: ByteArray)

internal fun interface PlatformHttpTransport {
    suspend fun get(url: String, headers: Map<String, String>): PlatformHttpResponse
}

internal interface PlatformFeedResolver {
    suspend fun resolveSourceUrl(sourceUrl: String): String = sourceUrl
    suspend fun resolve(sourceUrl: String, titleHint: String?): ParsedFeed?
    suspend fun resolveForImport(sourceUrl: String, titleHint: String?): ParsedFeed? = resolve(sourceUrl, titleHint)
    fun configureXiaoyuzhouCatalogueLoader(loader: suspend (String) -> ParsedFeed) = Unit
    suspend fun loadMore(sourceUrl: String, nextPage: String, existingGuids: Set<String>): ParsedFeed? = null
    suspend fun loadMore(
        sourceUrl: String, nextPage: String, existingGuids: Set<String>, existingAudioUrls: Set<String>,
    ): ParsedFeed? = loadMore(sourceUrl, nextPage, existingGuids)
    suspend fun loadMore(
        sourceUrl: String, nextPage: String, existingGuids: Set<String>, existingAudioUrls: Set<String>,
        existingEpisodes: List<cc.feedtune.android.core.Episode>,
    ): ParsedFeed? = loadMore(sourceUrl, nextPage, existingGuids, existingAudioUrls)
    suspend fun channelArtwork(sourceUrl: String): String? = null
    suspend fun channelMetadata(sourceUrl: String): ChannelMetadata? = channelArtwork(sourceUrl)?.let { ChannelMetadata(it) }
}

internal class HttpPlatformFeedResolver(
    private val transport: PlatformHttpTransport,
) : PlatformFeedResolver {
    constructor(client: OkHttpClient) : this(OkHttpPlatformHttpTransport(client))
    private val bilibili = BilibiliFeedResolver(transport)
    private val applePodcasts = ApplePodcastResolver(transport)
    @Volatile private var xiaoyuzhouCatalogueLoader: (suspend (String) -> ParsedFeed)? = null
    private val xiaoyuzhouPagination = XiaoyuzhouPagination(history = { source ->
        val podcastId = xiaoyuzhouPodcastId(source)
        val loader = xiaoyuzhouCatalogueLoader
            ?: throw PlatformFeedException("加载小宇宙完整节目目录需要先登录小宇宙账号")
        loader(podcastId)
    })

    override fun configureXiaoyuzhouCatalogueLoader(loader: suspend (String) -> ParsedFeed) {
        xiaoyuzhouCatalogueLoader = loader
    }

    override suspend fun resolveSourceUrl(sourceUrl: String): String {
        val input = FeedIdentity.checkedUrl(sourceUrl)
        if (BilibiliFeedResolver.supports(input.host)) return bilibili.expand(sourceUrl).toString()
        if (!SubscriptionLinks.neteaseShortHost(input.host)) return FeedIdentity.canonicalSubscriptionSource(sourceUrl)
        val response = transport.get(sourceUrl, mapOf(
            "User-Agent" to "Mozilla/5.0", "Accept" to "text/html,application/xhtml+xml",
        ))
        if (response.code !in 200..299) throw PlatformFeedException("网易云短链接展开失败（HTTP ${response.code}）")
        if (FeedIdentity.neteaseRoute(response.finalUrl) == null) {
            throw PlatformFeedException("网易云短链接未指向支持的公开歌单或电台")
        }
        return FeedIdentity.canonicalSubscriptionSource(response.finalUrl)
    }

    override suspend fun channelArtwork(sourceUrl: String): String? = channelMetadata(sourceUrl)?.artworkUrl
    override suspend fun channelMetadata(sourceUrl: String): ChannelMetadata? {
        val host = FeedIdentity.checkedUrl(sourceUrl).host
        if (host !in XIAOYUZHOU_HOSTS) return bilibili.channelMetadata(sourceUrl)
        val podcast = xiaoyuzhouPage(sourceUrl).podcast
        return ChannelMetadata(
            artworkUrl = safeHttpUrl(podcast.optJSONObject("image")?.optString("picUrl")),
            sourceEpisodeCount = podcast.optInt("episodeCount", -1).takeIf { it >= 0 },
            description = xiaoyuzhouDescription(podcast),
        )
    }

    override suspend fun loadMore(sourceUrl: String, nextPage: String, existingGuids: Set<String>): ParsedFeed? =
        loadMore(sourceUrl, nextPage, existingGuids, emptySet())

    override suspend fun loadMore(
        sourceUrl: String, nextPage: String, existingGuids: Set<String>, existingAudioUrls: Set<String>,
    ): ParsedFeed? =
        if (FeedIdentity.checkedUrl(sourceUrl).host in XIAOYUZHOU_HOSTS)
            xiaoyuzhouPagination.loadMore(sourceUrl, nextPage, existingGuids, existingAudioUrls)
        else bilibili.loadMore(sourceUrl, nextPage, existingGuids)

    override suspend fun loadMore(
        sourceUrl: String, nextPage: String, existingGuids: Set<String>, existingAudioUrls: Set<String>,
        existingEpisodes: List<cc.feedtune.android.core.Episode>,
    ): ParsedFeed? =
        if (FeedIdentity.checkedUrl(sourceUrl).host in XIAOYUZHOU_HOSTS)
            xiaoyuzhouPagination.loadMore(sourceUrl, nextPage, existingGuids, existingAudioUrls, existingEpisodes)
        else bilibili.loadMore(sourceUrl, nextPage, existingGuids)

    override suspend fun resolve(sourceUrl: String, titleHint: String?): ParsedFeed? {
        if (SubscriptionLinks.neteaseShortHost(FeedIdentity.checkedUrl(sourceUrl).host)) {
            return resolve(resolveSourceUrl(sourceUrl), titleHint)
        }
        val url = FeedIdentity.checkedUrl(sourceUrl)
        return when {
            ApplePodcastResolver.supports(url.host) -> applePodcasts.resolveFeed(sourceUrl)
            url.host in XIAOYUZHOU_HOSTS ->
                resolveXiaoyuzhou(sourceUrl)
            BilibiliFeedResolver.supports(url.host) -> bilibili.resolve(sourceUrl, titleHint)
            FeedIdentity.neteaseRoute(sourceUrl) != null -> resolveNetease(sourceUrl, titleHint)
            else -> null
        }
    }

    override suspend fun resolveForImport(sourceUrl: String, titleHint: String?): ParsedFeed? {
        if (FeedIdentity.checkedUrl(sourceUrl).host !in XIAOYUZHOU_HOSTS) return resolve(sourceUrl, titleHint)
        // Use the supplied Xiaoyuzhou page for the initial batch. Full history is loaded
        // on demand from the authenticated Xiaoyuzhou catalogue.
        val page = xiaoyuzhouPage(sourceUrl)
        return XiaoyuzhouCatalogueIntegration.attachPublicTranscriptLocators(
            page.podcast, xiaoyuzhouFeed(page.podcast, page.sharedEpisode),
        )
    }

    private suspend fun resolveXiaoyuzhou(sourceUrl: String): ParsedFeed {
        val page = xiaoyuzhouPage(sourceUrl)
        return XiaoyuzhouCatalogueIntegration.attachPublicTranscriptLocators(
            page.podcast, xiaoyuzhouFeed(page.podcast, page.sharedEpisode),
        )
    }

    private suspend fun xiaoyuzhouPodcastId(sourceUrl: String): String {
        val url = FeedIdentity.checkedUrl(sourceUrl)
        val parts = url.encodedPath.split('/').filter(String::isNotEmpty)
        if (parts.size != 2 || parts[0] !in setOf("podcast", "episode") || !isXyId(parts[1])) {
            throw PlatformFeedException("小宇宙地址格式不受支持，请使用节目或单集分享链接")
        }
        if (parts[0] == "podcast") return parts[1]
        return xiaoyuzhouPage(sourceUrl).podcast.optString("pid")
            .takeIf(::isXyId) ?: throw PlatformFeedException("无法从小宇宙单集链接识别节目")
    }

    private data class XiaoyuzhouPage(val podcast: JSONObject, val sharedEpisode: JSONObject?)

    /** Read the programme's total without loading historical RSS or parsing playable episodes. */
    private suspend fun xiaoyuzhouPage(sourceUrl: String): XiaoyuzhouPage {
        val input = FeedIdentity.checkedUrl(sourceUrl)
        val parts = input.encodedPath.split('/').filter(String::isNotEmpty)
        if (parts.size != 2 || parts[0] !in setOf("podcast", "episode") || !isXyId(parts[1])) {
            throw PlatformFeedException("小宇宙地址格式不受支持，请使用节目或单集分享链接")
        }
        val pageUrl = "https://www.xiaoyuzhoufm.com/${parts[0]}/${parts[1]}"
        val page = get(pageUrl, "text/html")
        val root = nextData(page)
        val props = root.optJSONObject("props")?.optJSONObject("pageProps")
            ?: throw PlatformFeedException("小宇宙页面没有公开节目数据")
        val podcastId: String
        val podcast: JSONObject
        val sharedEpisode: JSONObject?
        if (parts[0] == "podcast") {
            podcast = props.optJSONObject("podcast")
                ?: throw PlatformFeedException("小宇宙节目不存在或暂不可访问")
            podcastId = parts[1]
            sharedEpisode = null
        } else {
            val episode = props.optJSONObject("episode")
                ?: throw PlatformFeedException("小宇宙单集不存在或暂不可访问")
            val nested = episode.optJSONObject("podcast")
                ?: throw PlatformFeedException("该小宇宙单集没有可公开的节目目录")
            podcastId = nested.optString("pid")
            if (!isXyId(podcastId) || episode.optString("eid") != parts[1]) {
                throw PlatformFeedException("小宇宙单集页面与分享地址不匹配")
            }
            sharedEpisode = episode
            val finalPageUrl = "https://www.xiaoyuzhoufm.com/podcast/$podcastId"
            val podcastPage = nextData(get(finalPageUrl, "text/html"))
                .optJSONObject("props")?.optJSONObject("pageProps")?.optJSONObject("podcast")
                ?: throw PlatformFeedException("小宇宙节目不存在或暂不可访问")
            podcast = podcastPage
        }
        if (!isXyId(podcastId) || podcast.optString("pid") != podcastId) {
            throw PlatformFeedException("小宇宙节目页面数据无效")
        }
        return XiaoyuzhouPage(podcast, sharedEpisode)
    }

    private fun xiaoyuzhouFeed(podcast: JSONObject, sharedEpisode: JSONObject? = null): ParsedFeed {
        val title = podcast.optString("title").trim().takeIf { it.isNotEmpty() && it.length <= 200 }
            ?: throw PlatformFeedException("小宇宙节目没有有效名称")
        val id = podcast.optString("pid")
        val episodes = podcast.optJSONArray("episodes")
        val catalogue = linkedMapOf<String, cc.feedtune.android.accounts.XiaoyuzhouCatalogueEntry>()
        if (episodes != null) for (index in 0 until episodes.length()) {
            val item = episodes.optJSONObject(index) ?: continue
            xiaoyuzhouEntry(item, id)?.let { catalogue.putIfAbsent(it.id, it) }
        }
        val reportedCount = podcast.optInt("episodeCount", -1)
        val complete = episodes != null && reportedCount == catalogue.size &&
            episodes.length() == catalogue.size && (sharedEpisode == null || sharedEpisode.optString("eid") in catalogue)
        // Episode links can predate the current public batch and carry fuller show notes.
        sharedEpisode?.let { xiaoyuzhouEntry(it, id)?.let { catalogue[it.id] = it } }
        if (catalogue.isEmpty() && !complete) throw PlatformFeedException("小宇宙节目没有可公开查看的单集")
        val parsedEpisodes = catalogue.values.mapNotNull { entry ->
            val audio = entry.audioUrl?.takeUnless { entry.isPaid } ?: return@mapNotNull null
            // Preserve the existing public-page GUIDs and local playback identities.
            ParsedEpisode(entry.id, entry.title, audio, entry.description, podcast.optString("author"),
                entry.artworkUrl, entry.publishedAt ?: 0, entry.durationSeconds ?: 0.0)
        }
        val artwork = podcast.optJSONObject("image")?.optString("picUrl")
        val declaredCount = reportedCount.coerceAtLeast(catalogue.size)
        return ParsedFeed(
            title = title,
            description = xiaoyuzhouDescription(podcast),
            author = podcast.optString("author"),
            artworkUrl = safeHttpUrl(artwork),
            episodes = parsedEpisodes,
            sourceEpisodeCount = declaredCount,
            nextPage = XIAOYUZHOU_HISTORY_START.takeIf { declaredCount > catalogue.size },
            xiaoyuzhouCatalogue = cc.feedtune.android.accounts.XiaoyuzhouCatalogue(
                id, title, xiaoyuzhouDescription(podcast), podcast.optString("author"), safeHttpUrl(artwork),
                declaredCount, catalogue.values.toList(),
            ),
            isCompleteSnapshot = complete,
        )
    }

    private fun xiaoyuzhouEntry(item: JSONObject, podcastId: String): cc.feedtune.android.accounts.XiaoyuzhouCatalogueEntry? {
        val episodeId = item.optString("eid")
        if (!isXyId(episodeId) || !belongsToPodcast(item, podcastId)) return null
        if (item.optString("status") != "NORMAL") return null
        val payType = item.optString("payType").takeIf(String::isNotEmpty)
        val paid = payType != null && payType != "FREE"
        if (!paid && item.optBoolean("isPrivateMedia")) return null
        val mediaSource = item.optJSONObject("media")?.optJSONObject("source")
        val audio = if (paid) null else {
            if (mediaSource?.optString("mode") != "PUBLIC") return null
            safeHttpUrl(mediaSource.optString("url")) ?: return null
        }
        val description = (item.opt("shownotes") as? String).takeUnless { it.isNullOrBlank() }
            ?: (item.opt("description") as? String).orEmpty()
        return cc.feedtune.android.accounts.XiaoyuzhouCatalogueEntry(
            id = episodeId,
            title = item.optString("title").trim().ifEmpty { episodeId },
            audioUrl = audio,
            description = FeedText.clean(description),
            artworkUrl = safeHttpUrl(item.optJSONObject("image")?.optString("picUrl")),
            publishedAt = FeedValues.date(item.optString("pubDate")),
            durationSeconds = item.optDouble("duration", 0.0).takeIf { it.isFinite() && it > 0 } ?: 0.0,
            isPaid = paid,
            transcriptLocator = cc.feedtune.android.accounts.XiaoyuzhouIdentity.Episode(episodeId).transcriptLocator,
        )
    }

    private fun xiaoyuzhouDescription(podcast: JSONObject): String =
        FeedText.clean(podcast.optString("description").ifBlank { podcast.optString("brief") })

    private suspend fun resolveBilibili(sourceUrl: String, titleHint: String?): ParsedFeed {
        val url = FeedIdentity.checkedUrl(sourceUrl)
        val mid = url.encodedPath.split('/').filter(String::isNotEmpty).firstOrNull()
            ?.toLongOrNull()?.takeIf { it > 0 }
            ?: throw PlatformFeedException("B 站订阅地址不是有效的 UP 主空间页")
        val parameters = sortedMapOf(
            "build" to BILI_BUILD,
            "channel" to "master",
            "c_locale" to "zh_CN",
            "mobi_app" to "android",
            "platform" to "android",
            "ps" to "20",
            "qn" to "32",
            "s_locale" to "zh_CN",
            "statistics" to "{\"appId\":1,\"platform\":3,\"version\":\"8.43.0\",\"abtest\":\"\"}",
            "version" to BILI_VERSION,
            "vmid" to mid.toString(),
        )
        val episodes = ArrayList<ParsedEpisode>(BILIBILI_INITIAL_EPISODES)
        val seen = HashSet<String>()
        var author = ""
        var channelArtwork: String? = null
        var cursor: Pair<String, String>? = null
        for (pageIndex in 0 until BILIBILI_INITIAL_PAGES) {
            val pageParameters = parameters.toMutableMap()
            cursor?.let { (aid, next) ->
                pageParameters["aid"] = aid
                pageParameters["next"] = next
            }
            val endpoint = signedBilibiliUrl("https://app.bilibili.com/x/v2/space/archive/cursor", pageParameters)
            val response = try {
                get(endpoint, headers = mapOf(
                    "User-Agent" to BILI_APP_USER_AGENT,
                    "bili-http-engine" to "cronet",
                    "Referer" to "https://www.bilibili.com/",
                    "Cookie" to "buvid3=${UUID.randomUUID().toString().replace("-", "")}${Random.nextInt(100_000).toString().padStart(5, '0')}infoc",
                ))
            } catch (error: PlatformFeedException) {
                if (pageIndex == 0 || episodes.isEmpty()) throw error
                break
            }
            val root = json(response)
            val code = root.optInt("code", Int.MIN_VALUE)
            if (code != 0) {
                if (pageIndex == 0 || episodes.isEmpty()) throw bilibiliError(code)
                break
            }
            val data = root.optJSONObject("data") ?: throw PlatformFeedException("B 站返回了无法识别的频道数据")
            val raw = data.optJSONArray("item") ?: throw PlatformFeedException("B 站没有返回频道视频列表")
            for (index in 0 until raw.length()) {
                val item = raw.optJSONObject(index) ?: throw PlatformFeedException("B 站视频条目格式无效")
                val bvid = item.optString("bvid").takeIf { it.matches(BVID) }
                    ?: throw PlatformFeedException("B 站视频缺少有效编号")
                val cid = item.optLong("first_cid", item.optLong("cid", 0)).takeIf { it > 0 }
                val identity = cid?.let { "$bvid:$it" } ?: "$bvid:p1"
                if (!seen.add(identity)) continue
                val itemAuthor = item.optString("author")
                if (author.isEmpty() && itemAuthor.isNotEmpty()) author = itemAuthor
                val cover = item.optString("cover").ifEmpty { item.optString("pic") }
                if (channelArtwork == null) channelArtwork = safeBilibiliArtwork(cover)
                val stable = buildString {
                    append("https://www.bilibili.com/video/").append(bvid)
                    if (cid != null) append("?cid=").append(cid)
                }
                episodes += ParsedEpisode(
                    guid = identity,
                    title = item.optString("title").ifEmpty { "未命名视频" },
                    audioUrl = stable,
                    description = FeedText.clean(item.optString("desc").ifEmpty { item.optString("description") }),
                    author = itemAuthor,
                    artworkUrl = safeBilibiliArtwork(cover),
                    publishedAt = (item.optLong("ctime", item.optLong("pubdate", 0)) * 1_000L).coerceAtLeast(0),
                    durationSeconds = biliDuration(item.opt("duration") ?: item.opt("length")),
                )
                if (episodes.size >= BILIBILI_INITIAL_EPISODES) break
            }
            if (episodes.size >= BILIBILI_INITIAL_EPISODES || !data.optBoolean("has_next")) break
            val last = raw.optJSONObject(raw.length() - 1) ?: break
            val aid = last.optString("param").ifEmpty { last.optString("aid") }
            val next = data.optString("next_cursor").ifEmpty { data.optString("next") }
            if (aid.isEmpty() || next.isEmpty()) break
            val nextCursor = aid to next
            if (nextCursor == cursor) break
            cursor = nextCursor
            delay(300L)
        }
        if (episodes.isEmpty()) throw PlatformFeedException("B 站频道暂时没有可导入的视频")
        return ParsedFeed(
            title = titleHint?.trim()?.takeIf(String::isNotEmpty) ?: author.ifEmpty { "B 站频道 $mid" },
            description = "B 站 UP 主：$author",
            author = author,
            artworkUrl = channelArtwork,
            episodes = episodes,
        )
    }

    private suspend fun resolveNetease(sourceUrl: String, titleHint: String?): ParsedFeed {
        val route = requireNotNull(FeedIdentity.neteaseRoute(sourceUrl))
        val radioRoute = route.path == "radio"
        val endpoint = when (route.path) {
            "radio" -> neteaseRadioEndpoint(route.id, NETEASE_RADIO_PAGE_SIZE, 0)
            "playlist" -> "https://music.163.com/api/v6/playlist/detail".toHttpUrl().newBuilder()
                .addQueryParameter("id", route.id).build().toString()
            else -> throw PlatformFeedException("暂不支持这个网易云来源类型")
        }
        val collection: JSONObject
        val rows: JSONArray
        val complete: Boolean
        if (radioRoute) {
            val loaded = loadNeteaseRadioPrograms(route.id)
            rows = loaded.rows
            collection = loaded.metadata
            complete = loaded.complete
        } else {
            val root = json(requestNetease(endpoint))
            val code = root.optInt("code", 200)
            if (code != 200) throw neteaseError(code)
            collection = root.optJSONObject("playlist") ?: root.optJSONObject("result")
                ?: throw PlatformFeedException("网易云歌单不存在或不可访问")
            rows = loadNeteasePlaylistTracks(collection)
            val declaredCount = collection.optInt("trackCount", -1)
            val trackIds = collection.optJSONArray("trackIds")
            complete = declaredCount == rows.length() && (trackIds == null ||
                trackIds.length() == rows.length() && (0 until trackIds.length()).all {
                    trackIds.optJSONObject(it)?.optLong("id", 0) == rows.optJSONObject(it)?.optLong("id", -1)
                })
        }
        val episodes = ArrayList<ParsedEpisode>(rows.length())
        for (index in 0 until rows.length()) {
            val item = rows.optJSONObject(index) ?: throw PlatformFeedException("网易云条目格式无效")
            val itemId = item.optLong("id", 0).takeIf { it > 0 }
                ?: throw PlatformFeedException("网易云条目缺少有效编号")
            if (radioRoute) {
                val song = item.optJSONObject("mainSong")
                val songId = song?.optLong("id", itemId)?.takeIf { it > 0 } ?: itemId
                val duration = item.optLong("duration", song?.optLong("dt", 0) ?: 0)
                episodes += ParsedEpisode(
                    guid = "netease:program:$itemId",
                    title = item.optString("name").ifEmpty { song?.optString("name").orEmpty().ifEmpty { "未命名节目" } },
                    audioUrl = "https://music.163.com/song/media/outer/url?id=$songId.mp3",
                    description = FeedText.clean(item.optString("description").ifEmpty { item.optString("programDesc") }),
                    author = item.optJSONObject("dj")?.optString("nickname").orEmpty(),
                    artworkUrl = safeHttpUrl(item.optString("coverUrl").ifEmpty { item.optString("blurCoverUrl") }),
                    publishedAt = item.optLong("createTime", 0).coerceAtLeast(0),
                    durationSeconds = duration.coerceAtLeast(0) / 1_000.0,
                )
            } else {
                val album = item.optJSONObject("al") ?: item.optJSONObject("album")
                val artists = item.optJSONArray("ar") ?: item.optJSONArray("artists")
                val artist = (0 until (artists?.length() ?: 0)).mapNotNull {
                    artists?.optJSONObject(it)?.optString("name")?.takeIf(String::isNotBlank)
                }.joinToString(" / ")
                episodes += ParsedEpisode(
                    guid = "netease:track:$itemId",
                    title = item.optString("name").ifEmpty { "未命名歌曲" },
                    audioUrl = "https://music.163.com/song/media/outer/url?id=$itemId.mp3",
                    author = artist,
                    artworkUrl = safeHttpUrl(album?.optString("picUrl")),
                    durationSeconds = item.optLong("dt", item.optLong("duration", 0)).coerceAtLeast(0) / 1_000.0,
                )
            }
        }
        if (episodes.isEmpty() && !complete) throw PlatformFeedException("网易云来源没有可导入的单集")
        val title = titleHint?.trim()?.takeIf(String::isNotEmpty)
            ?: collection.optString("name").ifEmpty { if (radioRoute) "网易云电台" else "网易云歌单" }
        val author = (collection.optJSONObject("dj") ?: collection.optJSONObject("creator"))?.optString("nickname").orEmpty()
        val artwork = if (radioRoute) {
            collection.optString("intervenePicUrl").ifEmpty { collection.optString("picUrl") }
        } else collection.optString("coverImgUrl")
        return ParsedFeed(title, FeedText.clean(collection.optString("description")), author,
            safeHttpUrl(artwork), episodes, sourceEpisodeCount = collection.optInt("trackCount", -1).takeIf { !radioRoute && it >= 0 },
            isCompleteSnapshot = complete && episodes.distinctBy { it.guid }.size == episodes.size)
    }

    /** Playlist detail exposes every ID but may return only the first ten song details. */
    private suspend fun loadNeteasePlaylistTracks(collection: JSONObject): JSONArray {
        val tracks = collection.optJSONArray("tracks") ?: throw PlatformFeedException("网易云歌单没有返回歌曲列表")
        val ids = collection.optJSONArray("trackIds") ?: return tracks
        val orderedIds = (0 until ids.length()).map { index ->
            ids.optJSONObject(index)?.optLong("id", 0)?.takeIf { it > 0 }
                ?: throw PlatformFeedException("网易云歌单包含无效歌曲编号")
        }
        val songs = linkedMapOf<Long, JSONObject>()
        for (index in 0 until tracks.length()) {
            val song = tracks.optJSONObject(index) ?: continue
            song.optLong("id", 0).takeIf { it > 0 }?.let { songs[it] = song }
        }
        val missing = orderedIds.distinct().filterNot(songs::containsKey)
        for (batch in missing.chunked(100)) {
            val url = "https://music.163.com/api/song/detail/".toHttpUrl().newBuilder()
                .addQueryParameter("ids", JSONArray(batch).toString()).build().toString()
            val root = json(requestNetease(url))
            val code = root.optInt("code", 200)
            if (code != 200) throw neteaseError(code)
            val details = root.optJSONArray("songs") ?: throw PlatformFeedException("网易云没有返回歌曲详情")
            val requested = batch.toHashSet()
            for (index in 0 until details.length()) {
                val song = details.optJSONObject(index) ?: continue
                song.optLong("id", 0).takeIf { it in requested }?.let { songs[it] = song }
            }
        }
        // Missing/deleted songs leave a partial snapshot and must not remove stored local entries.
        return JSONArray().apply { orderedIds.forEach { id -> songs[id]?.let(::put) } }
    }

    private data class NeteaseRadioPrograms(val rows: JSONArray, val metadata: JSONObject, val complete: Boolean)

    private suspend fun loadNeteaseRadioPrograms(radioId: String): NeteaseRadioPrograms {
        val collected = JSONArray()
        val seen = HashSet<Long>()
        var collection = JSONObject()
        var offset = 0
        var pageSize = NETEASE_RADIO_PAGE_SIZE
        var pageIndex = 0
        var complete = false
        while (pageIndex < NETEASE_RADIO_MAX_PAGES) {
            val response = try {
                requestNetease(neteaseRadioEndpoint(radioId, pageSize, offset))
            } catch (error: PlatformFeedException) {
                val retryWithSmallerPage = pageSize == NETEASE_RADIO_PAGE_SIZE &&
                    error.message.orEmpty().contains("暂时限制了请求") &&
                    !error.message.orEmpty().contains("-462")
                if (retryWithSmallerPage) {
                    pageSize = NETEASE_RADIO_FALLBACK_PAGE_SIZE
                    continue
                }
                if (collected.length() > 0) break
                throw error
            }
            val root = json(response)
            val code = root.optInt("code", 200)
            if (code != 200) {
                if (collected.length() > 0) break
                throw neteaseError(code)
            }
            val programs = root.optJSONArray("programs")
                ?: throw PlatformFeedException("网易云没有返回电台节目列表")
            if (collection.length() == 0) {
                for (index in 0 until programs.length()) {
                    val radio = programs.optJSONObject(index)?.optJSONObject("radio")
                    if (radio != null) { collection = radio; break }
                }
            }
            for (index in 0 until programs.length()) {
                val program = programs.optJSONObject(index) ?: continue
                val id = program.optLong("id", 0)
                if (id > 0 && seen.add(id)) collected.put(program)
            }
            offset += programs.length()
            pageIndex++
            val count = root.optInt("count", -1)
            val more = root.opt("more") as? Boolean
            if (more == false || (count >= 0 && offset >= count)) {
                complete = more != true && (count < 0 || count == offset) && offset == collected.length()
                break
            }
            if (programs.length() == 0) break
            if (!root.has("more") && (count < 0 || programs.length() < pageSize)) break
            if (pageIndex < NETEASE_RADIO_MAX_PAGES) delay(400L)
        }
        if (collected.length() == 0 && !complete) throw PlatformFeedException("网易云电台暂时没有可导入的节目")
        return NeteaseRadioPrograms(collected, collection, complete)
    }

    private fun neteaseRadioEndpoint(radioId: String, limit: Int, offset: Int): String =
        "https://music.163.com/api/dj/program/byradio".toHttpUrl().newBuilder()
            .addQueryParameter("radioId", radioId)
            .addQueryParameter("limit", limit.toString())
            .addQueryParameter("offset", offset.toString())
            .addQueryParameter("asc", "false")
            .build().toString()

    private fun belongsToPodcast(episode: JSONObject, podcastId: String): Boolean {
        if (episode.optString("pid") == podcastId) return true
        if (episode.optJSONObject("podcast")?.optString("pid") == podcastId) return true
        val coPodcasts = episode.optJSONArray("coPodcasts") ?: return false
        return (0 until coPodcasts.length()).any { index ->
            val coPodcast = coPodcasts.optJSONObject(index) ?: return@any false
            coPodcast.optString("pid") == podcastId &&
                coPodcast.optString("coPodcastType") in setOf("ORIGINAL", "CO_CREATOR")
        }
    }

    private suspend fun requestNetease(url: String): PlatformHttpResponse {
        var lastCode = 0
        var lastBodyCode = 0
        repeat(3) { attempt ->
            val response = get(url, headers = mapOf(
                "Accept" to "application/json, text/plain, */*",
                "User-Agent" to "FeedTune/1.0",
                "Referer" to "https://music.163.com/",
            ))
            lastCode = response.code
            val bodyCode = runCatching { JSONObject(response.body.toString(Charsets.UTF_8)).optInt("code", 0) }.getOrDefault(0)
            lastBodyCode = bodyCode
            if (response.code in 200..299 && bodyCode !in NETEASE_RETRY_CODES) return response
            val retryable = response.code in setOf(406, 408, 412, 429) || response.code >= 500 || bodyCode in NETEASE_RETRY_CODES
            if (!retryable || attempt == 2) {
                if (bodyCode == -462) throw PlatformFeedException("网易云要求登录或暂时限制了匿名访问（错误 -462）")
                if (response.code == 401 || response.code == 403) throw PlatformFeedException("网易云来源需要登录或权限，Android 未导入账号凭证")
                if (response.code == 404 || bodyCode == -404) throw PlatformFeedException("网易云电台不存在或已下架")
                if (retryable) throw PlatformFeedException("网易云暂时限制了请求（HTTP ${response.code}）")
                throw PlatformFeedException("网易云返回了无法识别的数据（错误 $bodyCode）")
            }
            delay(350L * (attempt + 1))
        }
        throw PlatformFeedException("网易云请求失败（HTTP $lastCode，错误 $lastBodyCode）")
    }

    private suspend fun get(url: String, accept: String = "application/json, text/plain, */*",
                            headers: Map<String, String> = emptyMap()): PlatformHttpResponse {
        val checked = FeedIdentity.checkedUrl(url)
        val requestHeaders = mapOf("Accept" to accept, "User-Agent" to "FeedTune/1.0") + headers
        val response = try {
            transport.get(checked.toString(), requestHeaders)
        } catch (error: PlatformFeedException) {
            throw error
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: cc.feedtune.android.network.PlatformRequestBlockedException) {
            throw error
        } catch (error: Exception) {
            throw PlatformFeedException("平台网络请求失败，请检查网络后重试", error)
        }
        when (response.code) {
            in 200..299 -> return response
            401, 403 -> throw PlatformFeedException("平台拒绝访问；该内容可能需要登录、会员或地区权限（HTTP ${response.code}）")
            404, 410 -> throw PlatformFeedException("平台来源不存在或已下架（HTTP ${response.code}）")
            408, 412, 429 -> throw PlatformFeedException("平台暂时限制了请求，请稍后重试（HTTP ${response.code}）")
            in 500..599 -> throw PlatformFeedException("平台服务器暂时不可用（HTTP ${response.code}）")
            else -> throw PlatformFeedException("平台返回了无法识别的响应（HTTP ${response.code}）")
        }
    }

    private fun nextData(response: PlatformHttpResponse): JSONObject {
        val html = response.body.toString(Charsets.UTF_8)
        val match = NEXT_DATA.find(html) ?: throw PlatformFeedException("小宇宙页面没有嵌入公开目录数据")
        return runCatching { JSONObject(match.groupValues[1]) }
            .getOrElse { throw PlatformFeedException("小宇宙页面数据格式无效", it) }
    }

    private fun json(response: PlatformHttpResponse): JSONObject =
        runCatching { JSONObject(response.body.toString(Charsets.UTF_8)) }
            .getOrElse { throw PlatformFeedException("平台返回了无法识别的数据", it) }

    private fun safeHttpUrl(value: String?): String? {
        if (value.isNullOrBlank()) return null
        val normalized = if (value.startsWith("//")) "https:$value" else value
        return runCatching { FeedIdentity.canonicalSource(normalized) }.getOrNull()
    }

    private fun safeBilibiliArtwork(value: String?): String? = safeHttpUrl(value?.let {
        if (it.startsWith("//")) "https:$it" else it
    })

    private fun bilibiliError(code: Int): PlatformFeedException = when (code) {
        -352, -412, -799 -> PlatformFeedException("B 站暂时限制了匿名频道请求（错误 $code），请稍后重试")
        -403 -> PlatformFeedException("B 站频道需要登录或权限，Android 没有同步 iOS 账号")
        else -> PlatformFeedException("B 站返回了无法识别的频道数据（错误 $code）")
    }

    private fun neteaseError(code: Int): PlatformFeedException = when (code) {
        -462 -> PlatformFeedException("网易云要求登录或暂时限制了匿名访问（错误 -462）")
        -404, 404 -> PlatformFeedException("网易云电台不存在或已下架")
        else -> PlatformFeedException("网易云返回了无法识别的数据（错误 $code）")
    }

    private fun signedBilibiliUrl(base: String, values: Map<String, String>): String {
        val signed = values.toMutableMap().apply {
            put("appkey", BILI_APP_KEY)
            put("ts", (System.currentTimeMillis() / 1_000L).toString())
        }
        val unsigned = signed.toSortedMap().entries.joinToString("&") { (key, value) -> "${formSafeEncode(key)}=${formSafeEncode(value)}" }
        val signature = MessageDigest.getInstance("MD5")
            .digest((unsigned + BILI_APP_SECRET).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        signed["sign"] = signature
        val query = signed.toSortedMap().entries.joinToString("&") { (key, value) -> "${formSafeEncode(key)}=${formSafeEncode(value)}" }
        return "$base?$query"
    }

    private fun formSafeEncode(value: String): String = buildString {
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val code = byte.toInt() and 0xff
            val char = code.toChar()
            if (char in SAFE_QUERY_CHARS) append(char)
            else append('%').append(HEX[code ushr 4]).append(HEX[code and 15])
        }
    }

    private fun biliDuration(value: Any?): Double = when (value) {
        is Number -> value.toDouble().takeIf { it.isFinite() && it >= 0 } ?: 0.0
        is String -> {
            val parts = value.split(':')
            if (parts.isEmpty() || parts.size > 3 || parts.any { it.toIntOrNull() == null }) 0.0
            else parts.fold(0.0) { total, part -> total * 60.0 + (part.toIntOrNull() ?: 0) }
        }
        else -> 0.0
    }

    private fun isXyId(value: String): Boolean = value.matches(XY_ID)

    private companion object {
        val XY_ID = Regex("[0-9a-f]{24}")
        val BVID = Regex("BV[0-9A-Za-z]{10}")
        val NEXT_DATA = Regex("(?is)<script\\b(?=[^>]*\\bid\\s*=\\s*[\"']__NEXT_DATA__[\"'])[^>]*>(.*?)</script\\s*>")
        val NETEASE_RETRY_CODES = setOf(405, 406, 429, -460, -462)
        const val BILI_APP_KEY = "dfca71928277209b"
        const val BILI_APP_SECRET = "b5475a8825547a4fc26c7d518eaaa02e"
        const val BILI_BUILD = "8430300"
        const val BILI_VERSION = "8.43.0"
        const val BILIBILI_INITIAL_EPISODES = 30
        const val BILIBILI_INITIAL_PAGES = 2
        const val NETEASE_RADIO_PAGE_SIZE = 500
        const val NETEASE_RADIO_FALLBACK_PAGE_SIZE = 100
        const val NETEASE_RADIO_MAX_PAGES = 60
        const val BILI_APP_USER_AGENT = "Mozilla/5.0 BiliDroid/8.43.0 (bbcallen@gmail.com) os/android model/android mobi_app/android build/8430300 channel/master innerVer/8430300 osVer/15 network/2"
        const val HEX = "0123456789ABCDEF"
        const val SAFE_QUERY_CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_.!~*'()"
    }
}

private class OkHttpPlatformHttpTransport(private val client: OkHttpClient) : PlatformHttpTransport {
    private val http = client.withPlatformRequestPolicy()
    override suspend fun get(url: String, headers: Map<String, String>): PlatformHttpResponse {
        val request = Request.Builder().url(url).get().apply {
            headers.forEach { (name, value) -> header(name, value) }
        }.build()
        return http.newCall(request).await().use { response ->
            val body = response.body ?: throw PlatformFeedException("平台响应为空")
            if (body.contentLength() > MAX_PLATFORM_RESPONSE_BYTES) {
                throw PlatformFeedException("平台响应超过 16 MiB")
            }
            val output = ByteArrayOutputStream()
            body.byteStream().use { input ->
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_PLATFORM_RESPONSE_BYTES) throw PlatformFeedException("平台响应超过 16 MiB")
                    output.write(buffer, 0, count)
                }
            }
            PlatformHttpResponse(response.code, response.request.url.toString(), output.toByteArray())
        }
    }

    private suspend fun Call.await(): Response = kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                if (!continuation.isCancelled) continuation.resumeWith(Result.failure(error))
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response) { _, value, _ -> value.close() }
            }
        })
    }

    private companion object { const val MAX_PLATFORM_RESPONSE_BYTES = 16 * 1024 * 1024 }
}
