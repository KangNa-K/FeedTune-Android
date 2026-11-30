package cc.feedtune.android.data

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URLDecoder
import java.security.MessageDigest

/** RSS identity matches iOS SyncIdentity/SharedEpisodeIdentity; request URLs retain signed queries. */
object FeedIdentity {
    fun canonicalSource(url: String): String = checkedUrl(url).newBuilder().fragment(null).build().toString()

    /** Platform pages may use the fragment as their actual route (notably NetEase). */
    fun canonicalSubscriptionSource(url: String): String {
        val checked = checkedUrl(url)
        val route = neteaseRoute(url)
        return if (route == null) checked.newBuilder().fragment(null).build().toString()
        else "https://music.163.com/#/${route.path}?id=${route.id}"
    }

    fun feedId(sourceUrl: String): String {
        val url = checkedUrl(sourceUrl)
        neteaseRoute(sourceUrl)?.let { return "netease:${it.path}:${it.id}" }
        val path = decode(url.encodedPath)
        // iOS uses the local RSS route as identity, independent of host and rotating token.
        LOCAL_ROUTE.matchEntire(path.lowercase())?.let { return "/api/feed/${it.groupValues[1]}.xml" }
        val scheme = if ((url.host == "ximalaya.com" || url.host.endsWith(".ximalaya.com")) && url.scheme == "http") {
            "https"
        } else url.scheme
        val normalizedPath = if (path.isEmpty() || path.all { it == '/' }) "/" else "/" + path.trim('/')
        val host = if (url.host.contains(':')) "[${url.host}]" else url.host
        val port = if (url.port == HttpUrl.defaultPort(url.scheme)) "" else ":${url.port}"
        val query = url.encodedQuery?.let { "?" + sortedQuery(it) }.orEmpty()
        return "$scheme://$host$port${encode(normalizedPath, PATH_ALLOWED)}$query"
    }

    fun episodeId(feedId: String, guid: String): String {
        require(feedId.isNotBlank() && guid.isNotBlank())
        return digest("$feedId\n${guid.trim()}")
    }

    internal fun checkedUrl(value: String): HttpUrl {
        val raw = value.trim()
        require(raw.none { it.isISOControl() } && '\\' !in raw && HTTP_SCHEME.containsMatchIn(raw)) {
            "请输入有效的 HTTP 或 HTTPS 订阅地址"
        }
        val url = requireNotNull(raw.toHttpUrlOrNull()) { "请输入有效的 HTTP 或 HTTPS 订阅地址" }
        val authority = raw.substringAfter("://").takeWhile { it !in "/?#" }
        require(url.username.isEmpty() && url.password.isEmpty() && '@' !in authority) {
            "订阅和资源地址不能包含用户名或密码"
        }
        return url
    }

    internal data class NeteaseRoute(val path: String, val id: String)

    internal fun neteaseRoute(value: String): NeteaseRoute? {
        val url = checkedUrl(value)
        if (!SubscriptionLinks.neteaseHost(url.host)) return null
        val fragment = url.encodedFragment?.replace("%2F", "/", ignoreCase = true)
        val route = (fragment?.substringBefore('?') ?: url.encodedPath).trim('/').removePrefix("m/").lowercase()
        val kind = when (route) {
            "djradio", "radio" -> "radio"
            "playlist" -> "playlist"
            else -> return null
        }
        val query = fragment?.substringAfter('?', "") ?: url.encodedQuery.orEmpty()
        val id = query.split('&').firstNotNullOfOrNull { item ->
            val key = item.substringBefore('=').let(::decode)
            val value = item.substringAfter('=', "").let(::decode)
            value.takeIf { key.equals("id", ignoreCase = true) }
        }?.takeIf { it.isNotEmpty() && it.all { char -> char in '0'..'9' } } ?: return null
        return NeteaseRoute(kind, id)
    }

    // Foundation URLComponents treats '+' literally and re-encodes decoded query items.
    private fun sortedQuery(query: String): String = if (query.isEmpty()) "" else query.split('&')
        .map { component ->
            val separator = component.indexOf('=')
            if (separator < 0) decode(component) to null
            else decode(component.substring(0, separator)) to decode(component.substring(separator + 1))
        }.sortedWith(compareBy<Pair<String, String?>> { it.first }.thenBy { it.second.orEmpty() })
        .joinToString("&") { (name, value) ->
            encode(name, QUERY_ALLOWED) + (value?.let { "=" + encode(it, QUERY_ALLOWED) } ?: "")
        }

    private fun decode(value: String): String = URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")

    private fun encode(value: String, allowed: String): String = buildString {
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val unsigned = byte.toInt() and 0xff
            val char = unsigned.toChar()
            if (char in allowed) append(char)
            else append('%').append(HEX[unsigned ushr 4]).append(HEX[unsigned and 15])
        }
    }

    private fun digest(value: String): String = buildString(64) {
        for (byte in MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))) {
            val unsigned = byte.toInt() and 0xff
            append(HEX[unsigned ushr 4].lowercaseChar()).append(HEX[unsigned and 15].lowercaseChar())
        }
    }

    private const val HEX = "0123456789ABCDEF"
    private const val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
    private const val PATH_ALLOWED = UNRESERVED + "!$&'()*+,;=:@/"
    private const val QUERY_ALLOWED = UNRESERVED + "!$'()*+,;:@/?"
    private val HTTP_SCHEME = Regex("^https?://", RegexOption.IGNORE_CASE)
    private val LOCAL_ROUTE = Regex("/(?:api|multi-user)/feed/([0-9]+)\\.xml")
}
