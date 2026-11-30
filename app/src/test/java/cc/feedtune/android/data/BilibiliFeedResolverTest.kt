package cc.feedtune.android.data

import cc.feedtune.android.network.PlatformRequestBlockedException
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class BilibiliFeedResolverTest {
    @Test fun historyPagesDoNotWaitForOptionalPerVideoDescriptionRequests() = runBlocking {
        val requests = mutableListOf<String>()
        val rows = archiveRows(1, 1).apply { getJSONObject(0).remove("desc") }
        val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
            requests += url
            check(url.contains("/archive/cursor")) { "History must not fetch optional profile or video details" }
            response(url, JSONObject().put("item", rows).put("has_next", false))
        })
        val result = resolver.loadMore("https://space.bilibili.com/123456", "bili:restart", emptySet())!!
        assertEquals(1, result.episodes.size)
        assertEquals(1, requests.size)
        assertEquals("", result.episodes.single().description)
        assertEquals(null, result.nextPage)
    }

    @Test fun missingHistoryCanBeRecoveredLocallyOnlyForSupportedListRoutes() {
        for (source in listOf(
            "https://space.bilibili.com/123456", "https://space.bilibili.com/123456/upload/video",
            "https://space.bilibili.com/123456/lists/789?type=series",
            "https://space.bilibili.com/123456/lists/789?type=season",
            "https://space.bilibili.com/123456/favlist?fid=789",
            "https://www.bilibili.com/medialist/detail/ml789?type=1",
        )) assertEquals(source, "bili:restart", BilibiliFeedResolver.historyStart(source))
        for (source in listOf(
            "https://www.bilibili.com/video/BV1xx411c7mD", "https://publisher.example/feed.xml",
            "https://www.bilibili.com/", "https://b23.tv/unknown", "not-a-url",
        )) assertEquals(source, null, BilibiliFeedResolver.historyStart(source))
    }

    @Test fun channelFetchesMissingFullShowNotesAndFeedsTheChapterParser() = runBlocking {
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
            requests += url
            response(url, when {
                url.contains("archive/cursor") -> JSONObject().put("item", archiveRows(1, 2).also {
                    it.getJSONObject(0).remove("desc")
                }).put("has_next", false)
                url.contains("web-interface/view") -> JSONObject().put("bvid", "BV0000000001")
                    .put("desc", "<p>完整节目简介</p><p>00:00 开场<br/>00:30 主题</p>")
                else -> JSONObject().put("card", JSONObject().put("name", "UP 主").put("face", "https://i0.hdslb.com/face.jpg"))
                    .put("archive_count", 2)
            })
        })
        val feed = resolver.resolve("https://space.bilibili.com/123456", null)
        assertTrue(feed.episodes.first().description.contains("完整节目简介"))
        assertEquals(listOf("开场", "主题"), cc.feedtune.android.text.DescriptionChapterParser
            .parse(feed.episodes.first().description, 60_000).map { it.title })
        assertEquals("视频简介 2", feed.episodes.last().description)
        assertEquals(1, requests.count { it.contains("web-interface/view") })
    }

    @Test fun failedDescriptionLookupStopsFurtherBatchesButKeepsPlayableChannel() = runBlocking {
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
            requests += url
            if (url.contains("web-interface/view")) throw java.io.IOException("offline")
            response(url, if (url.contains("archive/cursor")) JSONObject().put("item", archiveRows(1, 5).also {
                for (index in 0 until it.length()) it.getJSONObject(index).remove("desc")
            }).put("has_next", false)
            else JSONObject().put("card", JSONObject().put("name", "UP 主").put("face", "https://i0.hdslb.com/face.jpg"))
                .put("archive_count", 5))
        })
        val feed = resolver.resolve("https://space.bilibili.com/123456", null)
        assertEquals(5, feed.episodes.size)
        assertTrue(feed.episodes.all { it.description.isEmpty() })
        assertEquals(1, requests.count { it.contains("web-interface/view") })
    }

    @Test fun restrictedAppChannelListDoesNotFallBackToWebOrWbi() = runBlocking {
        for ((status, code) in listOf(429 to 0, 412 to 0, 200 to -352, 200 to -412, 200 to -799, 200 to -509)) {
            val requests = mutableListOf<String>()
            val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
                requests += url.toHttpUrl().encodedPath
                restrictedResponse(url, status, code)
            })

            val failure = runCatching { resolver.resolve("https://space.bilibili.com/123456", null) }.exceptionOrNull()

            assertEquals("HTTP $status / code $code must stop at the app list",
                listOf("/x/v2/space/archive/cursor"), requests)
            assertTrue("HTTP $status / code $code must remain a restriction", failure is PlatformRequestBlockedException)
        }
    }

    @Test fun restrictedWebChannelListDoesNotFallBackToWbi() = runBlocking {
        for ((status, code) in listOf(429 to 0, 412 to 0, 200 to -352, 200 to -412, 200 to -799, 200 to -509)) {
            val requests = mutableListOf<String>()
            val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
                val path = url.toHttpUrl().encodedPath
                requests += path
                if (path == "/x/v2/space/archive/cursor") throw java.io.IOException("app API unavailable")
                restrictedResponse(url, status, code)
            })

            val failure = runCatching { resolver.resolve("https://space.bilibili.com/123456", null) }.exceptionOrNull()

            assertEquals("HTTP $status / code $code must stop before WBI nav or list requests",
                listOf("/x/v2/space/archive/cursor", "/x/space/arc/search"), requests)
            assertTrue("HTTP $status / code $code must remain a restriction", failure is PlatformRequestBlockedException)
        }
    }

    @Test fun restrictedAppProfileKeepsFetchedChannelWithoutWebProfileFallback() = runBlocking {
        for ((status, code) in listOf(429 to 0, 412 to 0, 200 to -352, 200 to -412, 200 to -799, 200 to -509)) {
            val requests = mutableListOf<String>()
            val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
                val path = url.toHttpUrl().encodedPath
                requests += path
                if (path == "/x/v2/space/archive/cursor") response(url, JSONObject()
                    .put("item", archiveRows(1, 2)).put("has_next", false).put("archive_count", 42))
                else restrictedResponse(url, status, code)
            })

            val feed = resolver.resolve("https://space.bilibili.com/123456", "原有名称")

            assertEquals("HTTP $status / code $code must not trigger a web profile request",
                listOf("/x/v2/space/archive/cursor", "/x/v2/space"), requests)
            assertEquals(listOf("BV0000000001:2001", "BV0000000002:2002"), feed.episodes.map { it.guid })
            assertEquals(listOf("视频简介 1", "视频简介 2"), feed.episodes.map { it.description })
            assertEquals("https://www.bilibili.com/video/BV0000000001?cid=2001", feed.episodes.first().audioUrl)
            assertEquals(42, feed.sourceEpisodeCount)
            assertEquals("原有名称", feed.title)
            assertNull(feed.artworkUrl)
        }
    }

    @Test fun restrictedMetadataRepairDoesNotFallBackToWebProfile() = runBlocking {
        for ((status, code) in listOf(429 to 0, 412 to 0, 200 to -352, 200 to -412, 200 to -799, 200 to -509)) {
            val requests = mutableListOf<String>()
            val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
                requests += url.toHttpUrl().encodedPath
                restrictedResponse(url, status, code)
            })

            assertNull(resolver.channelMetadata("https://space.bilibili.com/123456"))
            assertEquals("HTTP $status / code $code must stop metadata repair at the app profile",
                listOf("/x/v2/space"), requests)
        }
    }

    @Test fun restrictedWebProfileSupplementKeepsAppMetadataAndFetchedEpisodes() = runBlocking {
        for ((status, code) in listOf(429 to 0, 412 to 0, 200 to -352, 200 to -412, 200 to -799, 200 to -509)) {
            val requests = mutableListOf<String>()
            val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
                val path = url.toHttpUrl().encodedPath
                requests += path
                when (path) {
                    "/x/v2/space/archive/cursor" -> response(url, JSONObject()
                        .put("item", archiveRows(1, 2)).put("has_next", false).put("archive_count", 42))
                    "/x/v2/space" -> response(url, JSONObject().put("card", JSONObject()
                        .put("name", "UP 主").put("face", "https://i0.hdslb.com/app-avatar.jpg")))
                    else -> restrictedResponse(url, status, code)
                }
            })

            val feed = resolver.resolve("https://space.bilibili.com/123456", null)

            assertEquals("HTTP $status / code $code must not retry the web profile supplement",
                listOf("/x/v2/space/archive/cursor", "/x/v2/space", "/x/web-interface/card"), requests)
            assertEquals(listOf("BV0000000001:2001", "BV0000000002:2002"), feed.episodes.map { it.guid })
            assertEquals("UP 主", feed.title)
            assertEquals("https://i0.hdslb.com/app-avatar.jpg", feed.artworkUrl)
            assertEquals(42, feed.sourceEpisodeCount)
        }
    }

    @Test fun channelKeepsPartiallyConsumedRemotePageAndLoadsRemainderWithoutDuplicates() = runBlocking {
        val requests = mutableListOf<String>()
        val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
            requests += url
            if (!url.contains("archive/cursor")) return@PlatformHttpTransport response(url,
                JSONObject().put("card", JSONObject().put("name", "UP 主").put("face", "https://i0.hdslb.com/avatar.jpg")))
            val query = url.toHttpUrl()
            val start = when {
                query.queryParameter("next") == null -> 1
                query.queryParameter("next") == "after-1" -> 21
                else -> 41
            }
            PlatformHttpResponse(200, url, JSONObject().put("code", 0).put("data", JSONObject()
                .put("item", archiveRows(start, 20)).put("has_next", start < 41).put("next_cursor", "after-$start"))
                .toString().toByteArray())
        })

        val first = resolver.resolve("https://space.bilibili.com/1479442448", "陈鲁豫-慢谈")
        val next = resolver.loadMore("https://space.bilibili.com/1479442448", first.nextPage!!,
            first.episodes.mapTo(mutableSetOf()) { it.guid })!!

        assertEquals(30, first.episodes.size)
        assertFalse(first.isCompleteSnapshot)
        assertFalse(next.isCompleteSnapshot)
        assertEquals("BV0000000030:2030", first.episodes.last().guid)
        assertEquals(10, next.episodes.size)
        assertEquals("BV0000000031:2031", next.episodes.first().guid)
        assertTrue(next.episodes.none { it.guid in first.episodes.map { old -> old.guid } })
        assertNotNull(next.nextPage)
        assertEquals("after-1", requests.last().toHttpUrl().queryParameter("next"))
    }

    @Test fun opmlTitleAndRefreshStillUseOwnerAvatarWhileEpisodesKeepThumbnails() = runBlocking {
        val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
            response(url, if (url.contains("archive/cursor")) JSONObject()
                .put("item", archiveRows(1, 1)).put("has_next", false)
            else JSONObject().put("card", JSONObject().put("name", "UP 主本名")
                .put("face", "https://i0.hdslb.com/bfs/face/avatar.jpg")))
        })
        val imported = resolver.resolve("https://space.bilibili.com/123456", "我的频道名称")
        val refreshed = resolver.resolve("https://space.bilibili.com/123456", imported.title)
        assertEquals("我的频道名称", refreshed.title)
        assertEquals("UP 主本名", refreshed.author)
        assertEquals("https://i0.hdslb.com/bfs/face/avatar.jpg", refreshed.artworkUrl)
        assertEquals("https://i0.hdslb.com/bfs/archive/video-1.jpg", refreshed.episodes.single().artworkUrl)
    }

    @Test fun missingAppAvatarFallsBackToWebProfileAndRepairDoesNotFetchEpisodes() = runBlocking {
        val requested = mutableListOf<String>()
        val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
            requested += url
            response(url, if (url.contains("web-interface/card")) JSONObject().put("card", JSONObject()
                .put("face", "https://i0.hdslb.com/web-avatar.jpg")) else JSONObject())
        })
        assertEquals("https://i0.hdslb.com/web-avatar.jpg", resolver.channelArtwork("https://space.bilibili.com/123456"))
        assertEquals(2, requested.size)
        assertTrue(requested.none { it.contains("archive/cursor") })
        assertNull(resolver.channelArtwork("https://space.bilibili.com/123456/favlist?fid=55"))
        assertEquals(2, requested.size)
    }

    @Test fun unavailableProfileNeverFallsBackToLatestVideoCover() = runBlocking {
        val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
            if (!url.contains("archive/cursor")) throw java.io.IOException("profile unavailable")
            response(url, JSONObject().put("item", archiveRows(1, 1)).put("has_next", false))
        })
        val feed = resolver.resolve("https://space.bilibili.com/123456", "原有名称")
        assertNull(feed.artworkUrl)
        assertEquals("原有名称", feed.title)
        assertEquals("https://i0.hdslb.com/bfs/archive/video-1.jpg", feed.episodes.single().artworkUrl)
    }

    @Test fun avatarOnlyAppProfileSupplementsActualTotalFromWebCard() = runBlocking {
        val requests = mutableListOf<String>()
        val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
            requests += url
            response(url, when {
                url.contains("archive/cursor") -> JSONObject().put("item", archiveRows(
                    if (url.toHttpUrl().queryParameter("next") == null) 1 else 21, 20))
                    .put("has_next", true).put("next_cursor", "older")
                url.contains("web-interface/card") -> JSONObject().put("archive_count", 167)
                    .put("card", JSONObject().put("face", "https://i0.hdslb.com/web-avatar.jpg"))
                else -> JSONObject().put("card", JSONObject().put("name", "UP 主")
                    .put("face", "https://i0.hdslb.com/app-avatar.jpg"))
            })
        })
        val feed = resolver.resolve("https://space.bilibili.com/123456", null)
        assertEquals(30, feed.episodes.size)
        assertEquals(167, feed.sourceEpisodeCount)
        assertEquals("https://i0.hdslb.com/app-avatar.jpg", feed.artworkUrl)
        assertTrue(requests.any { it.contains("web-interface/card") })
    }

    @Test fun metadataReadsBothProfileCountFormatsWithoutFetchingArchives() = runBlocking {
        for (webFallback in listOf(false, true)) {
            val requests = mutableListOf<String>()
            val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
                requests += url
                if (webFallback && url.contains("x/v2/space?")) throw java.io.IOException("unavailable")
                response(url, JSONObject().put("card", JSONObject().put("face", "https://i0.hdslb.com/avatar.jpg"))
                    .apply { if (webFallback) put("archive_count", 142) else put("archive", JSONObject().put("count", 142)) })
            })
            assertEquals(ChannelMetadata("https://i0.hdslb.com/avatar.jpg", 142),
                resolver.channelMetadata("https://space.bilibili.com/123456"))
            assertTrue(requests.none { it.contains("archive/cursor") })
        }
    }

    @Test fun unavailableSupplementPreservesAppAvatarAndUnknownCount() = runBlocking {
        val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
            if (url.contains("web-interface/card")) throw java.io.IOException("offline")
            response(url, JSONObject().put("card", JSONObject().put("face", "https://i0.hdslb.com/avatar.jpg")))
        })
        assertEquals(ChannelMetadata("https://i0.hdslb.com/avatar.jpg"),
            resolver.channelMetadata("https://space.bilibili.com/123456"))
    }

    @Test fun resolvesVideoCollectionFavoriteAndShortLinkRoutes() = runBlocking {
        val requested = mutableListOf<String>()
        val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
            requested += url
            when {
                url.startsWith("https://b23.tv/") -> PlatformHttpResponse(200,
                    "https://space.bilibili.com/123456", ByteArray(0))
                url.contains("x/web-interface/view") -> PlatformHttpResponse(200, url,
                    JSONObject().put("code", 0).put("data", JSONObject().put("title", "多分P")
                        .put("owner", JSONObject().put("name", "作者"))
                        .put("pages", JSONArray().put(JSONObject().put("cid", 11).put("page", 1).put("part", "上")
                            .put("duration", 60)).put(JSONObject().put("cid", 12).put("page", 2).put("part", "下")
                            .put("duration", 90)))).toString().toByteArray())
                url.contains("x/v3/fav/resource/list") -> PlatformHttpResponse(200, url,
                    JSONObject().put("code", 0).put("data", JSONObject().put("info", JSONObject()
                        .put("title", "收藏夹").put("cover", "https://i0.hdslb.com/favorite.jpg").put("media_count", 1))
                        .put("has_more", false).put("medias", JSONArray().put(JSONObject()
                            .put("bvid", "BV1xx411c7mD").put("page", 1).put("title", "收藏视频")
                            .put("ugc", JSONObject().put("first_cid", 7788))))).toString().toByteArray())
                url.contains("x/v2/space/archive/cursor") -> PlatformHttpResponse(200, url,
                    JSONObject().put("code", 0).put("data", JSONObject().put("item", archiveRows(1, 1))
                        .put("has_next", false)).toString().toByteArray())
                url.contains("x/v2/space?") -> PlatformHttpResponse(200, url,
                    JSONObject().put("code", 0).put("data", JSONObject().put("card", JSONObject()
                        .put("name", "短链作者").put("face", "https://i0.hdslb.com/face.jpg"))
                        .put("archive", JSONObject().put("count", 42))).toString().toByteArray())
                else -> error("Unexpected Bilibili request: ${url.substringBefore('?')}")
            }
        })

        val video = resolver.resolve("https://www.bilibili.com/video/BV1xx411c7mD", null)
        val favorite = resolver.resolve("https://www.bilibili.com/medialist/detail/ml123456?type=1", null)
        val channel = resolver.resolve("https://b23.tv/abc", null)

        assertEquals(listOf("BV1xx411c7mD:11", "BV1xx411c7mD:12"), video.episodes.map { it.guid })
        assertEquals("https://www.bilibili.com/video/BV1xx411c7mD?p=2&cid=12", video.episodes.last().audioUrl)
        assertEquals("BV1xx411c7mD:7788", favorite.episodes.single().guid)
        assertEquals("https://i0.hdslb.com/favorite.jpg", favorite.artworkUrl)
        assertTrue(video.isCompleteSnapshot)
        assertTrue(favorite.isCompleteSnapshot)
        assertEquals("短链作者", channel.title)
        assertEquals(42, channel.sourceEpisodeCount)
        assertFalse(channel.isCompleteSnapshot)
        assertTrue(requested.any { it.contains("media_id=123456") })
        assertFalse(requested.any { it.startsWith("https://example.com") })
    }

    @Test fun chargeMarkerSurvivesEveryListRouteWithoutPerItemDetailRequests() = runBlocking {
        val routes = listOf(
            Triple("https://space.bilibili.com/123456", "/x/v2/space/archive/cursor", "item"),
            Triple("https://space.bilibili.com/123456/lists/789?type=series", "/x/series/archives", "archives"),
            Triple("https://space.bilibili.com/123456/lists/789?type=season", "/x/polymer/web-space/seasons_archives_list", "archives"),
            Triple("https://space.bilibili.com/123456/favlist?fid=789", "/x/v3/fav/resource/list", "medias"),
            Triple("https://www.bilibili.com/medialist/play/789", "/x/v1/medialist/resource/list", "media_list"),
        )
        for ((source, path, key) in routes) {
            val requests = mutableListOf<String>()
            val rows = archiveRows(1, 4).apply {
                getJSONObject(0).put("is_upower_exclusive", true)
                getJSONObject(1).put("rights", JSONObject().put("is_upower_exclusive", false).put("elec", 1))
                getJSONObject(2).put("badges", JSONArray().put(JSONObject().put("text", "充电专属")))
                getJSONObject(3).put("rights", JSONObject().put("elec", 1))
            }
            val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
                requests += url.toHttpUrl().encodedPath
                check(requests.last() == path) { "Pagination must only fetch its list route" }
                response(url, JSONObject().put(key, rows).put("has_next", false).put("has_more", false))
            })
            val feed = resolver.loadMore(source, "bili:restart", emptySet())!!
            assertEquals(source, listOf(true, false, true, null), feed.episodes.map { it.bilibiliChargeExclusive })
            assertEquals(listOf(path), requests)
        }
    }

    @Test fun webAndWbiChannelFallbacksRetainExclusiveFlagsWithoutEnrichmentOnHistory() = runBlocking {
        for (wbi in listOf(false, true)) {
            val requests = mutableListOf<String>()
            val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
                val path = url.toHttpUrl().encodedPath
                requests += path
                when (path) {
                    "/x/v2/space/archive/cursor" -> throw java.io.IOException("app unavailable")
                    "/x/space/arc/search" -> {
                        if (wbi) throw java.io.IOException("web unavailable")
                        response(url, JSONObject().put("list", JSONObject().put("vlist", archiveRows(1, 1)
                            .apply { getJSONObject(0).put("is_upower_exclusive", true) }))
                            .put("page", JSONObject().put("count", 1)))
                    }
                    "/x/web-interface/nav" -> response(url, JSONObject().put("wbi_img", JSONObject()
                        .put("img_url", "https://i0.hdslb.com/0123456789abcdef0123456789abcdef.png")
                        .put("sub_url", "https://i0.hdslb.com/fedcba9876543210fedcba9876543210.png")))
                    "/x/space/wbi/arc/search" -> response(url, JSONObject().put("list", JSONObject().put("vlist", archiveRows(1, 1)
                        .apply { getJSONObject(0).put("rights", JSONObject().put("is_upower_exclusive", true)) }))
                        .put("page", JSONObject().put("count", 1)))
                    else -> error("No profile or details expected")
                }
            })
            assertEquals(true, resolver.loadMore("https://space.bilibili.com/123456", "bili:restart", emptySet())!!
                .episodes.single().bilibiliChargeExclusive)
            assertEquals(if (wbi) 4 else 2, requests.size)
            assertTrue(requests.none { it == "/x/web-interface/view" })
        }
    }

    @Test fun explicitBooleanFormatsPreserveBothTrueAndFalseAndRejectUnknownValues() = runBlocking {
        val values = listOf<Any>(true, 1, "1", "true", false, 0, "0", "false", 2, -1, 0.5, "yes", JSONObject.NULL)
        val rows = archiveRows(1, values.size).apply {
            values.forEachIndexed { index, value ->
                getJSONObject(index).put("is_upower_exclusive", value)
            }
        }
        val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
            response(url, JSONObject().put("item", rows).put("has_next", false))
        })
        assertEquals(listOf(true, true, true, true, false, false, false, false, null, null, null, null, null),
            resolver.loadMore("https://space.bilibili.com/123456", "bili:restart", emptySet())!!.episodes.map { it.bilibiliChargeExclusive })
    }

    @Test fun ordinaryChargingSupportPaidFlagsAndTextNeverImplyChargeExclusive() = runBlocking {
        val markers = listOf(
            JSONObject().put("rights", JSONObject().put("elec", 1).put("ugc_pay", 1).put("pay", 1)),
            JSONObject().put("is_upower_play", true).put("is_upower_preview", true),
            JSONObject().put("is_charging_arc", true).put("elec_arc_type", 1).put("is_chargeable_season", true),
            JSONObject().put("charge", true).put("charging", true).put("exclusive", true).put("is_ugcpay", true),
            JSONObject().put("badges", JSONArray().put(JSONObject().put("text", "已充电"))),
            JSONObject().put("badges", JSONArray().put(JSONObject().put("text", "支持充电"))),
            JSONObject().put("badges", JSONArray().put(JSONObject().put("text", "非充电专属"))),
            JSONObject().put("title", "充电专属功能介绍").put("desc", "普通视频聊聊充电专属"),
            JSONObject().put("badges", JSONArray()), JSONObject(),
        )
        val rows = archiveRows(1, markers.size).apply {
            markers.forEachIndexed { index, marker -> marker.keys().forEach { key -> getJSONObject(index).put(key, marker.get(key)) } }
        }
        val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
            response(url, JSONObject().put("item", rows).put("has_next", false))
        })
        assertTrue(resolver.loadMore("https://space.bilibili.com/123456", "bili:restart", emptySet())!!.episodes
            .all { it.bilibiliChargeExclusive == null })
    }

    @Test fun explicitTopLevelFlagPrecedesRightsAndBadgesAndRightsPrecedesBadges() = runBlocking {
        val rows = archiveRows(1, 3).apply {
            getJSONObject(0).put("is_upower_exclusive", false)
                .put("rights", JSONObject().put("is_upower_exclusive", true))
                .put("badges", JSONArray().put(JSONObject().put("text", "充电专属")))
            getJSONObject(1).put("rights", JSONObject().put("is_upower_exclusive", false))
                .put("badges", JSONArray().put(JSONObject().put("text", "充电专属")))
            getJSONObject(2).put("is_upower_exclusive", "unknown")
                .put("rights", JSONObject().put("is_upower_exclusive", true))
        }
        val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
            response(url, JSONObject().put("item", rows).put("has_next", false))
        })
        assertEquals(listOf(false, false, true), resolver.loadMore("https://space.bilibili.com/123456", "bili:restart", emptySet())!!
            .episodes.map { it.bilibiliChargeExclusive })
    }

    @Test fun videoPartsAllInheritDetailExclusiveStateUsingOneDetailRequest() = runBlocking {
        for (state in listOf(true, false, null)) {
            var requests = 0
            val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
                requests++
                check(url.toHttpUrl().encodedPath == "/x/web-interface/view")
                response(url, JSONObject().put("title", "视频").put("is_upower_exclusive", state ?: JSONObject.NULL)
                    .put("pages", JSONArray().put(JSONObject().put("cid", 11).put("page", 1).put("part", "上"))
                        .put(JSONObject().put("cid", 12).put("page", 2).put("part", "下"))))
            })
            val feed = resolver.resolve("https://www.bilibili.com/video/BV1xx411c7mD", null)
            assertEquals(listOf(state, state), feed.episodes.map { it.bilibiliChargeExclusive })
            assertEquals(listOf("BV1xx411c7mD:11", "BV1xx411c7mD:12"), feed.episodes.map { it.guid })
            assertEquals(1, requests)
        }
    }

    @Test fun existingDescriptionLookupsAlsoSupplementStateWithoutAddingRequests() = runBlocking {
        var details = 0
        val rows = archiveRows(1, 4).apply {
            for (index in 0..2) getJSONObject(index).remove("desc")
            getJSONObject(0).put("is_upower_exclusive", true)
            getJSONObject(1).put("is_upower_exclusive", true)
        }
        val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
            response(url, when (url.toHttpUrl().encodedPath) {
                "/x/v2/space/archive/cursor" -> JSONObject().put("item", rows).put("has_next", false)
                "/x/v2/space" -> JSONObject().put("card", JSONObject().put("name", "UP").put("face", "https://i0.hdslb.com/face.jpg"))
                    .put("archive_count", 4)
                "/x/web-interface/view" -> {
                    details++
                    val bvid = url.toHttpUrl().queryParameter("bvid")!!
                    JSONObject().put("bvid", bvid).apply {
                        if (bvid.endsWith("1")) put("is_upower_exclusive", false) // Even blank desc must carry state.
                        if (bvid.endsWith("2")) put("desc", "补充简介") // Missing state must retain the list's true.
                        if (bvid.endsWith("3")) put("rights", JSONObject().put("is_upower_exclusive", true))
                    }
                }
                else -> error("Unexpected request")
            })
        })
        val feed = resolver.resolve("https://space.bilibili.com/123456", null)
        assertEquals(listOf(false, true, true, null), feed.episodes.map { it.bilibiliChargeExclusive })
        assertEquals("", feed.episodes.first().description)
        assertEquals("补充简介", feed.episodes[1].description)
        assertEquals("视频简介 4", feed.episodes.last().description)
        assertEquals(3, details) // Only the same three blank-description entries as before.
    }

    @Test fun mismatchedDetailCannotSupplementChargeStateOrDescription() = runBlocking {
        val resolver = BilibiliFeedResolver(PlatformHttpTransport { url, _ ->
            response(url, when (url.toHttpUrl().encodedPath) {
                "/x/v2/space/archive/cursor" -> JSONObject().put("item", archiveRows(1, 1)
                    .apply { getJSONObject(0).remove("desc") }).put("has_next", false)
                "/x/v2/space" -> JSONObject().put("card", JSONObject().put("face", "https://i0.hdslb.com/face.jpg"))
                    .put("archive_count", 1)
                "/x/web-interface/view" -> JSONObject().put("bvid", "BV0000000002").put("desc", "其他视频")
                    .put("is_upower_exclusive", true)
                else -> error("Unexpected request")
            })
        })
        val episode = resolver.resolve("https://space.bilibili.com/123456", null).episodes.single()
        assertNull(episode.bilibiliChargeExclusive)
        assertEquals("", episode.description)
    }

    /** Explicit opt-in only. Uses the production transport and one history page, with no detail fan-out. */
    @Test fun livePublicChannelPreservesKnownExclusiveBadgeAndDoesNotMarkNormalSample() = runBlocking {
        assumeTrue(System.getenv("FEEDTUNE_LIVE_BILIBILI_CHARGE") == "true")
        val client = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build()
        try {
            val resolver = HttpPlatformFeedResolver(client)
            val source = "https://space.bilibili.com/49246269"
            val feed = resolver.loadMore(source, "bili:restart", emptySet())!!
            val exclusive = feed.episodes.single { it.guid.substringBefore(':') == "BV1gcsB6WE9c" }
            val normal = feed.episodes.single { it.guid.substringBefore(':') == "BV1pe1WzTE6X" }
            assertEquals(true, exclusive.bilibiliChargeExclusive)
            assertTrue(normal.bilibiliChargeExclusive != true) // Absence in an App list is still unknown.
            for ((bvid, expected) in listOf("BV1gcsB6WE9c" to true, "BV1pe1WzTE6X" to false)) {
                val detail = resolver.resolve("https://www.bilibili.com/video/$bvid", null)!!
                assertTrue(detail.episodes.isNotEmpty())
                assertTrue(detail.episodes.all { it.bilibiliChargeExclusive == expected })
            }
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private fun response(url: String, data: JSONObject) = PlatformHttpResponse(200, url,
        JSONObject().put("code", 0).put("data", data).toString().toByteArray())

    private fun restrictedResponse(url: String, status: Int, code: Int) = PlatformHttpResponse(status, url,
        if (status == 200) JSONObject().put("code", code).put("message", "请求过于频繁").toString().toByteArray()
        else ByteArray(0))

    private fun archiveRows(start: Int, count: Int): JSONArray = JSONArray().apply {
        for (index in start until start + count) put(JSONObject().put("bvid", "BV" + index.toString().padStart(10, '0'))
            .put("param", (2000 + index).toString()).put("first_cid", 2000 + index)
            .put("title", "视频 $index").put("author", "UP 主").put("duration", "1:00")
            .put("desc", "视频简介 $index")
            .put("pic", "https://i0.hdslb.com/bfs/archive/video-$index.jpg"))
    }
}
