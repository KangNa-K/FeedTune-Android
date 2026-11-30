package cc.feedtune.android.updates

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

internal const val MAX_UPDATE_SIZE = 250L * 1024 * 1024

data class UpdateManifest(
    val versionCode: Long,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val size: Long,
    val notes: String = "",
    val minSdk: Int = 26,
) {
    fun toJson(): String = JSONObject().apply {
        put("versionCode", versionCode); put("versionName", versionName)
        put("apkUrl", apkUrl); put("sha256", sha256); put("size", size)
        put("notes", notes); put("minSdk", minSdk)
    }.toString()

    companion object {
        fun parse(json: String): UpdateManifest {
            val value = JSONObject(json)
            fun integer(key: String): Long = value.get(key).toString().toLongOrNull()
                ?: throw IllegalArgumentException("更新信息中的 $key 必须为整数")
            return UpdateManifest(
                versionCode = integer("versionCode"), versionName = value.getString("versionName").trim(),
                apkUrl = secureUpdateUrl(value.getString("apkUrl")), sha256 = value.getString("sha256").lowercase(),
                size = integer("size"), notes = value.optString("notes").take(16000),
                minSdk = if (value.has("minSdk")) integer("minSdk").also { require(it in 26..Int.MAX_VALUE) }.toInt() else 26,
            ).also {
                require(it.versionCode > 0 && it.versionName.isNotBlank() && it.versionName.length <= 100) { "更新版本信息无效" }
                require(it.size in 1..MAX_UPDATE_SIZE) { "安装包大小无效" }
                require(it.sha256.matches(Regex("[a-f0-9]{64}"))) { "更新信息缺少有效的 SHA-256 校验值" }
            }
        }
    }
}

/** Sources can be hosted anywhere; transport and the installed signing certificate establish trust. */
internal fun secureUpdateUrl(raw: String): String {
    val url = raw.trim().toHttpUrlOrNull()
    require(url != null && url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.fragment == null) {
        "更新地址必须是无账号信息的 HTTPS 链接"
    }
    return url.toString()
}
