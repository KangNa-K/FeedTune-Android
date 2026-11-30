package cc.feedtune.android

import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.feedtune.android.data.FeedIdentity
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Synthetic archive -> real preview UI -> SQLite -> real MediaSession offline playback. */
@RunWith(AndroidJUnit4::class)
class LibraryTransferTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as FeedTuneApplication
    private val files = mutableListOf<File>()
    private val sourceUrl = "https://backup-fixture-${System.nanoTime()}.example.invalid/rss"
    private val playlistId = "transfer-fixture-list-${System.nanoTime()}"
    private val feedId = FeedIdentity.feedId(sourceUrl)

    @After fun cleanup() {
        runCatching {
            if (app.playback.state.value.isPlaying) app.playback.toggle()
            app.transfers.dismiss()
            runBlocking { app.repository.deleteFeed(feedId) }
        }
        files.forEach(File::delete)
    }

    @Test fun upgradePreviewConfirmDuplicateCorruptionAndOfflinePlayback() {
        runBlocking { if (app.repository.library.value.feeds.any { it.id == feedId }) app.repository.deleteFeed(feedId) }
        if (InstrumentationRegistry.getArguments().getString("upgradeFixture") == "true") {
            compose.waitUntil(10_000) { app.repository.library.value.feeds.any { it.title == "测试声音" } }
            val old = app.repository.library.value.episodes.first { it.title == "第1集 · 开始收听" }
            assertNotNull("v1 下载必须在升级后保留", old.localPath)
            assertTrue("v1 进度必须在升级后保留", old.positionMs >= 20_000)
            assertTrue(File(old.localPath!!).isFile)
        }
        compose.onNodeWithTag("navigation_settings").performClick()
        compose.onNodeWithTag("settings_category:资料库与存储").performClick()
        compose.onNodeWithTag("library_import_backup_zip").assertIsDisplayed()
        compose.onNodeWithTag("library_import_backup_directory").assertIsDisplayed()
        // Direct URI delivery below exercises the same action as the settings SAF callback.
        val archive = archive()
        compose.runOnIdle { app.transfers.prepareBackup(Uri.fromFile(archive).toString(), false) }
        compose.waitUntil(15_000) { app.transfers.state.value.preview != null || app.transfers.state.value.error != null }
        assertNull(app.transfers.state.value.error)
        compose.onNodeWithTag("transfer_preview").assertIsDisplayed()
        assertFalse(app.repository.library.value.feeds.any { it.id == feedId })
        capture("backup-preview")
        compose.onNodeWithTag("confirm_transfer").performClick()
        compose.waitUntil(15_000) { app.transfers.state.value.report != null || app.transfers.state.value.error != null }
        assertNull(app.transfers.state.value.error)
        compose.onNodeWithTag("transfer_close").performClick()
        compose.waitUntil(10_000) { app.repository.library.value.feeds.any { it.id == feedId } }
        val episodeId = FeedIdentity.episodeId(feedId, "synthetic-guid")
        compose.waitUntil(10_000) { app.repository.library.value.episodes.any { it.id == episodeId } }
        val episode = app.repository.library.value.episodes.single { it.id == episodeId }
        assertTrue(episode.favorite)
        assertEquals(3_345L, episode.positionMs)
        assertTrue(File(episode.localPath!!).length() > 44)
        assertEquals(listOf(episodeId), app.repository.library.value.playlists.single { it.id == playlistId }.episodeIds)

        compose.onAllNodesWithText("资料库")[0].performClick()
        compose.onNodeWithTag("playlist_manager_entry").performClick()
        compose.onNodeWithTag("playlist_manager").performScrollToNode(hasTestTag("imported_playlist:$playlistId"))
        compose.onNodeWithTag("imported_playlist:$playlistId").performClick()
        compose.onNodeWithTag("imported_playlist_detail").assertIsDisplayed()
        compose.onNodeWithTag("imported_playlist_detail").performScrollToNode(hasText("迁入离线声音"))
        compose.onNodeWithText("迁入离线声音").assertIsDisplayed()
        capture("imported-playlist")
        runBlocking {
            app.repository.setFavorite(episodeId, false)
            app.repository.saveProgress(episodeId, 2_000, 30_000)
        }
        compose.waitUntil(10_000) { app.repository.library.value.episodes.single { it.id == episodeId }.positionMs == 2_000L }

        compose.runOnIdle { app.transfers.prepareBackup(Uri.fromFile(archive).toString(), false) }
        compose.waitUntil(15_000) { app.transfers.state.value.preview != null }
        compose.onNodeWithTag("confirm_transfer").performClick()
        compose.waitUntil(15_000) { app.transfers.state.value.report != null }
        assertTrue(app.transfers.state.value.report!!.contains("新增 0"))
        val merged = app.repository.library.value.episodes.single { it.id == episodeId }
        assertFalse(merged.favorite)
        assertEquals(2_000L, merged.positionMs)
        compose.onNodeWithTag("transfer_close").performClick()

        compose.runOnIdle { app.playback.play(merged, listOf(merged)) }
        compose.waitUntil(15_000) { app.playback.state.value.episodeId == episodeId && app.playback.state.value.isPlaying }
        assertNull(app.playback.state.value.error)
        compose.runOnIdle { app.playback.toggle() }

        val counts = app.repository.library.value.let { it.feeds.size to it.episodes.size }
        compose.runOnIdle { app.transfers.prepareBackup(Uri.fromFile(archive(corrupted = true)).toString(), false) }
        compose.waitUntil(15_000) { app.transfers.state.value.error != null }
        assertNull(app.transfers.state.value.preview)
        assertEquals(counts, app.repository.library.value.let { it.feeds.size to it.episodes.size })
        compose.onNodeWithTag("transfer_close").performClick()
    }

    private fun archive(corrupted: Boolean = false): File {
        val date = "2026-11-26T08:00:00Z"
        val audio = wave(30)
        val resource = "resources/Downloads/synthetic.wav"
        val snapshot = JSONObject().put("version", 1).put("cursor", 0).put("server_time", date)
            .put("feeds", JSONArray().put(JSONObject().put("id", "ios-fixture-feed")
                .put("source_url", "ios-fixture-feed").put("feed_url", sourceUrl)
                .put("title", "迁入离线订阅").put("category", "podcast").put("changed_at", date)))
            .put("episodes", JSONArray().put(JSONObject().put("id", "ios-fixture-episode")
                .put("feed_id", "ios-fixture-feed").put("identity", "synthetic-guid").put("title", "迁入离线声音")
                .put("audio_url", "https://no-network.example.invalid/synthetic.wav").put("category", "podcast")
                .put("duration_seconds", 30).put("playback_position", 3.345).put("is_favorite", true).put("published_at", date)))
            .put("playlists", JSONArray().put(JSONObject().put("id", playlistId).put("name", "迁入测试列表")
                .put("member_kind", "episode").put("mode", "podcast").put("manual_sort_index", 0)))
            .put("playlist_entries", JSONArray().put(JSONObject().put("id", "transfer-fixture-entry")
                .put("playlist_id", playlistId).put("member_kind", "episode")
                .put("episode_id", "ios-fixture-episode").put("feed_id", "ios-fixture-feed").put("manual_sort_index", 0)))
        val manifest = JSONObject().put("archiveFormat", "cool.knj.rssmusic.library-backup").put("formatVersion", 1)
            .put("createdAt", date).put("snapshotData", Base64.getEncoder().encodeToString(snapshot.toString().toByteArray()))
            .put("episodeDetails", JSONArray().put(JSONObject().put("id", "ios-fixture-episode").put("feedID", "ios-fixture-feed")
                .put("identity", "synthetic-guid").put("downloadedRelativePath", "synthetic.wav").put("downloadedAt", date)))
            .put("files", JSONArray().put(JSONObject().put("path", resource).put("byteCount", audio.size)
                .put("sha256", MessageDigest.getInstance("SHA-256").digest(audio).joinToString("") { "%02x".format(it.toInt() and 255) })))
        return File(app.cacheDir, "transfer-test-${System.nanoTime()}.zip").also { file ->
            files += file
            ZipOutputStream(file.outputStream()).use { zip ->
                for ((path, bytes) in listOf("manifest.json" to manifest.toString().toByteArray(), resource to audio)) {
                    zip.putNextEntry(ZipEntry("fixture.feedtunebackup/$path"))
                    zip.write(if (corrupted && path == resource) ByteArray(audio.size) else bytes)
                    zip.closeEntry()
                }
            }
        }
    }

    private fun wave(seconds: Int): ByteArray {
        val samples = 16_000 * seconds
        return ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray())
            putInt(16).putShort(1).putShort(1).putInt(16_000).putInt(32_000).putShort(2).putShort(16)
            put("data".toByteArray()).putInt(samples * 2)
            repeat(samples) { putShort(0) }
        }.array()
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        val image = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        File(compose.activity.getExternalFilesDir(null), "$name.png").outputStream().use {
            image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        image.recycle()
    }
}
