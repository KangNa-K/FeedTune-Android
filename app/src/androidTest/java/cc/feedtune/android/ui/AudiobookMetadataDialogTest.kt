package cc.feedtune.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import cc.feedtune.android.FeedTuneApplication
import cc.feedtune.android.backup.DecodedBackup
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.data.AudiobookMatch
import cc.feedtune.android.data.AudiobookMetadataClient
import cc.feedtune.android.text.MetadataHttpResponse
import cc.feedtune.android.text.PublicMetadataTransport
import java.util.concurrent.CopyOnWriteArrayList
import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AudiobookMetadataDialogTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test fun ximalayaCanUseBookTitleForBlankQueryAndSelectionReturnsDraftMetadata() {
        val requests = CopyOnWriteArrayList<String>()
        var selected: AudiobookMatch? = null
        val client = AudiobookMetadataClient(PublicMetadataTransport { request ->
            requests += request.url.toString()
            if (request.url.encodedPath == "/revision/search") MetadataHttpResponse(200, XIMALAYA_RESULT)
            else MetadataHttpResponse(200, """{"ret":200,"data":{"mainInfo":{}}}""")
        })
        compose.setContent {
            MaterialTheme {
                AudiobookMetadataButton("《原始书名》有声小说", client = client, onSelect = { selected = it })
            }
        }

        compose.onNodeWithTag("audiobook_metadata_open").performClick()
        compose.onNodeWithTag("audiobook_metadata_source:XIMALAYA").assertIsDisplayed()
        compose.onNodeWithTag("audiobook_metadata_query").performTextClearance()
        compose.onNodeWithTag("audiobook_metadata_search").performScrollTo().performClick()
        compose.waitUntil(5_000) { requests.isNotEmpty() && compose.onAllNodes(
            androidx.compose.ui.test.hasTestTag("audiobook_metadata_candidate:XIMALAYA:book-1")
        ).fetchSemanticsNodes().isNotEmpty() }
        val searchRequest = requests.map { it.toHttpUrl() }.single { it.encodedPath == "/revision/search" }
        assertEquals("原始书名", searchRequest.queryParameter("kw"))

        compose.onNodeWithTag("audiobook_metadata_candidate:XIMALAYA:book-1").performScrollTo().performClick()
        compose.onNodeWithText("预览简介").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("audiobook_metadata_apply").performClick()
        compose.waitForIdle()
        assertEquals("喜马拉雅书名", selected?.title)
        assertEquals("预览简介", selected?.description)
    }

    @Test fun dramaPulseSourceAndQueryChangesDiscardOldCandidatesAndCancelDoesNotApply() {
        val requestedPaths = CopyOnWriteArrayList<String>()
        var selected: AudiobookMatch? = null
        val client = AudiobookMetadataClient(PublicMetadataTransport { request ->
            requestedPaths += request.url.encodedPath
            when (request.url.encodedPath) {
                "/revision/search" -> MetadataHttpResponse(200, XIMALAYA_RESULT)
                "/api/v1/search" -> MetadataHttpResponse(200, DRAMAPULSE_RESULT)
                "/api/v1/dramas/2" -> MetadataHttpResponse(200, """{"data":{"title":"剧脉书名"}}""")
                "/revision/album" -> MetadataHttpResponse(200, """{"ret":200,"data":{"mainInfo":{}}}""")
                else -> error("Unexpected request: ${request.url}")
            }
        })
        compose.setContent {
            MaterialTheme {
                AudiobookMetadataButton("原始书名", client = client, onSelect = { selected = it })
            }
        }

        compose.onNodeWithTag("audiobook_metadata_open").performClick()
        compose.onNodeWithTag("audiobook_metadata_search").performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(
            androidx.compose.ui.test.hasTestTag("audiobook_metadata_candidate:XIMALAYA:book-1")
        ).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("audiobook_metadata_candidate:XIMALAYA:book-1").performScrollTo().performClick()
        compose.onNodeWithTag("audiobook_metadata_source:DRAMAPULSE").performScrollTo().performClick()
        compose.onNodeWithTag("audiobook_metadata_candidate:XIMALAYA:book-1").assertDoesNotExist()
        compose.onNodeWithTag("audiobook_metadata_apply").assertIsNotEnabled()
        compose.onNodeWithTag("audiobook_metadata_search").performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(
            androidx.compose.ui.test.hasTestTag("audiobook_metadata_candidate:DRAMAPULSE:2")
        ).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf("/revision/search", "/revision/album", "/api/v1/search", "/api/v1/dramas/2"), requestedPaths.toList())

        compose.onNodeWithTag("audiobook_metadata_candidate:DRAMAPULSE:2").performScrollTo().performClick()
        compose.onNodeWithTag("audiobook_metadata_query").performScrollTo().performTextClearance()
        compose.onNodeWithTag("audiobook_metadata_candidate:DRAMAPULSE:2").assertDoesNotExist()
        compose.onNodeWithTag("audiobook_metadata_apply").assertIsNotEnabled()
        compose.onNodeWithTag("audiobook_metadata_search").performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("audiobook_metadata_candidate:DRAMAPULSE:2").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("audiobook_metadata_candidate:DRAMAPULSE:2").performScrollTo().performClick()
        compose.onNodeWithText("此结果没有简介，将保留当前简介。").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("取消", substring = false).performClick()
        compose.waitForIdle()
        assertNull("Cancelling a selected candidate must not apply it to the editor draft", selected)
        compose.onNodeWithTag("audiobook_metadata_open").performClick()
        compose.onNodeWithTag("audiobook_metadata_source:DRAMAPULSE").performClick()
        compose.onNodeWithTag("audiobook_metadata_search").performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("audiobook_metadata_candidate:DRAMAPULSE:2").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("audiobook_metadata_candidate:DRAMAPULSE:2").performScrollTo().performClick()
        compose.onNodeWithTag("audiobook_metadata_apply").performClick()
        compose.runOnIdle { assertEquals("剧脉书名", selected?.title) }
    }

    @Test fun selectedMatchStaysInDraftUntilSaveAndEditorCancelDiscardsIt() {
        val app = compose.activity.application as FeedTuneApplication
        val id = "metadata-ui-${UUID.randomUUID()}"
        val feed = Feed(id, "feedtune-backup:$id", "原始书名", mode = PlaybackMode.AUDIOBOOK)
        runBlocking {
            app.repository.restoreBackup(DecodedBackup(listOf(feed), emptyList(), emptyList()), emptyMap())
        }
        compose.waitUntil(5_000) { app.repository.library.value.feeds.any { it.id == id } }

        val client = AudiobookMetadataClient(PublicMetadataTransport { request ->
            if (request.url.encodedPath == "/revision/search") MetadataHttpResponse(200, XIMALAYA_RESULT)
            else MetadataHttpResponse(200, """{"ret":200,"data":{"mainInfo":{}}}""")
        })
        val editorOpen = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                if (editorOpen.value) FeedEditor(feed, metadataClient = client) { editorOpen.value = false }
            }
        }

        try {
            compose.onNodeWithTag("feed_editor_mode:AUDIOBOOK").assertIsDisplayed()
            compose.onNodeWithText("封面预览").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("audiobook_metadata_open").performScrollTo().performClick()
            compose.onNodeWithTag("audiobook_metadata_search").performScrollTo().performClick()
            compose.waitUntil(5_000) { compose.onAllNodes(
                androidx.compose.ui.test.hasTestTag("audiobook_metadata_candidate:XIMALAYA:book-1")
            ).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("audiobook_metadata_candidate:XIMALAYA:book-1").performScrollTo().performClick()
            compose.onNodeWithTag("audiobook_metadata_apply").performClick()

            compose.onNodeWithTag("feed_editor_title").assertTextContains("喜马拉雅书名")
            compose.onNodeWithTag("feed_editor_description").assertTextContains("预览简介")
            compose.onNodeWithTag("feed_editor_save").assertIsDisplayed()
            assertEquals("Selection edits only the visible draft", "原始书名",
                runBlocking { app.repository.committedLibrary(id).feeds.single().title })

            compose.onNodeWithTag("feed_editor_cancel").performClick()
            compose.waitUntil(5_000) { !editorOpen.value }
            assertEquals("Cancel must discard the unsaved metadata", "原始书名",
                runBlocking { app.repository.committedLibrary(id).feeds.single().title })

            compose.runOnIdle { editorOpen.value = true }
            compose.onNodeWithTag("feed_editor_title").assertTextContains("原始书名")
            compose.onNodeWithTag("audiobook_metadata_open").performScrollTo().performClick()
            compose.onNodeWithTag("audiobook_metadata_search").performScrollTo().performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("audiobook_metadata_candidate:XIMALAYA:book-1").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("audiobook_metadata_candidate:XIMALAYA:book-1").performScrollTo().performClick()
            compose.onNodeWithTag("audiobook_metadata_apply").performClick()
            compose.onNodeWithTag("feed_editor_save").performClick()
            compose.waitUntil(5_000) { !editorOpen.value }
            val saved = runBlocking { app.repository.committedLibrary(id).feeds.single() }
            assertEquals("喜马拉雅书名", saved.title)
            assertEquals("预览简介", saved.description)
        } finally {
            runBlocking { app.repository.deleteFeed(id) }
        }
    }

    private companion object {
        const val XIMALAYA_RESULT = """{"ret":200,"data":{"result":{"response":{"docs":[{"id":"book-1","title":"喜马拉雅书名","intro":"预览简介","cover_path":""}]}}}}"""
        const val DRAMAPULSE_RESULT = """{"dramas":[{"id":2,"title":"剧脉书名","cover_image_url":""}]}"""
    }
}
