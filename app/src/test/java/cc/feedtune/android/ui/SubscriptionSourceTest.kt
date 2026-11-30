package cc.feedtune.android.ui

import org.junit.Assert.*
import org.junit.Test

class SubscriptionSourceTest {
    @Test fun choicesMatchIosOrder() {
        assertEquals(listOf("B 站", "网易云音乐", "官方 RSS"), SubscriptionSource.entries.map { it.label })
    }

    @Test fun rssPreservesSignedQueryAndTrimsWhitespace() {
        val url = "https://example.com/feed.xml?token=abc%2Bdef&z=2&a=1"
        assertEquals(url, SubscriptionSource.RSS.validatedUrl("  $url  "))
    }

    @Test fun officialRssIncludesAppleAndBothXiaoyuzhouLinkKinds() {
        listOf("https://podcasts.apple.com/cn/podcast/show/id123456",
            "https://www.xiaoyuzhoufm.com/podcast/123456789012345678901234",
            "https://www.xiaoyuzhoufm.com/episode/123456789012345678901234").forEach { url ->
            assertEquals(SubscriptionSource.RSS, detectedSubscriptionSource(url))
            assertEquals(url, SubscriptionSource.RSS.validatedUrl(url))
        }
    }

    @Test fun bilibiliRecognizesVideoChannelFavoriteAndShortLinks() {
        listOf("https://www.bilibili.com/video/BV1xx411c7mD", "https://space.bilibili.com/123456",
            "https://space.bilibili.com/123456/favlist?fid=789", "https://b23.tv/abcdef").forEach { url ->
            assertEquals(SubscriptionSource.BILIBILI, detectedSubscriptionSource(url))
            assertEquals(url, SubscriptionSource.BILIBILI.validatedUrl(url))
        }
    }

    @Test fun neteaseFragmentsPassBothDialogAndControllerValidation() {
        listOf("djradio", "radio", "playlist").forEach { route ->
            val url = "https://music.163.com/#/$route?id=123456"
            assertEquals(url, SubscriptionSource.NETEASE.validatedUrl(url))
            assertEquals(url, validatedFeedUrl(url))
        }
    }

    @Test fun shortLinksAndCopiedShareTextSelectTheirPlatformAndSubmitOnlyTheUrl() {
        mapOf(
            "https://b23.tv/abcdef" to SubscriptionSource.BILIBILI,
            "https://bili2233.cn/abcdef" to SubscriptionSource.BILIBILI,
            "https://163cn.tv/bmdrwWkJ" to SubscriptionSource.NETEASE,
        ).forEach { (url, source) ->
            for (input in listOf(url, "$url。", "  $url\u00a0", "分享《真得听》：$url （来自 App）", "推荐链接「$url」。")) {
                assertEquals(input, source, detectedSubscriptionSource(input))
                assertEquals(input, url, source.validatedUrl(input))
                assertEquals(url, validatedFeedUrl(source.validatedUrl(input)!!))
                assertNull(SubscriptionSource.RSS.validatedUrl(input))
            }
        }
    }

    @Test fun neteaseMobileShareRouteSupportsTheActualShortLinkDestination() {
        val expected = "https://music.163.com/#/playlist?id=13964403714"
        for (host in listOf("music.163.com", "m.music.163.com", "y.music.163.com")) {
            assertEquals(expected, SubscriptionSource.NETEASE.validatedUrl(
                "https://$host/m/playlist?app_version=9.6.32&id=13964403714&userid=341026673"))
        }
        assertNull(SubscriptionSource.NETEASE.validatedUrl("https://163cn.tv.evil.example/bmdrwWkJ"))
        assertNull(SubscriptionSource.NETEASE.validatedUrl("https://user:password@163cn.tv/bmdrwWkJ"))
        assertNull(SubscriptionSource.NETEASE.validatedUrl("分享 https://163cn.tv/one https://163cn.tv/two"))
    }

    @Test fun neteasePathAndMobileLinksNormalizeToExistingParserRoute() {
        listOf("djradio", "radio", "playlist").forEach { route ->
            val expected = "https://music.163.com/#/$route?id=123456"
            listOf("https://music.163.com/$route?id=123456", "https://m.music.163.com/$route?id=123456",
                "https://m.music.163.com/#/$route?id=123456").forEach { input ->
                val normalized = SubscriptionSource.NETEASE.validatedUrl(input)
                assertEquals(expected, normalized)
                assertEquals(normalized, validatedFeedUrl(normalized!!))
            }
        }
    }

    @Test fun wrongSelectedSourceCannotFallThroughToRssParser() {
        val rss = "https://example.com/feed.xml"
        val bili = "https://space.bilibili.com/123456"
        val netease = "https://music.163.com/#/playlist?id=123456"
        assertNull(SubscriptionSource.BILIBILI.validatedUrl(rss))
        assertNull(SubscriptionSource.NETEASE.validatedUrl(rss))
        assertNull(SubscriptionSource.RSS.validatedUrl(bili))
        assertNull(SubscriptionSource.RSS.validatedUrl(netease))
        assertNull(SubscriptionSource.BILIBILI.validatedUrl(netease))
        assertNull(SubscriptionSource.NETEASE.validatedUrl(bili))
    }

    @Test fun malformedOrUnsupportedNeteaseRouteIsRejected() {
        listOf("https://music.163.com/", "https://music.163.com/#/song?id=123456",
            "https://music.163.com/#/playlist?id=nope", "https://music.163.com/djradio?id=12x",
            "https://music.163.com/#/playlist?id=１２３", "https://music.163.com/#/playlist?id=%EF%BC%91%EF%BC%92%EF%BC%93",
            "https://music.163.com/song?id=123456").forEach { assertNull(it, SubscriptionSource.NETEASE.validatedUrl(it)) }
    }

    @Test fun lookalikeHostsDoNotSelectPlatformParsers() {
        listOf("https://music.163.com.evil.example/#/playlist?id=123456",
            "https://bilibili.com.evil.example/123456", "https://notbilibili.com/123456").forEach {
            assertNull(detectedSubscriptionSource(it))
            assertNull(SubscriptionSource.BILIBILI.validatedUrl(it))
            assertNull(SubscriptionSource.NETEASE.validatedUrl(it))
        }
    }

    @Test fun invalidProtocolsCredentialsAndOrdinaryFragmentsStayRejected() {
        listOf("", "example.com/feed", "file:///tmp/feed.xml", "javascript:alert(1)",
            "https://user:secret@example.com/feed.xml", "https://example.com/feed.xml#section",
            "https://music.163.com/#/playlist?id=oops", "https://user:secret@music.163.com/playlist?id=123456").forEach { url ->
            SubscriptionSource.entries.forEach { assertNull("$it: $url", it.validatedUrl(url)) }
        }
    }
}
