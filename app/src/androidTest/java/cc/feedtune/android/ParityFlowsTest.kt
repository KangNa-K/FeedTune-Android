package cc.feedtune.android

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import cc.feedtune.android.automation.AutomationSettings
import cc.feedtune.android.automation.AutomationSettingsStore
import cc.feedtune.android.backup.BackupExporter
import cc.feedtune.android.backup.BackupPackageReader
import cc.feedtune.android.backup.DecodedBackup
import cc.feedtune.android.core.*
import cc.feedtune.android.data.*
import cc.feedtune.android.settings.AppSettings
import cc.feedtune.android.settings.LibraryLayout
import cc.feedtune.android.settings.LibraryLayoutStore
import cc.feedtune.android.settings.SeedSource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Device integration with real on-disk Room and production UI. All sources are in-memory;
 * no public provider, account, audio server, SMS, or network request is needed by these flows.
 */
@RunWith(AndroidJUnit4::class)
class ParityFlowsTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application as FeedTuneApplication
    private val prefix = "Parity-${UUID.randomUUID().toString().take(8)}"
    private val repositories = mutableListOf<RoomLibraryRepository>()
    private val databaseNames = mutableSetOf<String>()
    private val ownedFeeds = mutableSetOf<String>()
    private val ownedLists = mutableSetOf<String>()
    private lateinit var originalSettings: AppSettings
    private lateinit var originalAutomation: AutomationSettings
    private lateinit var originalLayouts: Map<PlaybackMode, LibraryLayout>
    private val files by lazy { File(app.cacheDir, prefix).apply { mkdirs() } }

    @Before fun prepare() {
        originalSettings = runBlocking { app.settings.awaitLoaded() }
        originalAutomation = runBlocking { AutomationSettingsStore.get(app).loaded() }
        originalLayouts = LibraryLayoutStore.get(app).layouts.value.toMap()
        compose.runOnIdle {
            if (app.playback.state.value.isPlaying) app.playback.toggle()
            // Each test starts from reachable, default library entries without changing other data.
            LibraryLayoutStore.get(app).update(PlaybackMode.PODCAST) { LibraryLayout() }
        }
        app.settings.update { it.copy(reducedMotion = true, seedSource = SeedSource.FIXED, dockPlayer = false, resumeOnStart = false) }
        compose.waitUntil(10_000) { app.settings.settings.value.let { it.reducedMotion && !it.dockPlayer && !it.resumeOnStart } }
    }

    @After fun cleanUp() {
        repositories.toList().forEach(::close)
        runBlocking {
            app.repository.organization.snapshot.value.tags.filter { it.name.startsWith(prefix) && it.deletedAt == null }
                .forEach { app.repository.organization.deleteTag(it.id) }
            app.repository.organization.snapshot.value.smartLists.filter { it.name.startsWith(prefix) && it.deletedAt == null }
                .forEach { app.repository.organization.deleteSmartList(it.id) }
            ownedLists.forEach { app.repository.deletePlaylist(it) }
            ownedFeeds.forEach { app.repository.deleteFeed(it) }
            if (::originalAutomation.isInitialized) AutomationSettingsStore.get(app).update { originalAutomation }
            AutomationSettingsStore.get(app).pruneFeeds(app.repository.committedLibrary().feeds.map { it.id }.toSet())
        }
        if (::originalLayouts.isInitialized) compose.runOnIdle {
            originalLayouts.forEach { (mode, value) -> LibraryLayoutStore.get(app).update(mode) { value } }
        }
        if (::originalSettings.isInitialized) {
            app.settings.update { originalSettings }
            compose.waitUntil(10_000) { app.settings.settings.value == originalSettings }
        }
        databaseNames.forEach { app.deleteDatabase(it) }
        files.deleteRecursively()
    }

    @Test fun roomRestoreReopenAndDirectoryRoundTripKeepStateTextResourcesAndStatistics() = runBlocking {
        val fetcher = MemoryFeedFetcher()
        val name = "$prefix-restore.db"
        var repository = repository(name, fetcher)
        val feeds = PlaybackMode.entries.map { mode ->
            Feed("$prefix-${mode.name}", "https://parity.example.invalid/$prefix/${mode.name}.xml", "$prefix ${mode.label}", mode = mode)
        }
        val incoming = feeds.mapIndexed { index, feed -> Episode("ios-$index", feed.id, "same-guid", "$prefix episode $index",
            "https://audio.example.invalid/$index.wav", durationSeconds = 90.0, favorite = index == 0,
            saved = index == 1, positionMs = 12_345, changedAt = 1_790_000_000_000L) }
        val episodeIDs = incoming.associate { it.id to FeedIdentity.episodeId(it.feedId, it.guid) }
        val offline = File(files, "offline.wav").apply { writeBytes(ByteArray(128) { 1 }) }
        val tag = OrganizationTag(name = "$prefix restored", modeRaw = PlaybackMode.PODCAST.organizationRaw,
            itemIDs = setOf(organizationFeedID(feeds[0].id)), isPinned = true)
        val document = EpisodeDocument(incoming[0].id, listOf(TextCue("保留说话人与时间", 100, 900, speaker = "Speaker 1")),
            listOf(Chapter("开场", 0)), offsetMs = -175, source = "local:fixture.json")
        val collection = LibraryPlaylist("$prefix-imported", "$prefix collection", PlaybackMode.PODCAST, feedIds = listOf(feeds[0].id))
        val content = DecodedBackup(feeds, incoming, listOf(collection),
            episodeDownloads = mapOf(incoming[0].id to "resources/Downloads/offline.wav"),
            documents = listOf(document), listening = listOf(ListeningRecord(episodeId = incoming[0].id, mode = PlaybackMode.PODCAST,
                startedAt = 1_790_000_000_000, listenedMs = 7_000, portableId = UUID.randomUUID().toString(),
                deviceId = UUID.randomUUID().toString(), sessionId = UUID.randomUUID().toString(),
                feedId = feeds[0].id, feedTitle = feeds[0].title)),
            organizationJson = OrganizationJson.encode(OrganizationSnapshot(tags = listOf(tag))))
        val resources = mapOf("resources/Downloads/offline.wav" to offline.absolutePath)
        val first = repository.restoreBackup(content, resources)
        assertEquals(3, first.feedsAdded); assertEquals(3, first.episodesAdded)
        awaitLibrary(repository) { it.episodes.size == 3 }
        val podcastID = episodeIDs.getValue(incoming[0].id)
        repository.setFavorite(podcastID, false)
        repository.saveProgress(podcastID, 23_456, 90_000)
        val repeated = repository.restoreBackup(content, resources)
        assertEquals(0, repeated.feedsAdded); assertEquals(0, repeated.episodesAdded); assertEquals(0, repeated.playlistsAdded)
        close(repository)
        repository = repository(name, fetcher)
        val reopened = awaitLibrary(repository) { it.episodes.size == 3 }
        assertEquals(3, reopened.episodes.map { it.id }.toSet().size) // identical GUIDs across modes never collide.
        assertFalse(reopened.episodes.single { it.id == podcastID }.favorite)
        assertEquals(23_456L, reopened.episodes.single { it.id == podcastID }.positionMs)
        assertTrue(reopened.episodes.single { it.feedId == feeds[1].id }.saved)
        assertFalse(reopened.episodes.single { it.feedId == feeds[1].id }.favorite)
        assertEquals(offline.canonicalPath, reopened.episodes.single { it.id == podcastID }.localPath)
        val snapshot = repository.exportSnapshot()
        assertEquals("Speaker 1", snapshot.features.documents.getValue(podcastID).cues.single().speaker)
        assertEquals(-175L, snapshot.features.documents.getValue(podcastID).offsetMs)
        assertEquals(1, snapshot.features.listening.size)
        assertEquals(listOf(feeds[0].id), snapshot.library.playlists.single().feedIds)
        assertTrue(OrganizationJson.decode(snapshot.organizationJson!!).tags.single().isPinned)

        val directory = File(files, "roundtrip.feedtunebackup")
        BackupExporter.writeDirectory(snapshot, directory, BackupExporter.Options(includeDownloads = true))
        val prepared = BackupPackageReader.validateDirectory(directory)
        val target = repository("$prefix-roundtrip.db", fetcher)
        target.restoreBackup(prepared.content, prepared.content.resources.associate { it.path to File(prepared.root, it.path).absolutePath })
        val roundtrip = target.exportSnapshot()
        val roundtripPodcast = roundtrip.library.episodes.single { it.guid == "same-guid" && it.feedId == roundtrip.library.feeds.single { f -> f.mode == PlaybackMode.PODCAST }.id }
        assertFalse(roundtripPodcast.favorite)
        assertEquals(23_456L, roundtripPodcast.positionMs)
        assertTrue(File(roundtripPodcast.localPath!!).isFile)
        assertEquals("Speaker 1", roundtrip.features.documents.getValue(roundtripPodcast.id).cues.single().speaker)
        assertEquals(-175L, roundtrip.features.documents.getValue(roundtripPodcast.id).offsetMs)
        assertEquals("开场", roundtrip.features.documents.getValue(roundtripPodcast.id).chapters.single().title)
        assertEquals(7_000L, roundtrip.features.listening.single().listenedMs)
        target.deleteFeed(roundtripPodcast.feedId)
        val retained = target.exportSnapshot().features.listening.single()
        assertEquals(feeds[0].title, retained.feedTitle)
        assertEquals(7_000L, retained.listenedMs)
        assertTrue("Restore/export must never fetch source URLs", fetcher.requests.isEmpty())
    }

    @Test fun customChannelOverridesSurvivePublisherRefreshAndCanBeReset() = runBlocking {
        val fetcher = MemoryFeedFetcher()
        val source = "https://parity.example.invalid/$prefix/feed.xml"
        val chapter = ParsedEpisode("stable", "Publisher episode", "https://audio.example.invalid/one.wav", durationSeconds = 60.0)
        fetcher.response = ParsedFeed("Publisher title", "Publisher description", artworkUrl = "https://cover.example.invalid/old.png", episodes = listOf(chapter))
        var repository = repository("$prefix-custom.db", fetcher)
        repository.importFeed(source, PlaybackMode.PODCAST)
        val id = FeedIdentity.feedId(source)
        val episodeID = FeedIdentity.episodeId(id, chapter.guid)
        repository.saveProgress(episodeID, 15_000, 60_000)
        repository.editFeed(id, "$prefix custom title", "My description", "https://cover.example.invalid/custom.png", source, PlaybackMode.PODCAST)
        fetcher.response = ParsedFeed("Changed publisher", "Changed publisher description", artworkUrl = "https://cover.example.invalid/new.png",
            episodes = listOf(chapter.copy(title = "Updated episode"), chapter.copy(guid = "new", title = "New episode")))
        repository.refreshFeed(id)
        val snapshot = repository.exportSnapshot().library
        val customized = snapshot.feeds.single()
        assertEquals("$prefix custom title", customized.title)
        assertEquals("My description", customized.description)
        assertEquals("https://cover.example.invalid/custom.png", customized.artworkUrl)
        assertEquals(2, snapshot.episodes.size)
        assertEquals(15_000L, snapshot.episodes.single { it.id == episodeID }.positionMs)
        close(repository)
        repository = repository("$prefix-custom.db", fetcher)
        assertEquals("$prefix custom title", awaitLibrary(repository) { it.feeds.isNotEmpty() }.feeds.single().title)
        repository.editFeed(id, null, null, null, source, PlaybackMode.PODCAST)
        val reset = repository.exportSnapshot().library.feeds.single()
        assertEquals("Changed publisher", reset.title)
        assertEquals("Changed publisher description", reset.description)
        assertEquals("https://cover.example.invalid/new.png", reset.artworkUrl)
        assertEquals(listOf(source, source), fetcher.requests)
    }

    @Test fun removedOrganizationFeaturesStayAbsentAfterRestoringLegacyData() {
        seedUi()
        selectMode(PlaybackMode.PODCAST)
        val tagID = runBlocking { app.repository.organization.createTag("$prefix legacy", PlaybackMode.PODCAST) }
        runBlocking {
            app.repository.organization.setTagPinned(tagID, true)
            app.repository.organization.saveSmartList(OrganizationSmartList(name = "$prefix legacy rule", modeRaw = "podcast"))
        }
        compose.onNodeWithTag("navigation_home").performClick()
        compose.onNodeWithTag("home_organization_shortcuts").assertDoesNotExist()
        compose.onNodeWithText("智能列表与标签", substring = false).assertDoesNotExist()
        compose.onNodeWithTag("navigation_library").performClick()
        compose.onNodeWithTag("library_grid").assertIsDisplayed()
        compose.onNodeWithTag("organization_entry").assertDoesNotExist()
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("organization_entry").assertDoesNotExist()
        // Deprecated organization data still round-trips through backups without restoring UI.
        val legacy = OrganizationJson.decode(runBlocking { app.repository.exportSnapshot() }.organizationJson!!)
        assertTrue(legacy.tags.any { it.id == tagID })
    }

    @Test fun localAndImportedCollectionsUseTheSameEditableUiAndPersistMembers() {
        val fixture = seedUi()
        val local = runBlocking {
            app.repository.createPlaylist("$prefix local", PlaybackMode.PODCAST).also {
                ownedLists += it
                app.repository.setPlaylistItems(it, listOf(fixture.episodes[0].id, fixture.episodes[1].id))
            }
        }
        for ((id, icon) in listOf(local to "🎧", fixture.importedID to "📚")) {
            openPlaylist(id)
            compose.onNodeWithTag("playlist_detail").performScrollToNode(hasText("封面、图标与可见性"))
            compose.onNodeWithText("封面、图标与可见性").performClick()
            val renamed = "$prefix edited ${if (id == local) "local" else "imported"}"
            compose.onNode(hasText("名称") and hasSetTextAction()).performTextReplacement(renamed)
            compose.onNode(hasText("图标 / 表情") and hasSetTextAction()).performScrollTo().performTextReplacement(icon)
            compose.onNode(isToggleable() and hasAnySibling(hasText("显示在首页"))).performScrollTo().performClick()
            compose.onNodeWithText("保存", substring = false).performClick()
            compose.waitUntil(10_000) { app.repository.features.value.playlists.any { it.id == id && it.title == renamed && it.icon == icon && !it.isVisible } }
            if (id == local) {
                detailClick("playlist_add_items")
                compose.onNodeWithTag("playlist_item_picker").performScrollToNode(hasTestTag("playlist_item_choice:${fixture.episodes[0].id}"))
                compose.onNodeWithTag("playlist_item_choice:${fixture.episodes[0].id}").performClick()
                compose.onNodeWithText("保存 (1)").performClick()
                compose.waitUntil(10_000) { playlist(id).episodeIds == listOf(fixture.episodes[1].id) }
            } else {
                detailClick("playlist_manage_feeds")
                compose.onNode(isToggleable() and hasAnySibling(hasText(fixture.feeds[1].title))).performScrollTo().performClick()
                compose.onNodeWithTag("collection_save_feeds").performClick()
                compose.waitUntil(10_000) { playlist(id).feedIds == fixture.feeds.map { it.id } }
            }
            compose.activityRule.scenario.recreate()
            compose.onNodeWithTag("playlist_detail").assertIsDisplayed()
            assertEquals(icon, playlist(id).icon)
            assertFalse(playlist(id).isVisible)
        }
        val committed = runBlocking { app.repository.exportSnapshot() }
        assertEquals(listOf(fixture.episodes[1].id), committed.features.playlists.single { it.id == local }.episodeIds)
        val imported = committed.library.playlists.single { it.id == fixture.importedID }
        assertEquals(fixture.feeds.map { it.id }, imported.feedIds)
        assertEquals("📚", imported.icon)
        assertFalse(imported.isVisible)
    }

    @Test fun automationAndLayoutSettingsAreReachableAndPersistWithoutEnqueuingHistory() {
        val fixture = seedUi()
        selectMode(PlaybackMode.PODCAST)
        compose.onNodeWithTag("navigation_settings").performClick()
        compose.onNodeWithText("自动化与下载", substring = false).performScrollTo().performClick()
        compose.onNodeWithTag("automation_refresh_now").assertIsDisplayed()
        compose.onNode(hasText("搜索频道或书籍") and hasSetTextAction()).performScrollTo().performTextInput(prefix)
        val automatic = compose.onNodeWithTag("auto_download:${fixture.feeds[0].id}")
        automatic.performScrollTo().assertIsOff().performClick()
        val store = AutomationSettingsStore.get(app)
        compose.waitUntil(10_000) { fixture.feeds[0].id in store.settings.value.autoDownloadFeedIds }
        val checkpoint = runBlocking { store.checkpoints().getValue(fixture.feeds[0].id) }
        assertEquals(fixture.episodes.filter { it.feedId == fixture.feeds[0].id }.map { it.id }.toSet(), checkpoint.knownIds)
        assertTrue("Enabling auto-download must not enqueue the historical catalog", checkpoint.downloadIds.isEmpty())
        assertTrue(fixture.episodes.none { it.id in app.downloads.downloads.value })
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("auto_download:${fixture.feeds[0].id}").performScrollTo().assertIsOn()
        if (compose.onAllNodesWithContentDescription("返回设置分类").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithContentDescription("返回设置分类").performClick()
        }
        compose.onNode(hasText("资料库与存储", substring = false) and hasClickAction()).performScrollTo().performClick()
        compose.onNode(isToggleable() and hasAnySibling(hasText("使用自定首页板块"))).performScrollTo().performClick()
        compose.onNode(hasText("列表", substring = false) and hasClickAction()).performScrollTo().performClick()
        val layouts = LibraryLayoutStore.get(app)
        assertTrue(layouts.layouts.value.getValue(PlaybackMode.PODCAST).customizedHome)
        assertEquals(1, layouts.layouts.value.getValue(PlaybackMode.PODCAST).columns)
        assertEquals(originalLayouts.getValue(PlaybackMode.MUSIC), layouts.layouts.value.getValue(PlaybackMode.MUSIC))
        compose.onNodeWithTag("navigation_home").performClick()
        compose.onNodeWithTag("configured_home").assertIsDisplayed()
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("configured_home").assertIsDisplayed()
        assertEquals(1, layouts.layouts.value.getValue(PlaybackMode.PODCAST).columns)
    }

    private fun repository(name: String, fetcher: MemoryFeedFetcher): RoomLibraryRepository {
        databaseNames += name
        return RoomLibraryRepository(Room.databaseBuilder(app, LibraryDatabase::class.java, name).build(), fetcher)
            .also { repositories += it }
    }
    private fun close(repository: RoomLibraryRepository) { repositories.remove(repository); repository.close() }
    private suspend fun awaitLibrary(repository: RoomLibraryRepository, predicate: (LibrarySnapshot) -> Boolean): LibrarySnapshot =
        withTimeout(15_000) { repository.library.first(predicate) }

    private data class UiFixture(val feeds: List<Feed>, val episodes: List<Episode>, val importedID: String)
    private fun seedUi(): UiFixture {
        val feeds = (0..1).map { Feed("$prefix-feed-$it", "feedtune-backup:$prefix/$it", "$prefix 频道 $it") }
        val incoming = feeds.flatMapIndexed { feedIndex, feed -> (0..1).map { index ->
            Episode("$prefix-old-$feedIndex-$index", feed.id, "guid-$index", "$prefix 单集 $feedIndex-$index",
                "https://audio.example.invalid/$prefix/$feedIndex-$index.wav", durationSeconds = 90.0, favorite = index == 0)
        } }
        val importedID = "$prefix-imported-ui"
        ownedFeeds += feeds.map { it.id }; ownedLists += importedID
        runBlocking {
            app.repository.restoreBackup(DecodedBackup(feeds, incoming,
                listOf(LibraryPlaylist(importedID, "$prefix imported", PlaybackMode.PODCAST, feedIds = listOf(feeds[0].id)))), emptyMap())
        }
        compose.waitUntil(15_000) { app.repository.library.value.feeds.count { it.id in ownedFeeds } == 2 &&
            app.repository.features.value.playlists.any { it.id == importedID } }
        val episodes = incoming.map { it.copy(id = FeedIdentity.episodeId(it.feedId, it.guid)) }
        return UiFixture(feeds, episodes, importedID)
    }
    private fun playlist(id: String): LocalPlaylist = app.repository.features.value.playlists.single { it.id == id }
    private fun openPlaylist(id: String) {
        selectMode(PlaybackMode.PODCAST)
        compose.onNodeWithTag("navigation_library").performClick()
        compose.onNodeWithTag("library_grid").performScrollToNode(hasTestTag("playlist_manager_entry"))
        compose.onNodeWithTag("playlist_manager_entry").performClick()
        compose.onNodeWithTag("playlist_manager").performScrollToNode(hasTestTag("playlist:$id"))
        compose.onNodeWithTag("playlist:$id").performClick()
        compose.onNodeWithTag("playlist_detail").assertIsDisplayed()
    }
    private fun detailClick(tag: String) {
        compose.onNodeWithTag("playlist_detail").performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).performClick()
    }
    private fun selectMode(mode: PlaybackMode) {
        if (compose.onAllNodesWithContentDescription("切换内容模式").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithContentDescription("切换内容模式").performClick()
            compose.onNode(hasText(mode.label, substring = false) and hasClickAction() and hasAnyAncestor(isPopup())).performClick()
        } else compose.onNode(hasText(mode.label, substring = false) and hasClickAction()).performClick()
    }
}

/** Rejects unexpected fetches by default; responses never leave this process. */
private class MemoryFeedFetcher : FeedFetcher {
    var response: ParsedFeed? = null
    val requests = mutableListOf<String>()
    override suspend fun fetch(sourceUrl: String, validators: FeedValidators): FeedResponse {
        requests += sourceUrl
        return FeedResponse.Content(checkNotNull(response) { "Unexpected source fetch in offline parity fixture" }, FeedValidators())
    }
}
