package cc.feedtune.android.accounts

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal enum class XiaoyuzhouFailure { LOGIN_REQUIRED, RESTRICTED, RATE_LIMITED, CAPTCHA, OTHER }
internal class XiaoyuzhouAccountException(
    val kind: XiaoyuzhouFailure,
    message: String,
    val retryAfterSeconds: Int? = null,
) : IOException(message)
internal data class XiaoyuzhouSubscription(val id: String, val title: String)

/** Matches the client identity used by the iOS app for Xiaoyuzhou's Android API. */
internal object XiaoyuzhouAppIdentity {
    const val USER_AGENT = "Xiaoyuzhou/2.99.1(android 28)"

    fun headers(deviceId: String, accessToken: String): Map<String, String> = mapOf(
        "os" to "android",
        "os-version" to "28",
        "manufacturer" to "Xiaomi",
        "model" to "MI 6",
        "resolution" to "1080x1920",
        "market" to "xiaomi",
        "applicationid" to "app.podcast.cosmos",
        "app-version" to "2.99.1",
        "app-buildno" to "1362",
        "webviewversion" to "138.0.7204.179",
        "User-Agent" to USER_AGENT,
        "app-permissions" to "100100",
        "wificonnected" to "false",
        "timezone" to "Asia/Shanghai",
        "content-type" to "application/json;charset=utf-8",
        "x-jike-device-id" to deviceId,
        "x-jike-access-token" to accessToken,
        "abtest-info" to "{}",
    )
}

/** Matches the iOS reference's current Web Auth endpoints and subsequent app-token exchange. */
internal class XiaoyuzhouLoginClient(internal val transport: AccountTransport = OkHttpAccountTransport()) {
    fun validatePhone(area: String, phone: String) {
        if (!area.matches(Regex("\\+[0-9]{1,4}")) || !phone.matches(Regex("[0-9]{6,15}")) ||
            (area == "+86" && !phone.matches(Regex("1[0-9]{10}")))) {
            throw IOException("请输入正确的手机号和国家或地区代码，例如 +86。")
        }
    }

    suspend fun sendCode(area: String, phone: String, verifyParam: String, scene: String, isAgreed: Boolean) {
        validatePhone(area, phone)
        if (verifyParam.isBlank() || verifyParam.length > 65536) throw IOException("请先完成安全验证。")
        if (scene !in CAPTCHA_SCENES) throw IOException("安全验证场景无效，请重新验证。")
        if (!isAgreed) throw IOException("发送短信前请先阅读并同意用户协议和隐私政策。")
        auth("/v1/auth/send-code", JSONObject().put("areaCode", area).put("mobilePhoneNumber", phone).put("isAgreed", true)
            .put("captcha", JSONObject().put("scene", scene).put("verifyParam", verifyParam)), sendingCode = true)
    }

    suspend fun login(area: String, phone: String, code: String, deviceId: String): XiaoyuzhouAccount {
        validatePhone(area, phone)
        if (!code.matches(Regex("[0-9]{4,10}"))) throw IOException("请输入短信验证码。")
        val response = auth("/v1/auth/login-with-sms", JSONObject().put("areaCode", area)
            .put("mobilePhoneNumber", phone).put("verifyCode", code), sendingCode = false)
        val initial = XiaoyuzhouAccount(
            token(response, ACCESS_NAMES) ?: invalid(), token(response, REFRESH_NAMES) ?: invalid(), deviceId,
            nested(response.json, listOf("nickname")) ?: "小宇宙用户",
        )
        // The Web Auth session is no longer needed after the app tokens have
        // been issued. Do not let a later account switch reuse its cookies.
        transport.clearWebAuthCookies()
        return refresh(initial).also { checkAccount(it) }
    }

    suspend fun refresh(account: XiaoyuzhouAccount): XiaoyuzhouAccount {
        val request = appRequest("/app_auth_tokens.refresh", account)
            .header("x-jike-refresh-token", account.refreshToken)
            .header("content-type", "application/x-www-form-urlencoded; charset=utf-8")
            .post(ByteArray(0).toRequestBody("application/x-www-form-urlencoded; charset=utf-8".toMediaType())).build()
        val response = transport.send(request)
        checkStatus(response, refresh = true)
        return account.copy(accessToken = token(response, ACCESS_NAMES) ?: throw loginRequired(),
            refreshToken = token(response, REFRESH_NAMES) ?: account.refreshToken)
    }

    suspend fun checkAccount(account: XiaoyuzhouAccount) {
        appPost("/v1/subscription/list", account, subscriptionBody("1"))
    }

    suspend fun subscriptions(account: XiaoyuzhouAccount): List<XiaoyuzhouSubscription> {
        val result = LinkedHashMap<String, XiaoyuzhouSubscription>()
        val seen = HashSet<String>()
        var cursor: Any? = null
        repeat(100) {
            currentCoroutineContext().ensureActive()
            val body = subscriptionBody("200").apply { cursor?.let { put("loadMoreKey", it) } }
            val response = appPost("/v1/subscription/list", account, body)
            val rows = response.json.optJSONArray("data") ?: invalid()
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: invalid()
                val id = row.optString("pid")
                if (!id.matches(Regex("[a-f0-9]{24}"))) invalid()
                result[id] = XiaoyuzhouSubscription(id, row.optString("title").ifBlank { "小宇宙节目" })
            }
            cursor = response.json.opt("loadMoreKey")?.takeUnless { it == JSONObject.NULL }
            if (cursor == null) return result.values.toList()
            val key = canonical(cursor)
            if (rows.length() == 0 || !seen.add(key)) throw IOException("小宇宙订阅分页未能完整读取，请重试同步。")
        }
        throw IOException("小宇宙订阅分页超出限制，请稍后重试。")
    }

    private suspend fun auth(path: String, body: JSONObject, sendingCode: Boolean): AccountResponse {
        val request = Request.Builder().url("https://web-api.xiaoyuzhoufm.com$path")
            .header("Origin", "https://accounts.xiaoyuzhoufm.com").header("Referer", "https://accounts.xiaoyuzhoufm.com/")
            .header("Accept", "application/json, text/plain, */*")
            .header("x-jike-allow-app-token-in-cookie", "true")
            .post(body.toString().toRequestBody("application/json;charset=UTF-8".toMediaType())).build()
        val response = transport.send(request)
        val failure = businessCode(response.json)
        if (response.status !in 200..299 || hasError(response.json)) {
            val detail = failure?.let { "（错误码 $it）" }.orEmpty()
            val reason = authFailureReason(response.json, body)
            val kind = when {
                response.status == 429 || isRateLimitReason(reason) -> XiaoyuzhouFailure.RATE_LIMITED
                response.status == 403 -> XiaoyuzhouFailure.RESTRICTED
                response.status == 412 || failure == "1037" || failure == "1003" -> XiaoyuzhouFailure.CAPTCHA
                else -> XiaoyuzhouFailure.OTHER
            }
            val fallback = when (kind) {
                XiaoyuzhouFailure.CAPTCHA -> "请重新完成安全验证。"
                XiaoyuzhouFailure.RATE_LIMITED -> "请求过于频繁，请稍后重试。"
                XiaoyuzhouFailure.RESTRICTED -> "请在官方 App 内核实账号状态。"
                else -> if (sendingCode) "请稍后重试。" else "请检查验证码后重试。"
            }
            val action = if (sendingCode) "短信发送未获平台确认" else "短信登录未获平台确认"
            // 1013 alone does not establish a captcha failure or an account restriction.
            throw XiaoyuzhouAccountException(kind, "$action$detail：${reason ?: fallback}",
                response.headers["Retry-After"]?.toIntOrNull()?.takeIf { it in 1..86_400 })
        }
        return response
    }

    /** Keep the platform's explanation, but never display echoed credentials or request data. */
    private fun authFailureReason(root: JSONObject, request: JSONObject): String? {
        val data = root.optJSONObject("data")
        val error = root.optJSONObject("error")
        val dataError = data?.optJSONObject("error")
        val envelopes = listOfNotNull(error, root, dataError, data)
        val raw = envelopes.flatMap { envelope ->
            listOf("toast", "message", "msg", "errorMessage", "error_message", "reason")
                .map(envelope::opt)
        }.plus(root.opt("error"))
            .filterIsInstance<String>().firstOrNull(String::isNotBlank) ?: return null
        val secrets = mutableSetOf<String>()
        fun collect(value: Any?, allStrings: Boolean = false, depth: Int = 0) {
            if (depth > 12) return
            when (value) {
                is JSONObject -> for (key in value.keys()) collect(value.opt(key), allStrings ||
                    key in ACCESS_NAMES || key in REFRESH_NAMES || key.contains("token", ignoreCase = true), depth + 1)
                is JSONArray -> for (index in 0 until value.length()) collect(value.opt(index), allStrings, depth + 1)
                is String -> if (allStrings && value.length >= 4) secrets += value
            }
        }
        collect(request, allStrings = true)
        collect(root)
        var safe = raw
        for (secret in secrets.sortedByDescending(String::length)) safe = safe.replace(secret, "[已隐藏]")
        return safe.replace(Regex("https?://\\S+", RegexOption.IGNORE_CASE), "[链接已隐藏]")
            .replace(Regex("[A-Za-z0-9_./+=-]{16,}|[0-9]{4,}"), "[已隐藏]")
            .replace(Regex("[\\p{Cc}\\p{Cf}\\s]+"), " ").trim().take(180).takeIf(String::isNotBlank)
    }

    private fun isRateLimitReason(reason: String?): Boolean = reason != null &&
        listOf("频繁", "次数过多", "次数已达", "次数达到", "请求过多", "too many", "rate limit")
            .any { reason.contains(it, ignoreCase = true) }

    private suspend fun appPost(path: String, account: XiaoyuzhouAccount, body: JSONObject): AccountResponse {
        val response = transport.send(appRequest(path, account)
            .post(body.toString().toRequestBody("application/json;charset=utf-8".toMediaType())).build())
        checkStatus(response, authorized = true)
        if (response.status !in 200..299 || hasError(response.json)) throw IOException("小宇宙账号请求失败，请稍后重试。")
        return response
    }

    internal fun appRequest(path: String, account: XiaoyuzhouAccount): Request.Builder = Request.Builder()
        .url("https://api.xiaoyuzhoufm.com$path").apply {
            (XiaoyuzhouAppIdentity.headers(account.deviceId, account.accessToken) +
                ("local-time" to java.time.OffsetDateTime.now(java.time.ZoneId.of("Asia/Shanghai"))
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSZ"))))
                .forEach { (name, value) -> header(name, value.filter { it.code in 0x20..0x7e }) }
        }

    internal fun checkStatus(response: AccountResponse, refresh: Boolean = false, authorized: Boolean = false) {
        when (response.status) {
            401 -> if (authorized || refresh) throw loginRequired()
            400 -> if (refresh) throw loginRequired()
            403 -> throw XiaoyuzhouAccountException(XiaoyuzhouFailure.RESTRICTED, "小宇宙拒绝了账号请求（HTTP 403），请在官方 App 内核实账号状态。")
            412 -> throw XiaoyuzhouAccountException(XiaoyuzhouFailure.CAPTCHA, "小宇宙要求额外安全验证，请在官方 App 内完成后重试。")
            429 -> throw XiaoyuzhouAccountException(XiaoyuzhouFailure.RATE_LIMITED, "小宇宙请求过于频繁（HTTP 429），请稍后重试。")
        }
        if (refresh && response.status !in 200..299) throw IOException("小宇宙登录续期失败（HTTP ${response.status}）。")
    }

    private fun token(response: AccountResponse, names: List<String>): String? {
        for (name in names) response.headers[name]?.takeIf { it.isNotBlank() }?.let { return it }
        for (raw in response.headers.values("Set-Cookie")) {
            val cookie = Cookie.parse("https://api.xiaoyuzhoufm.com".toHttpUrl(), raw)
            if (cookie != null && cookie.name in names && cookie.value.isNotBlank()) return cookie.value
        }
        return nested(response.json, names)
    }

    private fun nested(value: Any?, names: List<String>, depth: Int = 0): String? {
        if (depth > 12) return null
        if (value is JSONObject) {
            for (name in names) (value.opt(name) as? String)?.takeIf(String::isNotBlank)?.let { return it }
            for (name in value.keys()) nested(value.opt(name), names, depth + 1)?.let { return it }
        } else if (value is JSONArray) for (index in 0 until value.length()) nested(value.opt(index), names, depth + 1)?.let { return it }
        return null
    }

    /** Retain a short error code only; platform bodies can echo phone numbers, OTPs and tokens. */
    private fun businessCode(root: JSONObject): String? {
        val containers = listOfNotNull(root.optJSONObject("error"), root, root.optJSONObject("data")?.optJSONObject("error"), root.optJSONObject("data"))
        return containers.firstNotNullOfOrNull { objectValue ->
            listOf("errorCode", "error_code", "error_no", "code").firstNotNullOfOrNull { name ->
                objectValue.opt(name)?.toString()?.takeIf { it != "0" && it.matches(Regex("[0-9]{1,5}|[A-Za-z][A-Za-z_.-]{0,31}")) }
            }
        }
    }
    private fun hasError(root: JSONObject): Boolean = root.opt("success") == false ||
        root.opt("error")?.let { it != JSONObject.NULL && it != false && it != "" } == true || businessCode(root) != null
    private fun subscriptionBody(limit: String) = JSONObject().put("limit", limit).put("sortOrder", "desc").put("sortBy", "subscribedAt")
    private fun canonical(value: Any): String = when (value) {
        is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }
    private fun invalid(): Nothing = throw IOException("小宇宙返回的数据无效，请稍后重试。")
    private fun loginRequired() = XiaoyuzhouAccountException(XiaoyuzhouFailure.LOGIN_REQUIRED, "小宇宙登录已失效，请重新登录。")
    private companion object {
        val ACCESS_NAMES = listOf("x-jike-access-token", "accessToken", "access_token")
        val REFRESH_NAMES = listOf("x-jike-refresh-token", "refreshToken", "refresh_token")
        val CAPTCHA_SCENES = setOf("h5", "web")
    }
}
