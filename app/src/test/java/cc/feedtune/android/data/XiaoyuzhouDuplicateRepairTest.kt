package cc.feedtune.android.data

import androidx.room.Room
import cc.feedtune.android.accounts.XiaoyuzhouIdentity
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.PlaybackMode
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = android.app.Application::class)
class XiaoyuzhouDuplicateRepairTest {
    @get:Rule val files = TemporaryFolder()
    private lateinit var db: LibraryDatabase
    private val pid = "5e2839ca418a84a0462431b7"
    private val eid = "6b03ca2b77e5b18a33315ae2"
    private val otherEid = "6afaaf7ea4a79edf137a0c2b"
    private val feed = Feed("native-feed", "https://www.xiaoyuzhoufm.com/podcast/$pid", "凹凸电波")
    private val published = Instant.parse("2026-11-23T12:00:00Z").toEpochMilli()
    private val title = "文艺复兴！GGMM们的古早网络流行语，羞耻考古进行中！"

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), LibraryDatabase::class.java).build()
        db.libraryDao().insertFeed(FeedEntity.from(feed, null, null))
    }

    @After fun tearDown() = db.close()

    private fun native(id: String = "native-local", nativeID: String = eid) = EpisodeEntity.from(Episode(
        id, feed.id, nativeID, title,
        "https://media.xyzcdn.net/$pid/lv4eOvWE8RtDN9S6a-ZBmw7fGMoJ.m4a",
        publishedAt = published, durationSeconds = 4265.0,
    ))

    private fun alias(id: String = "rss-local") = native(id).copy(
        guid = "xmly_track_1034845624",
        audioUrl = "https://jt.ximalaya.com//GKwRIW4O2Y1xAg7pLQT_1U90.m4a?channel=rss&album_id=19206382&track_id=1034845624&uid=96384113&jt=https://podcast.xmcdn.com/storages/98eb-audiofreehighqps/72/6B/GKwRIW4O2Y1xAg7pLQT_1U90.m4a",
    )

    private suspend fun seed(vararg rows: EpisodeEntity) = db.libraryDao().upsertEpisodes(rows.toList())

    @Test fun realMetadataAliasKeepsNativeIdentityAndEverySupportedReferenceAndIsIdempotent() = runBlocking {
        val download = files.newFile("download.m4a").apply { writeBytes(byteArrayOf(1, 2, 3)) }.absolutePath
        val canonical = native().copy(
            localPath = files.root.resolve("missing.m4a").absolutePath,
            changedAt = 3000, // An untouched row with a later bookkeeping timestamp is not playback state.
            compatibilityJson = """{"canonical":true,"nested":{"one":1}}""",
            newEpisodesDismissedAt = 100,
        )
        val duplicate = alias().copy(
            title = "  $title  ", durationSeconds = 4265.2,
            description = "已有的完整节目简介", author = "原作者", artworkUrl = "https://art.example/cover.jpg",
            favorite = true, saved = true, positionMs = 1_406_000, changedAt = 2000, localPath = download,
            transcriptUrl = "https://text.example/episode.vtt", chaptersUrl = "https://text.example/chapters.json",
            compatibilityJson = """{"alias":true,"nested":{"two":2}}""", newEpisodesDismissedAt = 200,
        )
        val unrelated = native("unrelated").copy(guid = "unrelated-guid", title = "另一集")
        seed(canonical, duplicate, unrelated)
        val local = db.localContentDao()
        local.insertPlaylist(LocalPlaylistEntity("list", "顺序", PlaybackMode.PODCAST.name, 1))
        local.insertPlaylistItems(listOf(
            PlaylistItemEntity("list", 0, duplicate.id), PlaylistItemEntity("list", 1, unrelated.id),
            PlaylistItemEntity("list", 2, canonical.id),
        ))
        local.insertPlaylist(LocalPlaylistEntity("alias-only", "仅别名", PlaybackMode.PODCAST.name, 2))
        local.insertPlaylistItems(listOf(PlaylistItemEntity("alias-only", 0, duplicate.id)))
        val imported = PlaylistEntity(
            "imported", "导入列表", PlaybackMode.PODCAST.name, JSONArray(listOf(feed.id)).toString(),
            JSONArray(listOf(duplicate.id, unrelated.id, canonical.id, "missing-id")).toString(), 5,
            icon = "star", modifiedAt = 456, compatibilityJson = "{\"retained\":true}",
        )
        db.libraryDao().savePlaylist(imported)
        local.insertListening(ListeningEntity(
            episodeId = duplicate.id, mode = PlaybackMode.PODCAST.name, startedAt = 11, listenedMs = 900,
            portableId = "alias-session", deviceId = "device", sessionId = "session", feedId = feed.id, feedTitle = feed.title,
        ))
        local.insertListening(ListeningEntity(
            episodeId = canonical.id, mode = PlaybackMode.PODCAST.name, startedAt = 12, listenedMs = 100,
            portableId = "canonical-session", feedId = feed.id,
        ))
        val listeningBefore = local.listening()
        addText(canonical.id, IMPORTED_TEXT, "canonical-text")
        addText(duplicate.id, IMPORTED_TEXT, "losing-text")
        local.insertCues(listOf(TextCueEntity(duplicate.id, IMPORTED_TEXT, 1, "不得混入", 200, 300, "", "")))
        addText(duplicate.id, PUBLISHER_TEXT, "moved-text")
        addChapters(duplicate.id, IMPORTED_CHAPTERS, "moved-chapters")
        local.saveOffset(DocumentOffsetEntity(canonical.id, -10))
        local.saveOffset(DocumentOffsetEntity(canonical.id, -20, "canonical-text"))
        local.saveOffset(DocumentOffsetEntity(duplicate.id, -100, "losing-text"))
        local.saveOffset(DocumentOffsetEntity(duplicate.id, -200, "moved-text"))
        local.saveOffset(DocumentOffsetEntity(duplicate.id, -300))
        val tag = OrganizationTagEntity("tag", "保留标签", "podcast", JSONArray(listOf(
            "episode:${duplicate.id}", "episode:${canonical.id}", "feed:${duplicate.id}", "episode:orphan",
        )).toString(), true, 123.5, 456.5)
        val smartList = OrganizationSmartListEntity(
            "smart", "保留规则", "podcast",
            """{"sourceFeedIDs":["${feed.id}","${duplicate.id}"],"favoritesOnly":true,"downloadedOnly":true}""",
            789.5, null,
        )
        db.organizationDao().saveTags(listOf(tag))
        db.organizationDao().saveSmartLists(listOf(smartList))

        repairXiaoyuzhouDuplicates(db, feed)

        val merged = db.libraryDao().episode(canonical.id)!!
        assertNull(db.libraryDao().episode(duplicate.id))
        assertEquals(2, db.libraryDao().episodeCount(feed.id))
        assertEquals(canonical.guid, merged.guid)
        assertEquals(canonical.audioUrl, merged.audioUrl)
        assertEquals(canonical.title, merged.title)
        assertTrue(merged.favorite)
        assertTrue(merged.saved)
        assertEquals(duplicate.positionMs, merged.positionMs)
        assertEquals(3000L, merged.changedAt)
        assertEquals(download, merged.localPath)
        assertEquals(duplicate.description, merged.description)
        assertEquals(duplicate.author, merged.author)
        assertEquals(duplicate.artworkUrl, merged.artworkUrl)
        assertEquals(duplicate.transcriptUrl, merged.transcriptUrl)
        assertEquals(duplicate.chaptersUrl, merged.chaptersUrl)
        assertEquals(200L, merged.newEpisodesDismissedAt)
        val compatibility = JSONObject(merged.compatibilityJson!!)
        assertTrue(compatibility.getBoolean("canonical"))
        assertTrue(compatibility.getBoolean("alias"))
        assertEquals(1, compatibility.getJSONObject("nested").getInt("one"))
        assertEquals(2, compatibility.getJSONObject("nested").getInt("two"))
        assertEquals(listOf(canonical.id, unrelated.id), local.playlistItems().filter { it.playlistId == "list" }.map { it.episodeId })
        assertEquals(listOf(0, 1), local.playlistItems().filter { it.playlistId == "list" }.map { it.position })
        assertEquals(canonical.id, local.playlistItems().single { it.playlistId == "alias-only" }.episodeId)
        assertEquals(imported.copy(episodeIds = JSONArray(listOf(canonical.id, unrelated.id, "missing-id")).toString()), db.libraryDao().playlist(imported.id))
        assertEquals(listeningBefore.map { it.copy(episodeId = canonical.id) }, local.listening())
        val sources = local.sources()
        assertEquals(setOf(IMPORTED_TEXT, PUBLISHER_TEXT, IMPORTED_CHAPTERS), sources.map { it.kind }.toSet())
        assertTrue(sources.all { it.episodeId == canonical.id })
        assertEquals("original:canonical-text", sources.single { it.kind == IMPORTED_TEXT }.originalContent)
        assertEquals("canonical-text", local.cues().single { it.kind == IMPORTED_TEXT }.text)
        assertEquals("moved-text", local.cues().single { it.kind == PUBLISHER_TEXT }.text)
        assertEquals(setOf("canonical-text", "moved-text"), local.words().map { it.text }.toSet())
        assertEquals(canonical.id, local.chapters().single().episodeId)
        assertEquals("moved-chapters", local.chapters().single().title)
        assertTrue(local.offsets().all { it.episodeId == canonical.id })
        assertEquals(mapOf("" to -10L, "canonical-text" to -20L, "losing-text" to -100L, "moved-text" to -200L),
            local.offsets().associate { it.sourceKey to it.offsetMs })
        assertEquals(tag.copy(itemIDs = JSONArray(listOf("episode:${canonical.id}", "feed:${duplicate.id}", "episode:orphan")).toString()), db.organizationDao().tags().single())
        assertEquals(smartList, db.organizationDao().smartLists().single())
        db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
        val once = snapshot()
        repairXiaoyuzhouDuplicates(db, feed)
        assertEquals(once, snapshot())
    }

    @Test fun mostRecentActualPlaybackStateWinsEvenWhenItsPositionIsSmaller() = runBlocking {
        seed(native().copy(positionMs = 200_000, changedAt = 10, favorite = true),
            alias().copy(positionMs = 1000, changedAt = 20, played = true, playedAt = 19, saved = true))
        repairXiaoyuzhouDuplicates(db, feed)
        val merged = db.libraryDao().episodes(feed.id).single()
        assertEquals(1000L, merged.positionMs)
        assertTrue(merged.played)
        assertEquals(19L, merged.playedAt)
        assertEquals(20L, merged.changedAt)
        assertTrue(merged.favorite)
        assertTrue(merged.saved)
    }

    @Test fun untimestampedStateFallsBackToLargestPositionAndKeepsCanonicalValidDownload() = runBlocking {
        val file = files.newFile("native.m4a").apply { writeText("audio") }.absolutePath
        seed(native().copy(positionMs = 5000, localPath = file), alias().copy(positionMs = 10_000, localPath = "/missing"))
        repairXiaoyuzhouDuplicates(db, feed)
        val merged = db.libraryDao().episodes(feed.id).single()
        assertEquals(10_000L, merged.positionMs)
        assertEquals(file, merged.localPath)
    }

    @Test fun aLaterRewindDoesNotRetainAnOlderCompletionTimestamp() = runBlocking {
        seed(native().copy(positionMs = 4_265_000, changedAt = 10, played = true, playedAt = 10),
            alias().copy(positionMs = 1000, changedAt = 20, played = false, playedAt = null))
        repairXiaoyuzhouDuplicates(db, feed)
        val merged = db.libraryDao().episodes(feed.id).single()
        assertEquals(1000L, merged.positionMs)
        assertFalse(merged.played)
        assertNull(merged.playedAt)
    }

    @Test fun realPublisherUploadTimeAndDurationDifferencesAreRepaired() = runBlocking {
        val fixtures = listOf(
            Triple(1793620800000L, 1793620800000L, 3977.0 to 3976.0),
            Triple(1792411200000L, 1792412829000L, 4330.0 to 4330.0),
            Triple(1786362568638L, 1786363200000L, 4189.0 to 4189.0),
        )
        for ((index, fixture) in fixtures.withIndex()) {
            seed(native("native-$index").copy(guid = "%024x".format(index + 1), title = "实例 $index",
                publishedAt = fixture.first, durationSeconds = fixture.third.first),
                alias("rss-$index").copy(guid = "publisher-$index", title = "实例 $index",
                    publishedAt = fixture.second, durationSeconds = fixture.third.second, favorite = true))
        }
        repairXiaoyuzhouDuplicates(db, feed)
        val rows = db.libraryDao().episodes(feed.id)
        assertEquals(3, rows.size)
        assertTrue(rows.all { it.id.startsWith("native-") && it.favorite })
    }

    @Test fun overlappingTimeToleranceDoesNotTransitivelyJoinDistantEpisodes() = runBlocking {
        seed(native(), alias().copy(publishedAt = published + 3_600_000),
            alias("third").copy(guid = "third-publisher", publishedAt = published + 7_200_000))
        val before = snapshot()
        repairXiaoyuzhouDuplicates(db, feed)
        assertEquals(before, snapshot())
    }

    @Test fun missingCanonicalDocumentsMoveWithWordsChaptersOriginalContentAndLegacyOffset() = runBlocking {
        seed(native(), alias())
        addText("rss-local", IMPORTED_TEXT, "text")
        addChapters("rss-local", IMPORTED_CHAPTERS, "chapters")
        db.localContentDao().saveOffset(DocumentOffsetEntity("rss-local", 123))
        repairXiaoyuzhouDuplicates(db, feed)
        val local = db.localContentDao()
        assertEquals("original:text", local.sources().single { it.kind == IMPORTED_TEXT }.originalContent)
        assertEquals("application/json", local.sources().single { it.kind == IMPORTED_TEXT }.originalContentType)
        assertEquals("native-local", local.words().single().episodeId)
        assertEquals("native-local", local.chapters().single().episodeId)
        assertEquals(DocumentOffsetEntity("native-local", 123), local.offsets().single())
        assertEquals(123L, local.readFeatures().documents.getValue("native-local").offsetMs)
    }

    @Test fun conflictingDocumentLegacyOffsetNeverChangesTheRetainedDocument() = runBlocking {
        seed(native(), alias())
        addText("native-local", IMPORTED_TEXT, "canonical")
        addText("rss-local", IMPORTED_TEXT, "alias")
        db.localContentDao().saveOffset(DocumentOffsetEntity("rss-local", 999))
        repairXiaoyuzhouDuplicates(db, feed)
        assertEquals(DocumentOffsetEntity("native-local", 999, "alias"), db.localContentDao().offsets().single())
        assertEquals(5L, db.localContentDao().readFeatures().documents.getValue("native-local").offsetMs)
    }

    @Test fun sameTitleDifferentNativeEidsAreNeverMerged() = runBlocking {
        seed(native(), native("other-native", otherEid), alias())
        val before = snapshot()
        repairXiaoyuzhouDuplicates(db, feed)
        assertEquals(before, snapshot())
    }

    @Test fun multipleUnknownAliasesInALargerGroupAreAmbiguous() = runBlocking {
        seed(native(), alias(), alias("another-rss").copy(guid = "another-rss-guid"))
        val before = snapshot()
        repairXiaoyuzhouDuplicates(db, feed)
        assertEquals(before, snapshot())
    }

    @Test fun severalExplicitRowsForOneEidAndAtMostOneUnknownAliasCanMerge() = runBlocking {
        seed(native(), native("prefixed-native").copy(guid = "xiaoyuzhou:$eid"), alias())
        repairXiaoyuzhouDuplicates(db, feed)
        assertEquals(native(), db.libraryDao().episodes(feed.id).single())
    }

    @Test fun internalNativeIdentityConflictsDoNotBecomeUnknownAliases() = runBlocking {
        seed(native(), alias().copy(guid = "xiaoyuzhou:$eid", transcriptUrl = XiaoyuzhouIdentity.Episode(otherEid).transcriptLocator))
        val before = snapshot()
        repairXiaoyuzhouDuplicates(db, feed)
        assertEquals(before, snapshot())
    }

    @Test fun noExplicitNativeIdentityMeansNoRepair() = runBlocking {
        seed(alias(), alias("rss-second").copy(guid = "second-guid"))
        val before = snapshot()
        repairXiaoyuzhouDuplicates(db, feed)
        assertEquals(before, snapshot())
    }

    @Test fun incompleteMetadataAndSameTitleDifferentDateOrDurationStaySeparate() = runBlocking {
        val cases = listOf(
            native().copy(title = ""), native().copy(publishedAt = 0), native().copy(durationSeconds = 0.0),
            native().copy(durationSeconds = 0.5),
        )
        val rows = cases.flatMapIndexed { index, row -> listOf(
            row.copy(id = "native-$index", guid = "xiaoyuzhou:${index.toString(16).padStart(24, '0')}"),
            alias("alias-$index").copy(guid = "rss-$index", title = row.title, publishedAt = row.publishedAt, durationSeconds = row.durationSeconds),
        ) }
        seed(*rows.toTypedArray(), native("different-date"), alias("different-duration").copy(durationSeconds = 100.0),
            alias("different-publication").copy(guid = "rss-different-date", publishedAt = published + 3_600_001))
        val before = snapshot()
        repairXiaoyuzhouDuplicates(db, feed)
        assertEquals(before, snapshot())
    }

    @Test fun ordinaryRssAndProviderRssAreOutsideTheRepairScope() = runBlocking {
        for ((index, source) in listOf("https://rss.example/show.xml", "https://feed.xyzfm.space/show").withIndex()) {
            val rssFeed = feed.copy(id = "rss-feed-$index", sourceUrl = source)
            db.libraryDao().insertFeed(FeedEntity.from(rssFeed, null, null))
            seed(native("native-$index").copy(feedId = rssFeed.id), alias("rss-$index").copy(feedId = rssFeed.id))
            val before = snapshot()
            repairXiaoyuzhouDuplicates(db, rssFeed)
            assertEquals(before, snapshot())
        }
    }

    @Test fun episodeShareChannelsAreSupportedAndOtherChannelsAreUntouched() = runBlocking {
        val shared = feed.copy(sourceUrl = "https://xiaoyuzhoufm.com/episode/$eid")
        db.libraryDao().updateFeed(FeedEntity.from(shared, null, null))
        val otherFeed = feed.copy(id = "other-feed", sourceUrl = "https://xiaoyuzhoufm.com/podcast/abcdef0123456789abcdef01")
        db.libraryDao().insertFeed(FeedEntity.from(otherFeed, null, null))
        seed(native(), alias(), native("foreign-native").copy(feedId = otherFeed.id), alias("foreign-alias").copy(feedId = otherFeed.id))
        val foreignBefore = db.libraryDao().episodes(otherFeed.id)
        repairXiaoyuzhouDuplicates(db, shared)
        assertEquals(1, db.libraryDao().episodeCount(shared.id))
        assertEquals(foreignBefore, db.libraryDao().episodes(otherFeed.id))
    }

    @Test fun malformedReferenceJsonSkipsTheEntireRepairWithoutBlockingItsCaller() = runBlocking {
        seed(native(), alias().copy(favorite = true, positionMs = 1000))
        val broken = PlaylistEntity("broken", "列表", "PODCAST", "[]", "not-json", 0)
        db.libraryDao().savePlaylist(broken)
        val before = snapshot()
        repairXiaoyuzhouDuplicates(db, feed)
        assertEquals(before, snapshot())
        db.libraryDao().savePlaylist(broken.copy(episodeIds = "[]"))
        repairXiaoyuzhouDuplicates(db, feed)
        assertEquals(1, db.libraryDao().episodeCount(feed.id))
        assertTrue(db.libraryDao().episode("native-local")!!.favorite)
    }

    @Test fun staleCallerCannotRepairAFeedRetargetedToAnotherNativeChannel() = runBlocking {
        seed(native(), alias())
        db.libraryDao().updateFeed(FeedEntity.from(
            feed.copy(sourceUrl = "https://www.xiaoyuzhoufm.com/podcast/abcdef0123456789abcdef01"), null, null,
        ))
        val before = snapshot()
        repairXiaoyuzhouDuplicates(db, feed)
        assertEquals(before, snapshot())
    }

    private suspend fun addText(id: String, kind: String, label: String) {
        val local = db.localContentDao()
        local.insertSource(DocumentSourceEntity(id, kind, "source:$label", 5, label, "original:$label", "application/json"))
        local.insertCues(listOf(TextCueEntity(id, kind, 0, label, 0, 100, "译文", "拼音", "speaker")))
        local.insertWords(listOf(TextWordEntity(id, kind, 0, 0, label, 0, 100)))
    }

    private suspend fun addChapters(id: String, kind: String, label: String) {
        db.localContentDao().insertSource(DocumentSourceEntity(id, kind, "source:$label", fingerprint = label))
        db.localContentDao().insertChapters(listOf(ChapterEntity(id, kind, 0, label, 0, 100)))
    }

    private suspend fun snapshot(): List<Any> = listOf(
        db.libraryDao().allEpisodes().sortedBy { it.id }, db.libraryDao().allPlaylists(),
        db.localContentDao().playlists(), db.localContentDao().playlistItems(), db.localContentDao().listening(),
        db.localContentDao().sources(), db.localContentDao().cues(), db.localContentDao().words(),
        db.localContentDao().chapters(), db.localContentDao().offsets().sortedWith(compareBy<DocumentOffsetEntity> { it.episodeId }.thenBy { it.sourceKey }),
        db.organizationDao().tags(), db.organizationDao().smartLists(),
    )
}
