package cc.feedtune.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class FeedIdentityTest {
    @Test fun requestUrlRetainsSignedQueryButIdentitySortsQueryLikeIos() {
        val a = "HTTPS://Example.COM:443/feed.xml?token=b%2Fa&x=1#player"
        val b = "https://example.com/feed.xml?token=b%2Fa&x=1"
        assertEquals(b, FeedIdentity.canonicalSource(a))
        assertEquals(FeedIdentity.feedId(a), FeedIdentity.feedId(b))
        assertEquals("https://example.com/feed.xml?token=b/a&x=1", FeedIdentity.feedId(b))
        assertEquals(FeedIdentity.feedId(b), FeedIdentity.feedId("https://example.com/feed.xml?x=1&token=b%2Fa"))
    }

    @Test fun sameGuidIsIsolatedBySourceAndStableAcrossCalls() {
        val first = FeedIdentity.feedId("https://one.example/feed")
        val second = FeedIdentity.feedId("https://two.example/feed")
        assertNotEquals(FeedIdentity.episodeId(first, "guid-1"), FeedIdentity.episodeId(second, "guid-1"))
        assertEquals(FeedIdentity.episodeId(first, "guid-1"), FeedIdentity.episodeId(first, "guid-1"))
        assertEquals(FeedIdentity.episodeId(first, "guid-1"), FeedIdentity.episodeId(first, " \nguid-1\t"))
        assertNotEquals(FeedIdentity.episodeId("ab", "c"), FeedIdentity.episodeId("a", "bc"))
    }

    @Test fun rejectsNonHttpSourcesAndEmptyKeys() {
        assertThrows(IllegalArgumentException::class.java) { FeedIdentity.feedId("file:///tmp/feed.xml") }
        assertThrows(IllegalArgumentException::class.java) { FeedIdentity.episodeId("feed", " ") }
    }

    @Test fun iosFeedIdNormalizesPathQueryAndDefaultPortsAndKeepsHttpScheme() {
        assertEquals("http://example.com/show?a=1&a=2&z=3", FeedIdentity.feedId("HTTP://EXAMPLE.COM:80///show///?z=3&a=2&a=1#fragment"))
        assertEquals("https://example.com/", FeedIdentity.feedId("https://example.com"))
        assertNotEquals(FeedIdentity.feedId("http://example.com/feed"), FeedIdentity.feedId("https://example.com/feed"))
        assertEquals("https://example.com/feed?q=a+b", FeedIdentity.feedId("https://example.com/feed?q=a%2Bb"))
        assertEquals("https://example.com/%E4%B8%AD%E6%96%87?q=%E7%94%B2%26%E4%B9%99", FeedIdentity.feedId("https://example.com/中文?q=甲%26乙"))
    }

    @Test fun localRssRouteIgnoresRotatingTokenAndMatchesIosRouteIdentity() {
        assertEquals("/api/feed/123.xml", FeedIdentity.feedId("https://old.example/multi-user/feed/123.xml?token=old"))
        assertEquals("/api/feed/123.xml", FeedIdentity.feedId("http://new.example/api/feed/123.xml?token=new"))
    }

    @Test fun neteaseFragmentRoutesKeepTheirIdsAndIgnoreUnrelatedShareParameters() {
        val first = "https://music.163.com/#/djradio?id=981473429"
        val second = "https://music.163.com/#/radio?app_version=9.6.25&id=981473429&dlt=0846"
        val playlist = "https://music.163.com/#/playlist?id=981473429"
        assertEquals("https://music.163.com/#/radio?id=981473429", FeedIdentity.canonicalSubscriptionSource(first))
        assertEquals("https://music.163.com/#/radio?id=981473429", FeedIdentity.canonicalSubscriptionSource(second))
        assertEquals("netease:radio:981473429", FeedIdentity.feedId(first))
        assertEquals(FeedIdentity.feedId(first), FeedIdentity.feedId(second))
        assertEquals("netease:playlist:981473429", FeedIdentity.feedId(playlist))
        assertNotEquals(FeedIdentity.feedId(first), FeedIdentity.feedId(playlist))
    }

    @Test fun refusesUserInfoIncludingEmptyUserInfoAndEncodedCredentials() {
        listOf(
            "https://user:password@example.com/feed", "https://user@example.com/feed",
            "https://:password@example.com/feed", "https://@example.com/feed",
            "https://u%73er:p%40ss@example.com/feed",
        ).forEach { url ->
            assertThrows(IllegalArgumentException::class.java) { FeedIdentity.canonicalSource(url) }
            assertThrows(IllegalArgumentException::class.java) { FeedIdentity.feedId(url) }
        }
    }

    @Test fun neteaseMobileAndDesktopShareRoutesUseOneStableIdentity() {
        listOf(
            "https://music.163.com/m/playlist?app_version=9.6.32&id=13964403714&userid=341026673",
            "https://m.music.163.com/playlist?id=13964403714",
            "https://music.163.com/playlist?id=13964403714",
            "https://music.163.com/?userid=341026673#/playlist?id=13964403714",
        ).forEach {
            assertEquals("netease:playlist:13964403714", FeedIdentity.feedId(it))
            assertEquals("https://music.163.com/#/playlist?id=13964403714", FeedIdentity.canonicalSubscriptionSource(it))
        }
    }

    @Test fun episodeIdsMatchFixedIosSha256VectorsWithNoPrefix() {
        assertEquals(
            "d7df71d26a42cb815d5199fe2b48d8418cc19b23bc7ec7050194d4b063effa11",
            FeedIdentity.episodeId("https://example.com/feed.xml", " \nguid-1\t"),
        )
        assertEquals(
            "ea37480077e93aae017d6a68cad3a49dd1685697a7b4b8c6ea36a632d43a9023",
            FeedIdentity.episodeId("/api/feed/123.xml", "中文 GUID"),
        )
    }
}
