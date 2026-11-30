package cc.feedtune.android.accounts

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

data class XiaoyuzhouCatalogueEntry(
    val id: String,
    val title: String,
    val description: String,
    val artworkUrl: String?,
    val publishedAt: Long?,
    val durationSeconds: Double?,
    val isPaid: Boolean,
    /** Paid items remain metadata-only; resolve full audio for the current account at playback time. */
    val audioUrl: String?,
    val transcriptLocator: String,
) {
    val guid: String get() = "xiaoyuzhou:$id"
    val officialUrl: String get() = "https://www.xiaoyuzhoufm.com/episode/$id"
}

data class XiaoyuzhouCatalogue(
    val id: String, val title: String, val description: String, val author: String,
    val artworkUrl: String?, val declaredEpisodeCount: Int?, val entries: List<XiaoyuzhouCatalogueEntry>,
) {
    val officialUrl: String get() = "https://www.xiaoyuzhoufm.com/podcast/$id"
    val containsPaidEpisodes: Boolean get() = entries.any { it.isPaid }
}

/** Reads the authenticated catalogue directly. Public website/RSS discovery is not a prerequisite. */
internal class XiaoyuzhouCatalogueClient(
    transport: AccountTransport = OkHttpAccountTransport(),
    budget: XiaoyuzhouContentBudget = XiaoyuzhouContentBudget.shared,
) {
    private val api = XiaoyuzhouContentApi(transport, budget)

    suspend fun fetch(account: XiaoyuzhouAccount?, podcastId: String): AccountContentOutcome<XiaoyuzhouCatalogue> {
        if (!XiaoyuzhouIdentity.isId(podcastId)) return AccountContentOutcome.UnrecognizedSource
        if (account == null) return AccountContentOutcome.LoginRequired
        return accountContentOutcome {
            val detail = api.request(account, "/v1/podcast/get?pid=$podcastId").optJSONObject("data")
                ?: throw XiaoyuzhouContentFormatException()
            if (detail.optString("pid") != podcastId) throw XiaoyuzhouContentFormatException()
            val title = detail.optString("title").trim().takeIf(String::isNotEmpty)
                ?: throw XiaoyuzhouContentFormatException()
            val artwork = safeUrl(detail.optJSONObject("image")?.optString("picUrl"))
            val entries = LinkedHashMap<String, XiaoyuzhouCatalogueEntry>()
            val cursors = HashSet<String>()
            var cursor: Any? = null
            var complete = false
            for (page in 0 until 1000) {
                currentCoroutineContext().ensureActive()
                val body = JSONObject().put("pid", podcastId).put("limit", "100").put("order", "desc")
                cursor?.let { body.put("loadMoreKey", it) }
                val response = api.request(account, "/v1/episode/list", body)
                val rows = response.optJSONArray("data") ?: throw XiaoyuzhouContentFormatException()
                if (rows.length() > 1000 || entries.size + rows.length() > 100_000) throw XiaoyuzhouContentFormatException()
                for (index in 0 until rows.length()) {
                    val row = rows.optJSONObject(index) ?: throw XiaoyuzhouContentFormatException()
                    val id = row.optString("eid")
                    if (!XiaoyuzhouIdentity.isId(id)) throw XiaoyuzhouContentFormatException()
                    // The API for this show also returns co-created episodes with another primary pid.
                    if (entries.containsKey(id)) continue
                    parse(row, artwork)?.let { entries[id] = it }
                }
                cursor = response.opt("loadMoreKey")?.takeUnless { it == JSONObject.NULL }
                if (cursor == null) { complete = true; break }
                if (rows.length() == 0 || !cursors.add(canonical(cursor))) throw XiaoyuzhouContentFormatException()
            }
            if (!complete) throw XiaoyuzhouContentFormatException()
            XiaoyuzhouCatalogue(podcastId, title, detail.optString("description"), detail.optString("author"), artwork,
                (detail.opt("episodeCount") as? Number)?.toInt()?.takeIf { it >= 0 }, entries.values.toList())
        }
    }

    private fun parse(row: JSONObject, artwork: String?): XiaoyuzhouCatalogueEntry? {
        val status = row.opt("status") as? String
        if (status != null && status != "NORMAL") return null
        val title = (row.opt("title") as? String)?.trim()?.takeIf(String::isNotEmpty)
            ?: throw XiaoyuzhouContentFormatException()
        val payType = (row.opt("payType") as? String)?.takeIf(String::isNotEmpty)
        val paid = payType != null && payType != "FREE"
        val source = row.optJSONObject("media")?.optJSONObject("source")
        val privateMedia = row.optBoolean("isPrivateMedia") ||
            source?.optString("mode")?.let { it.isNotEmpty() && it != "PUBLIC" } == true
        val audio = if (paid || privateMedia) null else safeUrl((source?.opt("url") as? String)
            ?: (row.optJSONObject("enclosure")?.opt("url") as? String))
        if (audio == null && !paid) return null
        val mediaId = listOf(row.opt("transcriptMediaId"), row.optJSONObject("transcript")?.opt("mediaId"),
            row.optJSONObject("media")?.opt("id")).filterIsInstance<String>().map(String::trim)
            .firstOrNull { it.isNotEmpty() && it.length <= 256 && it.none(Char::isISOControl) }
        val id = row.getString("eid")
        return XiaoyuzhouCatalogueEntry(id, title,
            (row.opt("shownotes") as? String) ?: (row.opt("description") as? String).orEmpty(),
            safeUrl(row.optJSONObject("image")?.optString("picUrl")) ?: artwork,
            (row.opt("pubDate") as? String)?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() },
            (row.opt("duration") as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 }, paid, audio,
            XiaoyuzhouIdentity.Episode(id, mediaId).transcriptLocator)
    }

    private fun safeUrl(raw: String?): String? = XiaoyuzhouIdentity.httpUrl(raw)?.toString()
    private fun canonical(value: Any): String = when (value) {
        is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }
}
