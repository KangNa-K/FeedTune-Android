package cc.feedtune.android.data

import android.app.Application
import androidx.room.Room
import cc.feedtune.android.backup.IosBackupDecoder
import cc.feedtune.android.backup.SyntheticIosBackup
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.text.LyricsProvider
import cc.feedtune.android.text.LyricsSelection
import cc.feedtune.android.text.MatchedMusicMetadata
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class MatchedMusicIntegrationTest {
    private val original = "\uFEFF[00:01]Original\r\n[00:03]Next\r\n"
    private val artwork = "https://image.example/matched.jpg"
    private val clock = 1_800_000_000_000L
    private fun envelope(cover: Boolean = true): String = JSONObject()
        .put("_feedTuneOriginalLyrics", original).put("_feedTuneOriginalContentType", "text/lrc")
        .put("_feedTuneMusicMatch", JSONObject().put("title", "Matched song").put("artist", "").apply {
            if (cover) put("artworkURLString", artwork)
        }).toString()

    private fun compatibility(text: String?, marker: JSONObject? = null): String = JSONObject().put("_feedtuneBackup", JSONObject().apply {
        marker?.let { put("musicMatch", it) }
        text?.let { put("details", JSONObject().put("lyricsText", it)) }
    }).toString()

    private fun decoded(mode: PlaybackMode, text: String) = SyntheticIosBackup.let { fixture ->
        val snapshot = fixture.snapshot(feeds = listOf(fixture.feed(category = mode.name.lowercase())),
            episodes = listOf(fixture.episode().put("author", "Publisher artist").put("artwork_url", "https://image.example/publisher.jpg")))
        val manifest = fixture.manifest(snapshot = snapshot)
        manifest.getJSONArray("episodeDetails").getJSONObject(0).put("lyricsText", text)
            .put("lyricsContentType", "application/json").put("loadedLyricsContentType", "application/json")
        IosBackupDecoder.decode(fixture.bytes(manifest))
    }

    @Test fun standardIosEnvelopeProjectsOnlyMetadataAndRetainsRawSource() {
        val text = envelope()
        val result = decoded(PlaybackMode.MUSIC, text)
        val episode = result.episodes.single()
        assertEquals("Matched song", episode.title)
        assertEquals("", episode.author)
        assertEquals(artwork, episode.artworkUrl)
        assertEquals(120.5, episode.durationSeconds, 0.0)
        assertEquals(12_345L, episode.positionMs)
        assertEquals("shared-guid", episode.guid)
        val details = JSONObject(episode.compatibilityJson!!).getJSONObject("_feedtuneBackup").getJSONObject("details")
        assertEquals(text, details.getString("lyricsText"))
        assertEquals(original, MatchedMusicMetadata.parse(details.getString("lyricsText"))!!.originalLyrics)
    }

    @Test fun decoderDoesNotProjectMusicMetadataInOtherModes() {
        for (mode in listOf(PlaybackMode.PODCAST, PlaybackMode.AUDIOBOOK)) {
            val episode = decoded(mode, envelope()).episodes.single()
            assertEquals("合成单集", episode.title)
            assertEquals("Publisher artist", episode.author)
            assertEquals("https://image.example/publisher.jpg", episode.artworkUrl)
        }
    }

    @Test fun malformedIosMatchKeepsPublisherProjectionAndOriginalEnvelope() {
        val malformed = listOf(
            JSONObject(envelope()).apply { getJSONObject("_feedTuneMusicMatch").put("title", 42) },
            JSONObject(envelope()).apply { getJSONObject("_feedTuneMusicMatch").put("artist", JSONObject.NULL) },
            JSONObject(envelope()).apply { getJSONObject("_feedTuneMusicMatch").put("artworkURLString", "https://user:password@image.example/a.jpg") },
            JSONObject(envelope()).put("_feedTuneOriginalLyrics", JSONObject.NULL),
            JSONObject(envelope()).put("_feedTuneAndroidMusicMatch", JSONObject().put("provider", "netease")
                .put("songId", "123").put("album", "Album").put("durationSeconds", "120")),
        )
        for (payload in malformed) {
            val text = payload.toString()
            val episode = decoded(PlaybackMode.MUSIC, text).episodes.single()
            assertEquals("合成单集", episode.title)
            assertEquals("Publisher artist", episode.author)
            assertEquals("https://image.example/publisher.jpg", episode.artworkUrl)
            assertEquals(text, JSONObject(episode.compatibilityJson!!).getJSONObject("_feedtuneBackup")
                .getJSONObject("details").getString("lyricsText"))
        }
    }

    private fun episode() = Episode("e", "f", "g", "Publisher", "https://audio.example/one.mp3",
        author = "Publisher artist", artworkUrl = "https://image.example/publisher.jpg", durationSeconds = 120.0)

    @Test fun refreshUsesTypedBoundValuesWhileRetainingPlaybackState() {
        val old = episode().copy(title = "Stale projection", author = "Stale artist", favorite = true, positionMs = 30_000,
            saved = true, localPath = "/offline/audio", compatibilityJson = compatibility(envelope()))
        val incoming = episode().copy(title = "New publisher", audioUrl = "https://audio.example/new.mp3", durationSeconds = 180.0)
        val result = EpisodeMergeRules.merge(incoming, old, PlaybackMode.MUSIC)
        assertEquals("Matched song", result.title)
        assertEquals("", result.author)
        assertEquals(artwork, result.artworkUrl)
        assertEquals(incoming.audioUrl, result.audioUrl)
        assertEquals(180.0, result.durationSeconds, 0.0)
        assertEquals(30_000L, result.positionMs)
        assertTrue(result.favorite)
        assertTrue(result.saved)
        assertEquals(old.localPath, result.localPath)
        assertEquals(old.compatibilityJson, result.compatibilityJson)
    }

    @Test fun legacyMarkerAndInvalidEnvelopeCannotLockPublisherFields() {
        val legacy = JSONObject().put("title", "Legacy title").put("artist", "Artist").put("artwork", artwork)
        val invalid = JSONObject(envelope()).apply { getJSONObject("_feedTuneMusicMatch").put("artist", 42) }.toString()
        for (text in listOf(null, "Plain original lyrics", invalid)) {
            val old = episode().copy(title = "Stale title", author = "Stale author", artworkUrl = artwork,
                compatibilityJson = compatibility(text, legacy))
            val result = EpisodeMergeRules.merge(episode(), old, PlaybackMode.MUSIC)
            assertEquals("Publisher", result.title)
            assertEquals("Publisher artist", result.author)
            assertEquals("https://image.example/publisher.jpg", result.artworkUrl)
        }
        // Earlier apply versions stored both a marker and the full envelope; validate the latter.
        assertEquals("Matched song", EpisodeMergeRules.merge(episode(), episode().copy(
            compatibilityJson = compatibility(envelope(), legacy)), PlaybackMode.MUSIC).title)
    }

    @Test fun refreshIsModeScopedAndMissingMatchedCoverDoesNotFreezePublisherCover() {
        val old = episode().copy(title = "Stale", artworkUrl = artwork, compatibilityJson = compatibility(envelope(false)))
        for (mode in listOf(PlaybackMode.PODCAST, PlaybackMode.AUDIOBOOK)) {
            assertEquals("Publisher", EpisodeMergeRules.merge(episode(), old, mode).title)
        }
        assertEquals("Publisher", EpisodeMergeRules.merge(episode(), old).title)
        val music = EpisodeMergeRules.merge(episode(), old, PlaybackMode.MUSIC)
        assertEquals("Matched song", music.title)
        assertEquals("https://image.example/publisher.jpg", music.artworkUrl)
    }

    private fun selection() = LyricsSelection(LyricsProvider.NETEASE, "123", "Chosen song", "Chosen artist", "Album",
        artwork, 234.5, """{"segments":[{"body":"Exact original","startTime":1,"endTime":2}]}""")

    private fun <T> withRepository(mode: PlaybackMode = PlaybackMode.MUSIC, block: suspend (LibraryDatabase, RoomLibraryRepository, String) -> T): T = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), LibraryDatabase::class.java).build()
        val repository = RoomLibraryRepository(database, FeedFetcher { _, _ -> FeedResponse.Content(
            ParsedFeed("Publisher", "Description", episodes = listOf(ParsedEpisode("one", "Publisher song",
                "https://audio.example/one.mp3", durationSeconds = 120.0))), FeedValidators()) }) { clock }
        try {
            val url = "https://publisher.example/feed"
            repository.importFeed(url, mode)
            block(database, repository, FeedIdentity.episodeId(FeedIdentity.feedId(url), "one"))
        } finally { repository.close() }
    }

    @Test fun roomApplyPersistsStampedMetadataAndExactOriginalAndClearsOldSource(): Unit = withRepository { database, repository, id ->
        repository.saveProgress(id, 30_000, 120_000)
        val before = database.libraryDao().episode(id)!!
        val stale = JSONObject().put("lyricsURLString", "https://old.example/text")
            .put("fallbackLyricsURLString", "https://old.example/fallback").put("fallbackLyricsContentType", "text/lrc")
            .put("lyricsMatchError", "Old error").put("lyricsLoadFailed", true).put("unrelatedField", "keep")
        database.libraryDao().upsertEpisodes(listOf(before.copy(compatibilityJson = JSONObject()
            .put("_feedtuneBackup", JSONObject().put("details", stale)).toString())))
        val selection = selection()
        repository.applyLyricsSelection(id, selection)
        val stored = database.libraryDao().episode(id)!!
        assertEquals(selection.title, stored.title)
        assertEquals(selection.artist, stored.author)
        assertEquals(artwork, stored.artworkUrl)
        assertEquals(before.audioUrl, stored.audioUrl)
        assertEquals(before.guid, stored.guid)
        assertEquals(before.positionMs, stored.positionMs)
        assertEquals(120.0, stored.durationSeconds, 0.0)
        assertEquals(clock, stored.changedAt)
        val extra = JSONObject(stored.compatibilityJson!!).getJSONObject("_feedtuneBackup")
        val details = extra.getJSONObject("details")
        for (key in listOf("lyricsURLString", "fallbackLyricsURLString", "fallbackLyricsContentType", "lyricsMatchError")) assertFalse(details.has(key))
        assertEquals("keep", details.getString("unrelatedField"))
        assertFalse(details.getBoolean("lyricsLoadFailed"))
        assertEquals("manual", details.getString("lyricsSource"))
        val envelope = details.getString("lyricsText")
        assertNotNull(MatchedMusicMetadata.parse(envelope))
        val payload = JSONObject(envelope)
        assertEquals(selection.transcriptJson, payload.getString("_feedTuneOriginalLyrics"))
        for (metadata in listOf(extra.getJSONObject("musicMatch"), payload.getJSONObject("_feedTuneAndroidMusicMatch"))) {
            assertEquals(234.5, metadata.getDouble("durationSeconds"), 0.0)
            assertEquals(selection.filename, metadata.getString("filename"))
            assertEquals(clock, metadata.getLong("appliedAt"))
        }
        val document = repository.features.value.documents.getValue(id)
        assertEquals(envelope, document.originalContent)
        assertEquals("application/json", document.originalContentType)
    }

    @Test fun roomInvalidSelectionLeavesMetadataAndDocumentUnchanged(): Unit = withRepository { database, repository, id ->
        repository.applyLyricsSelection(id, selection())
        val before = database.libraryDao().episode(id)
        val document = repository.features.value.documents.getValue(id)
        val invalid = listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY).map { selection().copy(durationSeconds = it) } +
            listOf(selection().copy(artworkUrl = "https://user:password@image.example/a.jpg"), selection().copy(songId = ""))
        for (selection in invalid) {
            assertThrows(IllegalArgumentException::class.java) { runBlocking { repository.applyLyricsSelection(id, selection) } }
            assertEquals(before, database.libraryDao().episode(id))
            assertEquals(document, repository.features.value.documents.getValue(id))
        }
    }

    @Test fun roomApplyRejectsNonMusicMode(): Unit = withRepository(PlaybackMode.PODCAST) { database, repository, id ->
        val before = database.libraryDao().episode(id)
        assertThrows(IllegalArgumentException::class.java) { runBlocking { repository.applyLyricsSelection(id, selection()) } }
        assertEquals(before, database.libraryDao().episode(id))
        assertFalse(repository.features.value.documents.containsKey(id))
    }

    @Test fun automaticIdentityKeepsPublisherLyricsTimingCalibrationAndArtwork(): Unit = withRepository { database, repository, id ->
        val dao = database.localContentDao()
        dao.insertSource(DocumentSourceEntity(id, PUBLISHER_TEXT, "https://publisher.example/song.lrc", 150,
            "publisher-fingerprint", original, "text/lrc"))
        dao.insertCues(listOf(TextCueEntity(id, PUBLISHER_TEXT, 0, "Original", 1000, 3000, "原文", "", "")))
        dao.saveOffset(DocumentOffsetEntity(id, 450, "publisher-fingerprint"))
        val before = withTimeout(5000) { repository.features.first {
            it.documents[id]?.let { document -> document.cues.isNotEmpty() && document.offsetMs == 450L } == true
        }.documents.getValue(id) }
        val episode = database.libraryDao().episode(id)!!.toModel()

        assertTrue(repository.applyAutomaticMusicSelection(episode, selection(), before))

        val stored = database.libraryDao().episode(id)!!
        val after = repository.features.value.documents.getValue(id)
        assertEquals("Chosen song", stored.title)
        assertEquals("Chosen artist", stored.author)
        assertEquals(episode.artworkUrl, stored.artworkUrl)
        assertEquals(before.cues, after.cues)
        assertEquals(before.source, after.source)
        assertEquals(before.offsetMs, after.offsetMs)
        assertEquals("publisher-fingerprint", dao.sources().single { it.episodeId == id }.fingerprint)
        assertEquals(before.originalContent, MatchedMusicMetadata.parse(after.originalContent)!!.originalLyrics)
        repository.refreshFeed(episode.feedId)
        assertEquals("Chosen song", database.libraryDao().episode(id)!!.title)
    }
}
