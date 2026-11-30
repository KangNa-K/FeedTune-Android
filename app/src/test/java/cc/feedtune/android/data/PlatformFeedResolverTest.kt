package cc.feedtune.android.data

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import cc.feedtune.android.text.DescriptionChapterParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class PlatformFeedResolverTest {
    @Test fun playlistLoadsAll142TracksInOriginalOrderWhenOnlyTenDetailsAreReturned() = runBlocking {
        val requests = mutableListOf<List<Long>>()
        val ids = (1L..142L).toList()
        fun song(id: Long) = JSONObject().put("id", id).put("name", "歌曲 $id")
        val resolver = resolver { url, _ ->
            val parsed = url.toHttpUrl()
            val root = if (parsed.encodedPath == "/api/v6/playlist/detail") {
                JSONObject().put("code", 200).put("playlist", JSONObject().put("name", "真得听")
                    .put("trackCount", 142).put("tracks", JSONArray(ids.take(10).map(::song)))
                    .put("trackIds", JSONArray(ids.map { JSONObject().put("id", it) })))
            } else {
                assertEquals("/api/song/detail/", parsed.encodedPath)
                val batch = JSONArray(parsed.queryParameter("ids"))
                val requested = (0 until batch.length()).map(batch::getLong)
                requests += requested
                // Detail endpoints need not return songs in playlist order.
                JSONObject().put("code", 200).put("songs", JSONArray(requested.reversed().map(::song)))
            }
            PlatformHttpResponse(200, url, root.toString().toByteArray())
        }
        val feed = resolver.resolve("https://music.163.com/#/playlist?id=13964403714", null)!!
        assertEquals(ids.map { "netease:track:$it" }, feed.episodes.map { it.guid })
        assertEquals(listOf(100, 32), requests.map { it.size })
        assertEquals(ids.drop(10), requests.flatten())
        assertEquals(142, feed.sourceEpisodeCount)
        assertTrue(feed.isCompleteSnapshot)
    }

    @Test fun playlistUnavailableDetailsPreserveReportedCountAndCannotEstablishRemovals() = runBlocking {
        val resolver = resolver { url, _ ->
            val body = if (url.contains("/playlist/detail")) {
                """{"code":200,"playlist":{"name":"歌单","trackCount":3,"trackIds":[{"id":1},{"id":2},{"id":3}],
                    "tracks":[{"id":1,"name":"已有歌曲"}]}}"""
            } else """{"code":200,"songs":[{"id":3,"name":"补全歌曲"},{"id":999,"name":"无关歌曲"}]}"""
            PlatformHttpResponse(200, url, body.toByteArray())
        }
        val feed = resolver.resolve("https://music.163.com/#/playlist?id=1", null)!!
        assertEquals(listOf("netease:track:1", "netease:track:3"), feed.episodes.map { it.guid })
        assertEquals(3, feed.sourceEpisodeCount)
        assertFalse(feed.isCompleteSnapshot)
    }

    @Test fun playlistFailedDetailRequestNeverReturnsASupposedlyCompleteTenSongSnapshot() = runBlocking<Unit> {
        val resolver = resolver { url, _ ->
            val body = if (url.contains("/playlist/detail")) {
                """{"code":200,"playlist":{"name":"歌单","trackCount":2,"trackIds":[{"id":1},{"id":2}],
                    "tracks":[{"id":1,"name":"已有歌曲"}]}}"""
            } else """{"code":403}"""
            PlatformHttpResponse(200, url, body.toByteArray())
        }
        org.junit.Assert.assertThrows(PlatformFeedException::class.java) {
            runBlocking { resolver.resolve("https://music.163.com/#/playlist?id=1", null) }
        }
    }

    @Test fun neteaseShortPlaylistResolvesLegacyResponseAndTrackMetadata() = runBlocking {
        val requests = mutableListOf<String>()
        val resolver = resolver { url, _ ->
            requests += url
            if (url == "https://163cn.tv/bmdrwWkJ") {
                PlatformHttpResponse(200, "https://music.163.com/m/playlist?app_version=9.6.32&id=13964403714&userid=341026673", ByteArray(0))
            } else {
                assertEquals("https://music.163.com/api/v6/playlist/detail?id=13964403714", url)
                PlatformHttpResponse(200, url, """{"code":200,"result":{"name":"真得听","trackCount":1,
                    "creator":{"nickname":"__L1NK"},"coverImgUrl":"https://p1.music.126.net/cover.jpg",
                    "tracks":[{"id":1488258201,"name":"年轮说","duration":295023,
                    "artists":[{"name":"吴青峰"},{"name":"合唱者"}],"album":{"picUrl":"https://p1.music.126.net/album.jpg"}}]}}""".toByteArray())
            }
        }
        val feed = resolver.resolveForImport("https://163cn.tv/bmdrwWkJ", null)!!
        assertEquals(2, requests.size)
        assertEquals("真得听", feed.title)
        assertEquals("__L1NK", feed.author)
        assertTrue(feed.isCompleteSnapshot)
        val song = feed.episodes.single()
        assertEquals("netease:track:1488258201", song.guid)
        assertEquals("吴青峰 / 合唱者", song.author)
        assertEquals("https://p1.music.126.net/album.jpg", song.artworkUrl)
        assertEquals(295.023, song.durationSeconds, 0.001)
    }

    @Test fun neteaseModernPlaylistRemainsSupportedAndPartialListsStayIncomplete() = runBlocking {
        val resolver = resolver { url, _ ->
            PlatformHttpResponse(200, url, """{"code":200,"playlist":{"name":"新版歌单","trackCount":2,
                "tracks":[{"id":42,"name":"歌曲","dt":180000,"ar":[{"name":"歌手"}],
                "al":{"picUrl":"https://p1.music.126.net/album.jpg"}}]}}""".toByteArray())
        }
        val feed = resolver.resolve("https://music.163.com/m/playlist?id=42", null)!!
        assertEquals("新版歌单", feed.title)
        assertEquals("歌手", feed.episodes.single().author)
        assertEquals(180.0, feed.episodes.single().durationSeconds, 0.0)
        assertFalse(feed.isCompleteSnapshot)
    }

    @Test fun neteaseShortLinksRejectForeignOrUnsupportedDestinationsAndHttpErrors() = runBlocking {
        for ((code, destination) in listOf(
            200 to "https://evil.example/playlist?id=1",
            200 to "https://music.163.com/song?id=1",
            200 to "https://163cn.tv/loop",
            404 to "https://music.163.com/playlist?id=1",
        )) {
            var requests = 0
            val resolver = resolver { _, _ ->
                requests++
                PlatformHttpResponse(code, destination, ByteArray(0))
            }
            org.junit.Assert.assertThrows(PlatformFeedException::class.java) {
                runBlocking { resolver.resolve("https://163cn.tv/bmdrwWkJ", null) }
            }
            assertEquals(1, requests)
        }
    }

    @Test fun xiaoyuzhouImportReadsOnlyTheSuppliedPageEvenWhenHistoryIsMissing() = runBlocking {
        val podcastId = "5e2839ca418a84a0462431b7"
        val episodeId = "66c0594c0ed65f2e6940fb6e"
        val source = "https://www.xiaoyuzhoufm.com/podcast/$podcastId"
        val episode = JSONObject().put("eid", episodeId).put("pid", podcastId)
            .put("title", "公开单集").put("status", "NORMAL").put("payType", "FREE")
            .put("description", "公开简介")
            .put("media", JSONObject().put("id", "transcript-media")
                .put("source", JSONObject().put("mode", "PUBLIC").put("url", "https://audio.example/one.mp3")))
        val paid = JSONObject(episode.toString()).put("eid", "66c0594c0ed65f2e6940fb6f").put("payType", "PAID")
            .put("media", JSONObject().put("source", JSONObject()
                .put("mode", "PUBLIC").put("url", "https://audio.example/paid.mp3")))
        val requests = mutableListOf<String>()
        val resolver = resolver { url, _ ->
            requests += url
            assertEquals("Initial import must not consult Apple or request historical RSS", source, url)
            PlatformHttpResponse(200, url, xiaoyuzhouPage(podcastId, "公开节目", JSONArray().put(episode).put(paid), 100).toByteArray())
        }

        val feed = resolver.resolveForImport(source, "OPML 名称")!!

        assertEquals(listOf(source), requests)
        assertEquals("公开节目", feed.title)
        assertEquals(100, feed.sourceEpisodeCount)
        assertEquals(XIAOYUZHOU_HISTORY_START, feed.nextPage)
        assertEquals(listOf(episodeId), feed.episodes.map { it.guid })
        val paidEntry = feed.xiaoyuzhouCatalogue!!.entries.single { it.isPaid }
        assertEquals("66c0594c0ed65f2e6940fb6f", paidEntry.id)
        assertEquals(null, paidEntry.audioUrl)
        assertEquals("公开简介", feed.episodes.single().description)
        val transcript = feed.episodes.single().transcriptUrl!!
        assertTrue(transcript, transcript.contains("/episode/$episodeId"))
        assertTrue(transcript, transcript.contains("mediaId=transcript-media"))
    }

    @Test fun xiaoyuzhouSharedEpisodeImportNeedsOnlyItsPageAndItsPodcastPage() = runBlocking {
        val podcastId = "5e2839ca418a84a0462431b7"
        val episodeId = "66c0594c0ed65f2e6940fb6e"
        val source = "https://www.xiaoyuzhoufm.com/episode/$episodeId"
        val canonical = "https://www.xiaoyuzhoufm.com/podcast/$podcastId"
        val shared = JSONObject().put("eid", episodeId).put("pid", podcastId)
            .put("podcast", JSONObject().put("pid", podcastId))
            .put("title", "历史分享单集").put("status", "NORMAL").put("payType", "FREE")
            .put("description", "00:00 完整简介\n01:05 深入讨论")
            .put("media", JSONObject().put("source", JSONObject()
                .put("mode", "PUBLIC").put("url", "https://audio.example/old.mp3")))
        val requests = mutableListOf<String>()
        val resolver = resolver { url, _ ->
            requests += url
            val body = when (url) {
                source -> {
                    val root = JSONObject().put("props", JSONObject().put("pageProps", JSONObject().put("episode", shared)))
                    "<script id=\"__NEXT_DATA__\" type=\"application/json\">$root</script>"
                }
                canonical -> xiaoyuzhouPage(podcastId, "公开节目", JSONArray(), 100)
                else -> error("Initial import must not request directory or historical RSS: $url")
            }
            PlatformHttpResponse(200, url, body.toByteArray())
        }

        val feed = resolver.resolveForImport(source, null)!!

        assertEquals(listOf(source, canonical), requests)
        assertEquals(100, feed.sourceEpisodeCount)
        assertEquals(episodeId, feed.episodes.single().guid)
        assertEquals(listOf("完整简介", "深入讨论"), DescriptionChapterParser.parse(
            feed.episodes.single().description, 3_600_000,
        ).map { it.title })
        assertTrue(feed.episodes.single().transcriptUrl!!.contains("/episode/$episodeId"))
    }

    @Test fun xiaoyuzhouMetadataReadsTotalWithoutFetchingHistoricalEpisodes() = runBlocking {
        val podcastId = "66c0594c0ed65f2e6940fb6e"
        val source = "https://www.xiaoyuzhoufm.com/podcast/$podcastId"
        val requests = mutableListOf<String>()
        val resolver = resolver { url, _ ->
            requests += url
            assertEquals(source, url)
            PlatformHttpResponse(200, url, xiaoyuzhouPage(podcastId, "不吱声", JSONArray(), 100).toByteArray())
        }

        val metadata = resolver.channelMetadata(source)!!

        assertEquals(100, metadata.sourceEpisodeCount)
        assertEquals("https://images.example/cover.jpg", metadata.artworkUrl)
        assertEquals("节目简介", metadata.description)
        assertEquals(listOf(source), requests)
    }

    @Test fun xiaoyuzhouMetadataFallsBackToBriefWhenFullDescriptionIsMissing() = runBlocking {
        val podcastId = "66c0594c0ed65f2e6940fb6e"
        val podcast = JSONObject().put("pid", podcastId).put("title", "频道")
            .put("brief", "频道短简介")
        val root = JSONObject().put("props", JSONObject().put("pageProps", JSONObject().put("podcast", podcast)))
        val resolver = resolver { url, _ ->
            PlatformHttpResponse(200, url,
                "<script id=\"__NEXT_DATA__\" type=\"application/json\">$root</script>".toByteArray())
        }

        assertEquals("频道短简介", resolver.channelMetadata(
            "https://www.xiaoyuzhoufm.com/podcast/$podcastId",
        )!!.description)
    }

    @Test fun xiaoyuzhouEpisodeShareReadsItsCanonicalPodcastTotal() = runBlocking {
        val podcastId = "66c0594c0ed65f2e6940fb6e"
        val episodeId = "66c0594c0ed65f2e6940fb6f"
        val source = "https://www.xiaoyuzhoufm.com/episode/$episodeId"
        val canonical = "https://www.xiaoyuzhoufm.com/podcast/$podcastId"
        val requests = mutableListOf<String>()
        val resolver = resolver { url, _ ->
            requests += url
            val body = if (url == source) {
                val episode = JSONObject().put("eid", episodeId).put("podcast",
                    JSONObject().put("pid", podcastId).put("episodeCount", 1))
                val root = JSONObject().put("props", JSONObject().put("pageProps", JSONObject().put("episode", episode)))
                "<script id=\"__NEXT_DATA__\" type=\"application/json\">$root</script>"
            } else {
                assertEquals(canonical, url)
                xiaoyuzhouPage(podcastId, "不吱声", JSONArray(), 100)
            }
            PlatformHttpResponse(200, url, body.toByteArray())
        }

        assertEquals(100, resolver.channelMetadata(source)!!.sourceEpisodeCount)
        assertEquals(listOf(source, canonical), requests)
    }

    @Test fun xiaoyuzhouEpisodeShareImportsAnOlderEpisodeWithItsDescriptionAndChapters() = runBlocking {
        val podcastId = "66c0594c0ed65f2e6940fb6e"
        val episodeId = "66c0594c0ed65f2e6940fb70"
        val source = "https://www.xiaoyuzhoufm.com/episode/$episodeId"
        val canonical = "https://www.xiaoyuzhoufm.com/podcast/$podcastId"
        val episode = JSONObject().put("eid", episodeId)
            .put("podcast", JSONObject().put("pid", podcastId))
            .put("title", "较早的分享单集").put("status", "NORMAL").put("payType", "FREE")
            .put("duration", 3_600).put("pubDate", "2023-01-02T03:04:05Z")
            .put("media", JSONObject().put("source", JSONObject().put("mode", "PUBLIC")
                .put("url", "https://audio.example/older.mp3")))
            .put("shownotes", JSONObject.NULL)
            .put("description", "<p>本期简介</p><p>00:00 开场</p><p>01:05 深入讨论</p>")
        val requests = mutableListOf<String>()
        val resolver = resolver { url, _ ->
            requests += url
            val body = when (url) {
                source -> {
                    val root = JSONObject().put("props", JSONObject().put("pageProps", JSONObject().put("episode", episode)))
                    "<script id=\"__NEXT_DATA__\" type=\"application/json\">$root</script>"
                }
                canonical -> xiaoyuzhouPage(podcastId, "不吱声", JSONArray(), 100)
                else -> JSONObject().put("results", JSONArray()).toString()
            }
            PlatformHttpResponse(200, url, body.toByteArray())
        }

        val feed = resolver.resolve(source, null)!!
        val imported = feed.episodes.single()

        assertEquals("不吱声", feed.title)
        assertEquals(100, feed.sourceEpisodeCount)
        assertEquals(episodeId, imported.guid)
        assertEquals("https://audio.example/older.mp3", imported.audioUrl)
        assertEquals("较早的分享单集", imported.title)
        assertTrue(imported.description.contains("本期简介"))
        assertEquals(3_600.0, imported.durationSeconds, 0.0)
        assertEquals(
            listOf("开场", "深入讨论"),
            DescriptionChapterParser.parse(imported.description, 3_600_000).map { it.title },
        )
        assertTrue(requests.contains(source))
        assertTrue(requests.contains(canonical))
    }

    @Test fun xiaoyuzhouEpisodeShareReplacesItsShortDuplicateWithoutAddingAnotherRow() = runBlocking {
        val podcastId = "66c0594c0ed65f2e6940fb6e"
        val episodeId = "66c0594c0ed65f2e6940fb70"
        val source = "https://www.xiaoyuzhoufm.com/episode/$episodeId"
        val listed = JSONObject().put("eid", episodeId).put("pid", podcastId)
            .put("title", "单集").put("status", "NORMAL").put("payType", "FREE")
            .put("duration", 3_600).put("media", JSONObject().put("source", JSONObject()
                .put("mode", "PUBLIC").put("url", "https://audio.example/older.mp3")))
            .put("description", "00:00 开场")
        val shared = JSONObject(listed.toString()).put("podcast", JSONObject().put("pid", podcastId))
            .put("description", "<p>00:00 完整开场</p><p>01:05 深入讨论</p>")
        val resolver = resolver { url, _ ->
            val body = when (url) {
                source -> {
                    val root = JSONObject().put("props", JSONObject().put("pageProps", JSONObject().put("episode", shared)))
                    "<script id=\"__NEXT_DATA__\" type=\"application/json\">$root</script>"
                }
                else -> xiaoyuzhouPage(podcastId, "不吱声", JSONArray().put(listed), 1)
            }
            PlatformHttpResponse(200, url, body.toByteArray())
        }

        val feed = resolver.resolve(source, null)!!

        assertEquals(1, feed.episodes.size)
        assertEquals(listOf("完整开场", "深入讨论"),
            DescriptionChapterParser.parse(feed.episodes.single().description, 3_600_000).map { it.title })
    }

    @Test fun xiaoyuzhouMetadataRejectsAnotherPodcastAndDoesNotInventAMissingTotal() = runBlocking {
        val podcastId = "66c0594c0ed65f2e6940fb6e"
        val resolver = resolver { url, _ ->
            PlatformHttpResponse(200, url, xiaoyuzhouPage(podcastId, "不吱声", JSONArray()).toByteArray())
        }
        assertEquals(null, resolver.channelMetadata("https://xiaoyuzhoufm.com/podcast/$podcastId")!!.sourceEpisodeCount)
        val failure = runCatching {
            resolver.channelMetadata("https://www.xiaoyuzhoufm.com/podcast/66c0594c0ed65f2e6940fb6f")
        }.exceptionOrNull()
        assertTrue(failure is PlatformFeedException)
    }

    @Test fun xiaoyuzhouImportsOnlyPublicFreeEpisodesFromItsPodcastPage() = runBlocking {
        val podcastId = "5e2839ca418a84a0462431b7"
        val free = JSONObject().put("eid", "66c0594c0ed65f2e6940fb6e").put("pid", podcastId)
            .put("title", "公开单集").put("status", "NORMAL").put("payType", "FREE")
            .put("duration", 125.5).put("pubDate", "2026-11-27T00:00:00Z")
            .put("media", JSONObject().put("source", JSONObject().put("mode", "PUBLIC")
                .put("url", "https://audio.example/episode.mp3")))
        val paid = JSONObject().put("eid", "66c0594c0ed65f2e6940fb6f").put("pid", podcastId)
            .put("title", "付费单集").put("status", "NORMAL").put("payType", "PAID")
            .put("media", JSONObject().put("source", JSONObject().put("mode", "PUBLIC")
                .put("url", "https://audio.example/preview.mp3")))
        val page = xiaoyuzhouPage(podcastId, "凹凸电波", JSONArray().put(free).put(paid), 2)
        val resolver = resolver { url, _ -> PlatformHttpResponse(200, url, page.toByteArray()) }

        val feed = resolver.resolve("https://www.xiaoyuzhoufm.com/podcast/$podcastId", null)!!

        assertEquals("凹凸电波", feed.title)
        assertEquals("节目简介", feed.description)
        assertEquals(1, feed.episodes.size)
        assertEquals("66c0594c0ed65f2e6940fb6e", feed.episodes.single().guid)
        assertEquals("https://audio.example/episode.mp3", feed.episodes.single().audioUrl)
        assertEquals(125.5, feed.episodes.single().durationSeconds, 0.0)
        assertTrue(feed.isCompleteSnapshot)
        assertTrue(feed.xiaoyuzhouCatalogue!!.containsPaidEpisodes)
        assertEquals(null, feed.xiaoyuzhouCatalogue!!.entries.single { it.isPaid }.audioUrl)
    }

    @Test fun paidOnlyPublicShowImportsMetadataWithoutPreviewOrMedia() = runBlocking {
        val pid = "5e2839ca418a84a0462431b7"
        val eid = "66c0594c0ed65f2e6940fb6f"
        for (payType in listOf("PAID", "PAY")) {
            val paid = JSONObject().put("eid", eid).put("pid", pid).put("title", "付费专享")
                .put("status", "NORMAL").put("payType", payType).put("isPrivateMedia", true)
            val resolver = resolver { url, _ -> PlatformHttpResponse(200, url,
                xiaoyuzhouPage(pid, "付费节目", JSONArray().put(paid)).toByteArray()) }
            val feed = resolver.resolveForImport("https://www.xiaoyuzhoufm.com/podcast/$pid", null)!!
            assertTrue(feed.episodes.isEmpty())
            assertEquals(1, feed.sourceEpisodeCount)
            assertEquals("付费专享", feed.xiaoyuzhouCatalogue!!.entries.single().title)
            assertEquals(null, feed.xiaoyuzhouCatalogue!!.entries.single().audioUrl)
            assertEquals("https://www.xiaoyuzhoufm.com/episode/$eid", feed.xiaoyuzhouCatalogue!!.entries.single().officialUrl)
        }
    }

    @Test fun deletedPrivateFreeAndOtherShowsPaidEntriesAreNotAdvertised() = runBlocking {
        val pid = "5e2839ca418a84a0462431b7"
        val visible = JSONObject().put("eid", "66c0594c0ed65f2e6940fb6f").put("pid", pid)
            .put("title", "付费可见").put("status", "NORMAL").put("payType", "PAID")
        val rows = JSONArray().put(visible)
            .put(JSONObject(visible.toString()).put("eid", "111111111111111111111111").put("status", "DELETED"))
            .put(JSONObject(visible.toString()).put("eid", "222222222222222222222222").put("payType", "FREE").put("isPrivateMedia", true))
            .put(JSONObject(visible.toString()).put("eid", "333333333333333333333333").put("pid", "444444444444444444444444"))
        val resolver = resolver { url, _ -> PlatformHttpResponse(200, url, xiaoyuzhouPage(pid, "节目", rows).toByteArray()) }
        val parsed = resolver.resolveForImport("https://www.xiaoyuzhoufm.com/podcast/$pid", null)!!
        assertEquals(listOf("付费可见"), parsed.xiaoyuzhouCatalogue!!.entries.map { it.title })
        assertTrue(parsed.episodes.isEmpty())
    }

    @Test fun bilibiliUsesSignedAnonymousAppArchiveAndMapsVideoMetadata() = runBlocking {
        var calledUrl = ""
        var requestHeaders = emptyMap<String, String>()
        val body = JSONObject().put("code", 0).put("data", JSONObject().put("item", JSONArray().put(
            JSONObject().put("bvid", "BV1xx411c7mD").put("first_cid", 7788)
                .put("title", "频道视频").put("author", "作者").put("cover", "//i0.hdslb.com/cover.jpg")
                .put("desc", "简介").put("ctime", 1_700_000_000).put("duration", "12:34")
        )))
        val resolver = resolver { url, headers ->
            if (!url.contains("archive/cursor")) return@resolver PlatformHttpResponse(200, url,
                """{"code":0,"data":{"card":{"name":"作者","face":"https://i0.hdslb.com/avatar.jpg"}}}""".toByteArray())
            calledUrl = url
            requestHeaders = headers
            PlatformHttpResponse(200, url, body.toString().toByteArray())
        }

        val feed = resolver.resolve("https://space.bilibili.com/1479442448", "陈鲁豫-慢谈")!!

        val query = calledUrl.toHttpUrl()
        assertTrue(query.encodedPath.endsWith("/x/v2/space/archive/cursor"))
        assertTrue(query.queryParameter("sign").orEmpty().matches(Regex("[0-9a-f]{32}")))
        assertTrue(query.queryParameter("vmid") == "1479442448")
        assertTrue(requestHeaders["User-Agent"].orEmpty().contains("BiliDroid"))
        assertTrue(requestHeaders["Cookie"].orEmpty().startsWith("buvid3="))
        assertEquals("陈鲁豫-慢谈", feed.title)
        assertEquals("BV1xx411c7mD:7788", feed.episodes.single().guid)
        assertEquals("https://www.bilibili.com/video/BV1xx411c7mD?cid=7788", feed.episodes.single().audioUrl)
        assertEquals(754.0, feed.episodes.single().durationSeconds, 0.0)
        assertEquals("https://i0.hdslb.com/cover.jpg", feed.episodes.single().artworkUrl)
    }

    @Test fun bilibiliChannelFollowsCursorUntilIosInitialThirtyItemsAreLoaded() = runBlocking {
        val requests = mutableListOf<String>()
        val resolver = resolver { url, _ ->
            if (!url.contains("archive/cursor")) return@resolver PlatformHttpResponse(200, url,
                """{"code":0,"data":{"card":{"name":"UP 主","face":"https://i0.hdslb.com/avatar.jpg"}}}""".toByteArray())
            requests += url
            val page = url.toHttpUrl().queryParameter("next")
            val start = if (page == null) 1 else 21
            val items = JSONArray()
            for (index in start until start + 20) {
                items.put(JSONObject().put("bvid", "BV" + index.toString().padStart(10, '0'))
                    .put("aid", index + 1000).put("first_cid", index + 2000)
                    .put("title", "视频 $index").put("author", "UP 主").put("duration", "1:00"))
            }
            val data = JSONObject().put("item", items).put("has_next", true).put("next_cursor", "cursor-${start + 19}")
            PlatformHttpResponse(200, url, JSONObject().put("code", 0).put("data", data).toString().toByteArray())
        }

        val feed = resolver.resolve("https://space.bilibili.com/123456", "分页频道")!!

        assertEquals(30, feed.episodes.size)
        assertEquals(2, requests.size)
        val secondPage = requests.last().toHttpUrl()
        assertEquals("1020", secondPage.queryParameter("aid"))
        assertEquals("cursor-20", secondPage.queryParameter("next"))
        assertEquals("BV0000000030:2030", feed.episodes.last().guid)
    }

    @Test fun neteaseAnonymousLoginGateIsReportedInsteadOfAParserFailure() = runBlocking {
        var calls = 0
        val resolver = resolver { url, _ ->
            calls++
            PlatformHttpResponse(200, url, "{\"code\":-462}".toByteArray())
        }

        val failure = runCatching {
            resolver.resolve("https://music.163.com/#/djradio?id=981473429", "莫说诡事")
        }.exceptionOrNull()

        assertEquals(3, calls)
        assertTrue(failure is PlatformFeedException)
        assertTrue(failure?.message.orEmpty().contains("-462"))
        assertTrue(failure?.message.orEmpty().contains("登录"))
    }

    @Test fun neteaseRadioLoadsFollowingOffsetPagesAndKeepsStableProgramIdentity() = runBlocking {
        val requests = mutableListOf<String>()
        val resolver = resolver { url, _ ->
            requests += url
            val offset = url.toHttpUrl().queryParameter("offset")?.toInt() ?: 0
            val count = if (offset == 0) 500 else 1
            val rows = JSONArray()
            repeat(count) { index ->
                val id = offset + index + 1
                rows.put(JSONObject().put("id", id).put("name", "节目 $id")
                    .put("mainSong", JSONObject().put("id", id + 10_000).put("dt", 120_000))
                    .put("radio", JSONObject().put("id", 981473429).put("name", "电台")))
            }
            val body = JSONObject().put("code", 200).put("count", 501)
                .put("more", offset == 0).put("programs", rows)
            PlatformHttpResponse(200, url, body.toString().toByteArray())
        }

        val feed = resolver.resolve("https://music.163.com/#/djradio?id=981473429", "目标电台")!!

        assertEquals(501, feed.episodes.size)
        assertTrue(feed.isCompleteSnapshot)
        assertEquals(listOf("0", "500"), requests.map { it.toHttpUrl().queryParameter("offset") })
        assertEquals("netease:program:501", feed.episodes.last().guid)
        assertEquals("https://music.163.com/song/media/outer/url?id=10501.mp3", feed.episodes.last().audioUrl)
    }

    @Test fun xiaoyuzhouRejectsNonPublicOnlyCatalogues() = runBlocking {
        val podcastId = "5e2839ca418a84a0462431b7"
        val episode = JSONObject().put("eid", "66c0594c0ed65f2e6940fb6e").put("pid", podcastId)
            .put("title", "非公开").put("status", "NORMAL").put("payType", "FREE")
            .put("media", JSONObject().put("source", JSONObject().put("mode", "PRIVATE")
                .put("url", "https://audio.example/private.mp3")))
        val resolver = resolver { url, _ ->
            PlatformHttpResponse(200, url, xiaoyuzhouPage(podcastId, "节目", JSONArray().put(episode)).toByteArray())
        }
        val failure = runCatching {
            resolver.resolve("https://www.xiaoyuzhoufm.com/podcast/$podcastId", null)
        }.exceptionOrNull()

        assertTrue(failure is PlatformFeedException)
        assertTrue(failure?.message.orEmpty().contains("可公开查看"))
    }

    @Test fun xiaoyuzhouTouchBottomUsesOnlyTheAuthenticatedOfficialCatalogue() = runBlocking {
        val pid = "63834041f7bba5282e405ea2"
        val source = "https://www.xiaoyuzhoufm.com/podcast/$pid"
        val firstRows = JSONArray().apply {
            for (index in 1..15) put(JSONObject().put("eid", index.toString(16).padStart(24, '0')).put("pid", pid)
                .put("title", "第 $index 集").put("status", "NORMAL").put("payType", "FREE")
                .put("media", JSONObject().put("source", JSONObject().put("mode", "PUBLIC")
                    .put("url", "https://media.xyzcdn.net/$pid/${index.toString(16).padStart(24, '0')}.mp3"))))
        }
        val pageRequests = mutableListOf<String>()
        val resolver = resolver { url, _ ->
            pageRequests += url
            assertFalse("A Xiaoyuzhou page load must not consult Apple or publisher RSS", url.contains("itunes.apple.com"))
            PlatformHttpResponse(200, url, xiaoyuzhouPage(pid, "鲶鱼夜话", firstRows, 78).toByteArray())
        }
        var officialLoads = 0
        resolver.configureXiaoyuzhouCatalogueLoader { requestedPid ->
            assertEquals(pid, requestedPid)
            officialLoads++
            ParsedFeed("鲶鱼夜话", episodes = (1..78).map { index ->
                ParsedEpisode(index.toString(16).padStart(24, '0'), "第 $index 集",
                    "https://media.xyzcdn.net/$pid/${index.toString(16).padStart(24, '0')}.mp3")
            }, sourceEpisodeCount = 78)
        }

        val initial = resolver.resolveForImport(source, null)!!
        assertFalse(initial.isCompleteSnapshot)
        val known = initial.episodes.mapTo(hashSetOf()) { it.guid }
        var token = initial.nextPage!!
        val batches = mutableListOf<Int>()
        do {
            val more = resolver.loadMore(source, token, known)!!
            assertTrue(more.episodes.none { it.guid in known })
            assertTrue(more.episodes.all { it.guid.matches(Regex("[0-9a-f]{24}")) })
            batches += more.episodes.size
            known += more.episodes.map { it.guid }
            token = more.nextPage ?: break
        } while (true)

        assertEquals(listOf(30, 30, 3), batches)
        assertEquals(78, known.size)
        assertEquals(1, officialLoads)
        assertEquals(listOf(source), pageRequests)
    }

    @Test fun xiaoyuzhouHistoryRequiresOfficialAccountLoaderAndDoesNotCacheFailure() = runBlocking {
        val pid = "5e2839ca418a84a0462431b7"
        val source = "https://www.xiaoyuzhoufm.com/podcast/$pid"
        val firstId = "66c0594c0ed65f2e6940fb6e"
        val first = JSONObject().put("eid", firstId).put("pid", pid).put("title", "首屏节目")
            .put("status", "NORMAL").put("payType", "FREE")
            .put("media", JSONObject().put("source", JSONObject().put("mode", "PUBLIC")
                .put("url", "https://audio.example/first.mp3")))
        val resolver = resolver { url, _ ->
            PlatformHttpResponse(200, url, xiaoyuzhouPage(pid, "节目", JSONArray().put(first), 100).toByteArray())
        }
        val initial = resolver.resolveForImport(source, null)!!
        val known = initial.episodes.mapTo(hashSetOf()) { it.guid }
        assertTrue(runCatching {
            resolver.loadMore(source, initial.nextPage!!, known)
        }.exceptionOrNull() is PlatformFeedException)

        resolver.configureXiaoyuzhouCatalogueLoader { ParsedFeed("节目", episodes = listOf(
            ParsedEpisode(firstId, "首屏节目", "https://audio.example/first.mp3"),
            ParsedEpisode("66c0594c0ed65f2e6940fb70", "官方历史单集", "https://audio.example/official.mp3"),
        )) }
        assertEquals("66c0594c0ed65f2e6940fb70",
            resolver.loadMore(source, initial.nextPage!!, known)!!.episodes.single().guid)
    }

    private fun resolver(handler: suspend (String, Map<String, String>) -> PlatformHttpResponse) =
        HttpPlatformFeedResolver(PlatformHttpTransport(handler))

    private fun xiaoyuzhouPage(id: String, title: String, episodes: JSONArray, declaredCount: Int? = null): String {
        val podcast = JSONObject().put("pid", id).put("title", title)
            .put("description", "节目简介").put("author", "播客作者")
            .put("image", JSONObject().put("picUrl", "https://images.example/cover.jpg"))
            .put("episodes", episodes)
        declaredCount?.let { podcast.put("episodeCount", it) }
        val root = JSONObject().put("props", JSONObject().put("pageProps", JSONObject().put("podcast", podcast)))
        return "<html><script id=\"__NEXT_DATA__\" type=\"application/json\">$root</script></html>"
    }
}
