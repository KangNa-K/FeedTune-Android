package cc.feedtune.android.accounts

import org.json.JSONObject
import java.io.IOException

/**
 * Resolve for the current account at playback time. Never persist the returned signed URL.
 * Trial schema/player evidence (2026-11-29): official cosmos/_next/static/chunks/pages/
 * _app-71dfb024bc60f2e1.js, module 9556 and the audio player's trial.segment/from/to logic.
 */
internal class XiaoyuzhouAudioClient(
    transport: AccountTransport = OkHttpAccountTransport(),
    budget: XiaoyuzhouContentBudget = XiaoyuzhouContentBudget.shared,
) {
    private val api = XiaoyuzhouContentApi(transport, budget)

    suspend fun resolve(account: XiaoyuzhouAccount?, episodeId: String): AccountContentOutcome<String> {
        if (!XiaoyuzhouIdentity.isId(episodeId)) return AccountContentOutcome.UnrecognizedSource
        if (account == null) return AccountContentOutcome.LoginRequired
        return accountContentOutcome {
            val episode = api.request(account, "/v1/episode/get?eid=$episodeId").optJSONObject("data")
                ?: throw XiaoyuzhouContentFormatException()
            if (episode.opt("eid") != episodeId) throw XiaoyuzhouContentFormatException()
            val status = episode.opt("status")
            if (status != null && status != JSONObject.NULL && status != "NORMAL") throw noFullAccess()

            // A paid catalogue's PUBLIC/enclosure URL may be a preview even for a buyer.
            // Only an explicit ALL_ALLOWED trial or a successful private-media grant can
            // authorize full playback. Purchase-looking booleans are not evidence.
            publicFullAudio(episode) ?: privateAudio(account, episodeId, episode)
        }
    }

    private suspend fun privateAudio(account: XiaoyuzhouAccount, eid: String, episode: JSONObject): String {
        // https://github.com/ultrazg/xyz/blob/main/doc/docs/privateMedia.md
        // https://github.com/ultrazg/xyz/blob/main/handlers/private.go
        // Its successful response is {data:{key,ttl,url}}; the server checks the buyer.
        val data = api.request(account, "/v1/private-media/get?dubbing=false&eid=$eid").optJSONObject("data")
            ?: throw XiaoyuzhouContentFormatException()
        if (data.has("eid") && data.opt("eid") != eid) throw XiaoyuzhouContentFormatException()
        val key = (data.opt("key") as? String)?.takeIf {
            it.isNotBlank() && it.length <= 1024 && it.none(Char::isISOControl)
        } ?: throw XiaoyuzhouContentFormatException()
        val ttl = (data.opt("ttl") as? Number)?.toDouble()
        if (ttl == null || !ttl.isFinite() || ttl <= 0 || ttl % 1.0 != 0.0) throw XiaoyuzhouContentFormatException()
        val source = episode.optJSONObject("media")?.optJSONObject("source")
        val expectedKey = (source?.opt("key") as? String)?.takeIf(String::isNotBlank)
        if (expectedKey != null && expectedKey.trimStart('/') != key.trimStart('/')) throw XiaoyuzhouContentFormatException()

        // A response that explicitly describes a partial/unknown trial is never a full grant.
        if (hasTrial(data) && !allAllowed(data)) throw noFullAccess()
        val url = httpsUrl(data.opt("url")) ?: throw XiaoyuzhouContentFormatException()
        if (!allAllowed(episode) && url == trialUrl(episode)) throw noFullAccess()
        return url
    }

    private fun publicFullAudio(episode: JSONObject): String? {
        val source = episode.optJSONObject("media")?.optJSONObject("source")
        val privateMedia = episode.opt("isPrivateMedia")
        if ((privateMedia != null && privateMedia != JSONObject.NULL && privateMedia != false) ||
            source?.opt("mode")?.let { it != JSONObject.NULL && it != "PUBLIC" } == true) return null
        val payType = episode.opt("payType")
        val free = payType == "FREE"
        if (!free && !allAllowed(episode)) return null
        if (hasTrial(episode) && !allAllowed(episode)) return null
        // The official web player prefers trial.segment, even when enclosure has a URL.
        return if (hasTrial(episode)) trialUrl(episode)
            ?: httpsUrl(source?.opt("url")) ?: httpsUrl(episode.optJSONObject("enclosure")?.opt("url"))
        else httpsUrl(source?.opt("url")) ?: httpsUrl(episode.optJSONObject("enclosure")?.opt("url"))
    }

    private fun hasTrial(row: JSONObject): Boolean = row.opt("trial")?.let { it != JSONObject.NULL } == true

    private fun allAllowed(row: JSONObject): Boolean {
        val trial = row.optJSONObject("trial") ?: return false
        if (trial.opt("type") != "ALL_ALLOWED") return false
        // Contradictory clipped ranges must not turn a segment into the complete episode.
        if (trial.has("from") && (trial.opt("from") as? Number)?.toDouble() != 0.0) return false
        if (trial.has("to")) {
            val end = (trial.opt("to") as? Number)?.toDouble() ?: return false
            val duration = (trial.opt("fullDuration") as? Number)?.toDouble()
                ?: (row.opt("duration") as? Number)?.toDouble() ?: return false
            if (!end.isFinite() || !duration.isFinite() || duration <= 0 || end < duration) return false
        }
        return true
    }

    private fun trialUrl(row: JSONObject): String? {
        val segment = row.optJSONObject("trial")?.opt("segment")
        return httpsUrl(if (segment is JSONObject) segment.opt("url") else segment)
    }

    private fun httpsUrl(raw: Any?): String? = XiaoyuzhouIdentity.httpUrl(raw as? String)?.takeIf {
        it.isHttps && it.port == 443 && it.fragment == null
    }?.toString()

    private fun noFullAccess() = XiaoyuzhouAccountException(XiaoyuzhouFailure.RESTRICTED,
        "当前小宇宙账号没有此单集的完整收听权限，请在小宇宙 App 内确认购买和账号状态。")
}

/** A datasource can surface a useful error without exposing a token or signed media address. */
internal class XiaoyuzhouAudioException(
    val outcome: AccountContentOutcome<*>?,
    message: String,
) : IOException(message) {
    // Media3 reconstructs a remote player's exception through its String constructor.
    @androidx.annotation.Keep
    constructor(message: String) : this(null, message)
}

internal fun AccountContentOutcome<String>.requireXiaoyuzhouAudioUrl(): String = when (this) {
    is AccountContentOutcome.Available -> value
    AccountContentOutcome.LoginRequired -> throw XiaoyuzhouAudioException(this, "小宇宙登录已失效或尚未登录，请登录后重试播放。")
    AccountContentOutcome.Forbidden -> throw XiaoyuzhouAudioException(this, "当前小宇宙账号没有完整收听权限，或平台要求验证，请在小宇宙 App 内确认。")
    AccountContentOutcome.Absent -> throw XiaoyuzhouAudioException(this, "小宇宙未提供此单集的完整音频，请在官方 App 内确认收听权限。")
    AccountContentOutcome.UnrecognizedSource -> throw XiaoyuzhouAudioException(this, "无法识别小宇宙单集，请重新打开节目后重试。")
    is AccountContentOutcome.RateLimited -> throw XiaoyuzhouAudioException(this, "小宇宙请求过于频繁，请稍后重试播放。")
    AccountContentOutcome.NetworkFailure -> throw XiaoyuzhouAudioException(this, "无法获取小宇宙音频，请检查网络后重试。")
    AccountContentOutcome.InvalidResponse -> throw XiaoyuzhouAudioException(this, "小宇宙返回的音频权限或地址无效，请稍后重试。")
}
