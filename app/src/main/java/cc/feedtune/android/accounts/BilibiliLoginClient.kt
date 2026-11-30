package cc.feedtune.android.accounts

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest

internal object BilibiliCookiePolicy {
    private val namePattern = Regex("[a-zA-Z0-9!#$%&'*+.^_`|~-]+")
    private val accountNames = setOf("SESSDATA", "DedeUserID", "DedeUserID__ckMd5", "bili_jct", "sid")
    fun allowed(url: okhttp3.HttpUrl): Boolean = url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() &&
        (url.host == "bilibili.com" || url.host.endsWith(".bilibili.com") ||
            url.host == "biliapi.com" || url.host.endsWith(".biliapi.com"))

    fun header(cookies: Map<String, String>): String? = cookies.toSortedMap().filter { (name, value) ->
        namePattern.matches(name) && value.isNotEmpty() && value.all { it.code in 0x21..0x7e && it != ';' }
    }.entries.joinToString("; ") { "${it.key}=${it.value}" }.ifEmpty { null }

    fun merge(vararg headers: String?): String? = header(headers.filterNotNull().flatMap { it.split(';') }.mapNotNull { part ->
        val separator = part.indexOf('=')
        if (separator < 1) null else part.substring(0, separator).trim() to part.substring(separator + 1).trim()
    }.toMap())

    /** Called for each network hop, including redirects out of the platform. */
    fun interceptor(provider: () -> String?) = Interceptor { chain ->
        val request = chain.request()
        val builder = request.newBuilder()
        val existing = request.header("Cookie")
        val cookie = if (allowed(request.url)) merge(existing, provider()) else {
            header(existing.orEmpty().split(';').mapNotNull { part ->
                val split = part.indexOf('=')
                if (split < 1) null else part.substring(0, split).trim() to part.substring(split + 1).trim()
            }.filterNot { it.first in accountNames }.toMap())
        }
        builder.removeHeader("Cookie")
        cookie?.let { builder.header("Cookie", it) }
        chain.proceed(builder.build())
    }
}

internal data class BilibiliQrSession(val authCode: String, val url: String)
internal sealed interface BilibiliQrResult {
    data object Waiting : BilibiliQrResult
    data object Scanned : BilibiliQrResult
    data object Expired : BilibiliQrResult
    data class Authenticated(val account: BilibiliAccount) : BilibiliQrResult
}

internal class BilibiliLoginClient(private val transport: AccountTransport = OkHttpAccountTransport()) {
    suspend fun requestQrCode(): BilibiliQrSession {
        val root = send(signed("/x/passport-tv-login/qrcode/auth_code", mapOf(
            "local_id" to "0", "platform" to "android", "mobi_app" to "android_hd")))
        checkCode(root)
        val data = root.optJSONObject("data") ?: invalid()
        val authCode = data.optString("auth_code").takeIf(String::isNotBlank) ?: invalid()
        val url = data.optString("url").toHttpUrlOrNull()?.takeIf { BilibiliCookiePolicy.allowed(it) } ?: invalid()
        return BilibiliQrSession(authCode, url.toString())
    }

    suspend fun poll(session: BilibiliQrSession): BilibiliQrResult {
        val root = send(signed("/x/passport-tv-login/qrcode/poll", mapOf("auth_code" to session.authCode, "local_id" to "0")))
        return when (root.optInt("code", Int.MIN_VALUE)) {
            86101, 86039 -> BilibiliQrResult.Waiting
            86090 -> BilibiliQrResult.Scanned
            86038 -> BilibiliQrResult.Expired
            0 -> {
                val rows = root.optJSONObject("data")?.optJSONObject("cookie_info")?.optJSONArray("cookies") ?: invalid()
                val cookies = buildMap {
                    for (index in 0 until rows.length()) rows.optJSONObject(index)?.let {
                        put(it.optString("name"), it.optString("value"))
                    }
                }
                if (cookies["SESSDATA"].isNullOrEmpty() || cookies["DedeUserID"].isNullOrEmpty()) invalid()
                val cookie = BilibiliCookiePolicy.header(cookies) ?: invalid()
                val nav = send(baseRequest("https://api.bilibili.com/x/web-interface/nav").header("Cookie", cookie).build())
                checkCode(nav)
                val data = nav.optJSONObject("data") ?: invalid()
                val mid = data.optLong("mid").takeIf { it > 0 } ?: invalid()
                val name = data.optString("uname").takeIf(String::isNotBlank) ?: invalid()
                if (!data.optBoolean("isLogin") || mid.toString() != cookies["DedeUserID"]) invalid()
                BilibiliQrResult.Authenticated(BilibiliAccount(mid, name,
                    data.optString("face").takeIf { it.toHttpUrlOrNull()?.isHttps == true }, cookies))
            }
            else -> { checkCode(root); invalid() }
        }
    }

    private fun signed(path: String, values: Map<String, String>): Request {
        val params = (values + mapOf("appkey" to "dfca71928277209b", "ts" to (System.currentTimeMillis() / 1000).toString())).toSortedMap()
        val query = params.entries.joinToString("&") { "${encode(it.key)}=${encode(it.value)}" }
        val sign = MessageDigest.getInstance("MD5").digest((query + "b5475a8825547a4fc26c7d518eaaa02e").toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val url = "https://passport.bilibili.com$path".toHttpUrl().newBuilder()
        params.forEach { (name, value) -> url.addQueryParameter(name, value) }
        url.addQueryParameter("sign", sign)
        return baseRequest(url.build().toString()).post(ByteArray(0).toRequestBody()).build()
    }

    private suspend fun send(request: Request): JSONObject {
        val response = transport.send(request)
        if (response.status !in 200..299) throw IOException("B 站登录请求失败（HTTP ${response.status}）。")
        return response.json
    }
    private fun baseRequest(url: String) = Request.Builder().url(url)
        .header("User-Agent", "Mozilla/5.0 BiliDroid/8.43.0 (bbcallen@gmail.com) os/android mobi_app/android_hd")
        .header("Referer", "https://www.bilibili.com/").header("Accept", "application/json, text/plain, */*")
    private fun checkCode(root: JSONObject) {
        if (root.optInt("code", Int.MIN_VALUE) != 0) throw IOException("B 站登录失败（错误 ${root.optInt("code", -1)}），请重试。")
    }
    private fun invalid(): Nothing = throw IOException("B 站返回的登录数据无效，请重新获取二维码。")
    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20").replace("%7E", "~")
}
