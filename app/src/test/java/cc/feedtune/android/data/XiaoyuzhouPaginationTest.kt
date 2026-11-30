package cc.feedtune.android.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class XiaoyuzhouPaginationTest {
    private val source = "https://www.xiaoyuzhoufm.com/podcast/5e2839ca418a84a0462431b7"
    private fun feed(count: Int) = ParsedFeed("节目", episodes = (1..count).map {
        ParsedEpisode("episode-$it", "第 $it 集", "https://audio.example/$it.mp3")
    }, sourceEpisodeCount = count)

    @Test fun scrollLoadsThirtyAtATimeSkipsKnownIdentitiesAndEnds() = runBlocking {
        var requests = 0
        val pagination = XiaoyuzhouPagination(history = { requests++; feed(78) })
        val known = (1..15).mapTo(hashSetOf()) { "episode-$it" }
        var token = XIAOYUZHOU_HISTORY_START
        val sizes = mutableListOf<Int>()
        do {
            val page = pagination.loadMore(source, token, known)
            sizes += page.episodes.size
            assertTrue(page.episodes.none { it.guid in known })
            known += page.episodes.map { it.guid }
            assertNotEquals(token, page.nextPage)
            token = page.nextPage ?: break
        } while (true)
        assertEquals(listOf(30, 30, 3), sizes)
        assertEquals(78, known.size)
        assertEquals(1, requests)
    }

    @Test fun prefixedAccountIdsAndRefreshAdditionsDoNotDuplicateOrSkipHistory() = runBlocking {
        val pagination = XiaoyuzhouPagination(history = { feed(50) })
        val known = (1..15).mapTo(hashSetOf()) { "xiaoyuzhou:episode-$it" }
        known += "episode-40" // A concurrent refresh may have already added an older shared episode.
        val page = pagination.loadMore(source, XIAOYUZHOU_HISTORY_START, known)
        assertEquals(30, page.episodes.size)
        assertEquals("episode-16", page.episodes.first().guid)
        assertEquals("episode-46", page.episodes.last().guid)
        assertFalse(page.episodes.any { it.guid == "episode-40" })
    }

    @Test fun failureIsNotCachedAndTheSameCursorCanBeRetried() = runBlocking {
        var requests = 0
        val pagination = XiaoyuzhouPagination(history = {
            if (++requests == 1) throw IOException("network unavailable")
            feed(40)
        })
        assertTrue(runCatching { pagination.loadMore(source, XIAOYUZHOU_HISTORY_START, emptySet()) }.exceptionOrNull() is IOException)
        assertEquals(30, pagination.loadMore(source, XIAOYUZHOU_HISTORY_START, emptySet()).episodes.size)
        assertEquals(2, requests)
    }

    @Test fun savedAudioAliasesResumeAfterRestartWithoutRepeatingThirtyKnownEpisodes() = runBlocking {
        val known = (1..45).mapTo(hashSetOf()) { "saved-$it" }
        val knownAudio = (1..45).mapTo(hashSetOf()) { "HTTPS://AUDIO.EXAMPLE:443/$it.mp3#player" }
        val first = XiaoyuzhouPagination(history = { feed(78) })
            .loadMore(source, XIAOYUZHOU_HISTORY_START, known, knownAudio)
        assertEquals((46..75).map { "episode-$it" }, first.episodes.map { it.guid })
        known += first.episodes.map { it.guid }
        knownAudio += first.episodes.map { it.audioUrl }

        val resumed = XiaoyuzhouPagination(history = { feed(78) })
            .loadMore(source, first.nextPage!!, known, knownAudio)
        assertEquals((76..78).map { "episode-$it" }, resumed.episodes.map { it.guid })
        assertNull(resumed.nextPage)
    }

    @Test fun audioMatchingPreservesQueryParametersAndIgnoresInvalidSavedUrls() = runBlocking {
        val complete = ParsedFeed("节目", episodes = listOf(
            ParsedEpisode("one", "第一集", "https://audio.example/shared.mp3?episode=1"),
            ParsedEpisode("two", "第二集", "https://audio.example/shared.mp3?episode=2"),
        ))
        val page = XiaoyuzhouPagination(history = { complete }).loadMore(
            source, XIAOYUZHOU_HISTORY_START, emptySet(),
            setOf("not a URL", "https://audio.example/shared.mp3?episode=1#player"),
        )
        assertEquals(listOf("two"), page.episodes.map { it.guid })
        assertNull(page.nextPage)
    }

    @Test fun restartingWithOnlyAPersistedCursorStillResumesFromSavedGuids() = runBlocking {
        val first = XiaoyuzhouPagination(history = { feed(70) })
            .loadMore(source, XIAOYUZHOU_HISTORY_START, emptySet())
        val resumed = XiaoyuzhouPagination(history = { feed(70) }).loadMore(
            source, first.nextPage!!, first.episodes.mapTo(hashSetOf()) { it.guid })
        assertEquals("episode-31", resumed.episodes.first().guid)
        assertEquals(30, resumed.episodes.size)
        assertNotNull(resumed.nextPage)
    }

    @Test fun publisherAliasesBeyondThePageWindowAreSkippedBeforeApplyingTheBatchLimit() = runBlocking {
        val saved = (1..45).map { index ->
            cc.feedtune.android.core.Episode("local-$index", source, "%024x".format(index), "第 $index 集",
                "https://media.xyzcdn.net/show/page-$index.m4a", publishedAt = index * 1000L, durationSeconds = 100.0)
        }
        fun history() = ParsedFeed("节目", episodes = (1..78).map { index ->
            ParsedEpisode("xmly_track_$index", "第 $index 集", "https://audio.xmcdn.com/$index.m4a",
                publishedAt = index * 1000L, durationSeconds = 100.0)
        })
        val first = XiaoyuzhouPagination(history = { history() }).loadMore(source, XIAOYUZHOU_HISTORY_START,
            saved.mapTo(hashSetOf()) { it.guid }, saved.mapTo(hashSetOf()) { it.audioUrl }, saved)
        assertEquals((46..75).map { "xmly_track_$it" }, first.episodes.map { it.guid })
        val resumed = XiaoyuzhouPagination(history = { history() }).loadMore(source, first.nextPage!!,
            (saved.map { it.guid } + first.episodes.map { it.guid }).toSet(),
            (saved.map { it.audioUrl } + first.episodes.map { it.audioUrl }).toSet(), saved)
        assertEquals((76..78).map { "xmly_track_$it" }, resumed.episodes.map { it.guid })
        assertNull(resumed.nextPage)
    }

    @Test fun snapshotsExpireAndCannotLeakAcrossChannels() = runBlocking {
        var clock = 0L
        val requests = mutableListOf<String>()
        val pagination = XiaoyuzhouPagination(history = { requests += it; feed(40) }, now = { clock })
        pagination.loadMore(source, XIAOYUZHOU_HISTORY_START, emptySet())
        pagination.loadMore(source.replace("5e2839ca418a84a0462431b7", "6e2839ca418a84a0462431b7"), XIAOYUZHOU_HISTORY_START, emptySet())
        clock = 300_001
        pagination.loadMore(source, XIAOYUZHOU_HISTORY_START, emptySet())
        assertEquals(3, requests.size)
    }

    @Test fun invalidCursorNeverMakesANetworkRequest() = runBlocking {
        val pagination = XiaoyuzhouPagination(history = { error("must not fetch") })
        for (token in listOf("https://untrusted.example/history", "xyz:history:-1", "bili:restart")) {
            assertTrue(runCatching { pagination.loadMore(source, token, emptySet()) }.exceptionOrNull() is PlatformFeedException)
        }
    }
}
