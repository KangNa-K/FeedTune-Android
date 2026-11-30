package cc.feedtune.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Run after FirstPlaybackTest with preserveFixture=true and an external force-stop. */
@RunWith(AndroidJUnit4::class)
class RestoredPlaybackTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application as FeedTuneApplication
    private var originalDockPlayer: Boolean? = null

    @Before fun prepareMiniPlayer() {
        originalDockPlayer = runBlocking { app.settings.awaitLoaded().dockPlayer }
        // FirstPlayback restores the user's preference before its process is stopped.
        // Set this independently so cold launch still verifies the real saved queue.
        app.settings.update { it.copy(dockPlayer = false) }
        compose.waitUntil(10_000) { !app.settings.settings.value.dockPlayer }
        assertTrue("MiniPlayer setup must be persisted", !runBlocking { app.settings.awaitLoaded().dockPlayer })
    }

    @After fun restoreDockingPreference() {
        originalDockPlayer?.let { original ->
            app.settings.update { it.copy(dockPlayer = original) }
            compose.waitUntil(10_000) { app.settings.settings.value.dockPlayer == original }
            assertEquals("Docking preference must be restored", original,
                runBlocking { app.settings.awaitLoaded().dockPlayer })
        }
    }

    @Test fun coldLaunchRestoresCheckpointAndReplaysDownloadedAudioWithoutServer() {
        org.junit.Assume.assumeTrue("需先保留样例并由外部停止应用进程", 
            androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("restoreFixture") == "true")
        compose.waitUntil(15_000) {
            app.repository.library.value.episodes.any { it.title == "第1集 · 开始收听" } &&
                app.playback.state.value.title == "第1集 · 开始收听"
        }
        val episode = app.repository.library.value.episodes.first { it.title == "第1集 · 开始收听" }
        assertTrue(java.io.File(episode.localPath!!).isFile)
        assertTrue(app.playback.state.value.positionMs >= 20_000)
        assertTrue(!app.playback.state.value.isPlaying)
        compose.onNodeWithTag("mini_player").assertIsDisplayed()
        compose.runOnIdle { app.playback.toggle() }
        compose.waitUntil(15_000) { app.playback.state.value.isPlaying }
        assertEquals(episode.id, app.playback.state.value.episodeId)
        compose.runOnIdle { app.playback.toggle() }
        val fixtures = app.repository.library.value.feeds.filter { it.title == "测试声音" }
        runBlocking { fixtures.forEach { app.repository.deleteFeed(it.id) } }
        compose.waitUntil(10_000) { app.playback.state.value.episodeId == null }
    }
}
