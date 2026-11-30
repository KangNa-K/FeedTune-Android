package cc.feedtune.android

import android.os.SystemClock
import android.util.Log
import android.net.Uri
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.feedtune.android.core.PlaybackMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Opt-in live acceptance on the dedicated emulator; never run against the user's library. */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class ProviderPlaybackTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application as FeedTuneApplication

    @Test fun liveAvatarPreheatAndPlayThroughChannelUi() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveProviders") == "true")
        val validationId = UUID.randomUUID().toString()
        val sources = listOf(
            "https://space.bilibili.com/1479442448?feedtune_validation=$validationId",
            "https://www.xiaoyuzhoufm.com/podcast/66c0594c0ed65f2e6940fb6e?feedtune_validation=$validationId",
        )
        try {
            for ((index, source) in sources.withIndex()) {
                runBlocking { app.repository.importFeed(source, PlaybackMode.PODCAST, "起播验证 $index") }
                compose.waitUntil(120_000) { app.repository.library.value.feeds.any { it.sourceUrl == source } }
                val feed = app.repository.library.value.feeds.first { it.sourceUrl == source }
                val episode = app.repository.library.value.episodes.first { it.feedId == feed.id }
                val audioHost = Uri.parse(episode.audioUrl).host
                assertTrue("预期使用支持预热的直连音源，实际: $audioHost",
                    audioHost == "dts-api.xiaoyuzhoufm.com" || audioHost == "media.xyzcdn.net" ||
                        audioHost == "www.bilibili.com" || audioHost == "bilibili.com")
                if (index == 0) {
                    assertEquals("起播验证 0", feed.title)
                    assertTrue("频道必须使用 UP 头像", feed.artworkUrl?.contains("/bfs/face/") == true)
                    assertTrue("单集必须保留视频封面", episode.artworkUrl != feed.artworkUrl)
                    val avatarRequest = okhttp3.Request.Builder().url(feed.artworkUrl!!).build()
                    okhttp3.OkHttpClient().newCall(avatarRequest).execute().use {
                        assertTrue("头像应可通过网络下载", it.isSuccessful && it.body?.contentLength() != 0L)
                    }
                }
                compose.onNodeWithText("资料库").performClick()
                compose.onNodeWithTag("library_grid").performScrollToNode(hasTestTag("feed:${feed.id}"))
                compose.onNodeWithTag("feed:${feed.id}").performClick()
                compose.waitUntil(15_000) { app.downloads.hasAttemptedPlaybackPreheat(episode.id) }
                compose.waitUntil(15_000) { app.downloads.hasCompletedPlaybackPreheat(episode.id) }
                runBlocking { app.downloads.awaitPlaybackPrefetch() }
                val prefetched = app.downloads.hasPlaybackPrefix(episode.id)
                val cachedBytes = app.downloads.playbackPrefixBytes(episode.id)
                compose.onNodeWithTag("feed_detail_list").performScrollToNode(hasTestTag("episode:${episode.id}"))
                val started = SystemClock.elapsedRealtime()
                compose.onNodeWithTag("episode:${episode.id}").performClick()
                compose.waitUntil(60_000) { app.playback.state.value.episodeId == episode.id &&
                    app.playback.state.value.isPlaying && app.playback.state.value.durationMs > 0 }
                compose.waitUntil(10_000) { app.playback.state.value.positionMs > 300 }
                val elapsed = SystemClock.elapsedRealtime() - started
                assertTrue(app.playback.state.value.error == null)
                Log.i("FeedTuneProviderAcceptance", "provider=$index audioHost=$audioHost prefixCached=$prefetched cachedBytes=$cachedBytes tapToProgressMs=$elapsed")
                InstrumentationRegistry.getInstrumentation().runOnMainSync { app.playback.toggle() }
                compose.waitUntil(5_000) { !app.playback.state.value.isPlaying }
                val image = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
                java.io.File(app.getExternalFilesDir(null), "provider-$index.png").outputStream().use {
                    image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
                image.recycle()
            }
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                if (app.playback.state.value.isPlaying) app.playback.toggle()
            }
            runBlocking {
                app.repository.library.value.feeds.filter { it.sourceUrl in sources }
                    .forEach { app.repository.deleteFeed(it.id) }
            }
        }
    }
}
