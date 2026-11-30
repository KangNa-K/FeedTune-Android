package cc.feedtune.android.data

import cc.feedtune.android.accounts.XiaoyuzhouCatalogue
import cc.feedtune.android.accounts.XiaoyuzhouCatalogueEntry
import cc.feedtune.android.accounts.XiaoyuzhouIdentity
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import org.junit.Assert.*
import org.junit.Test

class XiaoyuzhouRssAssociationMatcherTest {
    private val pid = "abcdef0123456789abcdef01"
    private val eid = "0123456789abcdef01234567"
    private val other = "111111111111111111111111"
    private val feed = Feed("rss-feed", "https://rss.example/feed.xml", "同名节目")
    private fun episode(id: String = "local", audio: String = "https://audio.example/full.mp3", guid: String = "rss-guid", text: String? = null) =
        Episode(id, feed.id, guid, "同名单集", audio, transcriptUrl = text)
    private fun entry(id: String = eid, audio: String? = "https://audio.example/full.mp3", paid: Boolean = false) =
        XiaoyuzhouCatalogueEntry(id, "同名单集", "", null, null, null, paid, audio, XiaoyuzhouIdentity.Episode(id).transcriptLocator)
    private fun catalogue(vararg entries: XiaoyuzhouCatalogueEntry = arrayOf(entry())) =
        XiaoyuzhouCatalogue(pid, "同名节目", "", "", null, entries.size, entries.toList())

    @Test fun completeUrlEqualityAllowsOnlyStandardHttpNormalization() {
        val result = XiaoyuzhouRssAssociationMatcher.match(feed,
            listOf(episode(audio = "https://AUDIO.EXAMPLE:443/full.mp3?a=1&sig=secret")),
            catalogue(entry(audio = "https://audio.example/full.mp3?a=1&sig=secret")))
        assertEquals(eid, result.matches.single().platformEpisodeId)
        assertEquals(64, result.matches.single().audioFingerprint.length)
        assertFalse(result.matches.single().audioFingerprint.contains("secret"))
    }

    @Test fun titlesBareGuidsFilenameAndChangedQueriesNeverEstablishIdentity() {
        val episodes = listOf(
            episode("query", "https://audio.example/full.mp3?sig=old", guid = eid),
            episode("host", "https://other.example/full.mp3", guid = eid),
            episode("scheme", "http://audio.example/full.mp3", guid = eid),
            episode("path", "https://audio.example/other/full.mp3", guid = eid),
        )
        val result = XiaoyuzhouRssAssociationMatcher.match(feed, episodes, catalogue())
        assertTrue(result.matches.isEmpty())
        assertEquals(4, result.skipped[XiaoyuzhouAssociationSkip.NO_EXACT_AUDIO])
        assertNotEquals(XiaoyuzhouRssAssociationMatcher.audioUrl("https://audio.example/a?x=1&y=2"),
            XiaoyuzhouRssAssociationMatcher.audioUrl("https://audio.example/a?y=2&x=1"))
    }

    @Test fun duplicateMediaOnEitherSideAndDuplicateNativeIdsAreRejected() {
        val localDuplicates = XiaoyuzhouRssAssociationMatcher.match(feed, listOf(episode("a"), episode("b")), catalogue())
        assertTrue(localDuplicates.matches.isEmpty())
        assertEquals(2, localDuplicates.skipped[XiaoyuzhouAssociationSkip.AMBIGUOUS_AUDIO])
        val remoteDuplicates = XiaoyuzhouRssAssociationMatcher.match(feed, listOf(episode()), catalogue(entry(), entry(id = other)))
        assertTrue(remoteDuplicates.matches.isEmpty())
        val reusedNativeId = XiaoyuzhouRssAssociationMatcher.match(feed,
            listOf(episode("a"), episode("b", "https://audio.example/b.mp3")),
            catalogue(entry(), entry(audio = "https://audio.example/b.mp3")))
        assertTrue(reusedNativeId.matches.isEmpty())
    }

    @Test fun paidPreviewCannotCreateAnAssociationEvenWithMatchingAudio() {
        val result = XiaoyuzhouRssAssociationMatcher.match(feed, listOf(episode(guid = "xiaoyuzhou:$eid")), catalogue(entry(paid = true)))
        assertTrue(result.matches.isEmpty())
        assertEquals(1, result.skipped[XiaoyuzhouAssociationSkip.NO_EXACT_AUDIO])
    }

    @Test fun existingPublisherTextAndConflictingNativeIdentityAreProtected() {
        val publisher = XiaoyuzhouRssAssociationMatcher.match(feed, listOf(episode(text = "https://publisher.example/transcript.vtt")), catalogue())
        assertEquals(1, publisher.skipped[XiaoyuzhouAssociationSkip.EXISTING_TEXT])
        val conflictingGuid = XiaoyuzhouRssAssociationMatcher.match(feed, listOf(episode(guid = "xiaoyuzhou:$other")), catalogue())
        assertEquals(1, conflictingGuid.skipped[XiaoyuzhouAssociationSkip.IDENTITY_CONFLICT])
        val conflictingLocator = XiaoyuzhouRssAssociationMatcher.match(feed,
            listOf(episode(text = XiaoyuzhouIdentity.Episode(other).transcriptLocator)), catalogue())
        assertTrue(conflictingLocator.matches.isEmpty())
        val alreadyCorrect = XiaoyuzhouRssAssociationMatcher.match(feed,
            listOf(episode(text = XiaoyuzhouIdentity.Episode(eid).transcriptLocator)), catalogue())
        assertEquals(eid, alreadyCorrect.matches.single().platformEpisodeId)
    }

    @Test fun credentialsFragmentsAndNonHttpAudioAreNotComparable() {
        listOf("https://user:password@audio.example/full.mp3", "https://audio.example/full.mp3#eid", "file:///full.mp3").forEach {
            assertNull(XiaoyuzhouRssAssociationMatcher.audioUrl(it))
            assertTrue(XiaoyuzhouRssAssociationMatcher.match(feed, listOf(episode(audio = it)), catalogue(entry(audio = it))).matches.isEmpty())
        }
    }
}
