package cc.feedtune.android.backup

import cc.feedtune.android.core.*
import cc.feedtune.android.data.FeedIdentity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class BackupExporterTest {
    @get:Rule val temporary = TemporaryFolder()
    private val fixture = SyntheticIosBackup
    private val now = Instant.parse("2026-11-28T01:02:03.456Z").toEpochMilli()
    // macOS /var is a symlink. Tests must use the same canonical staging paths as Android.
    private fun folder(name: String): File = File(temporary.root.canonicalFile, name).apply { mkdirs() }
    private fun output(name: String): File = File(temporary.root.canonicalFile, name)

    @Test fun iosAndroidIosPreservesOriginalIdentitiesFieldsAndStatistics() {
        val resources = fixture.resources()
        val stat = JSONObject().put("id", "portable-stat").put("deviceID", "phone").put("sessionID", "session")
            .put("feedID", "old-feed").put("episodeID", "old-episode").put("feedTitle", "历史标题").put("mode", "podcast")
            .put("start", 817_509_600.125).put("end", 817_509_610.125).put("seconds", 4.25)
        resources[BackupValidation.STATISTICS] = JSONArray().put(stat).toString().toByteArray()
        val originalEpisode = fixture.episode().put("content_id", 12345).put("field_changed_at", JSONObject().put("is_saved", fixture.DATE))
        val manifest = fixture.manifest(snapshot = fixture.snapshot(episodes = listOf(originalEpisode),
            playlists = listOf(fixture.playlist()), entries = listOf(fixture.entry("stable-entry"))), resources = resources)
        val text = "[00:01.000]原始歌词"
        manifest.getJSONArray("episodeDetails").getJSONObject(0).put("lyricsText", text).put("lyricsContentType", "text/lrc")
            .put("lyricsTimingOffset", .25).put("lyricsTimingSourceFingerprint", BackupCompatibility.fingerprint(text, null, "text/lrc"))
        val prepared = BackupPackageReader.validateDirectory(fixture.directory(folder("input"), manifest, resources))
        val decoded = prepared.content
        val feed = decoded.feeds.single()
        val episode = decoded.episodes.single()
        assertFalse(episode.favorite); assertTrue(episode.saved)
        assertEquals(250, decoded.documents.single().offsetMs.toInt())
        val snapshot = BackupExportSnapshot(LibrarySnapshot(decoded.feeds.map { it.copy(artworkUrl = File(prepared.root, fixture.COVER).absolutePath) },
            decoded.episodes.map { it.copy(localPath = File(prepared.root, fixture.AUDIO).absolutePath) }, decoded.playlists),
            LocalFeatures(listening = decoded.listening, documents = decoded.documents.associateBy { it.episodeId }),
            listeningJson = decoded.listeningJson)
        val output = output("output.feedtunebackup")
        BackupExporter.writeDirectory(snapshot, output, BackupExporter.Options(true, "test", now))
        System.getProperty("feedtune.contractOutput")?.let { output.copyRecursively(File(it), overwrite = false) }
        val exported = JSONObject(File(output, "manifest.json").readText())
        val sync = JSONObject(String(Base64.getDecoder().decode(exported.getString("snapshotData"))))
        assertEquals("old-feed", sync.getJSONArray("feeds").getJSONObject(0).getString("id"))
        val row = sync.getJSONArray("episodes").getJSONObject(0)
        assertEquals("old-episode", row.getString("id")); assertEquals("old-feed", row.getString("feed_id"))
        assertEquals(12345, row.getInt("content_id")); assertFalse(row.getBoolean("is_favorite")); assertTrue(row.getBoolean("is_saved"))
        assertEquals(fixture.DATE, row.getJSONObject("field_changed_at").getString("is_saved"))
        assertEquals("stable-entry", sync.getJSONArray("playlist_entries").getJSONObject(0).getString("id"))
        assertEquals("home.layout", exported.getJSONObject("preferences").keys().next())
        assertNotNull(exported.getJSONArray("episodeDetails").getJSONObject(0).getString("downloadedAt"))
        val restored = BackupPackageReader.validateDirectory(output).content
        assertEquals(episode.playedAt, restored.episodes.single().playedAt)
        assertEquals(feed.id, restored.feeds.single().id)
        assertEquals("portable-stat", restored.listening.single().portableId)
        assertEquals(4250, restored.listening.single().listenedMs.toInt())
        val actualStats = JSONArray(File(output, BackupValidation.STATISTICS).readText()).getJSONObject(0)
        assertEquals(stat.getDouble("end"), actualStats.getDouble("end"), 0.0)
        assertEquals("old-episode", actualStats.getString("episodeID"))
    }

    @Test fun androidDirectoryAndZipRestoreDocumentsCollectionsAndDistinctSavedState() {
        val feed = Feed("feed", "https://example.invalid/rss", "书 & 剧", mode = PlaybackMode.AUDIOBOOK)
        val episode = Episode("episode", feed.id, "guid", "第一章", "https://example.invalid/audio.mp3", saved = true,
            played = true, playedAt = now - 1000, changedAt = now, newEpisodesDismissedAt = now - 500)
        val document = EpisodeDocument(episode.id, cues = listOf(TextCue("段落", 1000, 2000,
            listOf(TimedWord("段落", 1000, 2000)), translation = "Translation", romanization = "duan luo", speaker = "说话人")),
            chapters = listOf(Chapter("章一", 0)), offsetMs = -350, source = "本地")
        val list = LocalPlaylist("book-list", "书籍集合", PlaybackMode.AUDIOBOOK, feedIds = listOf(feed.id), icon = "book", isVisible = false,
            artworkUrl = "https://example.invalid/book.jpg")
        val snapshot = BackupExportSnapshot(LibrarySnapshot(listOf(feed), listOf(episode)),
            LocalFeatures(listOf(list), documents = mapOf(episode.id to document)))
        val output = output("android.feedtunebackup")
        BackupExporter.writeDirectory(snapshot, output, BackupExporter.Options(createdAt = now))
        System.getProperty("feedtune.contractOutput")?.let { output.copyRecursively(File(it).resolveSibling("android.feedtunebackup")) }
        var closed = false
        val zip = object : ByteArrayOutputStream() { override fun close() { closed = true; super.close() } }
        BackupExporter.writeZip(output, zip)
        assertFalse("The caller owns the output stream", closed)
        val prepared = BackupPackageReader.prepareZip(zip.toByteArray().inputStream(), folder("zip"))
        val decoded = prepared.content
        assertEquals("book", decoded.playlists.single().icon); assertFalse(decoded.playlists.single().isVisible)
        assertEquals(list.artworkUrl, decoded.playlists.single().artworkUrl)
        assertEquals(episode.newEpisodesDismissedAt, decoded.episodes.single().newEpisodesDismissedAt)
        assertEquals(listOf(decoded.feeds.single().id), decoded.playlists.single().feedIds)
        assertEquals(document.copy(episodeId = decoded.episodes.single().id), decoded.documents.single())
        assertTrue(decoded.episodes.single().saved); assertFalse(decoded.episodes.single().favorite)
        assertTrue(decoded.episodeDownloads.isEmpty())
        assertTrue(File(prepared.root, BackupValidation.STATISTICS).isFile)
        assertEquals("[]", File(prepared.root, BackupValidation.STATISTICS).readText())
    }

    @Test fun lyricsEnvelopeAndValidatedXiaoyuzhouLocatorSurviveIosRoundTrip() {
        val eid = "89abcdef0123456701234567"
        val locator = "https://www.xiaoyuzhoufm.com/episode/$eid#rssmusic-transcript"
        val feed = Feed("feed", "https://publisher.example.invalid/rss", "播客")
        val episode = Episode("episode", feed.id, "xiaoyuzhou:$eid", "单集", "https://cdn.example.invalid/track.mp3",
            transcriptUrl = locator, chaptersUrl = "https://publisher.example.invalid/chapters.json")
        val lyrics = "[00:01.000]原始歌词\n[00:02.000]第二行"
        val envelope = JSONObject().put("_feedTuneOriginalLyrics", lyrics)
            .put("_feedTuneOriginalContentType", "text/lrc")
            .put("_feedTuneMusicMatch", JSONObject().put("title", "匹配歌曲").put("artist", "歌手"))
            .toString()
        val document = cc.feedtune.android.text.TextDocumentParser.parse("lyrics.json", envelope, "application/json")
        val output = output("xiaoyuzhou-roundtrip.feedtunebackup")
        BackupExporter.writeDirectory(BackupExportSnapshot(LibrarySnapshot(listOf(feed), listOf(episode)),
            LocalFeatures(documents = mapOf(episode.id to EpisodeDocument(episode.id, document.cues,
                originalContent = document.originalContent, originalContentType = document.originalContentType)))), output)
        val firstManifest = JSONObject(File(output, "manifest.json").readText())
        val firstDetails = firstManifest.getJSONArray("episodeDetails").getJSONObject(0)
        assertEquals(locator, firstDetails.getString("lyricsURLString"))
        assertEquals(envelope, firstDetails.getString("lyricsText"))
        val firstDecoded = BackupPackageReader.validateDirectory(output).content
        assertEquals(locator, firstDecoded.episodes.single().transcriptUrl)
        assertEquals("https://publisher.example.invalid/chapters.json", firstDecoded.episodes.single().chaptersUrl)
        assertEquals(envelope, firstDecoded.documents.single().originalContent)

        val second = output("xiaoyuzhou-roundtrip-2.feedtunebackup")
        BackupExporter.writeDirectory(BackupExportSnapshot(LibrarySnapshot(firstDecoded.feeds, firstDecoded.episodes),
            LocalFeatures(documents = firstDecoded.documents.associateBy { it.episodeId })), second)
        assertEquals(locator, JSONObject(File(second, "manifest.json").readText()).getJSONArray("episodeDetails")
            .getJSONObject(0).getString("lyricsURLString"))
        assertEquals(envelope, JSONObject(File(second, "manifest.json").readText()).getJSONArray("episodeDetails")
            .getJSONObject(0).getString("lyricsText"))
        assertTrue(firstManifest.getJSONObject("androidExtensions").getJSONArray("episodeStates")
            .getJSONObject(0).getString("chaptersUrl").contains("chapters.json"))
    }

    @Test fun paidIdentityFavoritesProgressAndOfflineReferencesSurviveDirectoryZipAndReexport() {
        val eid = "89abcdef0123456701234567"
        val source = "https://publisher.example.invalid/paid.xml"
        val feed = Feed(FeedIdentity.feedId(source), source, "付费节目",
            compatibilityJson = JSONObject().put("id", "portable-paid-feed").toString())
        val guid = "xiaoyuzhou:$eid"
        val transcript = "https://www.xiaoyuzhoufm.com/episode/$eid?mediaId=public-media#rssmusic-transcript"
        val audioBytes = "complete synthetic paid audio".toByteArray()
        val downloaded = File(folder("paid-original"), "audio.m4a").apply { writeBytes(audioBytes) }
        val privateAudio = "https://audio.example.invalid/full.m4a?token=must-not-export"
        val legacy = JSONObject().put("id", "portable-paid-episode").put("audio_url", privateAudio)
            .put("xiaoyuzhou_paid_episode_id", "222222222222222222222222")
        val episode = Episode(FeedIdentity.episodeId(feed.id, guid), feed.id, guid, "付费完整单集", XiaoyuzhouPaidAudio.locator(eid),
            favorite = true, saved = true, positionMs = 45_678, durationSeconds = 240.0,
            played = true, playedAt = now - 1_000, changedAt = now, localPath = downloaded.absolutePath,
            transcriptUrl = transcript, compatibilityJson = legacy.toString())
        val playlist = LibraryPlaylist("paid-list", "已收藏节目", PlaybackMode.PODCAST, episodeIds = listOf(episode.id))
        val snapshot = BackupExportSnapshot(LibrarySnapshot(listOf(feed), listOf(episode), listOf(playlist)), LocalFeatures())
        val root = output("paid.feedtunebackup")
        BackupExporter.writeDirectory(snapshot, root, BackupExporter.Options(includeDownloads = true, createdAt = now))
        val row = sync(root).getJSONArray("episodes").getJSONObject(0)
        assertEquals(eid, row.getString("xiaoyuzhou_paid_episode_id"))
        assertTrue(row.isNull("audio_url"))
        assertFalse(sync(root).toString().contains(privateAudio))
        assertFalse(sync(root).toString().contains(episode.audioUrl))
        val manifest = JSONObject(File(root, "manifest.json").readText())
        val details = manifest.getJSONArray("episodeDetails").getJSONObject(0)
        assertEquals(transcript, details.getString("lyricsURLString"))
        assertFalse(details.toString().contains(privateAudio))

        fun assertPaid(content: DecodedBackup) {
            val restored = content.episodes.single()
            assertEquals(episode.id, restored.id)
            assertEquals(guid, restored.guid)
            assertTrue(restored.isPaid)
            assertEquals(episode.audioUrl, restored.audioUrl)
            assertTrue(restored.favorite); assertTrue(restored.saved)
            assertEquals(episode.positionMs, restored.positionMs)
            assertEquals(episode.durationSeconds, restored.durationSeconds, 0.0)
            assertTrue(restored.played); assertEquals(episode.playedAt, restored.playedAt)
            assertEquals(transcript, restored.transcriptUrl)
            assertNull(restored.localPath)
            assertEquals(listOf(restored.id), content.playlists.single().episodeIds)
            assertFalse(restored.compatibilityJson!!.contains(privateAudio))
        }
        val first = BackupPackageReader.validateDirectory(root).content
        assertPaid(first)
        assertEquals(episode.id, first.episodeIdAliases["portable-paid-episode"])
        val reference = first.episodeDownloads.getValue(episode.id)
        assertEquals("resources/Downloads/${details.getString("downloadedRelativePath")}", reference)
        assertArrayEquals(audioBytes, File(root, reference).readBytes())

        val zip = ByteArrayOutputStream()
        BackupExporter.writeZip(root, zip)
        val prepared = BackupPackageReader.prepareZip(zip.toByteArray().inputStream(), folder("paid-zip"))
        assertPaid(prepared.content)
        assertEquals(first.episodeDownloads, prepared.content.episodeDownloads)
        val second = output("paid-reexport.feedtunebackup")
        BackupExporter.writeDirectory(BackupExportSnapshot(LibrarySnapshot(prepared.content.feeds,
            prepared.content.episodes.map { it.copy(localPath = File(prepared.root, reference).absolutePath) },
            prepared.content.playlists), LocalFeatures()), second,
            BackupExporter.Options(includeDownloads = true, createdAt = now))
        val reexported = BackupPackageReader.validateDirectory(second).content
        assertPaid(reexported)
        assertEquals(first.episodeDownloads, reexported.episodeDownloads)
        assertEquals(eid, sync(second).getJSONArray("episodes").getJSONObject(0).getString("xiaoyuzhou_paid_episode_id"))
        assertArrayEquals(audioBytes, File(second, reference).readBytes())

        val withoutAudio = output("paid-without-downloads.feedtunebackup")
        BackupExporter.writeDirectory(snapshot, withoutAudio, BackupExporter.Options(createdAt = now))
        val metadataOnly = BackupPackageReader.validateDirectory(withoutAudio).content
        assertPaid(metadataOnly)
        assertTrue(metadataOnly.episodeDownloads.isEmpty())
        assertTrue(metadataOnly.resources.none { it.path.startsWith("resources/Downloads/") })
    }

    @Test fun freeAudioExportsRemoveStalePaidIdentityInsteadOfRevivingItOnRestore() {
        val feed = Feed("feed", "https://publisher.example.invalid/free.xml", "普通节目")
        val audio = "https://audio.example.invalid/free.mp3"
        for ((index, stale) in listOf("89abcdef0123456701234567", "https://untrusted.example.invalid/audio.mp3").withIndex()) {
            val episode = Episode("episode", feed.id, "free-guid", "免费单集", audio,
                compatibilityJson = JSONObject().put("xiaoyuzhou_paid_episode_id", stale).toString())
            val root = output("free-stale-$index.feedtunebackup")
            BackupExporter.writeDirectory(BackupExportSnapshot(LibrarySnapshot(listOf(feed), listOf(episode)), LocalFeatures()), root)
            val row = sync(root).getJSONArray("episodes").getJSONObject(0)
            assertFalse(row.has("xiaoyuzhou_paid_episode_id"))
            assertEquals(audio, row.getString("audio_url"))
            val restored = BackupPackageReader.validateDirectory(root).content.episodes.single()
            assertFalse(restored.isPaid)
            assertEquals(audio, restored.audioUrl)
        }
    }

    @Test fun bilibiliChargeMetadataUnknownFieldsAndUserStateSurviveDirectoryZipAndReexport() {
        val source = "https://space.bilibili.com/123"
        val feed = Feed(FeedIdentity.feedId(source), source, "B 站频道")
        val video = "https://www.bilibili.com/video/BV1xx411c7mD?p=2&cid=456"
        val guid = "BV1xx411c7mD:456"
        val audioBytes = "synthetic bilibili offline audio".toByteArray()
        val offline = File(folder("charge-original"), "audio.m4a").apply { writeBytes(audioBytes) }
        for ((index, charged) in listOf(true, false, null).withIndex()) {
            val raw = JSONObject().put("id", "portable-charge-episode")
                .put("future_episode_metadata", JSONObject().put("revision", 9).put("opaque", JSONArray().put("keep")))
            val episode = Episode(FeedIdentity.episodeId(feed.id, guid), feed.id, guid, "视频", video,
                favorite = true, saved = true, positionMs = 23_750, durationSeconds = 120.0,
                played = true, playedAt = now - 1_000, changedAt = now, localPath = offline.absolutePath,
                compatibilityJson = BilibiliChargeMetadata.merge(raw.toString(), charged))
            val root = output("bilibili-charge-$index.feedtunebackup")
            BackupExporter.writeDirectory(BackupExportSnapshot(LibrarySnapshot(listOf(feed), listOf(episode)), LocalFeatures()),
                root, BackupExporter.Options(includeDownloads = true, createdAt = now))
            fun assertMetadata(row: JSONObject) {
                assertEquals(charged != null, row.has(BilibiliChargeMetadata.KEY))
                if (charged != null) assertEquals(charged, row.get(BilibiliChargeMetadata.KEY))
                assertEquals("portable-charge-episode", row.getString("id"))
                assertEquals(9, row.getJSONObject("future_episode_metadata").getInt("revision"))
                assertEquals("keep", row.getJSONObject("future_episode_metadata").getJSONArray("opaque").getString(0))
            }
            fun assertContent(content: DecodedBackup) {
                val restored = content.episodes.single()
                assertEquals(episode.id, restored.id)
                assertEquals(video, restored.audioUrl)
                assertEquals(charged == true, restored.isBilibiliChargeExclusive)
                assertFalse(restored.isPaid)
                assertTrue(restored.favorite); assertTrue(restored.saved); assertTrue(restored.played)
                assertEquals(episode.positionMs, restored.positionMs)
                assertEquals(episode.playedAt, restored.playedAt)
                assertMetadata(JSONObject(restored.compatibilityJson!!))
            }
            assertMetadata(sync(root).getJSONArray("episodes").getJSONObject(0))
            val directory = BackupPackageReader.validateDirectory(root).content
            assertContent(directory)
            val reference = directory.episodeDownloads.getValue(episode.id)
            assertArrayEquals(audioBytes, File(root, reference).readBytes())
            val zip = ByteArrayOutputStream()
            BackupExporter.writeZip(root, zip)
            val prepared = BackupPackageReader.prepareZip(zip.toByteArray().inputStream(), folder("bilibili-charge-zip-$index"))
            assertContent(prepared.content)
            assertEquals(directory.episodeDownloads, prepared.content.episodeDownloads)
            val second = output("bilibili-charge-reexport-$index.feedtunebackup")
            BackupExporter.writeDirectory(BackupExportSnapshot(LibrarySnapshot(prepared.content.feeds,
                prepared.content.episodes.map { it.copy(localPath = File(prepared.root, reference).absolutePath) }), LocalFeatures()),
                second, BackupExporter.Options(includeDownloads = true, createdAt = now))
            assertMetadata(sync(second).getJSONArray("episodes").getJSONObject(0))
            assertContent(BackupPackageReader.validateDirectory(second).content)
            assertArrayEquals(audioBytes, File(second, reference).readBytes())
        }
    }

    @Test fun deletedPlaylistHandlesMixedLegacyRowsAndRemovedMembersUseStableIosIds() {
        val mixed = LibraryPlaylist("mixed", "旧列表", PlaybackMode.PODCAST,
            feedIds = listOf("feed"), episodeIds = listOf("episode"))
        val deleted = JSONObject(BackupDeletedRecords.playlist(mixed, now))
        assertEquals(1, deleted.getJSONArray("playlists").length())
        assertEquals(2, deleted.getJSONArray("playlist_entries").length())

        val compatibility = JSONObject().put("id", "portable-list").put("_feedtuneBackup", JSONObject().put("entries",
            JSONArray().put(SyntheticIosBackup.entry("portable-member", episode = "portable-episode"))))
        val list = LibraryPlaylist("list", "歌单", PlaybackMode.MUSIC, episodeIds = listOf("local-episode"),
            compatibilityJson = compatibility.toString())
        val memberBundle = JSONObject(BackupDeletedRecords.removedMembers(list, emptySet(), setOf("local-episode"), now,
            mapOf("local-episode" to "portable-episode"))!!)
        val tombstone = memberBundle.getJSONArray("playlist_entries").getJSONObject(0)
        assertEquals("portable-member", tombstone.getString("id"))
        assertEquals("portable-list", tombstone.getString("playlist_id"))
        assertEquals("portable-episode", tombstone.getString("episode_id"))
        assertNotNull(tombstone.getString("deleted_at"))

        val active = JSONObject().put("version", 1).put("feeds", JSONArray()).put("episodes", JSONArray())
            .put("playlists", JSONArray()).put("playlist_entries", JSONArray().put(SyntheticIosBackup.entry("portable-member")))
        BackupDeletedRecords.appendToSnapshot(active, memberBundle.toString())
        assertEquals(1, active.getJSONArray("playlist_entries").length())
        assertFalse(active.getJSONArray("playlist_entries").getJSONObject(0).has("deleted_at"))
    }

    @Test fun sourceWithUnknownMimeSurvivesSeparateChaptersButRealWordEditsAreExported() {
        val feed = Feed("feed", "https://publisher.example/rss", "Podcast")
        val eid = "89abcdef0123456701234567"
        val locator = "https://www.xiaoyuzhoufm.com/episode/$eid#rssmusic-transcript"
        val episode = Episode("episode", feed.id, "xiaoyuzhou:$eid", "Episode", "https://cdn.example/audio.mp3", transcriptUrl = locator)
        val source = """{"segments":[{"body":"two words","startTime":1,"endTime":3,"words":[{"body":"two","startTime":1,"endTime":2},{"body":"words","startTime":2,"endTime":3}]}]}"""
        val parsed = cc.feedtune.android.text.TextDocumentParser.parse("source.json", source)
        val document = EpisodeDocument(episode.id, parsed.cues, chapters = listOf(Chapter("Separate chapter", 0)),
            originalContent = source, originalContentType = null)
        fun export(name: String, doc: EpisodeDocument): JSONObject {
            val target = output(name)
            BackupExporter.writeDirectory(BackupExportSnapshot(LibrarySnapshot(listOf(feed), listOf(episode)),
                LocalFeatures(documents = mapOf(episode.id to doc))), target)
            return JSONObject(File(target, "manifest.json").readText()).getJSONArray("episodeDetails").getJSONObject(0)
        }
        val original = export("unknown-mime.feedtunebackup", document)
        assertEquals(source, original.getString("lyricsText"))
        assertTrue(original.isNull("loadedLyricsContentType"))
        val changed = document.copy(cues = document.cues.map { cue -> cue.copy(words = cue.words.mapIndexed { index, word ->
            if (index == 0) word.copy(endMs = 1500) else word
        }) }, offsetMs = 250)
        val updated = export("word-edit.feedtunebackup", changed)
        assertNotEquals(source, updated.getString("lyricsText"))
        assertEquals(locator, updated.getString("lyricsURLString"))
        assertEquals(BackupCompatibility.fingerprint(updated.getString("lyricsText"), locator, "application/json"),
            updated.getString("lyricsTimingSourceFingerprint"))
        assertEquals(1.5, JSONObject(updated.getString("lyricsText")).getJSONArray("segments").getJSONObject(0)
            .getJSONArray("words").getJSONObject(0).getDouble("endTime"), 0.0)
    }

    @Test fun statisticsWithDeletedSubscriptionSurviveAndInvalidStatisticsFailBeforeRestore() {
        val record = ListeningRecord(episodeId = "deleted-episode", mode = PlaybackMode.MUSIC, startedAt = now,
            listenedMs = 1500, portableId = "history", deviceId = "device", sessionId = "session", feedId = "deleted-feed", feedTitle = "已删除节目")
        val output = output("history.feedtunebackup")
        BackupExporter.writeDirectory(BackupExportSnapshot(LibrarySnapshot(), LocalFeatures(listening = listOf(record))), output)
        assertEquals(record, BackupPackageReader.validateDirectory(output).content.listening.single())
        val resources = fixture.resources()
        resources[BackupValidation.STATISTICS] = "[{\"id\":\"bad\"}]".toByteArray()
        val directory = fixture.directory(folder("invalid"), fixture.manifest(resources = resources), resources)
        assertThrows(BackupFormatException::class.java) { BackupPackageReader.validateDirectory(directory) }
    }

    @Test fun linksLocalTranscriptOnlyWithExactGuidAndAudioIdentity() {
        val resources = fixture.resources()
        val audio = "https://cdn.example.invalid/track.mp3"
        val path = "resources/LocalTranscripts/" + BackupCompatibility.hash("shared-guid\n$audio".toByteArray()) + ".json"
        resources[path] = "{\"version\":\"1\",\"segments\":[{\"body\":\"原始稿\",\"startTime\":1,\"endTime\":2,\"words\":[]}]}".toByteArray()
        val manifest = fixture.manifest(resources = resources).put("episodeDetails", JSONArray())
        val decoded = BackupPackageReader.validateDirectory(fixture.directory(folder("transcript"), manifest, resources)).content
        assertEquals(path, decoded.episodeTranscripts.values.single())
        assertEquals("原始稿", decoded.documents.single().cues.single().text)
    }

    @Test fun organizationLinksMapBackToOriginalIosIds() {
        val decoded = IosBackupDecoder.decode(fixture.bytes(fixture.manifest()))
        val organization = JSONObject().put("version", 1).put("smartLists", JSONArray()).put("tags", JSONArray().put(JSONObject()
            .put("id", "12345678-1234-1234-1234-123456789abc").put("name", "标签").put("modeRaw", "music")
            .put("itemIDs", JSONArray(listOf(decoded.episodes.single().id))).put("isPinned", true).put("modifiedAt", 817_509_600.0)))
        val output = output("organization.feedtunebackup")
        BackupExporter.writeDirectory(BackupExportSnapshot(LibrarySnapshot(decoded.feeds, decoded.episodes), LocalFeatures(), organization.toString()), output)
        System.getProperty("feedtune.contractOutput")?.let { output.copyRecursively(File(it).resolveSibling("organization.feedtunebackup")) }
        val manifest = JSONObject(File(output, "manifest.json").readText())
        val actual = JSONObject(String(Base64.getDecoder().decode(manifest.getString("organizationData"))))
        assertEquals("old-episode", actual.getJSONArray("tags").getJSONObject(0).getJSONArray("itemIDs").getString(0))
    }

    @Test fun settingsExtensionIsPortableAndUnknownNamespacesAreIgnored() {
        val output = output("settings.feedtunebackup")
        val raw = "{\"theme\":\"DARK\",\"defaultSpeed\":1.25}"
        BackupExporter.writeDirectory(BackupExportSnapshot(LibrarySnapshot(), LocalFeatures(),
            androidSettingsJson = JSONObject().put("appSettings.v1", raw).put("unknown.future", "{}").toString()), output)
        val decoded = JSONObject(BackupPackageReader.validateDirectory(output).content.androidSettingsJson!!)
        assertEquals(1, decoded.length())
        assertEquals("DARK", decoded.getJSONObject("appSettings.v1").getString("theme"))
    }

    @Test fun nativeAndroidStatesExportWithTheFieldClocksRequiredByIosMerge() {
        val feed = Feed("feed", "https://example.invalid/rss", "原生")
        val episode = Episode("episode", feed.id, "guid", "原生单集", "https://example.invalid/audio.mp3",
            favorite = true, saved = true, positionMs = 12345, played = true, playedAt = now - 1000, changedAt = now)
        val output = output("native.feedtunebackup")
        BackupExporter.writeDirectory(BackupExportSnapshot(LibrarySnapshot(listOf(feed), listOf(episode)), LocalFeatures()), output)
        System.getProperty("feedtune.contractOutput")?.let { output.copyRecursively(File(it).resolveSibling("native.feedtunebackup")) }
        val row = sync(output).getJSONArray("episodes").getJSONObject(0)
        for (key in listOf("is_favorite", "is_saved", "playback_position", "played_at", "content"))
            assertNotNull("iOS merge needs $key", row.getJSONObject("field_changed_at").getString(key))
        assertNotNull(row.getString("content_updated_at"))
    }

    @Test fun originalNanosecondsAndUnmatchedCalibrationRemainUntilUserChangesThem() {
        val precise = "2026-11-26T08:09:10.125678Z"
        val text = "[00:01.000]原文"
        val manifest = fixture.manifest(snapshot = fixture.snapshot(episodes = listOf(fixture.episode()
            .put("published_at", precise).put("played_at", precise).put("changed_at", precise)
            .put("field_changed_at", JSONObject().put("is_saved", precise)))))
        manifest.getJSONArray("episodeDetails").getJSONObject(0).put("lyricsText", text).put("lyricsContentType", "text/lrc")
            .put("lyricsTimingOffset", 2.345678).put("lyricsTimingSourceFingerprint", "old-source")
        val decoded = IosBackupDecoder.decode(fixture.bytes(manifest))
        val snapshot = BackupExportSnapshot(LibrarySnapshot(decoded.feeds, decoded.episodes),
            LocalFeatures(documents = decoded.documents.associateBy { it.episodeId }))
        val output = output("precision.feedtunebackup")
        BackupExporter.writeDirectory(snapshot, output)
        val row = sync(output).getJSONArray("episodes").getJSONObject(0)
        assertEquals(precise, row.getString("published_at")); assertEquals(precise, row.getString("played_at"))
        assertEquals(precise, row.getString("changed_at"))
        assertEquals(precise, row.getJSONObject("field_changed_at").getString("is_saved"))
        val detail = JSONObject(File(output, "manifest.json").readText()).getJSONArray("episodeDetails").getJSONObject(0)
        assertEquals(2.345678, detail.getDouble("lyricsTimingOffset"), 0.0)
        assertEquals("old-source", detail.getString("lyricsTimingSourceFingerprint"))
        val edited = output("edited.feedtunebackup")
        BackupExporter.writeDirectory(snapshot.copy(library = snapshot.library.copy(episodes = decoded.episodes.map {
            it.copy(title = "已编辑", favorite = true, changedAt = now) })), edited)
        val changed = sync(edited).getJSONArray("episodes").getJSONObject(0)
        assertEquals(BackupCompatibility.iso(now), changed.getJSONObject("field_changed_at").getString("is_favorite"))
        assertEquals(BackupCompatibility.iso(now), changed.getString("content_updated_at"))
        assertEquals(precise, changed.getJSONObject("field_changed_at").getString("is_saved"))
    }

    @Test fun invalidOriginalTranscriptIsPreservedByteForByte() {
        val resources = fixture.resources()
        val path = "resources/LocalTranscripts/" + BackupCompatibility.hash("shared-guid\nhttps://cdn.example.invalid/track.mp3".toByteArray()) + ".json"
        val raw = "{ broken future payload }\n".toByteArray()
        resources[path] = raw
        val prepared = BackupPackageReader.validateDirectory(fixture.directory(folder("original-transcript"),
            fixture.manifest(resources = resources).put("episodeDetails", JSONArray()), resources))
        val content = prepared.content
        assertTrue(content.documents.isEmpty()); assertEquals(path, content.episodeTranscripts.values.single())
        assertTrue(content.warnings.any { it.contains("原始资源已保留") })
        val output = output("transcript-roundtrip.feedtunebackup")
        BackupExporter.writeDirectory(BackupExportSnapshot(LibrarySnapshot(content.feeds, content.episodes), LocalFeatures(),
            preservedResources = mapOf(path to File(prepared.root, path).absolutePath)), output)
        assertArrayEquals(raw, File(output, path).readBytes())
        assertEquals(path, BackupPackageReader.validateDirectory(output).content.episodeTranscripts.values.single())
    }

    @Test fun settingsRemapLibraryIdsAndExcludeCredentialsTimersAndWorkerState() {
        val content = IosBackupDecoder.decode(fixture.bytes(fixture.manifest()))
        val feedId = content.feeds.single().id
        val settings = JSONObject().put("appSettings.v1", JSONObject().put("theme", "DARK").put("accountToken", "not-portable")
            .put("xiaoyuzhouLoginEnabled", true).put("diagnosticsUntil", now))
            .put("playbackPreferences.v1", JSONObject().put("channelSpeeds", JSONObject().put("PODCAST:$feedId", 1.25))
                .put("timers", JSONObject().put("PODCAST", "running")))
            .put("libraryLayout.v1", JSONObject().put("PODCAST", JSONObject().put("order", JSONArray(listOf(feedId))).put("columns", 2)))
            .put("automation.v1", JSONObject().put("autoDownloadFeedIds", JSONArray(listOf(feedId))).put("lastRefreshAt", now)
                .put("feed_checkpoints", JSONObject())).put("accountStore", JSONObject().put("cookie", "not-portable"))
        val output = output("settings-ids.feedtunebackup")
        BackupExporter.writeDirectory(BackupExportSnapshot(LibrarySnapshot(content.feeds, content.episodes), LocalFeatures(),
            androidSettingsJson = settings.toString()), output)
        val portable = JSONObject(File(output, "manifest.json").readText()).getJSONObject("androidExtensions").getJSONObject("settings")
        assertEquals(1.25, portable.getJSONObject("playbackPreferences.v1").getJSONObject("channelSpeeds").getDouble("PODCAST:old-feed"), 0.0)
        val restored = JSONObject(BackupPackageReader.validateDirectory(output).content.androidSettingsJson!!)
        assertFalse(restored.toString().contains("not-portable")); assertFalse(restored.toString().contains("timers"))
        assertFalse(restored.toString().contains("lastRefreshAt")); assertFalse(restored.toString().contains("feed_checkpoints"))
        assertEquals(feedId, restored.getJSONObject("libraryLayout.v1").getJSONObject("PODCAST").getJSONArray("order").getString(0))
        assertEquals(feedId, restored.getJSONObject("automation.v1").getJSONArray("autoDownloadFeedIds").getString(0))
    }

    @Test fun mixedCollectionsAndSymlinkAncestorsAreRejected() {
        val feed = Feed("feed", "https://example.invalid/rss", "节目")
        val episode = Episode("episode", feed.id, "guid", "单集", "https://example.invalid/audio.mp3")
        val list = LocalPlaylist("mixed", "混合列表", PlaybackMode.PODCAST, episodeIds = listOf(episode.id), feedIds = listOf(feed.id))
        assertThrows(BackupFormatException::class.java) { BackupExporter.writeDirectory(BackupExportSnapshot(
            LibrarySnapshot(listOf(feed), listOf(episode)), LocalFeatures(playlists = listOf(list))), output("mixed.feedtunebackup")) }
        val link = output("link")
        java.nio.file.Files.createSymbolicLink(link.toPath(), folder("real").toPath())
        assertThrows(BackupFormatException::class.java) { BackupExporter.writeDirectory(BackupExportSnapshot(LibrarySnapshot(), LocalFeatures()),
            File(link, "link.feedtunebackup")) }
    }

    @Test fun sourcePrecisionStatisticsAndDeletedOriginalIdentitiesSurviveExport() {
        val resources = fixture.resources()
        val record = JSONObject().put("id", "precise").put("deviceID", "phone").put("sessionID", "session")
            .put("feedID", "old-feed").put("episodeID", "old-episode").put("feedTitle", "历史").put("mode", "podcast")
            .put("start", 817_509_600.125123).put("end", 817_509_600.125623).put("seconds", .0005)
        resources[BackupValidation.STATISTICS] = JSONArray().put(record).toString().toByteArray()
        val content = BackupPackageReader.validateDirectory(fixture.directory(folder("precise-stats"), fixture.manifest(resources = resources), resources)).content
        assertEquals(1, content.listening.single().listenedMs.toInt())
        val output = output("precise-statistics.feedtunebackup")
        BackupExporter.writeDirectory(BackupExportSnapshot(LibrarySnapshot(), LocalFeatures(listening = content.listening),
            listeningJson = content.listeningJson), output)
        val actual = JSONArray(File(output, BackupValidation.STATISTICS).readText()).getJSONObject(0)
        assertEquals(record.getDouble("start"), actual.getDouble("start"), 0.0)
        assertEquals(record.getDouble("end"), actual.getDouble("end"), 0.0)
        assertEquals(.0005, actual.getDouble("seconds"), 0.0)
        assertEquals("old-feed", actual.getString("feedID")); assertEquals("old-episode", actual.getString("episodeID"))
        System.getProperty("feedtune.contractOutput")?.let { output.copyRecursively(File(it).resolveSibling("precise-statistics.feedtunebackup")) }
    }

    private fun sync(root: File): JSONObject = JSONObject(String(Base64.getDecoder().decode(
        JSONObject(File(root, "manifest.json").readText()).getString("snapshotData"))))

    @Test fun opmlEscapesTitlesAndQueriesAndSkipsPlatformPages() {
        val feeds = listOf(Feed("rss", "https://example.invalid/rss?a=1&b=2", "A <B> \"C\""),
            Feed("bili", "https://www.bilibili.com/video/BV1test", "视频"))
        val output = ByteArrayOutputStream()
        BackupExporter.writeOpml(BackupExportSnapshot(LibrarySnapshot(feeds), LocalFeatures()), output)
        val xml = output.toString("UTF-8")
        assertTrue(xml.contains("A &lt;B&gt; &quot;C&quot;")); assertTrue(xml.contains("a=1&amp;b=2"))
        assertFalse(xml.contains("bilibili.com"))
        assertEquals(listOf(feeds[0].sourceUrl), cc.feedtune.android.transfer.OpmlParser().parse(xml.byteInputStream()).urls)
    }
}
