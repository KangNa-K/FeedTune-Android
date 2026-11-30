package cc.feedtune.android.text

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.text.Normalizer
import java.util.Base64
import java.util.Locale
import kotlin.math.abs

enum class LyricsProvider(val wire: String, val label: String) {
    QQ_MUSIC("qq_music", "QQ 音乐"), NETEASE("netease", "网易云音乐")
}

/** Carries everything needed for atomic document + song metadata persistence by the library owner. */
data class LyricsSelection(
    val provider: LyricsProvider,
    val songId: String,
    val title: String,
    val artist: String,
    val album: String,
    val artworkUrl: String?,
    val durationSeconds: Double?,
    val transcriptJson: String,
) {
    val id: String get() = "${provider.wire}:$songId"
    val filename: String get() = "${provider.wire}-${songId.take(100).replace(Regex("[^A-Za-z0-9_-]"), "_")}.json"

    /** Existing iOS MatchedMusicMetadata envelope; leaves the original transcript bytes intact. */
    fun documentJson(): String = JSONObject()
        .put("_feedTuneOriginalLyrics", transcriptJson)
        .put("_feedTuneOriginalContentType", "application/json")
        .put("_feedTuneMusicMatch", JSONObject().put("title", title).put("artist", artist).apply {
            artworkUrl?.let { put("artworkURLString", it) }
        })
        .put("_feedTuneAndroidMusicMatch", JSONObject().put("provider", provider.wire).put("songId", songId).put("album", album).apply {
            durationSeconds?.let { put("durationSeconds", it) }
        })
        .toString()
}

/**
 * Required when applying a candidate: commit lyrics, metadata, artwork and backup envelope
 * atomically; preserve the selected fields across publisher refreshes. Return only after
 * publishing the committed library/document state. Failures must leave prior content intact.
 */
interface LyricsSelectionPersistence {
    suspend fun applyLyricsSelection(episodeId: String, selection: LyricsSelection)
}

internal data class LyricsSearchResult(val candidates: List<LyricsSelection>, val errors: Map<LyricsProvider, String> = emptyMap())
internal class LyricsSearchException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Same public provider routes and request parameters as iOS LyricsServices.swift. */
internal class LyricsSearchClient(private val transport: PublicMetadataTransport = OkHttpPublicMetadataTransport()) {
    private data class Batch(val candidates: List<LyricsSelection>, val error: String? = null)
    private val requests = Semaphore(5)

    suspend fun search(query: String, title: String = query, artist: String = "", durationSeconds: Double? = null): LyricsSearchResult = coroutineScope {
        val keyword = query.trim()
        require(keyword.isNotEmpty() && keyword.length <= 500) { "请输入不超过 500 字符的搜索关键词" }
        val batches = LyricsProvider.entries.map { source -> async { source to batch(source, keyword) } }.awaitAll()
        currentCoroutineContext().ensureActive()
        val all = batches.flatMap { it.second.candidates }.distinctBy { it.id }
        val normalizedTitle = normalized(title)
        val normalizedArtist = normalized(artist)
        fun titleScore(song: LyricsSelection): Int {
            val value = normalized(song.title)
            return when {
                value.isEmpty() || normalizedTitle.isEmpty() -> 0
                value == normalizedTitle -> 2
                value.contains(normalizedTitle) || normalizedTitle.contains(value) -> 1
                else -> 0
            }
        }
        fun artistScore(song: LyricsSelection): Int {
            val value = normalized(song.artist)
            return if (value.isNotEmpty() && normalizedArtist.isNotEmpty() &&
                (value.contains(normalizedArtist) || normalizedArtist.contains(value))) 2 else 0
        }
        val ranked = all.sortedWith(compareByDescending<LyricsSelection> { titleScore(it) }.thenByDescending { artistScore(it) }
            .thenBy { if (durationSeconds != null && it.durationSeconds != null) abs(durationSeconds - it.durationSeconds) else Double.MAX_VALUE }
            .thenBy { it.provider.ordinal }.thenBy { it.title }.thenBy { it.songId })
        LyricsSearchResult(ranked, batches.mapNotNull { (source, batch) -> batch.error?.let { source to it } }.toMap())
    }

    private suspend fun batch(provider: LyricsProvider, query: String): Batch = try {
        val songs = when (provider) {
            LyricsProvider.QQ_MUSIC -> qqSongs(query)
            LyricsProvider.NETEASE -> neteaseSongs(query)
        }.take(5)
        coroutineScope {
            val prepared = songs.map { song -> async {
                try {
                    val selection = when (provider) {
                        LyricsProvider.QQ_MUSIC -> qqCandidate(song)
                        LyricsProvider.NETEASE -> neteaseCandidate(song)
                    }
                    Batch(listOfNotNull(selection))
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    Batch(emptyList(), error.message ?: "歌词加载失败")
                }
            } }.awaitAll()
            Batch(prepared.flatMap { it.candidates }, prepared.firstNotNullOfOrNull { it.error })
        }
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        Batch(emptyList(), error.message ?: "来源暂时不可用")
    }

    private suspend fun qqSongs(query: String): List<JSONObject> {
        val root = request(LyricsProvider.QQ_MUSIC, url("https://c.y.qq.com/soso/fcgi-bin/search_for_qq_cp", mapOf(
            "w" to query, "format" to "json", "p" to "1", "n" to "5", "catZhida" to "1", "t" to "0",
            "flag_qc" to "0", "g_tk" to "5381", "uin" to "0", "platform" to "yqq.json", "needNewCode" to "0")))
        if (root.optInt("code", -1) != 0) throw LyricsSearchException("搜索请求失败（${root.opt("code")}）")
        val songs = root.optJSONObject("data")?.optJSONObject("song")
        if (songs?.optJSONArray("list") == null) throw LyricsSearchException("搜索结果格式无效")
        return songs.metadataObjects("list")
    }

    private suspend fun qqCandidate(song: JSONObject): LyricsSelection? {
        val id = song.metadataText("songmid") ?: return null
        val title = song.metadataText("songname") ?: return null
        if (!id.matches(Regex("[A-Za-z0-9]+"))) return null
        val root = request(LyricsProvider.QQ_MUSIC, url("https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg", mapOf(
            "songmid" to id, "g_tk" to "5381", "format" to "json", "nobase64" to "0")))
        if ((!root.has("retcode") && !root.has("code")) || listOf("retcode", "code").any { root.has(it) && root.optInt(it, -1) != 0 }) {
            throw LyricsSearchException("歌词请求失败")
        }
        val duration = song.optDouble("interval").takeIf { it.isFinite() && it > 0 }
        val transcript = LyricsTranscriptBuilder.build(decodeQQ(root.metadataText("lyric")),
            translation = decodeQQ(root.metadataText("trans")), durationSeconds = duration) ?: return null
        val album = song.metadataText("albummid")?.takeIf { it.matches(Regex("[A-Za-z0-9]+")) }
        return LyricsSelection(LyricsProvider.QQ_MUSIC, id, title, song.metadataObjects("singer").mapNotNull { it.metadataText("name") }.joinToString(" / "),
            song.metadataText("albumname").orEmpty(), album?.let { "https://y.gtimg.cn/music/photo_new/T002R800x800M000$it.jpg" }, duration, transcript)
    }

    private suspend fun neteaseSongs(query: String): List<JSONObject> {
        val form = FormBody.Builder().add("s", query).add("type", "1").add("offset", "0").add("total", "true").add("limit", "5").build()
        val root = request(LyricsProvider.NETEASE, "https://music.163.com/api/search/get/web", form)
        checkNetEaseCode(root)
        val result = root.optJSONObject("result") ?: throw LyricsSearchException("搜索结果格式无效")
        if (result.optJSONArray("songs") == null && result.optInt("songCount", -1) != 0) throw LyricsSearchException("搜索结果格式无效")
        return result.metadataObjects("songs")
    }

    private suspend fun neteaseCandidate(song: JSONObject): LyricsSelection? {
        val id = song.metadataText("id")?.toLongOrNull()?.takeIf { it > 0 }?.toString() ?: return null
        val title = song.metadataText("name") ?: return null
        val root = request(LyricsProvider.NETEASE, url("https://music.163.com/api/song/lyric", mapOf(
            "id" to id, "lv" to "-1", "kv" to "-1", "tv" to "-1", "yv" to "-1", "yrv" to "-1", "ytv" to "-1")))
        checkNetEaseCode(root)
        val duration = song.optDouble("duration").takeIf { it.isFinite() && it > 0 }?.div(1000)
        val transcript = LyricsTranscriptBuilder.build(root.optJSONObject("lrc")?.metadataText("lyric").orEmpty(),
            root.optJSONObject("yrc")?.metadataText("lyric").orEmpty(), root.optJSONObject("tlyric")?.metadataText("lyric").orEmpty(), duration) ?: return null
        val album = song.optJSONObject("album")
        var cover = highResolutionNetEaseArtwork(album?.metadataText("picUrl"))
        if (cover == null) try {
            val detail = request(LyricsProvider.NETEASE, url("https://music.163.com/api/song/detail/", mapOf("id" to id, "ids" to "[$id]")))
            cover = highResolutionNetEaseArtwork(detail.metadataObjects("songs").firstOrNull()?.optJSONObject("album")?.metadataText("picUrl"))
        } catch (error: Exception) { if (error is CancellationException) throw error }
        return LyricsSelection(LyricsProvider.NETEASE, id, title,
            song.metadataObjects("artists").mapNotNull { it.metadataText("name") }.joinToString(" / "),
            album?.metadataText("name").orEmpty(), cover, duration, transcript)
    }

    private fun checkNetEaseCode(root: JSONObject) {
        if (root.has("code") && root.optInt("code", -1) != 200) throw LyricsSearchException("来源请求失败（${root.opt("code")}）")
    }

    private suspend fun request(provider: LyricsProvider, url: String, form: FormBody? = null): JSONObject = requests.withPermit {
        currentCoroutineContext().ensureActive()
        val builder = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15")
            .header("Referer", if (provider == LyricsProvider.QQ_MUSIC) "https://y.qq.com/" else "https://music.163.com/")
        form?.let { builder.post(it) }
        val response = try { transport.execute(builder.build()) }
        catch (error: Exception) {
            if (error is CancellationException) throw error
            throw LyricsSearchException("无法连接歌词来源，请检查网络后重试", error)
        }
        currentCoroutineContext().ensureActive()
        if (response.code !in 200..299) throw LyricsSearchException(when (response.code) {
            408, 412, 425, 429 -> "请求过于频繁，请稍后重试"
            401, 403 -> "来源拒绝访问，请稍后重试"
            else -> "来源请求失败（HTTP ${response.code}），请检查网络后重试"
        })
        if (response.body.toByteArray().size > MAX_DOCUMENT_BYTES) throw LyricsSearchException("来源响应超过 4 MiB")
        try { checkJsonDepth(response.body); JSONObject(response.body) }
        catch (error: Exception) { throw LyricsSearchException("来源数据格式无效", error) }
    }

    companion object {
        /** Conservative automatic selection: require a clear title, then reject obvious duration/artist conflicts. */
        fun bestAutomaticCandidate(
            candidates: List<LyricsSelection>,
            title: String,
            artist: String,
            durationSeconds: Double,
        ): LyricsSelection? {
            val sourceTitle = normalizeMatch(title)
            if (sourceTitle.length < 2) return null
            val titleParts = title.split(Regex("\\s+[-–—]\\s+")).map(::normalizeMatch)
            val plausible = candidates.asSequence()
                .filter { candidate ->
                    val candidateTitle = normalizeMatch(candidate.title)
                    val candidateArtist = normalizeMatch(candidate.artist)
                    candidateTitle.length >= 2 && (candidateTitle == sourceTitle ||
                        titleParts.size == 2 && candidateArtist.isNotBlank() &&
                        (titleParts == listOf(candidateArtist, candidateTitle) || titleParts == listOf(candidateTitle, candidateArtist)))
                }
                .filter { candidate ->
                    val sourceArtist = normalizeMatch(artist)
                    val candidateArtist = normalizeMatch(candidate.artist)
                    sourceArtist.isEmpty() || candidateArtist.isEmpty() ||
                        sourceArtist == candidateArtist || minOf(sourceArtist.length, candidateArtist.length) >= 3 &&
                        (sourceArtist.contains(candidateArtist) || candidateArtist.contains(sourceArtist))
                }
                .filter { candidate ->
                    val candidateDuration = candidate.durationSeconds
                    !durationSeconds.isFinite() || durationSeconds <= 0 || candidateDuration == null ||
                        abs(candidateDuration - durationSeconds) <= maxOf(12.0, durationSeconds * 0.08)
                }
                .toList()
            // Different singers with the same title need an explicit user selection.
            if (artist.isBlank() && plausible.map { normalizeMatch(it.artist) }.distinct().size > 1) return null
            return plausible.sortedWith(compareBy<LyricsSelection> { if (normalizeMatch(it.title) == sourceTitle) 0 else 1 }.thenBy {
                    if (it.durationSeconds != null && durationSeconds.isFinite() && durationSeconds > 0)
                        abs(it.durationSeconds - durationSeconds) else Double.MAX_VALUE
                }.thenBy { it.provider.ordinal })
                .firstOrNull()
        }

        fun automaticQueries(title: String): List<String> = buildList {
            suggestedQuery(title).takeIf(String::isNotBlank)?.let(::add)
            val spaced = title.replace(Regex("\\s+[-–—]\\s+"), "\n").split('\n')
            if (spaced.size > 1) {
                spaced.first().trim().takeIf(String::isNotBlank)?.let(::add)
                spaced.last().trim().takeIf(String::isNotBlank)?.let(::add)
            }
            title.trim().takeIf(String::isNotBlank)?.let(::add)
        }.distinct().take(3)

        private fun normalizeMatch(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]"), "")

        fun suggestedQuery(title: String): String {
            var value = Normalizer.normalize(title, Normalizer.Form.NFKC).replace(Regex("\\s+"), " ").trim()
            val decoration = Regex("^[\\[【（(]([^]】）)]+)[]】）)]\\s*")
            while (true) {
                val match = decoration.find(value) ?: break
                if (!match.groupValues[1].replace(Regex("[^\\p{L}\\p{N}]"), "").matches(Regex("(?i)(官方|中英|双语|中文|英文|日文|中字|高清|超清|无损|完整版|正式|字幕|歌词|音质|音乐视频|版|mv|pv|official|musicvideo|lyrics?|4k|1080p|720p|60帧)+"))) break
                val remainder = value.substring(match.range.last + 1).trim()
                if (remainder.isEmpty()) break
                value = remainder
            }
            return Regex("《([^》]+)》").find(value)?.groupValues?.get(1)?.trim() ?: value
        }

        fun highResolutionNetEaseArtwork(value: String?): String? {
            val url = value?.toHttpUrlOrNull() ?: return null
            if (url.host != "music.163.com" && url.host != "music.126.net" && !url.host.endsWith(".music.126.net")) return null
            if (url.encodedPath.startsWith("/api/img/blur/") || url.username.isNotEmpty() || url.password.isNotEmpty()) return null
            return url.newBuilder().scheme("https").removeAllQueryParameters("param").build().toString()
        }

        private fun normalized(text: String) = text.filter(Char::isLetterOrDigit).lowercase(Locale.ROOT)
        private fun decodeQQ(value: String?): String {
            if (value.isNullOrEmpty()) return ""
            return runCatching { String(Base64.getDecoder().decode(value), Charsets.UTF_8) }.getOrNull()?.takeIf(String::isNotEmpty)
                ?: value.takeIf { '[' in it }.orEmpty()
        }
        private fun url(base: String, params: Map<String, String>) = base.toHttpUrl().newBuilder().apply {
            params.forEach { (name, value) -> addQueryParameter(name, value) }
        }.build().toString()
    }
}
