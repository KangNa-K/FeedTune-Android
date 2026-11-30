package cc.feedtune.android.ui

import cc.feedtune.android.data.ApplePodcastResolver
import cc.feedtune.android.data.BilibiliFeedResolver
import cc.feedtune.android.data.FeedIdentity
import cc.feedtune.android.data.SubscriptionLinks
import cc.feedtune.android.data.XIAOYUZHOU_HOSTS

/** The same three source choices as iOS; library mode is independent of link source. */
internal enum class SubscriptionSource(val label: String, val placeholder: String, val hint: String) {
    BILIBILI("B 站", "https://space.bilibili.com/123456/favlist?fid=123456",
        "支持 B 站视频、UP 主、合集、系列和公开收藏夹链接，也可粘贴短链或分享文字。"),
    NETEASE("网易云音乐", "https://music.163.com/#/djradio?id=123456",
        "支持网易云音乐的公开电台和歌单链接，也可粘贴 163cn.tv 短链或分享文字。"),
    RSS("官方 RSS", "https://example.com/feed.xml",
        "支持 RSS、Apple Podcasts 和小宇宙节目或单集分享链接。"),
    ;

    fun validatedUrl(input: String): String? {
        val url = normalizedSubscriptionUrl(input) ?: return null
        val detected = detectedSubscriptionSource(url)
        return when (this) {
            BILIBILI -> url.takeIf { detected == BILIBILI }
            NETEASE -> url.takeIf { detected == NETEASE && (FeedIdentity.neteaseRoute(it) != null ||
                SubscriptionLinks.neteaseShortHost(FeedIdentity.checkedUrl(it).host)) }
            RSS -> url.takeIf { detected == null || detected == RSS }
        }
    }
}

internal fun detectedSubscriptionSource(input: String): SubscriptionSource? = runCatching {
    val host = FeedIdentity.checkedUrl(SubscriptionLinks.inputUrl(input) ?: return null).host
    when {
        BilibiliFeedResolver.supports(host) -> SubscriptionSource.BILIBILI
        SubscriptionLinks.neteaseHost(host) || SubscriptionLinks.neteaseShortHost(host) -> SubscriptionSource.NETEASE
        ApplePodcastResolver.supports(host) || host in XIAOYUZHOU_HOSTS -> SubscriptionSource.RSS
        else -> null
    }
}.getOrNull()

private fun normalizedSubscriptionUrl(input: String): String? = runCatching {
    val candidate = SubscriptionLinks.inputUrl(input) ?: return null
    val url = FeedIdentity.checkedUrl(candidate)
    // Desktop URLs use a fragment; mobile/share URLs may use the same route in the path.
    // Normalize both to the route understood by the existing NetEase parser, before validation.
    val normalized = if (SubscriptionLinks.neteaseHost(url.host)) {
        val desktopUrl = url.newBuilder().host("music.163.com").build().toString()
        val route = FeedIdentity.neteaseRoute(desktopUrl) ?: return null
        if (url.fragment != null) desktopUrl else {
            val path = url.pathSegments.lastOrNull { it.isNotEmpty() } ?: return null
            "https://music.163.com/#/$path?id=${route.id}"
        }
    } else candidate
    validatedFeedUrl(normalized)
}.getOrNull()
