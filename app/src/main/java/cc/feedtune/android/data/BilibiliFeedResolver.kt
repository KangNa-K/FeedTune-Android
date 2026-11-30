package cc.feedtune.android.data

import cc.feedtune.android.network.PlatformRequestBlockedException
import cc.feedtune.android.network.PlatformRequestPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

internal data class ChannelMetadata(
    val artworkUrl: String? = null,
    val sourceEpisodeCount: Int? = null,
    val description: String = "",
)

/** Android implementation of the iOS source routes. Tokens describe provider state, never arbitrary URLs. */
internal class BilibiliFeedResolver(private val transport: PlatformHttpTransport) {
    private data class Route(val kind: String, val id: String, val mid: String = "")
    private data class Page(val items: List<ParsedEpisode>, val next: String?, val metadata: JSONObject = JSONObject(), val count: Int? = null)
    private data class Profile(val data: JSONObject?, val blocked: Boolean = false)
    private val buvid = UUID.randomUUID().toString().replace("-", "") + "00000infoc"

    /** Metadata-only repair for existing subscriptions; does not fetch archive pages. */
    suspend fun channelMetadata(source: String): ChannelMetadata? {
        if (!supports(FeedIdentity.checkedUrl(source).host)) return null
        val route = route(expand(source))
        if (route.kind != "channel") return null
        val profile = profile(route.id).data ?: return null
        return ChannelMetadata(artwork(profile.optJSONObject("card")?.text("face")), channelCount(profile))
    }

    suspend fun channelArtwork(source: String): String? = channelMetadata(source)?.artworkUrl

    suspend fun resolve(source: String, titleHint: String?): ParsedFeed {
        val route = route(expand(source))
        if (route.kind == "video") return video(route.id)
        val collected = mutableListOf<ParsedEpisode>()
        var token: String? = token(route)
        var metadata = JSONObject()
        var total: Int? = null
        val cursors = hashSetOf<String>()
        // UP pages begin with 30 episodes like iOS; favorites load their full public snapshot.
        val limit = if (route.kind == "favorite") 6_000 else 30
        for (pageIndex in 0 until 200) {
            val request = token ?: return feed(route, titleHint, collected, null, metadata, total, enrich = true)
            if (!cursors.add(request)) throw PlatformFeedException("B 站返回了重复分页游标，请稍后重试")
            val page = page(route, request)
            if (metadata.length() == 0) metadata = page.metadata
            total = page.count ?: total
            val known = collected.mapTo(hashSetOf()) { it.guid }
            val fresh = page.items.filter { known.add(it.guid) }
            val room = limit - collected.size
            collected += fresh.take(room)
            // Save the beginning of a partially consumed remote page, not its end.
            token = if (fresh.size > room) {
                // The current remote page was only partially consumed. Replay
                // this request on loadMore so the remaining rows are not
                // skipped by advancing directly to page.next.
                request
            } else page.next
            if (collected.size >= limit || token == null) return feed(route, titleHint, collected, token, metadata, total, enrich = true)
            delay(300)
        }
        throw PlatformFeedException("B 站列表分页未完成，请稍后重试")
    }

    suspend fun loadMore(source: String, cursor: String, existing: Set<String>): ParsedFeed? {
        if (!supports(FeedIdentity.checkedUrl(source).host)) return null
        val resolvedRoute = if (cursor == "bili:restart") route(expand(source)) else routeFromToken(cursor)
        if (resolvedRoute.kind == "video") return null
        var current: String? = if (cursor == "bili:restart") token(resolvedRoute) else cursor
        val seen = existing.toMutableSet()
        repeat(200) {
            val request = current ?: return feed(resolvedRoute, null, emptyList(), null, JSONObject(), null)
            if (!seen.add(request)) throw PlatformFeedException("B 站分页游标重复，已保留原有内容，请稍后重试")
            val page = page(resolvedRoute, request)
            val fresh = page.items.filter { item ->
                val matches = item.guid !in seen && !equivalentGuid(item.guid, seen)
                if (matches) seen += item.guid
                matches
            }
            current = page.next
            if (fresh.isNotEmpty() || current == null) return feed(resolvedRoute, null, fresh, current, page.metadata, page.count)
            delay(150)
        }
        throw PlatformFeedException("B 站历史列表过长，本次未完成，请重试")
    }

    private suspend fun page(route: Route, cursor: String): Page {
        val state = JSONObject(cursor)
        require(route == routeFromToken(cursor)) { "分页来源不匹配" }
        return if (route.kind == "channel") channelPage(route, state) else collectionPage(route, state.optInt("page", 1))
    }

    private suspend fun channelPage(route: Route, state: JSONObject): Page {
        val strategy = state.optString("strategy", "app")
        if (strategy != "app") return webChannelPage(route, state.optInt("page", 1), strategy == "wbi")
        try {
            val parameters = appParameters() + mapOf("vmid" to route.id, "ps" to "20", "qn" to "32",
                "statistics" to "{\"appId\":1,\"platform\":3,\"version\":\"8.43.0\",\"abtest\":\"\"}") +
                listOf("aid", "next").mapNotNull { key -> state.optString(key).takeIf { it.isNotBlank() }?.let { key to it } }.toMap()
            val data = data(signed("https://app.bilibili.com/x/v2/space/archive/cursor", parameters), appHeaders())
            val rows = data.optJSONArray("item") ?: throw PlatformFeedException("B 站没有返回频道视频列表")
            val hasNext = bool(data.opt("has_next")) ?: false
            val last = rows.optJSONObject(rows.length() - 1)
            val aid = last?.text("param", "aid").orEmpty()
            val next = data.text("next_cursor", "next")
            if (hasNext && (aid.isBlank() || next.isBlank())) throw PlatformFeedException("B 站历史分页信息不完整")
            return Page(map(rows), if (hasNext) token(route, aid = aid, next = next) else null,
                count = channelCount(data))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (blocked: PlatformRequestBlockedException) { throw blocked }
        catch (failure: Exception) {
            // Once a cursor exists, changing API families could skip older items. Preserve it for retry.
            if (state.has("aid")) throw failure
            try { return webChannelPage(route, 1, false) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (blocked: PlatformRequestBlockedException) { throw blocked }
            catch (_: Exception) { return webChannelPage(route, 1, true) }
        }
    }

    private suspend fun webChannelPage(route: Route, page: Int, wbi: Boolean): Page {
        val params = mapOf("mid" to route.id, "ps" to "30", "pn" to page.toString(), "order" to "pubdate",
            "tid" to "0", "keyword" to "", "platform" to "web", "web_location" to "1550101")
        val endpoint = if (wbi) wbiUrl("https://api.bilibili.com/x/space/wbi/arc/search", params)
            else query("https://api.bilibili.com/x/space/arc/search", params)
        val data = data(endpoint)
        val rows = data.optJSONObject("list")?.optJSONArray("vlist") ?: throw PlatformFeedException("B 站频道列表格式无效")
        val count = data.optJSONObject("page")?.optInt("count", -1)?.takeIf { it >= 0 }
        val hasMore = count?.let { page * 30 < it } ?: (rows.length() == 30)
        return Page(map(rows), if (hasMore && rows.length() > 0) token(route, page + 1, if (wbi) "wbi" else "web") else null, count = count)
    }

    private suspend fun collectionPage(route: Route, page: Int): Page {
        val params = mutableMapOf<String, String>()
        val endpoint = when (route.kind) {
            "series" -> {
                params += mapOf("mid" to route.mid, "series_id" to route.id, "only_normal" to "true", "sort" to "desc", "pn" to "$page", "ps" to "30")
                "https://api.bilibili.com/x/series/archives"
            }
            "season" -> {
                params += mapOf("mid" to route.mid, "season_id" to route.id, "sort_reverse" to "false", "page_num" to "$page", "page_size" to "30")
                "https://api.bilibili.com/x/polymer/web-space/seasons_archives_list"
            }
            "favorite" -> {
                params += mapOf("media_id" to route.id, "pn" to "$page", "ps" to "30", "order" to "mtime", "type" to "0", "tid" to "0", "platform" to "web", "keyword" to "")
                "https://api.bilibili.com/x/v3/fav/resource/list"
            }
            "medialist" -> {
                params += mapOf("media_id" to route.id, "pn" to "$page", "ps" to "30", "sort_field" to "pubtime")
                "https://api.bilibili.com/x/v1/medialist/resource/list"
            }
            else -> throw PlatformFeedException("不支持的 B 站分页来源")
        }
        val data = data(query(endpoint, params))
        val metadata = data.optJSONObject("info") ?: data
        val count = metadata.optInt("media_count", -1).takeIf { it >= 0 }
            ?: data.optJSONObject("page")?.let { it.optInt("total", it.optInt("count", -1)) }?.takeIf { it >= 0 }
        val key = when (route.kind) { "favorite" -> "medias"; "medialist" -> "media_list"; else -> "archives" }
        val rows = data.optJSONArray(key) ?: if (count == 0 && bool(data.opt("has_more")) == false) JSONArray()
            else throw PlatformFeedException("B 站列表未返回有效条目")
        val hasMore = bool(data.opt("has_more")) ?: bool(data.opt("has_more_data"))
            ?: count?.let { page * 30 < it } ?: (rows.length() == 30)
        if (hasMore && rows.length() == 0) throw PlatformFeedException("B 站列表分页不完整")
        return Page(map(rows, favorite = route.kind == "favorite"), if (hasMore) token(route, page + 1) else null, metadata, count)
    }

    private suspend fun feed(route: Route, hint: String?, entries: List<ParsedEpisode>, next: String?, metadata: JSONObject,
                             total: Int?, enrich: Boolean = false): ParsedFeed {
        var author = metadata.optJSONObject("upper")?.text("name").orEmpty().ifEmpty { entries.firstOrNull()?.author.orEmpty() }
        var title = metadata.text("title", "name").ifEmpty { metadata.optJSONObject("meta")?.text("name").orEmpty() }
            .ifEmpty { metadata.optJSONObject("season")?.text("title").orEmpty() }
        // A video thumbnail is episode artwork, never an UP channel avatar.
        var artwork = if (route.kind == "channel") null
            else artwork(metadata.text("cover")) ?: entries.firstOrNull()?.artworkUrl
        var description = metadata.text("intro", "description")
        var count = total
        var enrichmentBlocked = false
        // OPML and refresh supply the user's title, but still need the owner's
        // avatar. Apply the title hint only after enriching profile metadata.
        if (enrich && route.kind == "channel") {
            val result = profile(route.id)
            enrichmentBlocked = result.blocked
            val profile = result.data
            val card = profile?.optJSONObject("card")
            author = card?.text("name").orEmpty().ifEmpty { author }
            title = author
            artwork = artwork(card?.text("face")) ?: artwork
            count = profile?.let(::channelCount) ?: count
            description = card?.text("sign").orEmpty().ifEmpty { "B 站 UP 主 $author（UID ${route.id}）" }
        }
        title = hint?.trim()?.takeIf(String::isNotEmpty) ?: title.ifEmpty { if (route.kind == "channel") "B 站频道 ${route.id}" else "B 站合集" }
        // History pages can be displayed immediately; optional per-video lookups must not stall pagination.
        val complete = if (route.kind == "channel" && enrich && !enrichmentBlocked) withDescriptions(entries) else entries
        val sorted = if (route.kind == "favorite") complete.sortedWith(compareByDescending<ParsedEpisode> { it.publishedAt }.thenBy { it.guid }) else complete
        return ParsedFeed(title, FeedText.clean(description), author, artwork, sorted, next, count,
            isCompleteSnapshot = enrich && next == null && count == sorted.size)
    }

    /** Stop on the first failure so a rejected request cannot leave another batch in flight. */
    private suspend fun withDescriptions(entries: List<ParsedEpisode>): List<ParsedEpisode> {
        val details = mutableMapOf<String, JSONObject>()
        val missing = entries.filter { it.description.isBlank() }.mapNotNull {
            videoIdentity(it.audioUrl)?.substringBefore(':')
        }.distinct()
        for (bvid in missing) {
            try {
                val detail = data(query("https://api.bilibili.com/x/web-interface/view", mapOf("bvid" to bvid)))
                val returnedId = detail.text("bvid")
                if (returnedId.isEmpty() || returnedId == bvid) {
                    details[bvid] = detail
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: java.io.IOException) { break }
        }
        return entries.map { episode ->
            val bvid = videoIdentity(episode.audioUrl)?.substringBefore(':')
            val detail = details[bvid] ?: return@map episode
            episode.copy(
                description = if (episode.description.isBlank()) FeedText.clean(detail.text("desc"))
                    .takeIf(String::isNotBlank) ?: episode.description else episode.description,
                bilibiliChargeExclusive = chargeExclusive(detail) ?: episode.bilibiliChargeExclusive,
            )
        }
    }

    private suspend fun profile(mid: String): Profile {
        var appProfile: JSONObject? = null
        try {
            val result = data(signed("https://app.bilibili.com/x/v2/space", appParameters() + ("vmid" to mid)), appHeaders())
            appProfile = result
            if (artwork(result.optJSONObject("card")?.text("face")) != null && channelCount(result) != null) return Profile(result)
        }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: PlatformRequestBlockedException) { return Profile(appProfile, blocked = true) }
        catch (_: Exception) { /* Try the public web profile below. */ }
        try {
            val webProfile = data(query("https://api.bilibili.com/x/web-interface/card", mapOf("mid" to mid)))
            val combined = appProfile ?: return Profile(webProfile)
            if (artwork(combined.optJSONObject("card")?.text("face")) == null) {
                webProfile.optJSONObject("card")?.let { combined.put("card", it) }
            }
            if (channelCount(combined) == null) channelCount(webProfile)?.let { combined.put("archive_count", it) }
            return Profile(combined)
        }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: PlatformRequestBlockedException) { return Profile(appProfile, blocked = true) }
        catch (_: Exception) { return Profile(appProfile) }
    }

    private fun channelCount(profile: JSONObject): Int? =
        profile.optJSONObject("archive")?.optInt("count", -1)?.takeIf { it >= 0 }
            ?: profile.optInt("archive_count", -1).takeIf { it >= 0 }

    private suspend fun video(bvid: String): ParsedFeed {
        val detail = data(query("https://api.bilibili.com/x/web-interface/view", mapOf("bvid" to bvid)))
        val owner = detail.optJSONObject("owner")
        val pages = detail.optJSONArray("pages") ?: throw PlatformFeedException("B 站没有返回分 P 列表")
        val mapped = JSONArray()
        for (i in 0 until pages.length()) {
            val part = pages.optJSONObject(i) ?: continue
            mapped.put(JSONObject().put("bvid", bvid).put("cid", part.optLong("cid"))
                .put("page", part.optInt("page", i + 1)).put("title", if (pages.length() == 1) detail.text("title") else part.text("part"))
                .put("duration", part.opt("duration")).put("desc", detail.text("desc"))
                .put("author", owner?.text("name").orEmpty()).put("pic", detail.text("pic")).put("pubdate", detail.optLong("pubdate")))
        }
        val exclusive = chargeExclusive(detail)
        val items = map(mapped).map { it.copy(bilibiliChargeExclusive = exclusive) }
        if (items.isEmpty()) throw PlatformFeedException("B 站视频没有可播放的分 P")
        return ParsedFeed(detail.text("title"), FeedText.clean(detail.text("desc")), owner?.text("name").orEmpty(),
            artwork(owner?.text("face")) ?: artwork(detail.text("pic")), items, sourceEpisodeCount = items.size,
            isCompleteSnapshot = items.size == pages.length())
    }

    private fun map(rows: JSONArray, favorite: Boolean = false): List<ParsedEpisode> = (0 until rows.length()).mapNotNull { index ->
        val item = rows.optJSONObject(index) ?: return@mapNotNull null
        val bvid = item.text("bvid", "bv_id").takeIf { BVID.matches(it) } ?: return@mapNotNull null
        val page = item.optInt("page", 1).coerceAtLeast(1)
        val cid = (if (favorite && page == 1) item.optJSONObject("ugc")?.optLong("first_cid", 0) else null)?.takeIf { it > 0 }
            ?: item.optLong("first_cid", 0).takeIf { it > 0 } ?: item.optLong("cid", 0).takeIf { it > 0 }
        val stable = "https://www.bilibili.com/video/$bvid".toHttpUrl().newBuilder().apply {
            if (page > 1) addQueryParameter("p", page.toString())
            if (cid != null) addQueryParameter("cid", cid.toString())
        }.build().toString()
        val date = if (favorite) item.optLong("fav_time", item.optLong("pubtime", item.optLong("ctime")))
            else item.optLong("ctime", item.optLong("pubdate", item.optLong("pubtime")))
        ParsedEpisode(cid?.let { "$bvid:$it" } ?: "$bvid:p$page", item.text("title").ifEmpty { "未命名视频" }, stable,
            FeedText.clean(item.text("desc", "description", "intro")), item.text("author").ifEmpty { item.optJSONObject("upper")?.text("name").orEmpty() },
            artwork(item.text("cover", "pic")), if (date > 10_000_000_000L) date else date.coerceAtLeast(0) * 1_000,
            duration(item.opt("duration") ?: item.opt("length")),
            bilibiliChargeExclusive = chargeExclusive(item))
    }.distinctBy { it.guid }

    /**
     * is_upower_exclusive is the exclusive-content flag; rights.elec only means supporting tips.
     * https://github.com/pskdje/bilibili-API-collect/blob/bae574a1a944554956e627026bd5107d2e8a3d13/docs/video/info.md
     * App archive/cursor (vmid=49246269), observed 2026-11-29: BV1gcsB6WE9c has
     * badges:[{text:"充电专属",...}]. Missing badges/flags do not establish non-exclusivity.
     */
    private fun chargeExclusive(item: JSONObject): Boolean? {
        exclusiveFlag(item.opt("is_upower_exclusive"))?.let { return it }
        exclusiveFlag(item.optJSONObject("rights")?.opt("is_upower_exclusive"))?.let { return it }
        val badges = item.optJSONArray("badges") ?: return null
        return if ((0 until badges.length()).any {
            (badges.optJSONObject(it)?.opt("text") as? String)?.trim() == "充电专属"
        }) true else null
    }

    private fun exclusiveFlag(value: Any?): Boolean? = when (value) {
        is Boolean -> value
        is Number -> when (value.toDouble()) { 1.0 -> true; 0.0 -> false; else -> null }
        is String -> when (value.trim().lowercase()) { "true", "1" -> true; "false", "0" -> false; else -> null }
        else -> null
    }

    internal suspend fun expand(source: String): HttpUrl {
        val input = FeedIdentity.checkedUrl(source)
        if (!shortHost(input.host)) return input
        val response = transport.get(source, webHeaders() + ("Accept" to "text/html,application/xhtml+xml"))
        if (response.code !in 200..299) throw PlatformFeedException("B 站短链接展开失败（HTTP ${response.code}）")
        val result = FeedIdentity.checkedUrl(response.finalUrl)
        if (!biliHost(result.host)) throw PlatformFeedException("B 站短链接跳转到不受支持的来源")
        return result
    }

    private fun token(route: Route, page: Int = 1, strategy: String = "app", aid: String? = null, next: String? = null): String =
        JSONObject().put("kind", route.kind).put("id", route.id).put("mid", route.mid).put("page", page).put("strategy", strategy)
            .apply { if (aid != null) put("aid", aid); if (next != null) put("next", next) }.toString()

    private fun routeFromToken(raw: String): Route {
        val value = try { JSONObject(raw) } catch (e: Exception) { throw PlatformFeedException("分页记录无效，请刷新订阅", e) }
        val result = Route(value.optString("kind"), value.optString("id"), value.optString("mid"))
        require(result.kind in setOf("channel", "series", "season", "favorite", "medialist") && number(result.id) != null) { "分页记录无效" }
        if (result.kind in setOf("series", "season")) require(number(result.mid) != null)
        require(value.optInt("page", 1) in 1..200 && value.optString("strategy", "app") in setOf("app", "web", "wbi"))
        return result
    }

    private suspend fun data(url: String, headers: Map<String, String> = webHeaders()): JSONObject {
        val response = transport.get(url, headers)
        if (response.code in setOf(403, 412, 418, 429)) throw PlatformRequestBlockedException(response.code, 60, "B 站")
        if (response.code !in 200..299) throw PlatformFeedException("B 站接口请求失败（HTTP ${response.code}）")
        val root = try { JSONObject(response.body.toString(Charsets.UTF_8)) } catch (e: Exception) { throw PlatformFeedException("B 站响应格式无效", e) }
        val code = root.optInt("code", Int.MIN_VALUE)
        PlatformRequestPolicy.bilibiliRestriction(code)?.let { throw it }
        if (code != 0) throw PlatformFeedException(if (code in setOf(-352, -412, -799)) "B 站暂时限制了匿名请求（错误 $code）"
            else if (code in setOf(-101, -403, -10403)) "该 B 站来源需要登录或内容权限（错误 $code）" else "B 站来源暂不可用（错误 $code）")
        return root.optJSONObject("data") ?: throw PlatformFeedException("B 站来源数据无效")
    }

    private suspend fun wbiUrl(endpoint: String, parameters: Map<String, String>): String {
        val nav = transport.get("https://api.bilibili.com/x/web-interface/nav", webHeaders())
        val images = JSONObject(nav.body.toString(Charsets.UTF_8)).optJSONObject("data")?.optJSONObject("wbi_img")
            ?: throw PlatformFeedException("B 站签名信息无效")
        val key = images.text("img_url").substringAfterLast('/').substringBeforeLast('.') + images.text("sub_url").substringAfterLast('/').substringBeforeLast('.')
        if (key.length < 64) throw PlatformFeedException("B 站签名信息不完整")
        val mixin = WBI.take(32).map { key[it] }.joinToString("")
        val signed = parameters + ("wts" to (System.currentTimeMillis() / 1000).toString())
        val excluded = setOf('!', '\'', '(', ')', '*')
        val raw = signed.toSortedMap().entries.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v.filterNot(excluded::contains))}" }
        return query(endpoint, signed + ("w_rid" to md5(raw + mixin)))
    }

    private fun signed(endpoint: String, parameters: Map<String, String>): String {
        val values = parameters + mapOf("appkey" to "dfca71928277209b", "ts" to (System.currentTimeMillis() / 1000).toString())
        val raw = values.toSortedMap().entries.joinToString("&") { (k,v) -> "${encode(k)}=${encode(v)}" }
        return "$endpoint?$raw&sign=${md5(raw + "b5475a8825547a4fc26c7d518eaaa02e")}"
    }
    private fun appParameters() = mapOf("build" to "8430300", "version" to "8.43.0", "c_locale" to "zh_CN", "channel" to "master", "mobi_app" to "android", "platform" to "android", "s_locale" to "zh_CN")
    private fun appHeaders() = webHeaders() + mapOf("User-Agent" to "Mozilla/5.0 BiliDroid/8.43.0 (bbcallen@gmail.com) os/android model/android mobi_app/android build/8430300 channel/master innerVer/8430300 osVer/15 network/2", "bili-http-engine" to "cronet", "Cookie" to "buvid3=$buvid")
    private fun webHeaders() = mapOf("User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36", "Referer" to "https://www.bilibili.com/", "Accept" to "application/json, text/plain, */*")
    private fun query(endpoint: String, values: Map<String, String>) = endpoint.toHttpUrl().newBuilder().apply { values.forEach { (k,v) -> addQueryParameter(k,v) } }.build().toString()
    private fun JSONObject.text(vararg keys: String): String = keys.firstNotNullOfOrNull { key -> opt(key)?.takeIf { it != JSONObject.NULL }?.toString()?.takeIf(String::isNotBlank) }.orEmpty()
    private fun artwork(raw: String?): String? = raw?.takeIf(String::isNotBlank)?.let { if (it.startsWith("//")) "https:$it" else it }?.let { runCatching { FeedIdentity.canonicalSource(it) }.getOrNull() }
    private fun bool(value: Any?): Boolean? = when(value) { is Boolean -> value; is Number -> value.toInt() != 0; is String -> when(value.lowercase()) { "true", "1" -> true; "false", "0" -> false; else -> null }; else -> null }
    private fun duration(value: Any?): Double = if (value is Number) value.toDouble().takeIf { it.isFinite() && it > 0 } ?: 0.0 else value?.toString()?.split(':')?.map { it.toDoubleOrNull() }?.takeIf { it.all { n -> n != null && n >= 0 } }?.fold(0.0) { a,b -> a * 60 + b!! } ?: 0.0
    private fun encode(raw: String) = java.net.URLEncoder.encode(raw, "UTF-8").replace("+", "%20").replace("%7E", "~")
    private fun md5(raw: String) = MessageDigest.getInstance("MD5").digest(raw.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun equivalentGuid(guid: String, existing: Set<String>): Boolean = guid.endsWith(":p1") && existing.any { it.substringBefore(':') == guid.substringBefore(':') && !it.substringAfter(':').startsWith("p") }

    companion object {
        private val BVID = Regex("BV[0-9A-Za-z]{10}")
        private val WBI = listOf(46,47,18,2,53,8,23,32,15,50,10,31,58,3,45,35,27,43,5,49,33,9,42,19,29,28,14,39,12,38,41,13,37,48,7,16,24,55,40,61,26,17,0,1,60,51,30,4,22,25,54,21,56,59,6,63,57,62,11,36,20,34,44,52)
        private fun biliHost(host: String) = host == "bilibili.com" || host.endsWith(".bilibili.com")
        private fun shortHost(host: String) = listOf("b23.tv", "bili2233.cn").any { host == it || host.endsWith(".$it") }
        fun supports(host: String): Boolean = biliHost(host) || shortHost(host)

        /** Local recovery uses the same route parser as network requests; single videos have no history. */
        fun historyStart(source: String): String? = runCatching {
            route(FeedIdentity.checkedUrl(source)).takeUnless { it.kind == "video" }?.let { "bili:restart" }
        }.getOrNull()

        private fun route(url: HttpUrl): Route {
            if (!biliHost(url.host)) throw PlatformFeedException("不是有效的 B 站来源")
            val parts = url.pathSegments.filter(String::isNotEmpty)
            val video = parts.indexOf("video").takeIf { it >= 0 }?.let { parts.getOrNull(it + 1) } ?: url.queryParameter("bvid")
            if (video != null && BVID.matches(video)) return Route("video", video)
            val lists = parts.indexOf("lists")
            if (lists >= 0 && number(parts.firstOrNull()) != null && number(parts.getOrNull(lists + 1)) != null) {
                return Route(if (url.queryParameter("type") == "series") "series" else "season", parts[lists + 1], parts.first())
            }
            if ("favlist" in parts) {
                val id = listOf("fid", "media_id").firstNotNullOfOrNull { name ->
                    url.queryParameterNames.firstOrNull { it.equals(name, true) }?.let(url::queryParameter)?.let(::mediaID)
                }
                if (id != null) return Route("favorite", id)
            }
            if (parts.firstOrNull() in setOf("medialist", "list")) {
                parts.firstOrNull { it.startsWith("ml", true) }?.let(::mediaID)?.let { return Route("favorite", it) }
            }
            if (number(parts.firstOrNull()) != null && parts.drop(1).all { it in setOf("upload", "video") }) return Route("channel", parts.first())
            if (parts.firstOrNull() == "medialist") {
                (number(parts.getOrNull(2)) ?: number(url.queryParameter("media_id")))?.let { return Route("medialist", it) }
            }
            number(url.queryParameter("sid"))?.let { return Route("medialist", it) }
            throw PlatformFeedException("请使用 B 站视频、UP 主、合集、系列或收藏夹链接")
        }

        private fun number(raw: String?) = raw?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) && (it.toLongOrNull() ?: 0) > 0 }
        private fun mediaID(raw: String) = number(raw.removePrefix("ml").removePrefix("ML"))

        fun videoIdentity(raw: String): String? {
            val url = runCatching { FeedIdentity.checkedUrl(raw) }.getOrNull() ?: return null
            val path = url.pathSegments.filter(String::isNotEmpty)
            if (!biliHost(url.host) || path.size != 2 || path[0] != "video" || !BVID.matches(path[1])) return null
            return "${path[1]}:p${url.queryParameter("p")?.toIntOrNull()?.coerceAtLeast(1) ?: 1}"
        }
    }
}
