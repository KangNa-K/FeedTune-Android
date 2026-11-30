package cc.feedtune.android

import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.feedtune.android.backup.BackupExportSnapshot
import cc.feedtune.android.backup.BackupExporter
import cc.feedtune.android.backup.BackupFormatException
import cc.feedtune.android.backup.BackupPackageReader
import cc.feedtune.android.backup.DecodedBackup
import cc.feedtune.android.core.*
import cc.feedtune.android.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.ZoneOffset
import java.util.Locale
import java.util.UUID

/** Synthetic correctness baseline, not a benchmark of a real user's library. No network or UI. */
@RunWith(AndroidJUnit4::class)
class LargeLibraryParityTest {
    @Test
    fun syntheticThreeModeLibraryKeepsOrganizationAndBackupRelationships() = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val runID = UUID.randomUUID().toString()
        val staging = File(context.cacheDir, "m6-large-$runID")
        val report = Measurements(runID)
        var failure: Throwable? = null
        try {
            check(staging.mkdir())
            // Only the exporter's explicit manifest-size error permits a smaller repeatable fixture.
            // The report retains every attempt and records the actual successful baseline size.
            for ((attempt, perFeed) in listOf(200, 160, 120).withIndex()) {
                val fixture = report.phase("fixture_${perFeed}") { fixture(perFeed) }
                try {
                    baseline(context, "m6-large-$runID-$attempt.db", staging, fixture, report)
                    report.root.put("actualFeeds", fixture.feeds.size)
                        .put("actualEpisodes", fixture.episodes.size)
                        .put("actualEpisodesPerFeed", perFeed).put("status", "passed")
                    break
                } catch (error: BackupFormatException) {
                    if (attempt == 2 || error.message?.startsWith("备份清单超过 16 MiB") != true) throw error
                    report.event("manifest_limit", JSONObject().put("attemptEpisodes", fixture.episodes.size)
                        .put("nextEpisodesPerFeed", listOf(200, 160, 120)[attempt + 1]))
                }
            }
            assertEquals("passed", report.root.optString("status"))
        } catch (error: Throwable) {
            failure = error
            report.root.put("status", "failed").put("failureType", error.javaClass.name)
                .put("failureMessage", error.message ?: "")
            throw error
        } finally {
            try {
                report.phase("cleanup_staging") {
                    check(!staging.exists() || staging.deleteRecursively()) { "Owned backup staging cleanup failed" }
                }
            } catch (cleanup: Throwable) {
                failure?.addSuppressed(cleanup) ?: run { failure = cleanup }
            }
            try {
                val reports = File(context.filesDir, "m6_baselines")
                check(reports.isDirectory || reports.mkdirs())
                val output = File(reports, "large-library-$runID.json")
                report.root.put("cleanupSucceeded", !staging.exists())
                output.writeText(report.root.toString(2))
                Log.i(LOG_TAG, "report=${output.absolutePath} status=${report.root.optString("status")}")
            } catch (writeFailure: Throwable) {
                failure?.addSuppressed(writeFailure) ?: throw writeFailure
            }
            // Surface cleanup failure on an otherwise successful run, without hiding test failures.
            if (report.root.optString("status") == "passed") failure?.let { throw it }
        }
    }

    private suspend fun baseline(context: Context, databaseName: String, staging: File,
        fixture: Fixture, report: Measurements) {
        val database = Room.databaseBuilder(context, LibraryDatabase::class.java, databaseName).build()
        var repository: RoomLibraryRepository? = null
        var failure: Throwable? = null
        try {
            report.phase("seed_${fixture.episodes.size}") {
                database.withTransaction {
                    val dao = database.libraryDao()
                    fixture.feeds.forEach { dao.insertFeed(FeedEntity.from(it, null, null)) }
                    dao.upsertEpisodes(fixture.episodes.map(EpisodeEntity::from))
                    fixture.imported.forEachIndexed { index, list -> dao.insertPlaylist(PlaylistEntity.from(list, index)) }
                    val local = database.localContentDao()
                    fixture.local.forEach { list ->
                        local.insertPlaylist(LocalPlaylistEntity(list.id, list.name, list.mode.name, NOW,
                            feedIds = JSONArray(list.feedIds).toString(), icon = list.icon,
                            isVisible = list.isVisible, modifiedAt = NOW))
                        local.insertPlaylistItems(list.episodeIds.mapIndexed { index, id -> PlaylistItemEntity(list.id, index, id) })
                    }
                    fixture.listening.forEach { record -> local.insertListening(ListeningEntity(
                        episodeId = record.episodeId, mode = record.mode.name, startedAt = record.startedAt,
                        listenedMs = record.listenedMs, portableId = record.portableId,
                        deviceId = record.deviceId, sessionId = record.sessionId,
                        feedId = record.feedId, feedTitle = record.feedTitle)) }
                }
            }
            val repo = RoomLibraryRepository(database, FeedFetcher { _, _ ->
                error("Synthetic baseline must never fetch a source")
            }, now = { NOW })
            repository = repo
            report.phase("organization_restore_${fixture.episodes.size}") {
                repo.organization.restoreJson(OrganizationJson.encode(fixture.organization))
            }
            report.phase("guid_isolation_${fixture.episodes.size}") {
                // All feeds deliberately reuse g1; mutate through the real repository by stable ID.
                val target = fixture.episodes.first { it.guid == "g1" }
                repo.setFavorite(target.id, true)
                repo.saveProgress(target.id, 12_000, 90_000)
                val committed = repo.committedLibrary()
                assertEquals(60, committed.feeds.size)
                assertEquals(fixture.episodes.size, committed.episodes.size)
                val duplicates = committed.episodes.filter { it.guid == "g1" }
                assertEquals(60, duplicates.size)
                assertEquals(60, duplicates.map { it.id }.toSet().size)
                assertEquals(60, duplicates.map { it.feedId }.toSet().size)
                assertTrue(duplicates.single { it.id == target.id }.favorite)
                assertEquals(12_000L, duplicates.single { it.id == target.id }.positionMs)
                assertTrue(duplicates.filter { it.id != target.id }.all { !it.favorite && it.positionMs == 0L })
            }
            val snapshot = report.phase("snapshot_${fixture.episodes.size}") { repo.exportSnapshot() }
            report.phase("counts_and_organization_${fixture.episodes.size}") {
                assertEquals(fixture.episodes.size, snapshot.library.episodes.size)
                assertEquals(3, snapshot.library.playlists.size)
                assertEquals(3, snapshot.features.playlists.size)
                assertEquals(120, snapshot.features.listening.size)
                PlaybackMode.entries.forEach { mode ->
                    val ids = snapshot.library.feeds.filter { it.mode == mode }.map { it.id }.toSet()
                    assertEquals(20, ids.size)
                    assertEquals(fixture.perFeed * 20, snapshot.library.episodes.count { it.feedId in ids })
                    assertEquals(40, snapshot.features.listening.count { it.mode == mode })
                }
                val organization = OrganizationJson.decode(requireNotNull(snapshot.organizationJson))
                assertEquals(6, organization.tags.size)
                assertEquals(3, organization.smartLists.size)
                checkOrganization(snapshot.library, organization, fixture)
            }
            val directory = File(staging, "baseline-${fixture.perFeed}.feedtunebackup")
            report.phase("export_and_internal_validation_${fixture.episodes.size}") {
                BackupExporter.writeDirectory(snapshot, directory,
                    BackupExporter.Options(includeDownloads = false, appVersion = "M6-synthetic-v1", createdAt = NOW))
            }
            val manifestBytes = File(directory, "manifest.json").length()
            report.event("package", JSONObject().put("episodes", fixture.episodes.size)
                .put("manifestBytes", manifestBytes).put("manifestLimitBytes", 16L * 1024 * 1024))
            assertTrue(manifestBytes in 1..16L * 1024 * 1024)
            val decoded = report.phase("decode_and_resource_validation_${fixture.episodes.size}") {
                BackupPackageReader.validateDirectory(directory).content
            }
            report.phase("roundtrip_relationships_${fixture.episodes.size}") {
                checkRoundTrip(snapshot, decoded, fixture)
            }
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try {
                report.phase("cleanup_database_${fixture.episodes.size}") {
                    if (repository != null) repository.close() else database.close()
                    context.deleteDatabase(databaseName)
                    assertFalse("Owned temporary database remains", context.getDatabasePath(databaseName).exists())
                }
            } catch (cleanup: Throwable) {
                if (failure != null) failure.addSuppressed(cleanup) else throw cleanup
            }
        }
    }

    private fun checkOrganization(library: LibrarySnapshot, organization: OrganizationSnapshot, fixture: Fixture) {
        for (mode in listOf(PlaybackMode.PODCAST, PlaybackMode.MUSIC)) {
            val tags = organization.tags.filter { it.modeRaw == mode.organizationRaw }
            val rules = organization.smartLists.single { it.modeRaw == mode.organizationRaw }.rules
            // Expected members come from fixture coordinates, independent of production query code.
            val expected = fixture.episodes.filter { episode ->
                val feedIndex = fixture.feedIndex.getValue(episode.feedId)
                val chapter = episode.guid.removePrefix("g").toInt()
                fixture.feedModes.getValue(episode.feedId) == mode && (chapter % 5 == 0 || chapter % 11 == 0) &&
                    if (mode == PlaybackMode.MUSIC) chapter % 2 == 1 && chapter % 3 == 0
                    else feedIndex in 5..14
            }.sortedWith(compareByDescending<Episode> { it.publishedAt }.thenBy { it.id }).map { it.id }
            assertTrue("Fixture must exercise more than one filtered page", expected.size > 60)
            val actual = mutableListOf<String>()
            for (offset in 0..expected.size step 60) {
                val page = queryOrganization(library, organization, OrganizationQuery(mode,
                    tagIDs = tags.map { it.id }.toSet(), rules = rules, search = "match", offset = offset),
                    emptySet(), NOW, ZoneOffset.UTC)
                assertEquals(expected.size, page.totalCount)
                assertEquals(expected.drop(offset).take(60), page.items.map { requireNotNull(it.episode).id })
                actual += page.items.map { requireNotNull(it.episode).id }
            }
            assertEquals(expected, actual)
            assertEquals(actual.size, actual.toSet().size)
        }
        val books = library.feeds.filter { it.mode == PlaybackMode.AUDIOBOOK }
        val totalDuration = fixture.perFeed * 60.0
        val bookRules = organization.smartLists.single { it.modeRaw == PlaybackMode.AUDIOBOOK.organizationRaw }.rules
        val short = queryOrganization(library, organization, OrganizationQuery(PlaybackMode.AUDIOBOOK,
            rules = bookRules.copy(maxDurationSeconds = totalDuration - 1)), emptySet(), NOW, ZoneOffset.UTC)
        assertEquals("Duration applies to the entire book, not an individual chapter", 0, short.totalCount)
        val completeBooks = queryOrganization(library, organization, OrganizationQuery(PlaybackMode.AUDIOBOOK,
            rules = bookRules.copy(maxDurationSeconds = totalDuration)), emptySet(), NOW, ZoneOffset.UTC)
        assertEquals(20, completeBooks.totalCount)
        assertEquals(books.map { it.id }.toSet(), completeBooks.items.map { it.feed.id }.toSet())
        assertTrue(completeBooks.items.all { it.episode == null })
    }

    private fun checkRoundTrip(snapshot: BackupExportSnapshot, decoded: DecodedBackup, fixture: Fixture) {
        fun feedID(id: String) = requireNotNull(decoded.feedIdAliases[id]) { "Missing feed alias $id" }
        fun episodeID(id: String) = requireNotNull(decoded.episodeIdAliases[id]) { "Missing episode alias $id" }
        assertEquals(60, decoded.feeds.size)
        assertEquals(fixture.episodes.size, decoded.episodes.size)
        assertEquals(6, decoded.playlists.size)
        assertEquals(120, decoded.listening.size)
        val feeds = decoded.feeds.associateBy { it.id }
        val episodes = decoded.episodes.associateBy { it.id }
        snapshot.library.feeds.forEach { before ->
            val after = feeds.getValue(feedID(before.id))
            assertEquals(before.sourceUrl, after.sourceUrl)
            assertEquals(before.mode, after.mode)
        }
        snapshot.library.episodes.forEach { before ->
            val after = episodes.getValue(episodeID(before.id))
            assertEquals(feedID(before.feedId), after.feedId)
            assertEquals(before.guid, after.guid)
            assertEquals(before.audioUrl, after.audioUrl)
            assertEquals(before.favorite, after.favorite)
            assertEquals(before.saved, after.saved)
            assertEquals(before.played, after.played)
            assertEquals(before.positionMs, after.positionMs)
        }
        assertEquals(60, decoded.episodes.count { it.guid == "g1" })
        assertEquals(fixture.episodes.size, decoded.episodes.map { it.feedId to it.guid }.toSet().size)
        (fixture.imported + fixture.local).forEach { before ->
            val after = decoded.playlists.single { it.id == before.id }
            assertEquals(before.mode, after.mode)
            assertEquals(before.feedIds.map(::feedID), after.feedIds)
            assertEquals(before.episodeIds.map(::episodeID), after.episodeIds)
            assertEquals(before.icon, after.icon)
            assertEquals(before.isVisible, after.isVisible)
        }
        val listening = decoded.listening.associateBy { it.portableId }
        snapshot.features.listening.forEach { before ->
            val after = listening.getValue(before.portableId)
            assertEquals(episodeID(before.episodeId), after.episodeId)
            assertEquals(feedID(before.feedId), after.feedId)
            assertEquals(before.feedTitle, after.feedTitle)
            assertEquals(before.mode, after.mode)
            assertEquals(before.listenedMs, after.listenedMs)
            assertEquals(before.startedAt, after.startedAt)
            assertEquals(after.feedId, episodes.getValue(after.episodeId).feedId)
        }
        val original = OrganizationJson.decode(requireNotNull(snapshot.organizationJson))
        val expected = OrganizationJson.remap(original, decoded.feedIdAliases, decoded.episodeIdAliases)
        val restored = OrganizationJson.remap(OrganizationJson.decode(requireNotNull(decoded.organizationJson)),
            decoded.feedIdAliases, decoded.episodeIdAliases)
        assertEquals(expected.tags.associateBy { it.id }, restored.tags.associateBy { it.id })
        assertEquals(expected.smartLists.associateBy { it.id }, restored.smartLists.associateBy { it.id })
        assertTrue(decoded.episodeDownloads.isEmpty())
        assertTrue(decoded.documents.isEmpty())
        assertEquals(1, decoded.resources.size) // Only the generated statistics resource; no downloaded media.
    }

    private fun fixture(perFeed: Int): Fixture {
        val feeds = PlaybackMode.entries.flatMap { mode -> (0 until 20).map { index ->
            Feed("f${mode.ordinal}-$index", "https://m6.invalid/${mode.ordinal}/$index.xml",
                "M6 ${mode.name} ${index.toString().padStart(2, '0')}", mode = mode, refreshedAt = NOW)
        } }
        val feedIndex = feeds.associate { it.id to it.id.substringAfter('-').toInt() }
        val feedModes = feeds.associate { it.id to it.mode }
        // Compact stable fixture IDs also exercise decoder aliasing to production feed/GUID identities.
        val episodes = feeds.flatMap { feed -> (0 until perFeed).map { chapter ->
            Episode("${feed.id}e$chapter", feed.id, "g$chapter", "match $chapter",
                "https://m6.invalid/a/${feed.id}/$chapter.mp3",
                publishedAt = NOW - (chapter * 60L + feedIndex.getValue(feed.id)) * 1000,
                durationSeconds = if (feed.mode == PlaybackMode.AUDIOBOOK) 60.0 else 90.0,
                favorite = chapter % 5 == 0, saved = chapter % 11 == 0,
                positionMs = if (chapter == 0) 60_000 else 0,
                played = chapter == 0, playedAt = if (chapter == 0) NOW else null, changedAt = NOW)
        } }
        val imported = PlaybackMode.entries.map { mode ->
            val selected = feeds.filter { it.mode == mode }.take(4).reversed()
            LibraryPlaylist("imported-${mode.ordinal}", "Imported ${mode.name}", mode,
                feedIds = if (mode == PlaybackMode.MUSIC) emptyList() else selected.map { it.id },
                episodeIds = if (mode == PlaybackMode.MUSIC) selected.map { "${it.id}e7" } else emptyList(),
                icon = "I", modifiedAt = NOW)
        }
        val local = PlaybackMode.entries.map { mode ->
            val selected = feeds.filter { it.mode == mode }.takeLast(4).reversed()
            LibraryPlaylist("local-${mode.ordinal}", "Local ${mode.name}", mode,
                feedIds = if (mode == PlaybackMode.AUDIOBOOK) selected.map { it.id } else emptyList(),
                episodeIds = if (mode == PlaybackMode.AUDIOBOOK) emptyList() else selected.map { "${it.id}e9" },
                icon = "L", isVisible = false, modifiedAt = NOW)
        }
        val date = NOW / 1000.0 - 978_307_200.0
        val tags = PlaybackMode.entries.flatMap { mode -> (0..1).map { which ->
            val members = if (mode == PlaybackMode.MUSIC) episodes.filter {
                feedModes.getValue(it.feedId) == mode &&
                    if (which == 0) it.guid.removePrefix("g").toInt() % 2 == 1
                    else it.guid.removePrefix("g").toInt() % 3 == 0
            }.map { organizationEpisodeID(it.id) }.toSet() else feeds.filter {
                it.mode == mode && if (which == 0) feedIndex.getValue(it.id) < 15 else feedIndex.getValue(it.id) >= 5
            }.map { organizationFeedID(it.id) }.toSet()
            OrganizationTag(id = uuid("tag:${mode.name}:$which"), name = "M6 tag ${mode.name} $which",
                modeRaw = mode.organizationRaw, itemIDs = members, isPinned = which == 0, modifiedAt = date)
        } }
        val rules = PlaybackMode.entries.map { mode -> OrganizationSmartList(id = uuid("rule:${mode.name}"),
            name = "M6 rule ${mode.name}", modeRaw = mode.organizationRaw, modifiedAt = date,
            rules = OrganizationRules(sourceFeedIDs = feeds.filter { it.mode == mode }.map { it.id }.toSet(),
                favoritesOnly = mode != PlaybackMode.AUDIOBOOK,
                playback = if (mode == PlaybackMode.AUDIOBOOK) OrganizationPlayback.IN_PROGRESS else OrganizationPlayback.ANY,
                maxDurationSeconds = if (mode == PlaybackMode.AUDIOBOOK) perFeed * 60.0 else 90.0,
                publishedWithinDays = 7)) }
        val listening = feeds.flatMap { feed -> (0..1).map { index -> ListeningRecord(
            episodeId = "${feed.id}e$index", mode = feed.mode, startedAt = NOW - (index + 1) * 60_000,
            listenedMs = 15_000, portableId = uuid("listen:${feed.id}:$index"), deviceId = "M6-synthetic",
            sessionId = uuid("session:${feed.id}:$index"), feedId = feed.id, feedTitle = feed.title) } }
        return Fixture(perFeed, feeds, episodes, imported, local, OrganizationSnapshot(tags = tags, smartLists = rules),
            listening, feedIndex, feedModes)
    }

    private data class Fixture(val perFeed: Int, val feeds: List<Feed>, val episodes: List<Episode>,
        val imported: List<LibraryPlaylist>, val local: List<LibraryPlaylist>,
        val organization: OrganizationSnapshot, val listening: List<ListeningRecord>,
        val feedIndex: Map<String, Int>, val feedModes: Map<String, PlaybackMode>)

    private class Measurements(runID: String) {
        private val phases = JSONArray()
        private val events = JSONArray()
        val root = JSONObject().put("schema", 1).put("runID", runID).put("fixture", "M6-synthetic-v1")
            .put("scope", "Synthetic correctness and observed phase costs; not real-library performance acceptance")
            .put("requestedFeeds", 60).put("requestedEpisodes", 12_000)
            .put("candidateEpisodesPerFeed", JSONArray(listOf(200, 160, 120)))
            .put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL)
            .put("sdk", Build.VERSION.SDK_INT).put("fingerprint", Build.FINGERPRINT)
            .put("phases", phases).put("events", events)

        suspend fun <T> phase(name: String, block: suspend () -> T): T {
            val before = memory()
            val started = SystemClock.elapsedRealtimeNanos()
            var succeeded = false
            try { return block().also { succeeded = true } }
            finally {
                val duration = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0
                val after = memory()
                phases.put(JSONObject().put("name", name).put("elapsedMs", duration).put("succeeded", succeeded)
                    .put("memoryBefore", before).put("memoryAfter", after))
                Log.i(LOG_TAG, "$name elapsedMs=$duration succeeded=$succeeded memoryAfter=$after")
            }
        }

        fun event(name: String, value: JSONObject) {
            events.put(JSONObject().put("name", name).put("value", value))
            Log.i(LOG_TAG, "$name $value")
        }

        private fun memory(): JSONObject {
            val runtime = Runtime.getRuntime()
            val info = Debug.MemoryInfo()
            Debug.getMemoryInfo(info)
            return JSONObject().put("javaHeapUsedBytes", runtime.totalMemory() - runtime.freeMemory())
                .put("javaHeapCommittedBytes", runtime.totalMemory()).put("javaHeapMaxBytes", runtime.maxMemory())
                .put("nativeHeapAllocatedBytes", Debug.getNativeHeapAllocatedSize())
                .put("processPssKiB", info.totalPss)
        }
    }

    private fun uuid(seed: String): String = UUID.nameUUIDFromBytes(seed.toByteArray(Charsets.UTF_8))
        .toString().uppercase(Locale.ROOT)

    private companion object {
        const val NOW = 1_795_824_000_000L
        const val LOG_TAG = "LargeLibraryParity"
    }
}
