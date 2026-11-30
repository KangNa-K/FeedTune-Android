package cc.feedtune.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import cc.feedtune.android.text.LyricsProvider
import cc.feedtune.android.text.LyricsSearchClient
import cc.feedtune.android.text.LyricsSelection
import cc.feedtune.android.text.MetadataHttpResponse
import cc.feedtune.android.text.PublicMetadataTransport
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MusicMatchDialogTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test fun qqSearchDisplaysBothProvidersAndApplyReturnsCompleteSelection() {
        searchAndApply(expectedQqSelection())
    }

    @Test fun neteaseApplyReturnsCompleteSelectionIncludingWordTimingAndTranslation() {
        searchAndApply(expectedNeteaseSelection())
    }

    @Test fun changingQueryClearsCandidatesAndSelectionUntilAnotherCandidateIsChosen() {
        val requests = CopyOnWriteArrayList<Request>()
        val applied = CopyOnWriteArrayList<LyricsSelection>()
        showDialog(client(requests), applied)

        searchAndWaitForCandidates()
        compose.onNodeWithTag(QQ_CANDIDATE).performScrollTo().performClick()
        compose.onNodeWithTag("lyrics_search_apply").assertIsEnabled()

        compose.onNodeWithTag("lyrics_search_query").performScrollTo().performTextReplacement(UPDATED_QUERY)
        compose.onNodeWithTag(QQ_CANDIDATE).assertDoesNotExist()
        compose.onNodeWithTag(NETEASE_CANDIDATE).assertDoesNotExist()
        compose.onNodeWithTag("lyrics_search_apply").assertIsNotEnabled()
        compose.runOnIdle { assertTrue(applied.isEmpty()) }

        searchAndWaitForCandidates()
        assertSearchQueries(requests, listOf(QUERY, UPDATED_QUERY))
        compose.onNodeWithTag("lyrics_search_apply").assertIsNotEnabled()
        compose.onNodeWithTag(NETEASE_CANDIDATE).performScrollTo().performClick()
        compose.onNodeWithTag("lyrics_search_apply").performClick()
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(listOf(expectedNeteaseSelection()), applied.toList()) }
        compose.onNodeWithTag("lyrics_search_query").assertDoesNotExist()
    }

    @Test fun cancellingSelectedCandidateDismissesWithoutApplying() {
        val requests = CopyOnWriteArrayList<Request>()
        val applied = CopyOnWriteArrayList<LyricsSelection>()
        var dismissals = 0
        showDialog(client(requests), applied, onDismiss = { dismissals++ })

        searchAndWaitForCandidates()
        compose.onNodeWithTag(QQ_CANDIDATE).performScrollTo().performClick()
        compose.onNodeWithTag("lyrics_search_apply").assertIsEnabled()
        compose.runOnIdle { assertTrue(applied.isEmpty()) }
        compose.onNodeWithText("取消", substring = false).performClick()
        compose.waitForIdle()

        compose.onNodeWithTag("lyrics_search_query").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, dismissals)
            assertTrue("Cancelling must not apply the selected song or lyrics", applied.isEmpty())
        }
    }

    private fun searchAndApply(expected: LyricsSelection) {
        val requests = CopyOnWriteArrayList<Request>()
        val applied = CopyOnWriteArrayList<LyricsSelection>()
        val events = mutableListOf<String>()
        showDialog(client(requests), applied, onDismiss = { events += "dismiss" }, onApply = { events += "apply" })

        compose.onNodeWithTag("lyrics_search_query").assertTextContains(QUERY)
        compose.onNodeWithTag("lyrics_search_apply").assertIsNotEnabled()
        compose.onNodeWithText("搜索 QQ 音乐与网易云").performScrollTo().assertIsDisplayed()
        searchAndWaitForCandidates()
        assertSearchQueries(requests, listOf(QUERY))
        assertEquals(setOf(QQ_SEARCH_PATH, QQ_LYRICS_PATH, NETEASE_SEARCH_PATH, NETEASE_LYRICS_PATH),
            requests.map { it.url.encodedPath }.toSet())
        assertEquals(4, requests.size)
        compose.onNodeWithTag(QQ_CANDIDATE).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("海月 QQ").assertIsDisplayed()
        compose.onNodeWithText("QQ 歌手 / 合唱者").assertIsDisplayed()
        compose.onNodeWithText("QQ 专辑 · QQ 音乐").assertIsDisplayed()
        compose.onNodeWithTag(NETEASE_CANDIDATE).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("海月 网易云").assertIsDisplayed()
        compose.onNodeWithText("网易歌手").assertIsDisplayed()
        compose.onNodeWithText("网易专辑 · 网易云音乐").assertIsDisplayed()
        compose.onNodeWithTag("lyrics_search_apply").assertIsNotEnabled()

        compose.onNodeWithTag("lyrics_candidate:${expected.id}").performScrollTo().performClick()
        compose.onNodeWithTag("lyrics_search_apply").assertIsEnabled()
        compose.runOnIdle { assertTrue("Selecting only previews the candidate", applied.isEmpty()) }
        compose.onNodeWithTag("lyrics_search_apply").performClick()
        compose.waitForIdle()

        compose.runOnIdle {
            assertEquals(listOf(expected), applied.toList())
            assertEquals(listOf("apply", "dismiss"), events)
        }
        compose.onNodeWithTag("lyrics_search_query").assertDoesNotExist()
    }

    private fun showDialog(
        client: LyricsSearchClient,
        applied: MutableList<LyricsSelection>,
        onDismiss: () -> Unit = {},
        onApply: () -> Unit = {},
    ) {
        val open = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                if (open.value) LyricsSearchDialog(
                    title = QUERY,
                    artist = "原始歌手",
                    durationSeconds = 200.0,
                    client = client,
                    onDismiss = { onDismiss(); open.value = false },
                    onApply = { applied += it; onApply() },
                )
            }
        }
    }

    private fun searchAndWaitForCandidates() {
        compose.onNodeWithTag("lyrics_search_submit").performScrollTo().performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag(QQ_CANDIDATE).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodesWithTag(NETEASE_CANDIDATE).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun assertSearchQueries(requests: List<Request>, expected: List<String>) {
        val qq = requests.filter { it.url.encodedPath == QQ_SEARCH_PATH }
        assertEquals(expected, qq.map { it.url.queryParameter("w") })
        assertTrue(qq.all { it.method == "GET" && it.url.host == "c.y.qq.com" })
        val netease = requests.filter { it.url.encodedPath == NETEASE_SEARCH_PATH }
        assertEquals(expected, netease.map { request ->
            val form = request.body as FormBody
            (0 until form.size).single { form.name(it) == "s" }.let { form.value(it) }
        })
        assertTrue(netease.all { it.method == "POST" && it.url.host == "music.163.com" })
    }

    private fun client(requests: MutableList<Request>) = LyricsSearchClient(PublicMetadataTransport { request ->
        requests += request
        val body = when (request.url.encodedPath) {
            QQ_SEARCH_PATH -> QQ_SEARCH_RESULT
            QQ_LYRICS_PATH -> {
                assertEquals("MID01", request.url.queryParameter("songmid"))
                JSONObject().put("retcode", 0)
                    .put("lyric", base64("[00:01]海\n[00:03]月"))
                    .put("trans", base64("[00:01]Sea\n[00:03]Moon")).toString()
            }
            NETEASE_SEARCH_PATH -> NETEASE_SEARCH_RESULT
            NETEASE_LYRICS_PATH -> {
                assertEquals("42", request.url.queryParameter("id"))
                NETEASE_LYRICS_RESULT
            }
            else -> error("Unexpected request: ${request.url}")
        }
        MetadataHttpResponse(200, body)
    })

    private fun expectedQqSelection() = LyricsSelection(
        provider = LyricsProvider.QQ_MUSIC,
        songId = "MID01",
        title = "海月 QQ",
        artist = "QQ 歌手 / 合唱者",
        album = "QQ 专辑",
        artworkUrl = "https://y.gtimg.cn/music/photo_new/T002R800x800M000ALBUM01.jpg",
        durationSeconds = 210.0,
        transcriptJson = JSONObject(QQ_TRANSCRIPT).toString(),
    )

    private fun expectedNeteaseSelection() = LyricsSelection(
        provider = LyricsProvider.NETEASE,
        songId = "42",
        title = "海月 网易云",
        artist = "网易歌手",
        album = "网易专辑",
        artworkUrl = "https://p1.music.126.net/cover.jpg",
        durationSeconds = 180.0,
        transcriptJson = JSONObject(NETEASE_TRANSCRIPT).toString(),
    )

    private fun base64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    private companion object {
        const val QUERY = "海 & 月"
        const val UPDATED_QUERY = "海月 + 网易歌手"
        const val QQ_CANDIDATE = "lyrics_candidate:qq_music:MID01"
        const val NETEASE_CANDIDATE = "lyrics_candidate:netease:42"
        const val QQ_SEARCH_PATH = "/soso/fcgi-bin/search_for_qq_cp"
        const val QQ_LYRICS_PATH = "/lyric/fcgi-bin/fcg_query_lyric_new.fcg"
        const val NETEASE_SEARCH_PATH = "/api/search/get/web"
        const val NETEASE_LYRICS_PATH = "/api/song/lyric"
        const val QQ_SEARCH_RESULT = """{"code":0,"data":{"song":{"list":[{"songmid":"MID01","songname":"海月 QQ","albumname":"QQ 专辑","albummid":"ALBUM01","interval":210,"singer":[{"name":"QQ 歌手"},{"name":"合唱者"}]}]}}}"""
        const val NETEASE_SEARCH_RESULT = """{"code":200,"result":{"songs":[{"id":42,"name":"海月 网易云","duration":180000,"artists":[{"name":"网易歌手"}],"album":{"name":"网易专辑","picUrl":"http://p1.music.126.net/cover.jpg?param=100y100"}}]}}"""
        const val NETEASE_LYRICS_RESULT = """{"code":200,"lrc":{"lyric":"[00:01]fallback"},"yrc":{"lyric":"[1000,1500](1000,500,0)Hello (1600,900,0)world"},"tlyric":{"lyric":"[00:01.10]你好世界"}}"""
        const val QQ_TRANSCRIPT = """{"version":"1.0.0","segments":[{"startTime":1,"endTime":3,"body":"海","translation":"Sea"},{"startTime":3,"endTime":8,"body":"月","translation":"Moon"}]}"""
        const val NETEASE_TRANSCRIPT = """{"version":"1.0.0","segments":[{"startTime":1,"endTime":2.5,"body":"Hello world","translation":"你好世界","words":[{"startTime":1,"endTime":1.5,"body":"Hello "},{"startTime":1.6,"endTime":2.5,"body":"world"}]}]}"""
    }
}
