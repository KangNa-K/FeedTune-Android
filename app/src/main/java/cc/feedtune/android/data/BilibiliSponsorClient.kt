package cc.feedtune.android.data

import cc.feedtune.android.accounts.OkHttpPlatformContentTransport
import cc.feedtune.android.accounts.PlatformContentTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest

internal data class BilibiliSponsorSegment(val startMs: Long, val endMs: Long) {
    companion object {
        fun normalize(values: List<BilibiliSponsorSegment>): List<BilibiliSponsorSegment> {
            val output = mutableListOf<BilibiliSponsorSegment>()
            for (segment in values.filter { it.startMs >= 0 && it.endMs > it.startMs }.sortedBy { it.startMs }) {
                val last = output.lastOrNull()
                if (last != null && segment.startMs <= last.endMs) output[output.lastIndex] = last.copy(endMs = maxOf(last.endMs, segment.endMs))
                else output += segment
            }
            return output
        }

        /** Pass the replayed segment to suppress automatic re-skipping until it has ended or the source changes. */
        fun skipTarget(positionMs: Long, durationMs: Long, segments: List<BilibiliSponsorSegment>, replaying: BilibiliSponsorSegment? = null): Long? {
            if (positionMs < 0) return null
            val segment = segments.firstOrNull { positionMs >= it.startMs && positionMs < it.endMs } ?: return null
            if (segment == replaying) return null
            return (if (durationMs > 0) minOf(segment.endMs, durationMs) else segment.endMs).takeIf { it > positionMs }
        }
    }
}

/** Uses only the BV hash bucket; never sends feed URLs, account cookies or private query parameters to mirrors. */
internal class BilibiliSponsorClient(
    private val transport: PlatformContentTransport = OkHttpPlatformContentTransport(maximumBytes = 2 * 1024 * 1024),
) {
    suspend fun segments(source: BilibiliChapterSource): List<BilibiliSponsorSegment> {
        val cid = source.cid ?: resolveCid(source) ?: return emptyList()
        val prefix = MessageDigest.getInstance("SHA-256").digest(source.bvid.toByteArray(Charsets.UTF_8))
            .take(2).joinToString("") { "%02x".format(it.toInt() and 255) }
        var lastError: IOException? = null
        for (mirror in listOf("https://www.bsbsb.top", "https://bsbsb.cc")) {
            try { return parse(fetch("$mirror/api/skipSegments/$prefix", allowNotFound = true), source.bvid, cid) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: IOException) { lastError = error }
            catch (_: org.json.JSONException) { lastError = IOException("赞助片段响应格式无效。") }
        }
        throw lastError ?: IOException("赞助片段服务暂时不可用。")
    }

    private suspend fun resolveCid(source: BilibiliChapterSource): Long? {
        val root = JSONObject(fetch("https://api.bilibili.com/x/web-interface/view?bvid=${source.bvid}"))
        if (root.optInt("code", -1) != 0) throw IOException("B 站分 P 查询失败。")
        val data = root.optJSONObject("data") ?: throw IOException("B 站分 P 数据无效。")
        if (data.optString("bvid").let { it.isNotEmpty() && it != source.bvid }) throw IOException("B 站分 P 视频身份不匹配。")
        val pages = data.optJSONArray("pages") ?: throw IOException("B 站分 P 数据无效。")
        return (0 until pages.length()).mapNotNull(pages::optJSONObject).firstOrNull { it.optInt("page") == source.page }
            ?.optLong("cid")?.takeIf { it > 0 }
    }

    private suspend fun fetch(url: String, allowNotFound: Boolean = false): String {
        val request = Request.Builder().url(url).header("User-Agent", "FeedTune-SponsorSkip/1.0")
            .header("Accept", "application/json").apply {
                if (url.startsWith("https://api.bilibili.com/")) {
                    header("User-Agent", BILIBILI_METADATA_USER_AGENT)
                    header("Referer", "https://www.bilibili.com/")
                }
            }.build()
        val response = transport.send(request)
        currentCoroutineContext().ensureActive()
        if (allowNotFound && response.status == 404) return "[]"
        if (response.status !in 200..299 || response.body.size > 2 * 1024 * 1024) throw IOException("赞助片段服务暂时不可用。")
        return response.body.toString(Charsets.UTF_8)
    }

    companion object {
        fun parse(text: String, bvid: String, cid: Long): List<BilibiliSponsorSegment> {
            val rows = JSONArray(text)
            val result = mutableListOf<BilibiliSponsorSegment>()
            if (rows.length() > 10_000) throw IOException("赞助片段响应过大。")
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                if (row.optString("videoID") != bvid) continue
                val marks = row.optJSONArray("segments") ?: continue
                if (marks.length() > 20_000) throw IOException("赞助片段数量超出限制。")
                for (markIndex in 0 until marks.length()) {
                    val mark = marks.optJSONObject(markIndex) ?: continue
                    val rawCid = mark.opt("cid")
                    val markCid = when (rawCid) {
                        is String -> rawCid.toLongOrNull()
                        is Number -> rawCid.toDouble().takeIf { it.isFinite() && it % 1 == 0.0 && it > 0 }?.toLong()
                        else -> null
                    }
                    if (markCid != cid || mark.optString("category") != "sponsor" || mark.optString("actionType") != "skip") continue
                    val range = mark.optJSONArray("segment")?.takeIf { it.length() == 2 } ?: continue
                    fun milliseconds(index: Int): Long? = (range.opt(index) as? Number)?.toDouble()?.takeIf {
                        it.isFinite() && it >= 0 && it < Long.MAX_VALUE.toDouble() / 1000
                    }?.times(1000)?.toLong()
                    val start = milliseconds(0) ?: continue
                    val end = milliseconds(1) ?: continue
                    result += BilibiliSponsorSegment(start, end)
                }
            }
            return BilibiliSponsorSegment.normalize(result)
        }
    }
}
