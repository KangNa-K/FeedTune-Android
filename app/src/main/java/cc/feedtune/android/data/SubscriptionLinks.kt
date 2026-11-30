package cc.feedtune.android.data

/** Share sheets often copy a title and punctuation along with the actual link. */
internal object SubscriptionLinks {
    fun inputUrl(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.startsWith("https://", true) || trimmed.startsWith("http://", true)) {
            if (trimmed.none(Char::isWhitespace)) {
                val host = runCatching { FeedIdentity.checkedUrl(trimmed).host }.getOrNull()
                return if (host != null && (neteaseHost(host) || neteaseShortHost(host) || BilibiliFeedResolver.supports(host))) {
                    trimmed.trimEnd { it in "，。；、）】》」』”" }
                } else trimmed
            }
        }
        val links = Regex("https?://[^\\s\\u00a0<>\"“”]+", RegexOption.IGNORE_CASE)
            .findAll(trimmed).map { it.value.trimEnd { char -> char in "，。；、）)]】》」』,.;!！\"'" } }.toList()
        return links.singleOrNull()
    }

    fun neteaseHost(host: String): Boolean = host in setOf("music.163.com", "m.music.163.com", "y.music.163.com")
    fun neteaseShortHost(host: String): Boolean = host == "163cn.tv"
}
