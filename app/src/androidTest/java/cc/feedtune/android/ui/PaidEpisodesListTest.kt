package cc.feedtune.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.feedtune.android.FeedTuneApplication
import cc.feedtune.android.core.*
import cc.feedtune.android.settings.AppSettings
import cc.feedtune.android.settings.ThemeMode
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class PaidEpisodesListTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val feed = Feed("inline-paid-ui", "https://www.xiaoyuzhoufm.com/podcast/111111111111111111111111", "普通与付费节目")
    private val paid = Episode("paid-ui", feed.id, "xiaoyuzhou:222222222222222222222222", "付费单集完整故事",
        XiaoyuzhouPaidAudio.locator("222222222222222222222222"), publishedAt = 2000)
    private val newer = Episode("newer-ui", feed.id, "newer", "更新的免费节目", "https://audio.example/newer.mp3", publishedAt = 3000)
    private val older = Episode("older-ui", feed.id, "older", "更早的免费节目", "https://audio.example/older.mp3", publishedAt = 1000)
    private var selected: Episode? = null
    private var selectedSource = emptyList<Episode>()

    private fun show(episodes: List<Episode>, dark: Boolean = false, query: String = "", currentFeed: Feed = feed) {
        val app = compose.activity.application as FeedTuneApplication
        val repository = object : LibraryRepository by app.repository {
            override val library = MutableStateFlow(LibrarySnapshot(listOf(currentFeed), episodes))
            override suspend fun refreshFeed(feedId: String) = Unit
        }
        val playback = object : PlaybackActions by app.playback {
            override fun play(episode: Episode, source: List<Episode>) { selected = episode; selectedSource = source }
            override fun prefetch(episodes: List<Episode>) = Unit
        }
        compose.setContent {
            CompositionLocalProvider(LocalContentRepository provides app.repository,
                LocalMotionPolicy provides MotionPolicy(systemAnimations = true, reduced = true),
                LocalAppSettings provides AppSettings(reducedMotion = true,
                theme = if (dark) ThemeMode.DARK else ThemeMode.LIGHT)) {
                FeedTuneTheme {
                    val scope = rememberCoroutineScope()
                    val controller = remember { LibraryUiController(repository, scope, SnackbarHostState()) }
                    Box(Modifier.fillMaxSize()) {
                        FeedDetailScreen(currentFeed, episodes, query, emptySet(), playback, app.downloads, controller, null, null)
                    }
                }
            }
        }
        compose.waitForIdle()
        if (compose.onAllNodesWithTag("feed_detail_pager").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("feed_detail_pager").performTouchInput { swipeUp() }
        }
    }

    @Test fun mixedEpisodesKeepChronologicalOrderAndPaidMarkerOnTheirOwnRow() {
        show(listOf(newer, paid, older))
        compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("episode:${paid.id}"))
        compose.onNodeWithTag("episode_paid:${paid.id}", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("episode_paid:${newer.id}", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("feed_paid_notice").assertDoesNotExist()
        compose.onNodeWithTag("feed_paid_card_notice").assertDoesNotExist()
        compose.onNodeWithTag("episode:${paid.id}").performClick()
        assertEquals(paid.id, selected?.id)
        assertEquals(listOf(newer.id, paid.id, older.id), selectedSource.map { it.id })
        capture("mixed-inline-paid")
    }

    @Test fun paidOnlyShowHasAnEnabledNormalPlaybackRowInDarkTheme() {
        show(listOf(paid), dark = true)
        compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("episode:${paid.id}"))
        compose.onNodeWithTag("episode_paid:${paid.id}", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("episode:${paid.id}").assertIsEnabled().performClick()
        assertEquals(paid.id, selected?.id)
        compose.onNodeWithText("暂无可在此播放的免费单集").assertDoesNotExist()
        compose.onNodeWithTag("paid_episode_list").assertDoesNotExist()
        capture("paid-only-normal-list-dark")
    }

    @Test fun paidEpisodesParticipateInNormalSearch() {
        show(listOf(newer, paid, older), query = "付费单集")
        compose.onNodeWithTag("episode:${paid.id}").assertIsDisplayed()
        compose.onNodeWithTag("episode:${newer.id}").assertDoesNotExist()
        compose.onNodeWithTag("episode:${older.id}").assertDoesNotExist()
    }

    @Test fun freeEpisodeDoesNotHavePaidMarker() {
        show(listOf(newer))
        compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("episode:${newer.id}"))
        compose.onNodeWithTag("episode:${newer.id}").assertIsDisplayed()
        compose.onNodeWithTag("episode_paid:${newer.id}", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun bilibiliChargeExclusiveKeepsItsNormalPositionAndPlaybackAction() {
        val bilibili = Feed("bili-inline-ui", "https://space.bilibili.com/123", "B 站频道")
        val normal = newer.copy(feedId = bilibili.id, audioUrl = "https://www.bilibili.com/video/BV1234567890")
        val charge = paid.copy(feedId = bilibili.id, guid = "BV1234567891:p1", title = "充电专属视频",
            audioUrl = "https://www.bilibili.com/video/BV1234567891",
            compatibilityJson = """{"bilibili_charge_exclusive":true}""")
        show(listOf(normal, charge), currentFeed = bilibili)
        compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("episode:${charge.id}"))
        compose.onNodeWithTag("episode_paid:${charge.id}", useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithText("充电专属", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("episode_paid:${normal.id}", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("feed_paid_notice").assertDoesNotExist()
        compose.onNodeWithTag("episode:${charge.id}").assertIsEnabled().performClick()
        assertEquals(charge.id, selected?.id)
        assertEquals(listOf(normal.id, charge.id), selectedSource.map { it.id })
        capture("bilibili-charge-inline")
        compose.onNodeWithContentDescription("${charge.title}的更多操作").performClick()
        compose.onNodeWithText("前往小宇宙查看").assertDoesNotExist()
    }

    @Test fun bilibiliChargeBadgeIsVisibleInDarkTheme() {
        val bilibili = Feed("bili-dark-ui", "https://space.bilibili.com/123", "B 站频道")
        val charge = paid.copy(feedId = bilibili.id, title = "充电专属视频",
            audioUrl = "https://www.bilibili.com/video/BV1234567891",
            compatibilityJson = """{"bilibili_charge_exclusive":true}""")
        show(listOf(charge), dark = true, currentFeed = bilibili)
        compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("episode:${charge.id}"))
        compose.onNodeWithTag("episode_paid:${charge.id}", useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithText("充电专属", useUnmergedTree = true).assertIsDisplayed()
        capture("bilibili-charge-dark")
    }

    private fun capture(name: String) {
        val image = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        val directory = File(compose.activity.getExternalFilesDir(null), "paid-inline-screenshots").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
    }
}
