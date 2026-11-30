package cc.feedtune.android.accounts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

/** Only Absent permits a caller to conclude that no platform transcript exists. */
internal sealed interface AccountContentOutcome<out T> {
    data class Available<T>(val value: T) : AccountContentOutcome<T>
    data object Absent : AccountContentOutcome<Nothing>
    data object UnrecognizedSource : AccountContentOutcome<Nothing>
    data object LoginRequired : AccountContentOutcome<Nothing>
    data object Forbidden : AccountContentOutcome<Nothing>
    data class RateLimited(val retryAfterSeconds: Long?) : AccountContentOutcome<Nothing>
    data object NetworkFailure : AccountContentOutcome<Nothing>
    data object InvalidResponse : AccountContentOutcome<Nothing>
}

internal data class AccountTranscript(val json: String, val locator: String, val highlightChecked: Boolean)
internal typealias AccountTranscriptOutcome = AccountContentOutcome<AccountTranscript>
internal data class XiaoyuzhouTranscriptSource(
    val identity: String, val audioUrl: String, val feedUrl: String? = null, val transcriptUrl: String? = null,
)
private class NoXiaoyuzhouTranscript : IOException()

internal suspend fun <T> accountContentOutcome(block: suspend () -> T): AccountContentOutcome<T> = try {
    AccountContentOutcome.Available(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: NoXiaoyuzhouTranscript) {
    AccountContentOutcome.Absent
} catch (error: cc.feedtune.android.network.PlatformRequestBlockedException) {
    if (error.status in setOf(403, 412, 418)) AccountContentOutcome.Forbidden
    else AccountContentOutcome.RateLimited(error.retryAfterSeconds)
} catch (error: XiaoyuzhouRateLimitException) {
    AccountContentOutcome.RateLimited(error.retryAfterSeconds)
} catch (error: XiaoyuzhouAccountException) {
    when (error.kind) {
        XiaoyuzhouFailure.LOGIN_REQUIRED -> AccountContentOutcome.LoginRequired
        XiaoyuzhouFailure.RESTRICTED, XiaoyuzhouFailure.CAPTCHA -> AccountContentOutcome.Forbidden
        XiaoyuzhouFailure.RATE_LIMITED -> AccountContentOutcome.RateLimited(error.retryAfterSeconds?.toLong())
        XiaoyuzhouFailure.OTHER -> AccountContentOutcome.InvalidResponse
    }
} catch (_: XiaoyuzhouContentFormatException) {
    AccountContentOutcome.InvalidResponse
} catch (_: JSONException) {
    AccountContentOutcome.InvalidResponse
} catch (error: XiaoyuzhouContentHttpException) {
    when (error.status) {
        400 -> AccountContentOutcome.InvalidResponse
        401, 403, 412 -> AccountContentOutcome.Forbidden
        429 -> AccountContentOutcome.RateLimited(null)
        else -> AccountContentOutcome.NetworkFailure
    }
} catch (_: IOException) {
    AccountContentOutcome.NetworkFailure
}

/** iOS app API sequence. Source resolution precedes account access and never guesses CDN filenames. */
internal class AccountTranscriptClient(
    transport: AccountTransport = OkHttpAccountTransport(),
    private val resources: PlatformContentTransport = OkHttpPlatformContentTransport(),
    budget: XiaoyuzhouContentBudget = XiaoyuzhouContentBudget.shared,
) {
    private val api = XiaoyuzhouContentApi(transport, budget)

    suspend fun fetch(account: XiaoyuzhouAccount?, source: XiaoyuzhouTranscriptSource): AccountTranscriptOutcome {
        val identity = XiaoyuzhouIdentity.episode(source.identity, source.audioUrl, source.feedUrl, source.transcriptUrl)
            ?: return AccountContentOutcome.UnrecognizedSource
        if (account == null) return AccountContentOutcome.LoginRequired
        return accountContentOutcome {
            val hinted = identity.mediaId
            if (hinted == null) {
                download(account, identity.copy(mediaId = mediaId(account, identity.id)))
            } else {
                try { download(account, identity) }
                catch (error: IOException) {
                    currentCoroutineContext().ensureActive()
                    // A stale catalogue media hint can be rejected as 403. Resolve it once,
                    // but preserve that rejection if the detail endpoint cannot prove it changed.
                    val staleHintRejection = error is XiaoyuzhouAccountException &&
                        error.kind == XiaoyuzhouFailure.RESTRICTED
                    if (!staleHintRejection && error !is NoXiaoyuzhouTranscript && error !is XiaoyuzhouContentFormatException &&
                        !(error is XiaoyuzhouContentHttpException && error.status in setOf(400, 404))) throw error
                    val fresh = try { mediaId(account, identity.id) }
                    catch (_: NoXiaoyuzhouTranscript) {
                        if (staleHintRejection) throw error
                        throw NoXiaoyuzhouTranscript()
                    }
                    if (fresh == hinted) throw error
                    download(account, identity.copy(mediaId = fresh))
                }
            }
        }
    }

    private suspend fun mediaId(account: XiaoyuzhouAccount, eid: String): String {
        val root = try { api.request(account, "/v1/episode/get?eid=$eid") }
        catch (error: XiaoyuzhouContentHttpException) {
            if (error.status == 404) throw NoXiaoyuzhouTranscript() else throw error
        }
        val entry = root.optJSONObject("data") ?: throw XiaoyuzhouContentFormatException()
        if (entry.optString("eid") != eid) throw XiaoyuzhouContentFormatException()
        return listOf(entry.opt("transcriptMediaId"), entry.optJSONObject("transcript")?.opt("mediaId"),
            entry.optJSONObject("media")?.opt("id")).filterIsInstance<String>()
            .map(String::trim).firstOrNull { it.isNotEmpty() && it.length <= 256 && it.none(Char::isISOControl) }
            ?: throw NoXiaoyuzhouTranscript()
    }

    private suspend fun download(account: XiaoyuzhouAccount, identity: XiaoyuzhouIdentity.Episode): AccountTranscript {
        val root = api.request(account, "/v1/episode-transcript/get", JSONObject().put("eid", identity.id).put("mediaId", identity.mediaId))
        val data = root.opt("data")
        if (data == null || data == JSONObject.NULL) throw NoXiaoyuzhouTranscript()
        val link = data as? JSONObject ?: throw XiaoyuzhouContentFormatException()
        val nested = link.optJSONObject("data")
        val highlight = (link.opt("highlightUrl") as? String) ?: (nested?.opt("highlightUrl") as? String)
        val paragraph = (link.opt("transcriptUrl") as? String) ?: (nested?.opt("transcriptUrl") as? String)
        val highlightUrl = cdnUrl(highlight)
        val paragraphUrl = cdnUrl(paragraph)
        if (highlightUrl != null) {
            try {
                return AccountTranscript(XiaoyuzhouTranscriptConverter.convert(resource(highlightUrl), true), identity.transcriptLocator, true)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                currentCoroutineContext().ensureActive()
                if (paragraphUrl == null || paragraphUrl == highlightUrl) throw error
            }
        }
        if (paragraphUrl == null) {
            if (!highlight.isNullOrBlank() || !paragraph.isNullOrBlank()) throw XiaoyuzhouContentFormatException()
            throw NoXiaoyuzhouTranscript()
        }
        val checked = highlight.isNullOrEmpty()
        return AccountTranscript(XiaoyuzhouTranscriptConverter.convert(resource(paragraphUrl), checked), identity.transcriptLocator, checked)
    }

    private fun cdnUrl(raw: String?): HttpUrl? = XiaoyuzhouIdentity.httpUrl(raw)?.takeIf {
        it.isHttps && it.port == 443 && (it.host == "xyzcdn.net" || it.host.endsWith(".xyzcdn.net") ||
            it.host == "xiaoyuzhoufm.com" || it.host.endsWith(".xiaoyuzhoufm.com"))
    }

    private suspend fun resource(url: HttpUrl): String {
        val request = Request.Builder().url(url).header("User-Agent", XiaoyuzhouAppIdentity.USER_AGENT)
            .header("Accept", "application/json").build()
        val response = resources.send(request)
        currentCoroutineContext().ensureActive()
        if (response.status != 200) throw XiaoyuzhouContentHttpException(response.status)
        if (response.body.size > 4 * 1024 * 1024) throw XiaoyuzhouContentFormatException()
        return response.body.toString(Charsets.UTF_8)
    }
}

/** Produces the existing iOS paragraph JSON, including exact punctuation and optional word anchors. */
internal object XiaoyuzhouTranscriptConverter {
    fun convert(text: String, highlightChecked: Boolean): String {
        val source = JSONArray(text)
        if (source.length() == 0) throw NoXiaoyuzhouTranscript()
        if (source.length() > 20_000) throw XiaoyuzhouContentFormatException()
        val segments = JSONArray()
        var wordsCount = 0
        for (index in 0 until source.length()) {
            val row = source.optJSONObject(index) ?: throw XiaoyuzhouContentFormatException()
            val start = (row.opt("startMs") as? Number)?.toDouble()
                ?.takeIf { it.isFinite() && it >= 0 && it <= Long.MAX_VALUE.toDouble() / 2 }
                ?: throw XiaoyuzhouContentFormatException()
            val body = (row.opt("text") as? String)?.replace("\r\n", "\n")?.trim()
                ?: throw XiaoyuzhouContentFormatException()
            if (body.isEmpty()) continue
            val segment = JSONObject().put("body", body).put("startTime", start / 1000)
            (row.opt("speaker") as? String)?.trim()?.takeIf(String::isNotEmpty)?.let { segment.put("speaker", it) }
            val offsets = row.optJSONArray("offsets")
            wordsCount += offsets?.length() ?: 0
            if (wordsCount > 100_000) throw XiaoyuzhouContentFormatException()
            timedWords(body, start, offsets)?.let { segment.put("words", it) }
            segments.put(segment)
        }
        if (segments.length() == 0) throw NoXiaoyuzhouTranscript()
        return JSONObject().put("segmentGranularity", "paragraph").put("segments", segments)
            .apply { if (highlightChecked) put("xiaoyuzhouHighlightVersion", 2) }.toString()
    }

    private fun timedWords(text: String, start: Double, offsets: JSONArray?): JSONArray? {
        if (offsets == null || offsets.length() == 0) return null
        data class Anchor(val index: Int, val time: Double)
        val anchors = mutableListOf<Anchor>()
        var cursor = 0
        var previous = 0.0
        for (index in 0 until offsets.length()) {
            val row = offsets.optJSONObject(index) ?: return null
            val time = (row.opt("ts") as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= previous } ?: return null
            previous = time
            val word = (row.opt("word") as? String)?.takeIf(String::isNotEmpty) ?: return null
            val found = text.indexOf(word, cursor)
            if (found < 0) {
                if (text.contains(word)) return null // Word order conflicts with the paragraph.
                continue
            }
            anchors += Anchor(found, time)
            cursor = found + word.length
        }
        if (anchors.isEmpty()) return null
        val words = JSONArray()
        val prefix = text.substring(0, anchors.first().index)
        val spokenPrefix = prefix.codePoints().anyMatch { Character.isLetterOrDigit(it) || Character.getType(it) == Character.OTHER_SYMBOL.toInt() }
        if (spokenPrefix) words.put(JSONObject().put("body", prefix).put("startTime", start / 1000))
        for ((index, anchor) in anchors.withIndex()) {
            val lower = if (index == 0 && !spokenPrefix) 0 else anchor.index
            val upper = anchors.getOrNull(index + 1)?.index ?: text.length
            words.put(JSONObject().put("body", text.substring(lower, upper)).put("startTime", (start + anchor.time) / 1000))
        }
        return words
    }
}
