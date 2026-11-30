package cc.feedtune.android.text

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.FormBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LyricsSearchClientTest {
    @Test fun automaticSelectionRequiresClearTitleAndRejectsVersionAndArtistConflicts() {
        val song = LyricsSelection(LyricsProvider.NETEASE, "42", "海月", "歌手", "专辑", null, 200.0, "{}")
        fun choose(vararg songs: LyricsSelection, title: String = "海月", artist: String = "", duration: Double = 200.0) =
            LyricsSearchClient.bestAutomaticCandidate(songs.toList(), title, artist, duration)
        assertEquals(song, choose(song))
        assertNull(choose(song.copy(title = "别的歌曲")))
        assertNull(choose(song.copy(durationSeconds = 310.0)))
        assertNull(choose(song, artist = "另一位歌手"))
        assertNull(choose(song.copy(title = "A"), title = "Album"))
        assertEquals(song, choose(song.copy(title = "海月 Live", durationSeconds = 201.0), song))
        assertEquals("海月", LyricsSearchClient.automaticQueries("【官方MV】《海月》 - 歌手").first())
        assertTrue(LyricsSearchClient.automaticQueries("Re-entry").contains("Re-entry"))
        assertEquals(song.copy(title = "Ｓｏｎｇ"), choose(song.copy(title = "Ｓｏｎｇ"), title = "Song"))
        assertNull(choose(song.copy(title = "小海月")))
        assertNull(choose(song.copy(title = "海月 Live")))
        assertNull(choose(song, song.copy(songId = "cover", artist = "另一位歌手")))
        assertEquals(song, choose(song, title = "歌手 - 海月"))
        assertNull(choose(song.copy(title = "歌手 Tribute"), title = "歌手 - 海月"))
    }

    @Test fun qqUsesCurrentRouteBase64AndIosMetadataEnvelope() = runBlocking {
        val client = LyricsSearchClient(PublicMetadataTransport { request ->
            assertNull(request.header("Cookie")); assertNull(request.header("Authorization"))
            when (request.url.encodedPath) {
                "/soso/fcgi-bin/search_for_qq_cp" -> {
                    assertEquals("海 & 月", request.url.queryParameter("w"))
                    assertEquals("https://y.qq.com/", request.header("Referer"))
                    ok(qqSongs(qqSong()))
                }
                "/lyric/fcgi-bin/fcg_query_lyric_new.fcg" -> {
                    assertEquals("MID01", request.url.queryParameter("songmid"))
                    assertEquals("0", request.url.queryParameter("nobase64"))
                    ok(JSONObject().put("retcode", 0).put("lyric", base64("[00:00]作词：某人\n[00:01]海\n[00:03]月"))
                        .put("trans", base64("[00:01]Sea\n[00:03]Moon")).toString())
                }
                "/api/search/get/web" -> ok("""{"code":200,"result":{"songCount":0}}""")
                else -> error(request.url.toString())
            }
        })
        val result = client.search("海 & 月")
        assertTrue(result.errors.isEmpty())
        val selection = result.candidates.single()
        assertEquals("Singer", selection.artist)
        assertEquals("Album", selection.album)
        assertEquals(210.0, selection.durationSeconds!!, 0.0)
        assertEquals("https://y.gtimg.cn/music/photo_new/T002R800x800M000ALBUM.jpg", selection.artworkUrl)
        val envelope = JSONObject(selection.documentJson())
        assertEquals("海月", envelope.getJSONObject("_feedTuneMusicMatch").getString("title"))
        assertEquals(selection.transcriptJson, envelope.getString("_feedTuneOriginalLyrics"))
        assertEquals("application/json", envelope.getString("_feedTuneOriginalContentType"))
        val androidMatch = envelope.getJSONObject("_feedTuneAndroidMusicMatch")
        assertEquals("qq_music", androidMatch.getString("provider"))
        assertEquals("MID01", androidMatch.getString("songId"))
        assertEquals("Album", androidMatch.getString("album"))
        assertEquals(210.0, androidMatch.getDouble("durationSeconds"), 0.0)
        val parsed = TextDocumentParser.parse(selection.filename, selection.documentJson())
        assertEquals(listOf("海", "月"), parsed.cues.map { it.text })
        assertEquals(listOf("Sea", "Moon"), parsed.cues.map { it.translation })
        assertEquals(listOf(1000L, 3000L), parsed.cues.map { it.startMs })
    }

    @Test fun neteaseUsesEncodedPostYrcAndUnblurredDetailArtwork() = runBlocking {
        var detailRequested = false
        val client = LyricsSearchClient(PublicMetadataTransport { request ->
            when (request.url.encodedPath) {
                "/soso/fcgi-bin/search_for_qq_cp" -> ok(qqSongs())
                "/api/search/get/web" -> {
                    assertEquals("POST", request.method)
                    val form = request.body as FormBody
                    assertEquals("Song + Artist", (0 until form.size).first { form.name(it) == "s" }.let { form.value(it) })
                    ok("""{"code":200,"result":{"songs":[{"id":42,"name":"Song","duration":180000,"artists":[{"name":"Artist"}],"album":{"name":"Album","picUrl":"https://music.163.com/api/img/blur/123"}}]}}""")
                }
                "/api/song/lyric" -> {
                    assertEquals("-1", request.url.queryParameter("yv"))
                    ok("""{"code":200,"lrc":{"lyric":"[00:01]fallback"},"yrc":{"lyric":"[1000,1500](1000,500,0)Hello (1600,900,0)world"},"tlyric":{"lyric":"[00:01.10]你好世界"}}""")
                }
                "/api/song/detail/" -> {
                    detailRequested = true
                    assertEquals("[42]", request.url.queryParameter("ids"))
                    ok("""{"songs":[{"album":{"picUrl":"http://p1.music.126.net/cover.jpg?param=100y100&x=1"}}]}""")
                }
                else -> error(request.url.toString())
            }
        })
        val selected = client.search("Song + Artist").candidates.single()
        assertTrue(detailRequested)
        assertEquals("https://p1.music.126.net/cover.jpg?x=1", selected.artworkUrl)
        assertEquals(180.0, selected.durationSeconds!!, 0.0)
        val cue = TextDocumentParser.parse("lyrics.json", selected.documentJson()).cues.single()
        assertEquals("Hello world", cue.text)
        assertEquals("你好世界", cue.translation)
        assertEquals(listOf(1000L, 1600L), cue.words.map { it.startMs })
        assertEquals(listOf(1500L, 2500L), cue.words.map { it.endMs })
    }

    @Test fun providerRateLimitDoesNotDiscardOtherProvidersCandidates() = runBlocking {
        val result = LyricsSearchClient(PublicMetadataTransport { request ->
            when (request.url.encodedPath) {
                "/api/search/get/web" -> MetadataHttpResponse(429, "blocked")
                "/soso/fcgi-bin/search_for_qq_cp" -> ok(qqSongs(qqSong()))
                else -> ok("""{"code":0,"lyric":"[00:01]Hello"}""")
            }
        }).search("Hello")
        assertEquals(1, result.candidates.size)
        assertTrue(result.errors[LyricsProvider.NETEASE].orEmpty().contains("频繁"))
        assertFalse(result.errors.containsKey(LyricsProvider.QQ_MUSIC))
    }

    @Test fun emptyResultsDifferFromMalformedOrFailedResponses() = runBlocking {
        val empty = LyricsSearchClient(PublicMetadataTransport { request ->
            ok(if (request.url.host == "c.y.qq.com") qqSongs() else """{"code":200,"result":{"songCount":0}}""")
        }).search("none")
        assertTrue(empty.candidates.isEmpty()); assertTrue(empty.errors.isEmpty())
        for (body in listOf("{}", "<html>login</html>", """{"code":403}""")) {
            val failed = LyricsSearchClient(PublicMetadataTransport { ok(body) }).search("none")
            assertEquals(2, failed.errors.size)
            assertTrue(failed.candidates.isEmpty())
        }
    }

    @Test fun instrumentalAndCreditsAreNotSelectableAndCancellationPropagates() = runBlocking {
        val result = LyricsSearchClient(PublicMetadataTransport { request ->
            when (request.url.encodedPath) {
                "/api/search/get/web" -> ok("""{"result":{"songs":[]}}""")
                "/soso/fcgi-bin/search_for_qq_cp" -> ok(qqSongs(qqSong()))
                else -> ok("""{"code":0,"lyric":"[00:01]纯音乐，请欣赏\n[00:02]作曲：某人"}""")
            }
        }).search("song")
        assertTrue(result.candidates.isEmpty()); assertTrue(result.errors.isEmpty())
        val failure = runCatching { LyricsSearchClient(PublicMetadataTransport { throw CancellationException("cancel") }).search("song") }.exceptionOrNull()
        assertTrue(failure is CancellationException)
    }

    @Test fun duplicatesAreRemovedAndExactTitleRanksAheadOfProviderPreference() = runBlocking {
        val candidates = LyricsSearchClient(PublicMetadataTransport { request ->
            when (request.url.encodedPath) {
                "/soso/fcgi-bin/search_for_qq_cp" -> ok(qqSongs(qqSong(), qqSong()))
                "/api/search/get/web" -> ok("""{"result":{"songs":[{"id":42,"name":"Exact","artists":[],"album":{"picUrl":"https://p1.music.126.net/a.jpg"}}]}}""")
                "/api/song/lyric" -> ok("""{"lrc":{"lyric":"[00:01]Text"}}""")
                else -> ok("""{"code":0,"lyric":"[00:01]Text"}""")
            }
        }).search("Exact", title = "Exact").candidates
        assertEquals(2, candidates.size)
        assertEquals(LyricsProvider.NETEASE, candidates.first().provider)
    }

    @Test fun artworkValidationAndSuggestedSearchPreserveSongTitle() {
        assertNull(LyricsSearchClient.highResolutionNetEaseArtwork("https://evil.example/a.jpg"))
        assertNull(LyricsSearchClient.highResolutionNetEaseArtwork("https://music.163.com/api/img/blur/2"))
        assertNull(LyricsSearchClient.highResolutionNetEaseArtwork("https://user:secret@music.163.com/a"))
        assertEquals("Song", LyricsSearchClient.suggestedQuery("【官方MV】《Song》 - Artist"))
        assertEquals("Re-entry", LyricsSearchClient.suggestedQuery("Re-entry"))
    }

    private fun ok(body: String) = MetadataHttpResponse(200, body)
    private fun base64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())
    private fun qqSongs(vararg songs: JSONObject) = JSONObject().put("code", 0)
        .put("data", JSONObject().put("song", JSONObject().put("list", JSONArray(songs)))).toString()
    private fun qqSong() = JSONObject().put("songmid", "MID01").put("songname", "海月").put("albumname", "Album")
        .put("albummid", "ALBUM").put("interval", 210).put("singer", JSONArray().put(JSONObject().put("name", "Singer")))
}
