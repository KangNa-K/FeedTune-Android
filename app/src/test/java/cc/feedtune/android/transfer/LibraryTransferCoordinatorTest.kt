package cc.feedtune.android.transfer

import android.content.Context
import android.net.Uri
import androidx.room.Room
import cc.feedtune.android.backup.SyntheticIosBackup
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.core.TransferState
import cc.feedtune.android.data.FeedFetcher
import cc.feedtune.android.data.FeedResponse
import cc.feedtune.android.data.FeedValidators
import cc.feedtune.android.data.LibraryDatabase
import cc.feedtune.android.data.ParsedEpisode
import cc.feedtune.android.data.ParsedFeed
import cc.feedtune.android.data.RoomLibraryRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LibraryTransferCoordinatorTest {
    private lateinit var context: Context
    private lateinit var database: LibraryDatabase
    private lateinit var repository: RoomLibraryRepository
    private lateinit var scope: CoroutineScope
    private lateinit var transfers: LibraryTransferCoordinator
    private val sources = mutableListOf<File>()
    private val fetched = CopyOnWriteArrayList<String>()
    private val fetchedTitles = CopyOnWriteArrayList<String?>()
    private var fetchGate: suspend (String) -> Unit = {}

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        repository = RoomLibraryRepository(database, object : FeedFetcher {
            override suspend fun fetch(sourceUrl: String, validators: FeedValidators): FeedResponse {
                fetched += sourceUrl
                fetchGate(sourceUrl)
                if (sourceUrl.contains("failed")) throw IOException("https://secret.example/token=private")
                return FeedResponse.Content(ParsedFeed(sourceUrl, episodes = listOf(
                    ParsedEpisode("same-guid", "合成声音", "https://audio.example.invalid/one.mp3"),
                )), FeedValidators())
            }

            override suspend fun fetch(sourceUrl: String, validators: FeedValidators, titleHint: String?): FeedResponse {
                fetchedTitles += titleHint
                return fetch(sourceUrl, validators)
            }
        }, importAssetDirectory = File(context.filesDir, "restored_resources"))
        scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        transfers = LibraryTransferCoordinator(context, repository, scope)
    }

    @After fun teardown() {
        scope.cancel()
        repository.close()
        sources.forEach(File::delete)
        File(context.cacheDir, "library_transfers").deleteRecursively()
        File(context.filesDir, "restored_resources").deleteRecursively()
    }

    private fun source(extension: String, bytes: ByteArray): String {
        val file = File(context.cacheDir, "transfer-${UUID.randomUUID()}.$extension").apply { writeBytes(bytes) }
        sources += file
        return Uri.fromFile(file).toString()
    }

    private fun opml(vararg paths: String) = source("opml", ("<opml><body>" +
        paths.joinToString("") { "<outline title=\"$it\" xmlUrl=\"https://$it.example.invalid/feed\"/>" } +
        "</body></opml>").toByteArray())

    private suspend fun state(predicate: (TransferState) -> Boolean) =
        withTimeout(15_000) { transfers.state.first(predicate) }

    @Test fun opmlPreviewDoesNotFetchAndPartialFailuresKeepSuccessfulImports() = runBlocking {
        transfers.prepareOpml(opml("one", "one", "failed", "two"), PlaybackMode.MUSIC)
        val preview = state { it.preview != null }.preview!!
        assertEquals(3, preview.feedCount)
        assertTrue(fetched.isEmpty())
        assertTrue(database.libraryDao().allFeeds().isEmpty())
        transfers.confirmImport()
        val report = state { it.report != null }.report!!
        assertTrue(report, report.contains("新增 2"))
        assertTrue(report, report.contains("失败 1"))
        assertTrue(report, report.contains("failed：网络请求失败或订阅格式无法解析"))
        assertFalse(report.contains("secret"))
        assertEquals(listOf("failed", "one", "two"), fetchedTitles.filterNotNull().sorted())
        assertEquals(2, database.libraryDao().allFeeds().size)
        assertTrue(database.libraryDao().allFeeds().all { it.mode == PlaybackMode.MUSIC.name })
    }

    @Test fun cancellingBatchKeepsCompletedFeedsAndDoesNotImportRemainingSources() = runBlocking {
        val blocked = Channel<Unit>(Channel.UNLIMITED)
        val release = CompletableDeferred<Unit>()
        fetchGate = { url ->
            if (url != "https://one.example.invalid/feed") {
                blocked.send(Unit)
                release.await()
            }
        }
        val document = opml("one", "slow", "three", "four", "five", "six", "seven")
        transfers.prepareOpml(document, PlaybackMode.PODCAST)
        state { it.preview != null }
        transfers.confirmImport()
        withTimeout(15_000) { repeat(4) { blocked.receive() } }
        state { it.message.contains("1/7") }
        transfers.cancel()
        val report = state { it.report != null }.report!!
        assertTrue(report.contains("已取消"))
        assertTrue(report, report.contains("已新增 1"))
        assertFalse(report, report.contains("资料库未更改"))
        assertEquals(1, database.libraryDao().allFeeds().size)
        assertEquals(5, fetched.size)

        // A new import after cancellation must not inherit an old worker or lose the saved source.
        withTimeout(15_000) { scope.coroutineContext[kotlinx.coroutines.Job]!!.children.toList().forEach { it.join() } }
        release.complete(Unit)
        fetchGate = {}
        transfers.prepareOpml(document, PlaybackMode.MUSIC)
        state { it.preview != null }
        transfers.confirmImport()
        val retry = state { it.report != null }.report!!
        assertTrue(retry, retry.contains("新增 6"))
        assertTrue(retry, retry.contains("已有 1"))
        val feeds = database.libraryDao().allFeeds()
        assertEquals(7, feeds.size)
        assertEquals(PlaybackMode.PODCAST.name, feeds.single { it.title.contains("one.") }.mode)
        assertEquals(6, feeds.count { it.mode == PlaybackMode.MUSIC.name })
    }

    @Test fun batchUsesFourSlotsAndRefillsBeforeASlowSourceFinishes() = runBlocking {
        val names = (1..8).map { "feed$it" }
        val releases = names.associateWith { CompletableDeferred<Unit>() }
        val started = Channel<String>(Channel.UNLIMITED)
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        fetchGate = { url ->
            val name = Uri.parse(url).host!!.substringBefore('.')
            val count = active.incrementAndGet()
            maximum.updateAndGet { maxOf(it, count) }
            try {
                started.send(name)
                releases.getValue(name).await()
            } finally { active.decrementAndGet() }
        }
        try {
            transfers.prepareOpml(opml(*names.toTypedArray()), PlaybackMode.PODCAST)
            state { it.preview != null }
            transfers.confirmImport()
            val initial = withTimeout(15_000) { List(4) { started.receive() } }
            assertEquals(names.take(4).toSet(), initial.toSet())
            assertEquals(4, active.get())
            assertEquals(4, fetched.size)

            releases.getValue(initial.last()).complete(Unit)
            assertEquals("feed5", withTimeout(15_000) { started.receive() })
            state { it.message.contains("1/8") }
            assertEquals(1, database.libraryDao().allFeeds().size)
            assertEquals(4, active.get())
            releases.values.forEach { it.complete(Unit) }

            val report = state { it.report != null }.report!!
            assertTrue(report, report.contains("新增 8"))
            assertEquals(8, database.libraryDao().allFeeds().size)
            assertEquals(8, fetched.size)
            assertEquals(4, maximum.get())
        } finally { releases.values.forEach { it.complete(Unit) } }
    }

    @Test fun parallelFailuresStayInDocumentOrderAndDoNotStopOtherSources() = runBlocking {
        val lastFailedStarted = CompletableDeferred<Unit>()
        fetchGate = { url ->
            when {
                url.contains("failed-first") -> lastFailedStarted.await()
                url.contains("failed-last") -> lastFailedStarted.complete(Unit)
            }
        }
        transfers.prepareOpml(opml("failed-first", "one", "failed-last", "two", "three"), PlaybackMode.MUSIC)
        state { it.preview != null }
        transfers.confirmImport()
        val report = state { it.report != null }.report!!
        assertTrue(report, report.contains("新增 3"))
        assertTrue(report, report.contains("失败 2"))
        assertTrue(report, report.indexOf("failed-first：") < report.indexOf("failed-last："))
        assertFalse(report, report.contains("secret"))
        assertEquals(3, database.libraryDao().allFeeds().size)
    }

    @Test fun existingSourceSkipsTheNetworkDuringConcurrentImport() = runBlocking {
        val original = "https://one.example.invalid/feed"
        repository.importFeed(original, PlaybackMode.PODCAST)
        fetched.clear()
        fetchedTitles.clear()
        transfers.prepareOpml(opml("one", "two", "three"), PlaybackMode.MUSIC)
        state { it.preview != null }
        transfers.confirmImport()
        val report = state { it.report != null }.report!!
        assertTrue(report, report.contains("新增 2"))
        assertTrue(report, report.contains("已有 1"))
        assertFalse(fetched.contains(original))
        assertEquals(2, fetched.size)
        assertEquals(PlaybackMode.PODCAST.name, database.libraryDao().feedByUrl(original)!!.mode)
    }

    @Test fun verifiedBackupWaitsForConfirmationAndWritesDurableOfflineAsset() = runBlocking {
        val bytes = SyntheticIosBackup.zip()
        transfers.prepareBackup(source("zip", bytes), false)
        val preview = state { it.preview != null || it.error != null }
        assertNull(preview.error)
        assertEquals(1, preview.preview!!.offlineCount)
        assertTrue(database.libraryDao().allFeeds().isEmpty())
        assertFalse(File(context.filesDir, "restored_resources").exists())
        transfers.confirmImport()
        state { it.report != null || it.error != null }.let { assertNull(it.error) }
        // The report is published before cleanup; assertions must observe the completed import.
        withTimeout(15_000) { scope.coroutineContext[kotlinx.coroutines.Job]!!.children.toList().forEach { it.join() } }
        val episode = database.libraryDao().allEpisodes().single()
        val local = File(episode.localPath!!)
        assertTrue(local.isFile)
        assertEquals("synthetic audio", local.readText())
        assertEquals(12_345L, episode.positionMs)
        assertFalse(episode.favorite)
        assertTrue(episode.saved)
        val cover = File(Uri.parse(database.libraryDao().allFeeds().single().customArtworkUrl!!).path!!)
        assertTrue("The successful-import cleanup must retain custom artwork", cover.isFile)
        assertEquals("synthetic cover", cover.readText())
        transfers.prepareBackup(source("zip", bytes), false)
        state { it.preview != null || it.error != null }.let { assertNull(it.error) }
        withTimeout(15_000) { scope.coroutineContext[kotlinx.coroutines.Job]!!.children.toList().forEach { it.join() } }
        assertTrue("Preparing another import must retain the current library's cover", cover.isFile)
        assertTrue(fetched.isEmpty())
    }

    @Test fun corruptedResourceFailsBeforePreviewAndKeepsExistingLibraryUntouched() = runBlocking {
        repository.importFeed("https://existing.example.invalid/feed", PlaybackMode.PODCAST)
        val resources = SyntheticIosBackup.resources()
        val manifest = SyntheticIosBackup.manifest(resources = resources)
        resources[SyntheticIosBackup.AUDIO] = "corrupted audio".toByteArray()
        transfers.prepareBackup(source("zip", SyntheticIosBackup.zip(manifest, resources)), false)
        val error = state { it.error != null }
        assertNull(error.preview)
        assertEquals(1, database.libraryDao().allFeeds().size)
        assertEquals(1, database.libraryDao().allEpisodes().size)
        assertFalse(File(context.filesDir, "restored_resources").exists())
    }
}
