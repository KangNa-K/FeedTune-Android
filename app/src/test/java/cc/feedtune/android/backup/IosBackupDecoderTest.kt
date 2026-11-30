package cc.feedtune.android.backup

import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.core.XiaoyuzhouPaidAudio
import cc.feedtune.android.core.isPaid
import cc.feedtune.android.data.FeedIdentity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class IosBackupDecoderTest {
    private val fixture = SyntheticIosBackup
    private fun decode(manifest: JSONObject = fixture.manifest()): DecodedBackup = IosBackupDecoder.decode(fixture.bytes(manifest))
    private fun decodeSnapshot(snapshot: JSONObject): DecodedBackup = decode(fixture.manifest(snapshot = snapshot))
    private val paidEid = "89abcdef0123456701234567"

    private fun paidManifest(
        guid: String = "xiaoyuzhou:$paidEid", field: Any? = paidEid, transcript: String? = null,
        source: String = fixture.SOURCE, audio: String? = null,
    ): JSONObject {
        val episode = fixture.episode(guid = guid).put("xiaoyuzhou_paid_episode_id", field ?: JSONObject.NULL)
            .put("audio_url", audio ?: JSONObject.NULL)
        val details = fixture.details(guid = guid)
        if (transcript != null) details.put("lyricsURLString", transcript)
        return fixture.manifest(snapshot = fixture.snapshot(feeds = listOf(fixture.feed().put("feed_url", source)),
            episodes = listOf(episode))).put("episodeDetails", JSONArray().put(details))
    }

    @Test fun paidIdentityRequiresMatchingGuidOrScopedTranscriptAndNeverImportsSuppliedMediaUrl() {
        val transcript = "https://www.xiaoyuzhoufm.com/episode/$paidEid#rssmusic-transcript"
        val pid = "0123456789abcdef01234567"
        val cases = listOf(
            Triple("xiaoyuzhou:$paidEid", fixture.SOURCE, null),
            Triple("https://www.xiaoyuzhoufm.com/episode/$paidEid", fixture.SOURCE, null),
            Triple(paidEid, "https://www.xiaoyuzhoufm.com/podcast/$pid", null),
            Triple(paidEid, "https://www.xiaoyuzhoufm.com/episode/$paidEid", null),
            Triple("publisher-guid", fixture.SOURCE, transcript),
        )
        val privateAudio = "https://audio.example.invalid/full.mp3?token=must-not-import"
        for ((guid, source, locator) in cases) {
            val content = decode(paidManifest(guid = guid, source = source, transcript = locator, audio = privateAudio))
            val episode = content.episodes.single()
            assertTrue(episode.isPaid)
            assertEquals(XiaoyuzhouPaidAudio.locator(paidEid), episode.audioUrl)
            assertEquals(guid, episode.guid)
            assertEquals(12_345L, episode.positionMs)
            assertTrue(episode.saved)
            assertEquals(fixture.AUDIO, content.episodeDownloads[episode.id])
            assertFalse(episode.compatibilityJson!!.contains(privateAudio))
            assertTrue(JSONObject(episode.compatibilityJson!!).isNull("audio_url"))
            if (locator != null) assertEquals(locator, episode.transcriptUrl)
        }
    }

    @Test fun paidFieldRejectsMalformedIdsWrongTypesAndUrlsWithSanitizedErrors() {
        val invalid = listOf(
            "", paidEid.dropLast(1), paidEid + "0", paidEid.uppercase(), "g".repeat(24),
            " $paidEid", "$paidEid\n", "$paidEid?token=private", "$paidEid#fragment",
            "https://audio.example.invalid/full.mp3?token=private", XiaoyuzhouPaidAudio.locator(paidEid),
            true, 123, JSONArray().put(paidEid), JSONObject().put("eid", paidEid),
        )
        for (value in invalid) {
            val error = assertThrows(BackupFormatException::class.java) { decode(paidManifest(field = value)) }
            if (value.toString().isNotEmpty()) assertFalse(error.message.orEmpty().contains(value.toString()))
            assertFalse(error.message.orEmpty().contains(paidEid))
        }
    }

    @Test fun paidFieldCannotOverrideMissingOrConflictingGuidOrTranscriptEvidence() {
        val other = "222222222222222222222222"
        for (guid in listOf("publisher-guid", "xiaoyuzhou:$other", "https://www.xiaoyuzhoufm.com/episode/$other")) {
            assertThrows(BackupFormatException::class.java) { decode(paidManifest(guid = guid)) }
        }
        for (fragment in listOf("", "#rssmusic-transcript")) {
            assertThrows(BackupFormatException::class.java) {
                decode(paidManifest(transcript = "https://www.xiaoyuzhoufm.com/episode/$other$fragment"))
            }
        }
        assertThrows(BackupFormatException::class.java) {
            decode(paidManifest(guid = other, source = "https://www.xiaoyuzhoufm.com/podcast/$paidEid",
                transcript = "https://www.xiaoyuzhoufm.com/episode/$paidEid#rssmusic-transcript"))
        }
        val wrongTuple = paidManifest(guid = "publisher-guid").put("episodeDetails", JSONArray().put(
            fixture.details(guid = "another-guid").put("lyricsURLString",
                "https://www.xiaoyuzhoufm.com/episode/$paidEid#rssmusic-transcript")))
        assertThrows(BackupFormatException::class.java) { decode(wrongTuple) }
        assertThrows(BackupFormatException::class.java) {
            decode(paidManifest(guid = "publisher-guid", transcript = "https://unrelated.example.invalid/episode/$paidEid#rssmusic-transcript"))
        }
    }

    @Test fun paidLocatorInAudioUrlAloneDoesNotEnableTheScheme() {
        val row = fixture.episode(guid = "xiaoyuzhou:$paidEid").put("audio_url", XiaoyuzhouPaidAudio.locator(paidEid))
        val episode = decodeSnapshot(fixture.snapshot(episodes = listOf(row))).episodes.single()
        assertFalse(episode.isPaid)
        assertEquals("", episode.audioUrl)
    }

    @Test fun mergedRowsRetainPaidIdentityAndRejectConflictingPaidIds() {
        val guid = "xiaoyuzhou:$paidEid"
        val paid = fixture.episode(id = "paid-old", guid = guid).put("xiaoyuzhou_paid_episode_id", paidEid)
            .put("is_favorite", true)
        val publicRow = fixture.episode(id = "public-new", guid = guid)
            .put("changed_at", "2026-11-27T08:09:10.125Z").put("playback_position", 56.75)
        for (rows in listOf(listOf(paid, publicRow), listOf(publicRow, paid))) {
            val content = decodeSnapshot(fixture.snapshot(episodes = rows))
            val restored = content.episodes.single()
            assertTrue(restored.isPaid)
            assertEquals(XiaoyuzhouPaidAudio.locator(paidEid), restored.audioUrl)
            assertTrue(restored.favorite)
            assertEquals(56_750L, restored.positionMs)
            assertEquals(restored.id, content.episodeIdAliases["paid-old"])
            assertEquals(restored.id, content.episodeIdAliases["public-new"])
            val raw = JSONObject(restored.compatibilityJson!!)
            assertEquals(paidEid, raw.getString("xiaoyuzhou_paid_episode_id"))
            assertTrue(raw.isNull("audio_url"))
        }
        val conflict = JSONObject(publicRow.toString()).put("xiaoyuzhou_paid_episode_id", "222222222222222222222222")
        assertThrows(BackupFormatException::class.java) {
            decodeSnapshot(fixture.snapshot(episodes = listOf(paid, conflict)))
        }
    }

    @Test fun decodesAllThreeActualArchiveVersionsAndPortableResourceLocations() {
        for (version in 1..3) {
            val decoded = decode(fixture.manifest(version))
            val feed = decoded.feeds.single()
            val episode = decoded.episodes.single()
            assertEquals(FeedIdentity.feedId(fixture.SOURCE), feed.id)
            assertEquals(fixture.SOURCE, feed.sourceUrl)
            assertEquals("我的标题", feed.title)
            assertEquals("我的简介", feed.description)
            assertEquals(FeedIdentity.episodeId(feed.id, "shared-guid"), episode.id)
            assertEquals(feed.id, episode.feedId)
            assertFalse(episode.favorite)
            assertTrue(episode.saved)
            assertEquals(12_345L, episode.positionMs)
            assertEquals(120.5, episode.durationSeconds, 0.0)
            assertTrue(episode.played)
            assertNull(episode.localPath)
            assertEquals(fixture.AUDIO, decoded.episodeDownloads[episode.id])
            assertEquals(fixture.COVER, decoded.feedArtwork[feed.id])
            assertEquals(if (version == 1) 2 else 3, decoded.resources.size)
        }
    }

    @Test fun warningsClearlyDescribeUnsupportedDataWithoutEchoingUrlsOrIds() {
        val decoded = decode()
        val text = decoded.warnings.joinToString("\n")
        assertTrue(text.contains("账号"))
        assertTrue(text.contains("偏好"))
        assertFalse(text.contains("不导入歌词"))
        assertFalse(text.contains("played_at 仅"))
        assertFalse(text.contains(fixture.SOURCE))
        assertFalse(text.contains("old-episode"))
    }

    @Test fun usesRequestUrlRatherThanLocalRouteIdAndRetainsRefreshQuery() {
        val source = "https://rss.example.invalid/multi-user/feed/42.xml?revision=2"
        val feed = fixture.feed("/api/feed/42.xml", source).put("source_url", "/api/feed/42.xml")
        val episode = fixture.episode(feed = "/api/feed/42.xml")
        val content = decodeSnapshot(fixture.snapshot(feeds = listOf(feed), episodes = listOf(episode)))
        assertEquals("/api/feed/42.xml", content.feeds.single().id)
        assertEquals(source, content.feeds.single().sourceUrl)
    }

    @Test fun fallsBackToValidHttpSourceUrlWhenOtherSourceFieldsAreNotHttp() {
        val feed = fixture.feed().put("feed_url", "/not/an/http/source").put("resolved_source_url", "file:///ios/feed.xml")
            .put("original_source_url", JSONObject.NULL).put("source_url", fixture.SOURCE)
        assertEquals(fixture.SOURCE, decodeSnapshot(fixture.snapshot(feeds = listOf(feed))).feeds.single().sourceUrl)
    }

    @Test fun sharedGuidInDifferentFeedsNeverCollidesAndOldPlaylistIdsAreRemapped() {
        val feeds = listOf(fixture.feed("first"), fixture.feed("second", "https://two.example.invalid/feed"))
        val episodes = listOf(fixture.episode("one", "first"), fixture.episode("two", "second"))
        val entries = listOf(fixture.entry("later", episode = "one", order = 10), fixture.entry("earlier", episode = "two", order = 2))
        val decoded = decodeSnapshot(fixture.snapshot(feeds, episodes, listOf(fixture.playlist()), entries))
        val one = decoded.episodes.single { it.feedId == FeedIdentity.feedId(fixture.SOURCE) }
        val two = decoded.episodes.single { it.feedId == "https://two.example.invalid/feed" }
        assertNotEquals(one.id, two.id)
        assertEquals(listOf(two.id, one.id), decoded.playlists.single().episodeIds)
    }

    @Test fun legacyFeedAliasesAndNormalizedFeedDedupPreserveRelationships() {
        val first = fixture.feed("old-feed", "HTTPS://ONE.EXAMPLE.INVALID:443/feed/?b=2&a=1")
            .put("legacy_feed_ids", JSONArray(listOf("legacy-feed"))).put("changed_at", "2026-11-25T00:00:00Z")
        val second = fixture.feed("new-feed", "https://one.example.invalid/feed?a=1&b=2")
        val episodes = listOf(fixture.episode("one", "legacy-feed"), fixture.episode("two", "new-feed"))
        val decoded = decodeSnapshot(fixture.snapshot(listOf(first, second), episodes, listOf(fixture.playlist()),
            listOf(fixture.entry("one-entry", episode = "one"))))
        assertEquals(1, decoded.feeds.size)
        assertEquals(1, decoded.episodes.size)
        assertEquals(listOf(decoded.episodes.single().id), decoded.playlists.single().episodeIds)
    }

    @Test fun platformSourcesKeepDistinctIdentitiesAndNeteaseFragmentRoutes() {
        val first = fixture.feed("platform-one", "https://music.163.com/#/playlist?id=1", "music")
            .put("source_kind", "netease").put("original_source_url", "https://music.163.com/#/playlist?id=1")
        val second = fixture.feed("platform-two", "https://music.163.com/#/playlist?id=2", "music")
            .put("source_kind", "netease").put("original_source_url", "https://music.163.com/#/playlist?id=2")
        val decoded = decodeSnapshot(fixture.snapshot(listOf(first, second),
            listOf(fixture.episode("one", "platform-one"), fixture.episode("two", "platform-two"))))
        assertEquals(listOf("platform-one", "platform-two"), decoded.feeds.map { it.id })
        assertTrue(decoded.feeds[0].sourceUrl.endsWith("#/playlist?id=1"))
        assertTrue(decoded.feeds[1].sourceUrl.endsWith("#/playlist?id=2"))
        assertEquals(2, decoded.episodes.size)
        assertTrue(decoded.warnings.any { it.contains("iOS 账号凭证不会迁移") && it.contains("账号权限") })
    }

    @Test fun preservesEntriesWithNoPortableSourceOrAudioButNeverImportsIosAbsolutePaths() {
        val feed = fixture.feed().put("feed_url", "file:///ios/feed.xml").put("original_source_url", JSONObject.NULL)
        val episode = fixture.episode().put("audio_url", "/ios/Downloads/track.mp3").put("artwork_url", "file:///ios/cover.jpg")
        val manifest = fixture.manifest(snapshot = fixture.snapshot(feeds = listOf(feed), episodes = listOf(episode)))
        manifest.getJSONArray("feedCustomizations").getJSONObject(0).put("artworkFilename", "/ios/cover.jpg")
        manifest.getJSONArray("episodeDetails").getJSONObject(0).put("downloadedRelativePath", "/ios/track.mp3")
        val decoded = decode(manifest)
        assertEquals("", decoded.feeds.single().sourceUrl)
        assertEquals("", decoded.episodes.single().audioUrl)
        assertNull(decoded.episodes.single().artworkUrl)
        assertTrue(decoded.feedArtwork.isEmpty())
        assertTrue(decoded.episodeDownloads.isEmpty())
        assertTrue(decoded.warnings.any { it.contains("绝对路径") })
    }

    @Test fun songAndFeedListsKeepManualOrderModeAndMemberKind() {
        val feeds = listOf(fixture.feed("first"), fixture.feed("second", "https://two.example.invalid/feed", "audiobook"))
        val lists = listOf(fixture.playlist("songs", order = 20), fixture.playlist("books", "feed", "audiobook", -1))
        val entries = listOf(
            fixture.entry("song", episode = "one"),
            fixture.entry("book-two", "books", null, "second", "feed", 5),
            fixture.entry("book-one", "books", "one", "first", "feed", 1),
        )
        val decoded = decodeSnapshot(fixture.snapshot(feeds, listOf(fixture.episode("one", "first")), lists, entries))
        assertEquals(listOf("books", "songs"), decoded.playlists.map { it.id })
        val books = decoded.playlists[0]
        assertEquals(PlaybackMode.AUDIOBOOK, books.mode)
        assertEquals(decoded.feeds.map { it.id }, books.feedIds)
        assertTrue(books.episodeIds.isEmpty())
        assertEquals(PlaybackMode.MUSIC, decoded.playlists[1].mode)
        assertEquals(listOf(decoded.episodes.single().id), decoded.playlists[1].episodeIds)
    }

    @Test fun missingTargetsNeverFallbackToOtherKindGuidTitleOrUnrelatedEntry() {
        val entries = listOf(
            fixture.entry("missing-episode", episode = "missing", feed = "old-feed"),
            fixture.entry("null-target", episode = null, feed = "old-feed"),
            fixture.entry("bare-guid", episode = "shared-guid"),
            fixture.entry("wrong-kind", episode = "old-episode", feed = "old-feed", kind = "feed"),
            fixture.entry("wrong-feed", episode = "old-episode", feed = "missing"),
            fixture.entry("missing-feed", playlist = "feeds", episode = "old-episode", feed = null, kind = "feed"),
        )
        val decoded = decodeSnapshot(fixture.snapshot(playlists = listOf(fixture.playlist(), fixture.playlist("feeds", "feed", "podcast")), entries = entries))
        assertTrue(decoded.playlists.all { it.feedIds.isEmpty() && it.episodeIds.isEmpty() })
        assertTrue(decoded.warnings.any { it.contains("不会用其他字段猜测关联") })
    }

    @Test fun deletedFeedsEpisodesPlaylistsAndMembersAreOnlySkipped() {
        val deletedFeed = fixture.feed("removed", "https://removed.example.invalid/feed").put("deleted_at", fixture.DATE)
        val deletedEpisode = fixture.episode("removed-episode").put("deleted_at", fixture.DATE)
        val lists = listOf(fixture.playlist(), fixture.playlist("removed-list").put("deleted_at", fixture.DATE))
        val entries = listOf(
            fixture.entry("deleted-member").put("deleted_at", fixture.DATE),
            fixture.entry("missing-target", episode = "removed-episode"),
            fixture.entry("deleted-parent", "removed-list"),
        )
        val decoded = decodeSnapshot(fixture.snapshot(listOf(fixture.feed(), deletedFeed),
            listOf(fixture.episode(), deletedEpisode, fixture.episode("orphan", "removed")), lists, entries))
        assertEquals(1, decoded.feeds.size)
        assertEquals(1, decoded.episodes.size)
        assertEquals(listOf("songs"), decoded.playlists.map { it.id })
        assertTrue(decoded.playlists.single().episodeIds.isEmpty())
        assertTrue(decoded.warnings.any { it.contains("不会删除 Android") })
    }

    @Test fun deletedOldIdsCannotBeRevivedByAliasOrDetailsTupleFallback() {
        val feed = fixture.feed().put("legacy_feed_ids", JSONArray(listOf("removed-feed")))
        val deletedFeed = fixture.feed("removed-feed", "https://removed.example.invalid/feed").put("deleted_at", fixture.DATE)
        val removedEpisode = fixture.episode("removed-episode").put("deleted_at", fixture.DATE)
        val manifest = fixture.manifest(snapshot = fixture.snapshot(listOf(feed, deletedFeed),
            listOf(fixture.episode(), removedEpisode, fixture.episode("orphan", "removed-feed"))))
        manifest.put("episodeDetails", JSONArray().put(fixture.details("removed-episode")))
        val decoded = decode(manifest)
        assertEquals(1, decoded.episodes.size)
        assertTrue(decoded.episodeDownloads.isEmpty())
    }

    @Test fun conflictingDetailsIdAndFeedGuidTupleCannotAttachAnotherEpisodesDownload() {
        val episodes = listOf(fixture.episode(), fixture.episode("other-episode", guid = "other-guid"))
        val manifest = fixture.manifest(snapshot = fixture.snapshot(episodes = episodes))
        manifest.put("episodeDetails", JSONArray().put(fixture.details(guid = "other-guid")))
        assertTrue(decode(manifest).episodeDownloads.isEmpty())
    }

    @Test fun detailsMayUseScopedFeedAndIdentityWhenOldEpisodeIdChanged() {
        val manifest = fixture.manifest().put("episodeDetails", JSONArray().put(fixture.details("previous-sync-id")))
        val decoded = decode(manifest)
        assertEquals(fixture.AUDIO, decoded.episodeDownloads[decoded.episodes.single().id])
    }

    @Test fun ambiguousFeedAliasesAreNotUsedForEpisodeOrPlaylistMembership() {
        val feeds = listOf(fixture.feed("one").put("legacy_feed_ids", JSONArray(listOf("ambiguous"))),
            fixture.feed("two", "https://two.example.invalid/feed").put("legacy_feed_ids", JSONArray(listOf("ambiguous"))))
        val decoded = decodeSnapshot(fixture.snapshot(feeds, listOf(fixture.episode(feed = "ambiguous")),
            listOf(fixture.playlist("feeds", "feed", "podcast")), listOf(fixture.entry("member", "feeds", null, "ambiguous", "feed"))))
        assertTrue(decoded.episodes.isEmpty())
        assertTrue(decoded.playlists.single().feedIds.isEmpty())
    }

    @Test fun isoDatesKeepMillisecondsOffsetAndPlayedAtPresence() {
        val episode = fixture.episode().put("published_at", "2026-11-26T16:09:10.125+08:00").put("played_at", JSONObject.NULL)
        val content = decodeSnapshot(fixture.snapshot(episodes = listOf(episode)))
        assertEquals(Instant.parse(fixture.DATE).toEpochMilli(), content.episodes.single().publishedAt)
        assertEquals(Instant.parse(fixture.DATE).toEpochMilli(), content.feeds.single().refreshedAt)
        assertFalse(content.episodes.single().played)
    }

    @Test fun numericInnerDatesUseSwift2001EpochButOuterManifestDatesAreIso() {
        val episode = fixture.episode().put("published_at", 0.125).put("played_at", 0)
        val decoded = decodeSnapshot(fixture.snapshot(episodes = listOf(episode)))
        assertEquals(978_307_200_125L, decoded.episodes.single().publishedAt)
        assertTrue(decoded.episodes.single().played)
        assertThrows(BackupFormatException::class.java) { decode(fixture.manifest().put("createdAt", 0)) }
        val badDetails = fixture.manifest()
        badDetails.getJSONArray("episodeDetails").getJSONObject(0).put("downloadedAt", 0)
        assertThrows(BackupFormatException::class.java) { decode(badDetails) }
    }

    @Test fun eachFavoriteSavedCombinationMapsToLogicalOr() {
        for (favorite in listOf(false, true)) for (saved in listOf(false, true)) {
            val episode = fixture.episode().put("is_favorite", favorite).put("is_saved", saved)
            val decoded = decodeSnapshot(fixture.snapshot(episodes = listOf(episode))).episodes.single()
            assertEquals(favorite, decoded.favorite)
            assertEquals(saved, decoded.saved)
        }
    }

    @Test fun unknownArchiveSnapshotOrPlaybackModeFailsInsteadOfPartiallyDecoding() {
        for (version in listOf(0, 4, 100)) assertThrows(BackupFormatException::class.java) { decode(fixture.manifest().put("formatVersion", version)) }
        assertThrows(BackupFormatException::class.java) { decodeSnapshot(fixture.snapshot().put("version", 2)) }
        assertThrows(BackupFormatException::class.java) { decodeSnapshot(fixture.snapshot(feeds = listOf(fixture.feed(category = "future-mode")))) }
    }

    @Test fun invalidBase64JsonDatesAndNumbersFailWithSanitizedErrors() {
        val invalid = listOf(
            fixture.manifest().put("snapshotData", "%%%"),
            fixture.manifest().put("snapshotData", Base64.getEncoder().encodeToString("not-json".toByteArray())),
            fixture.manifest().put("formatVersion", 1.5),
            fixture.manifest().put("createdAt", "bad-date"),
            fixture.manifest(snapshot = fixture.snapshot(episodes = listOf(fixture.episode().put("playback_position", -1)))),
            fixture.manifest(snapshot = fixture.snapshot(episodes = listOf(fixture.episode().put("playback_position", 1e30)))),
        )
        for (manifest in invalid) {
            val error = assertThrows(BackupFormatException::class.java) { decode(manifest) }
            assertFalse(error.message.orEmpty().contains(fixture.SOURCE))
        }
        assertThrows(BackupFormatException::class.java) { IosBackupDecoder.decode(byteArrayOf(0xc3.toByte(), 0x28)) }
        assertThrows(BackupFormatException::class.java) { IosBackupDecoder.decode(fixture.bytes(fixture.manifest()) + " {}".toByteArray()) }
    }

    @Test fun resourceDeclarationRejectsUnsafeDuplicateMissingStatisticsAndOverflow() {
        val unsafe = listOf("/absolute", "../outside", "resources/../outside", "C:/absolute", "resources\\file", "resources//file", "resources/./file")
        for (path in unsafe) {
            val manifest = fixture.manifest()
            manifest.getJSONArray("files").getJSONObject(0).put("path", path)
            assertThrows(BackupFormatException::class.java) { decode(manifest) }
        }
        val duplicate = fixture.manifest()
        duplicate.getJSONArray("files").put(duplicate.getJSONArray("files").getJSONObject(0))
        assertThrows(BackupFormatException::class.java) { decode(duplicate) }
        assertThrows(BackupFormatException::class.java) { decode(fixture.manifest(resources = emptyMap())) }
        val oversized = fixture.manifest()
        oversized.getJSONArray("files").getJSONObject(0).put("byteCount", BackupValidation.MAX_BYTES + 1)
        assertThrows(BackupFormatException::class.java) { decode(oversized) }
        val malformedHash = fixture.manifest()
        malformedHash.getJSONArray("files").getJSONObject(0).put("sha256", "invalid")
        assertThrows(BackupFormatException::class.java) { decode(malformedHash) }
    }

    @Test fun strictJsonRejectsDuplicateKeysCommentsTrailingCommasAndDeepNesting() {
        val malformed = listOf("{\"version\":1,\"version\":2}", "{unquoted:1}", "{\"value\":1,}", "{/* comment */\"value\":1}")
        for (json in malformed) {
            assertThrows(BackupFormatException::class.java) { BackupValidation.json(json.toByteArray()) }
        }
        val deep = "[".repeat(130) + "0" + "]".repeat(130)
        assertThrows(BackupFormatException::class.java) { BackupValidation.jsonValue(deep.toByteArray()) }
    }

    @Test fun actualRowIdOutranksAnotherFeedsLegacyAlias() {
        val feeds = listOf(fixture.feed(), fixture.feed("other", "https://two.example.invalid/feed")
            .put("legacy_feed_ids", JSONArray(listOf("old-feed"))))
        val decoded = decodeSnapshot(fixture.snapshot(feeds = feeds))
        assertEquals(1, decoded.episodes.size)
        assertEquals(FeedIdentity.feedId(fixture.SOURCE), decoded.episodes.single().feedId)
    }

    @Test fun equalManualIndicesUseCreationAndAddedDatesAsStableTieBreakers() {
        val episodes = listOf(fixture.episode(), fixture.episode("second", guid = "second-guid"))
        val lists = listOf(fixture.playlist("newer"), fixture.playlist("older").put("created_at", "2020-01-01T00:00:00Z"))
        val entries = listOf(fixture.entry("newer-member", "older"),
            fixture.entry("older-member", "older", "second").put("added_at", "2020-01-01T00:00:00Z"))
        val decoded = decodeSnapshot(fixture.snapshot(episodes = episodes, playlists = lists, entries = entries))
        assertEquals(listOf("older", "newer"), decoded.playlists.map { it.id })
        assertEquals(listOf(decoded.episodes[1].id, decoded.episodes[0].id), decoded.playlists[0].episodeIds)
    }
}
