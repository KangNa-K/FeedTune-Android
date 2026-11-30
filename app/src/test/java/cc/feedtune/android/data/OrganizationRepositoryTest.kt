package cc.feedtune.android.data

import androidx.room.Room
import androidx.room.withTransaction
import cc.feedtune.android.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class OrganizationRepositoryTest {
    private lateinit var database: LibraryDatabase
    private lateinit var scope: CoroutineScope
    private lateinit var repository: RoomOrganizationRepository
    private var clock = 1_800_000_000_000L
    private val feed = Feed("feed-one", "https://pod.example/rss", "播客")
    private val music = Feed("feed-music", "https://music.example/rss", "音乐", mode = PlaybackMode.MUSIC)

    @Before fun setup() = runBlocking {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), LibraryDatabase::class.java).build()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        repository = RoomOrganizationRepository(database, scope) { clock }
        database.withTransaction {
            database.libraryDao().insertFeed(FeedEntity.from(feed, null, null))
            database.libraryDao().insertFeed(FeedEntity.from(music, null, null))
            database.libraryDao().upsertEpisodes(listOf(
                Episode("episode-one", feed.id, "same-guid", "播客单集", "https://audio.example/one"),
                Episode("song-one", music.id, "same-guid", "歌曲", "https://audio.example/song"),
            ).map(EpisodeEntity::from))
        }
    }
    @After fun teardown() { scope.cancel(); database.close() }

    @Test fun batchIsAtomicAndModeValidatedAndSuccessfulReturnPublishesCommittedState() = runBlocking {
        val first = repository.createTag("  工作  ", PlaybackMode.PODCAST)
        val second = repository.createTag("周末", PlaybackMode.PODCAST)
        val foreign = repository.createTag("音乐", PlaybackMode.MUSIC)
        assertEquals("工作", repository.snapshot.value.tags.single { it.id == first }.name)
        repository.applyTags(PlaybackMode.PODCAST, setOf("feed:${feed.id}"), mapOf(first to true, second to true))
        assertTrue(repository.snapshot.value.tags.filter { it.id in setOf(first, second) }.all { "feed:${feed.id}" in it.itemIDs })
        val before = repository.exportJson()
        assertThrows(IllegalArgumentException::class.java) { runBlocking {
            repository.applyTags(PlaybackMode.PODCAST, setOf("feed:${feed.id}"), linkedMapOf(first to false, foreign to true))
        } }
        assertEquals(before, repository.exportJson())
        assertThrows(IllegalArgumentException::class.java) { runBlocking {
            repository.applyTags(PlaybackMode.PODCAST, setOf("episode:episode-one"), mapOf(first to false))
        } }
        assertEquals(before, repository.exportJson())
        repository.applyTags(PlaybackMode.PODCAST, setOf("feed:${feed.id}"), mapOf(second to false))
        assertEquals(setOf("feed:${feed.id}"), repository.snapshot.value.tags.single { it.id == first }.itemIDs)
        assertTrue(repository.snapshot.value.tags.single { it.id == second }.itemIDs.isEmpty())
    }

    @Test fun membershipsAndTombstonesSurviveContentDeletionAndIdenticalEditsAreNoOps() = runBlocking<Unit> {
        val id = repository.createTag("收藏", PlaybackMode.PODCAST)
        repository.applyTags(PlaybackMode.PODCAST, setOf("feed:${feed.id}"), mapOf(id to true))
        repository.setTagPinned(id, true)
        val saved = repository.exportJson()
        repository.setTagPinned(id, true)
        repository.renameTag(id, "收藏")
        assertEquals(saved, repository.exportJson())
        database.libraryDao().deleteFeed(feed.id)
        assertEquals(setOf("feed:${feed.id}"), repository.snapshot.value.tags.single().itemIDs)
        repository.deleteTag(id)
        val deleted = repository.snapshot.value.tags.single()
        assertNotNull(deleted.deletedAt)
        assertEquals(deleted.modifiedAt, deleted.deletedAt)
        assertTrue(repository.snapshot.value.tags(PlaybackMode.PODCAST).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { runBlocking { repository.setTagPinned(id, false) } }
    }

    @Test fun iosJsonPreservesPrecisionRulesTombstonesAndRemapsIdentitiesOnlyOnce() = runBlocking {
        val modified = 816_000_000.1234567
        val input = OrganizationSnapshot(tags = listOf(OrganizationTag(
            id = "12345678-1234-1234-1234-123456789abc", name = "原标签", modeRaw = "music",
            itemIDs = setOf("episode:ios-song", "episode:stale"), isPinned = true, modifiedAt = modified, deletedAt = modified + 1,
        )), smartLists = listOf(OrganizationSmartList(
            id = "abcdefab-1234-1234-1234-123456789abc", name = "原规则", modeRaw = "music",
            rules = OrganizationRules(sourceFeedIDs = setOf("ios-feed", "stale-source"), favoritesOnly = true, downloadedOnly = true,
                playback = OrganizationPlayback.IN_PROGRESS, maxDurationSeconds = 1200.5, publishedWithinDays = 7), modifiedAt = modified,
        )))
        val wire = OrganizationJson.encode(input)
        repository.restoreJson(wire, mapOf("ios-feed" to music.id), mapOf("ios-song" to "song-one"))
        val restored = OrganizationJson.decode(repository.exportJson())
        assertEquals(setOf("episode:song-one", "episode:stale"), restored.tags.single().itemIDs)
        assertEquals(modified, restored.tags.single().modifiedAt, 0.0)
        assertEquals(modified + 1, restored.tags.single().deletedAt!!, 0.0)
        assertEquals(setOf(music.id, "stale-source"), restored.smartLists.single().rules.sourceFeedIDs)
        assertEquals(input.smartLists.single().rules.copy(sourceFeedIDs = setOf(music.id, "stale-source")), restored.smartLists.single().rules)
        val once = repository.exportJson()
        repository.restoreJson(wire, mapOf("ios-feed" to music.id), mapOf("ios-song" to "song-one"))
        assertEquals(once, repository.exportJson())
    }

    @Test fun restoreIsLocalFirstEvenForNewerIncomingAndNeverRevivesTombstones() = runBlocking {
        val id = repository.createTag("本机", PlaybackMode.PODCAST)
        repository.setTagPinned(id, true)
        val local = repository.snapshot.value.tags.single()
        repository.restoreJson(OrganizationJson.encode(OrganizationSnapshot(tags = listOf(local.copy(name = "较新导入", modifiedAt = local.modifiedAt + 1000)))))
        assertEquals(local, repository.snapshot.value.tags.single())
        repository.deleteTag(id)
        val deleted = repository.exportJson()
        repository.restoreJson(OrganizationJson.encode(OrganizationSnapshot(tags = listOf(local.copy(modifiedAt = local.modifiedAt + 2000)))))
        assertEquals(deleted, repository.exportJson())
    }

    @Test fun corruptUnsupportedDuplicateAndInvalidNumericRestoreLeaveStateUntouched() = runBlocking {
        repository.createTag("原有", PlaybackMode.PODCAST)
        val before = repository.exportJson()
        val root = JSONObject(before)
        val duplicate = JSONObject(before).put("tags", JSONArray().put(root.getJSONArray("tags").getJSONObject(0)).put(root.getJSONArray("tags").getJSONObject(0)))
        val invalidList = JSONObject().put("id", "abcdefab-1234-1234-1234-123456789abc").put("name", "错误")
            .put("modeRaw", "podcast").put("modifiedAt", 1).put("rules", JSONObject().put("sourceFeedIDs", JSONArray())
                .put("favoritesOnly", false).put("downloadedOnly", false).put("playback", "any").put("publishedWithinDays", 1.5))
        val invalidRules = JSONObject(before).put("smartLists", JSONArray().put(invalidList))
        listOf("{broken", JSONObject(before).put("version", 2).toString(), duplicate.toString(), invalidRules.toString()).forEach { invalid ->
            try { repository.restoreJson(invalid); fail("Expected invalid snapshot to fail") } catch (_: Exception) { /* expected */ }
            assertEquals(before, repository.exportJson())
        }
    }

    @Test fun clockRollbackAndFutureImportedDateStillProduceStrictlyNewerLocalEdit() = runBlocking {
        val date = 9_000_000_000.123
        val list = OrganizationSmartList(id = "abcdefab-1234-1234-1234-123456789abc", name = "未来", modeRaw = "podcast", modifiedAt = date)
        repository.restoreJson(OrganizationJson.encode(OrganizationSnapshot(smartLists = listOf(list))))
        clock = 0
        val imported = repository.snapshot.value.smartLists.single()
        repository.saveSmartList(imported.copy(name = "本机改名"))
        val edited = repository.snapshot.value.smartLists.single()
        assertTrue(edited.modifiedAt > date)
        val encoded = OrganizationJson.decode(repository.exportJson())
        assertEquals(edited.modifiedAt, encoded.smartLists.single().modifiedAt, 0.0)
    }

    @Test fun externalDaoWritesAreObservedAndSmartListDeletionIsIdempotent() = runBlocking<Unit> {
        val draft = organizationTemplate(PlaybackMode.PODCAST)
        repository.saveSmartList(draft)
        repository.deleteSmartList(draft.id)
        val once = repository.exportJson()
        repository.deleteSmartList(draft.id)
        assertEquals(once, repository.exportJson())
        val id = "12345678-1234-1234-1234-123456789ABC"
        database.organizationDao().saveTags(listOf(OrganizationTagEntity(id, "外部写入", "podcast", "[]", false, 100.0, null)))
        withTimeout(10_000) { repository.snapshot.first { it.tags.any { tag -> tag.id == id } } }
    }
}
