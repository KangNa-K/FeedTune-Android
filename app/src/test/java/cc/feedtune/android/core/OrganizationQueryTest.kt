package cc.feedtune.android.core

import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class OrganizationQueryTest {
    private val podcast = Feed("podcast", "https://pod.example/rss", "播客")
    private val other = Feed("other", "https://other.example/rss", "另一个播客")
    private val book = Feed("book", "https://book.example/rss", "整本书", mode = PlaybackMode.AUDIOBOOK)
    private val music = Feed("music", "https://music.example/rss", "音乐", mode = PlaybackMode.MUSIC)
    private fun episode(id: String, feed: Feed = podcast, duration: Double = 120.0, played: Boolean = false, progress: Long = 0, favorite: Boolean = false, published: Long = 1000) =
        Episode(id, feed.id, id, id, "https://audio.example/$id", durationSeconds = duration, played = played, positionMs = progress, favorite = favorite, publishedAt = published)
    private fun tag(id: String, mode: PlaybackMode, vararg items: String) = OrganizationTag(id = id, name = id, modeRaw = mode.organizationRaw, itemIDs = items.toSet())
    private fun query(episodes: List<Episode>, rules: OrganizationRules, mode: PlaybackMode = PlaybackMode.AUDIOBOOK, downloaded: Set<String> = emptySet()) =
        queryOrganization(LibrarySnapshot(listOf(podcast, other, book, music), episodes), OrganizationSnapshot(), OrganizationQuery(mode, rules = rules), downloaded)

    @Test fun audiobookCompletionRequiresEveryChapterAndPartialCompletionIsInProgress() {
        val chapters = listOf(episode("one", book, played = true), episode("two", book))
        assertEquals(0, query(chapters, OrganizationRules(playback = OrganizationPlayback.COMPLETED)).totalCount)
        assertEquals(1, query(chapters, OrganizationRules(playback = OrganizationPlayback.IN_PROGRESS)).totalCount)
        assertEquals(0, query(chapters, OrganizationRules(playback = OrganizationPlayback.UNPLAYED)).totalCount)
        assertEquals(1, query(chapters.map { it.copy(played = true) }, OrganizationRules(playback = OrganizationPlayback.COMPLETED)).totalCount)
    }

    @Test fun emptyBookIsNotUnplayedCompletedOrDurationMatched() {
        listOf(OrganizationPlayback.UNPLAYED, OrganizationPlayback.IN_PROGRESS, OrganizationPlayback.COMPLETED).forEach {
            assertEquals(0, query(emptyList(), OrganizationRules(playback = it)).totalCount)
        }
        assertEquals(1, query(emptyList(), OrganizationRules()).totalCount)
        assertEquals(0, query(emptyList(), OrganizationRules(maxDurationSeconds = 300.0)).totalCount)
    }

    @Test fun audiobookDurationIsSumAndUnknownNanOrInfiniteChapterFailsCap() {
        val one = episode("one", book)
        assertEquals(0, query(listOf(one, episode("two", book)), OrganizationRules(maxDurationSeconds = 200.0)).totalCount)
        assertEquals(1, query(listOf(one, episode("two", book)), OrganizationRules(maxDurationSeconds = 240.0)).totalCount)
        listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY).forEach { invalid ->
            assertEquals(0, query(listOf(one, episode("two", book, invalid)), OrganizationRules(maxDurationSeconds = 300.0)).totalCount)
        }
    }

    @Test fun audiobookFavoriteAndDownloadCanBeDifferentChapters() {
        val chapters = listOf(episode("favorite", book, favorite = true), episode("download", book))
        val rules = OrganizationRules(favoritesOnly = true, downloadedOnly = true)
        assertEquals(1, query(chapters, rules, downloaded = setOf("download")).totalCount)
        assertEquals(0, query(chapters, rules, downloaded = emptySet()).totalCount)
    }

    @Test fun downloadedFilterDoesNotTrustNonNullLocalPath() {
        val row = episode("missing", podcast).copy(localPath = "/nonexistent/audio.mp3")
        assertEquals(0, query(listOf(row), OrganizationRules(downloadedOnly = true), PlaybackMode.PODCAST).totalCount)
        assertEquals(1, query(listOf(row), OrganizationRules(downloadedOnly = true), PlaybackMode.PODCAST, setOf(row.id)).totalCount)
    }

    @Test fun favoritesRuleIncludesSeparateIosSavedState() {
        val row = episode("saved", podcast).copy(saved = true, favorite = false)
        assertEquals(1, query(listOf(row), OrganizationRules(favoritesOnly = true), PlaybackMode.PODCAST).totalCount)
    }

    @Test fun sourcesAreOrButOtherRulesAreAnd() {
        val rows = listOf(episode("one", podcast, favorite = true), episode("two", other, favorite = true), episode("three", other), episode("music", music, favorite = true))
        val rules = OrganizationRules(sourceFeedIDs = setOf(podcast.id, other.id), favoritesOnly = true, playback = OrganizationPlayback.UNPLAYED)
        assertEquals(setOf("one", "two"), query(rows, rules, PlaybackMode.PODCAST).items.map { it.episode!!.id }.toSet())
        assertEquals(0, query(rows, rules.copy(sourceFeedIDs = setOf("missing")), PlaybackMode.PODCAST).totalCount)
    }

    @Test fun podcastTagsTargetFeedsWhileSmartRulesReturnEpisodes() {
        val tag = tag("p", PlaybackMode.PODCAST, "feed:podcast")
        val library = LibrarySnapshot(listOf(podcast, other), listOf(episode("one"), episode("two"), episode("three", other)))
        val state = OrganizationSnapshot(tags = listOf(tag))
        val catalog = queryOrganization(library, state, OrganizationQuery(PlaybackMode.PODCAST, catalog = true, tagIDs = setOf("p")), emptySet())
        assertEquals(listOf("feed:podcast"), catalog.items.map { it.id })
        val smart = queryOrganization(library, state, OrganizationQuery(PlaybackMode.PODCAST, tagIDs = setOf("p")), emptySet())
        assertEquals(2, smart.totalCount)
        assertTrue(smart.items.all { it.tagItemID == "feed:podcast" && it.episode != null })
    }

    @Test fun musicTagsTargetIndividualSongsAndTagIntersectionIsStrict() {
        val rows = listOf(episode("one", music), episode("two", music), episode("three", music))
        val state = OrganizationSnapshot(tags = listOf(
            tag("a", PlaybackMode.MUSIC, "episode:one", "episode:two", "episode:deleted"),
            tag("b", PlaybackMode.MUSIC, "episode:two", "episode:three"),
        ))
        val library = LibrarySnapshot(listOf(music), rows)
        val page = queryOrganization(library, state, OrganizationQuery(PlaybackMode.MUSIC, catalog = true, tagIDs = setOf("a", "b")), emptySet())
        assertEquals(listOf("episode:two"), page.items.map { it.id })
        assertEquals(2, queryOrganization(library, state, OrganizationQuery(PlaybackMode.MUSIC, tagIDs = setOf("a")), emptySet()).totalCount)
        assertEquals(0, queryOrganization(library, state, OrganizationQuery(PlaybackMode.MUSIC, tagIDs = setOf("a", "missing")), emptySet()).totalCount)
    }

    @Test fun unclassifiedIgnoresDeletedAndOtherModeTagsAndStaleMemberships() {
        val library = LibrarySnapshot(listOf(podcast, other), listOf(episode("one"), episode("two", other)))
        val state = OrganizationSnapshot(tags = listOf(
            tag("active", PlaybackMode.PODCAST, "feed:podcast", "feed:deleted"),
            tag("deleted", PlaybackMode.PODCAST, "feed:other").copy(deletedAt = 1.0),
            tag("foreign", PlaybackMode.MUSIC, "feed:other"),
        ))
        val page = queryOrganization(library, state, OrganizationQuery(PlaybackMode.PODCAST, catalog = true, unclassifiedOnly = true), emptySet())
        assertEquals(listOf("feed:other"), page.items.map { it.id })
    }

    @Test fun modeIsolationAndStableIdentityNeverUseGuidAlone() {
        val rows = listOf(episode("pod", podcast), episode("music", music).copy(guid = "pod"), episode("other", other).copy(guid = "pod"))
        assertEquals(setOf("pod", "other"), query(rows, OrganizationRules(), PlaybackMode.PODCAST).items.map { it.episode!!.id }.toSet())
        assertEquals(listOf("music"), query(rows, OrganizationRules(), PlaybackMode.MUSIC).items.map { it.episode!!.id })
    }

    @Test fun filtersAndSearchApplyBeforeFixedSixtyItemPagination() {
        val rows = (0 until 240).map { episode("item${it.toString().padStart(3, '0')}", music, favorite = it % 2 == 0, published = (1000 + it).toLong()) }
        val library = LibrarySnapshot(listOf(music), rows)
        val request = OrganizationQuery(PlaybackMode.MUSIC, rules = OrganizationRules(favoritesOnly = true), search = "item")
        val first = queryOrganization(library, OrganizationSnapshot(), request, emptySet())
        val second = queryOrganization(library, OrganizationSnapshot(), request.copy(offset = 60), emptySet())
        assertEquals(120, first.totalCount)
        assertEquals(60, first.items.size)
        assertEquals(60, second.items.size)
        assertTrue(first.items.map { it.id }.intersect(second.items.map { it.id }.toSet()).isEmpty())
        assertEquals(0, queryOrganization(library, OrganizationSnapshot(), request.copy(offset = 120), emptySet()).items.size)
    }

    @Test fun publicationUsesCalendarDaysAndAnyChapterForBooks() {
        val now = java.time.Instant.parse("2026-11-28T12:00:00Z").toEpochMilli()
        val library = LibrarySnapshot(listOf(book), listOf(episode("old", book, published = now - 20 * 86_400_000L), episode("new", book, published = now - 86_400_000L)))
        val page = queryOrganization(library, OrganizationSnapshot(), OrganizationQuery(PlaybackMode.AUDIOBOOK, rules = OrganizationRules(publishedWithinDays = 7)), emptySet(), now, ZoneId.of("Asia/Shanghai"))
        assertEquals(1, page.totalCount)
    }

    @Test fun templatesHaveSameModeSpecificSemanticsAndAreNotAutomaticallySaved() {
        assertEquals(7, organizationTemplate(PlaybackMode.PODCAST).rules.publishedWithinDays)
        assertEquals(OrganizationPlayback.UNPLAYED, organizationTemplate(PlaybackMode.PODCAST).rules.playback)
        assertTrue(organizationTemplate(PlaybackMode.MUSIC).rules.let { it.favoritesOnly && it.downloadedOnly })
        assertEquals(OrganizationPlayback.IN_PROGRESS, organizationTemplate(PlaybackMode.AUDIOBOOK).rules.playback)
        assertNotEquals(organizationTemplate(PlaybackMode.MUSIC).id, organizationTemplate(PlaybackMode.MUSIC).id)
        assertTrue(OrganizationSnapshot().smartLists.isEmpty())
    }

    @Test fun invalidRulesRejectedBeforeQuery() {
        listOf(OrganizationRules(maxDurationSeconds = 0.0), OrganizationRules(maxDurationSeconds = Double.NaN), OrganizationRules(publishedWithinDays = 0)).forEach { rules ->
            assertThrows(IllegalArgumentException::class.java) { query(emptyList(), rules) }
        }
    }
}
