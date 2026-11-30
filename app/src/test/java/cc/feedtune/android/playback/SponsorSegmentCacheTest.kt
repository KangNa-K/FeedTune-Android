package cc.feedtune.android.playback

import cc.feedtune.android.data.BilibiliChapterSource
import cc.feedtune.android.data.BilibiliSponsorSegment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

class SponsorSegmentCacheTest {
    @get:Rule val temporary = TemporaryFolder()
    private val file get() = File(temporary.root, "playback/sponsor.bin")
    private var clock = 1_800_000_000_000L
    private fun cache() = SponsorSegmentCache(file) { clock }
    private fun source(page: Int = 1, cid: Long? = 101, bvid: String = "BV1xx411c7mD", query: String = "") =
        requireNotNull(BilibiliChapterSource.fromUrl("https://www.bilibili.com/video/$bvid?p=$page" +
            (cid?.let { "&cid=$it" } ?: "") + query))
    private val markers = listOf(BilibiliSponsorSegment(1000, 5000))

    @Test fun newProcessRestoresNormalizedPublicMarkersWithoutPrivateUrlFields() {
        val withTracking = source(query = "&access_token=private-token&cookie=private-cookie")
        cache().recordSuccess(withTracking, listOf(BilibiliSponsorSegment(4000, 6000), markers.single()))
        assertEquals(SponsorCacheHit(listOf(BilibiliSponsorSegment(1000, 6000)), true), cache().lookup(source()))
        val encoded = file.readBytes().toString(Charsets.ISO_8859_1)
        for (privateValue in listOf("access_token", "private-token", "private-cookie", "https://", "cookie"))
            assertFalse(privateValue, encoded.contains(privateValue))
        assertFalse(File(file.parentFile, file.name + ".tmp").exists())
    }

    @Test fun bvidPageAndNullableCidAreAllIsolatedAcrossRecreation() {
        val keys = listOf(source(), source(page = 2), source(cid = 102), source(cid = null), source(bvid = "BV1yy411c7mD"))
        val store = cache()
        keys.forEachIndexed { index, key -> store.recordSuccess(key, listOf(BilibiliSponsorSegment(index * 1000L, index * 1000L + 500))) }
        val restored = cache()
        keys.forEachIndexed { index, key ->
            assertEquals(listOf(BilibiliSponsorSegment(index * 1000L, index * 1000L + 500)), restored.lookup(key)?.segments)
        }
        assertNull(restored.lookup(source(page = 2, cid = null)))
    }

    @Test fun sixtyFourSuccessesAreRetainedAndUpdatingExistingDoesNotEvictAnotherEntry() {
        val store = cache()
        (1..64).forEach { store.recordSuccess(source(page = it), markers) }
        store.recordSuccess(source(page = 1), markers) // Moves only this source to newest.
        assertNotNull(cache().lookup(source(page = 2)))
        store.recordSuccess(source(page = 65), markers)
        val restored = cache()
        assertNull(restored.lookup(source(page = 2)))
        assertNotNull(restored.lookup(source(page = 1)))
        (3..65).forEach { assertNotNull(restored.lookup(source(page = it))) }
    }

    @Test fun positiveTtlHasBoundedStaleUseAndReadsNeverRenewIt() {
        val store = cache()
        store.recordSuccess(source(), markers)
        clock += SponsorSegmentCache.FRESH_TTL_MS - 1
        assertTrue(cache().lookup(source())!!.fresh)
        clock++
        assertFalse(cache().lookup(source())!!.fresh)
        clock += SponsorSegmentCache.RETAIN_TTL_MS - SponsorSegmentCache.FRESH_TTL_MS - 1
        assertFalse(store.lookup(source())!!.fresh)
        clock++
        assertNull(cache().lookup(source()))
    }

    @Test fun emptySuccessReplacesOldMarkersButExpiresAfterFiveMinutes() {
        val store = cache()
        store.recordSuccess(source(), markers)
        store.recordSuccess(source(), emptyList())
        clock += SponsorSegmentCache.EMPTY_TTL_MS - 1
        assertEquals(SponsorCacheHit(emptyList(), true), cache().lookup(source()))
        clock++
        assertNull(cache().lookup(source()))
    }

    @Test fun failedAtomicWriteLeavesPreviousDiskAndMemoryResultsIntact() {
        val store = cache()
        store.recordSuccess(source(), markers)
        val before = file.readBytes()
        // Deterministic write failure, without relying on host permission behavior.
        File(file.parentFile, file.name + ".tmp").apply { mkdir(); resolve("blocked").writeText("blocked") }
        try {
            store.recordSuccess(source(), emptyList())
            fail("Expected a cache write failure")
        } catch (_: IOException) { }
        assertArrayEquals(before, file.readBytes())
        assertEquals(markers, store.lookup(source())?.segments)
        assertEquals(markers, cache().lookup(source())?.segments)
    }

    @Test fun damagedUnknownAndOversizedFilesCannotSupplySkipMarkers() {
        cache().recordSuccess(source(), markers)
        val valid = file.readBytes()
        file.writeBytes(valid.copyOf().apply { this[lastIndex - 10] = (this[lastIndex - 10].toInt() xor 1).toByte() })
        assertNull(cache().lookup(source())) // Payload checksum.
        file.writeBytes(valid.copyOf().apply { this[7] = 2 }) // Unsupported version.
        assertNull(cache().lookup(source()))
        file.writeBytes(valid.copyOf(valid.size / 2))
        assertNull(cache().lookup(source()))
        RandomAccessFile(file, "rw").use { it.setLength(3 * 1024 * 1024L + 1) }
        assertNull(cache().lookup(source()))
        // A successful lookup can repair an unusable cache.
        cache().recordSuccess(source(), markers)
        assertEquals(markers, cache().lookup(source())?.segments)
    }

    @Test fun clockRollbackDoesNotMakeStoredMarkersFresh() {
        cache().recordSuccess(source(), markers)
        clock--
        assertNull(cache().lookup(source()))
    }

    @Test fun freshCacheWorksWithNoNetworkAfterRecreation() {
        runBlocking {
            cache().recordSuccess(source(), markers)
            var published = false
            val lookup = SponsorSegmentLookup(cache()) { error("Fresh cache must not require network") }
            val result = lookup.load(source()) { published = true; assertEquals(markers, it.segments) }
            assertTrue(published)
            assertTrue(result is SponsorLookupResult.Cached)
        }
    }

    @Test fun staleOfflineMarkersAreAppliedBeforeNetworkAndRetainedOnFailureWithoutExtendingTtl() {
        runBlocking {
            cache().recordSuccess(source(), markers)
            val before = file.readBytes()
            clock += SponsorSegmentCache.FRESH_TTL_MS
            var applied = false
            val policy = SponsorPlaybackPolicy()
            val lookup = SponsorSegmentLookup(cache()) {
                assertTrue("Disk ranges must be usable before waiting for the network", applied)
                throw IOException("Offline")
            }
            val result = lookup.load(source()) { hit ->
                assertFalse(hit.fresh)
                policy.setRanges(hit.segments)
                assertEquals(5000L, policy.skipTarget(1000, 10_000))
                assertNotNull(policy.allow(1000))
                assertNull(policy.skipTarget(2000, 10_000))
                applied = true
            }
            assertTrue(result is SponsorLookupResult.Failed && result.cached?.segments == markers)
            assertArrayEquals(before, file.readBytes())
            assertNull(policy.skipTarget(5000, 10_000))
            assertEquals(5000L, policy.skipTarget(1000, 10_000)) // Replay expires as usual.
            clock += SponsorSegmentCache.RETAIN_TTL_MS - SponsorSegmentCache.FRESH_TTL_MS
            assertNull(cache().lookup(source()))
        }
    }

    @Test fun forcedRefreshFailureKeepsFreshMarkersAndItsOriginalTimestamp() {
        runBlocking {
            cache().recordSuccess(source(), markers)
            val before = file.readBytes()
            var requests = 0
            val lookup = SponsorSegmentLookup(cache()) { requests++; throw IOException("Unavailable") }
            val result = lookup.load(source(), force = true) { assertEquals(markers, it.segments) }
            assertEquals(1, requests)
            assertTrue(result is SponsorLookupResult.Failed && result.cached?.fresh == true)
            assertArrayEquals(before, file.readBytes())
        }
    }

    @Test fun expiredEmptyResultRetriesInsteadOfHidingNewMarkers() {
        runBlocking {
            cache().recordSuccess(source(), emptyList())
            clock += SponsorSegmentCache.EMPTY_TTL_MS
            val result = SponsorSegmentLookup(cache()) { markers }.load(source()) { fail("Empty cache has expired") }
            assertEquals(SponsorLookupResult.Updated(markers, true), result)
            assertEquals(markers, cache().lookup(source())?.segments)
        }
    }

    @Test fun storageFailureStillReturnsNewOnlineMarkersWithoutDestroyingTheOldFile() {
        runBlocking {
            cache().recordSuccess(source(), markers)
            val before = file.readBytes()
            File(file.parentFile, file.name + ".tmp").apply { mkdir(); resolve("blocked").writeText("blocked") }
            val updated = listOf(BilibiliSponsorSegment(2000, 7000))
            val result = SponsorSegmentLookup(cache()) { updated }.load(source(), force = true) { }
            assertEquals(SponsorLookupResult.Updated(updated, false), result)
            assertArrayEquals(before, file.readBytes())
        }
    }

    @Test fun cancellationCannotOverwriteCacheWithAnUnfinishedLookup() {
        runBlocking {
            cache().recordSuccess(source(), markers)
            val before = file.readBytes()
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val lookup = SponsorSegmentLookup(cache()) { started.complete(Unit); finish.await(); emptyList() }
            val job = launch { lookup.load(source(), force = true) { } }
            started.await()
            job.cancelAndJoin()
            assertArrayEquals(before, file.readBytes())
            assertEquals(markers, cache().lookup(source())?.segments)
        }
    }

    @Test fun beyondRetentionOfflineFailureDoesNotApplyExpiredMarkers() {
        runBlocking {
            cache().recordSuccess(source(), markers)
            clock += SponsorSegmentCache.RETAIN_TTL_MS
            val result = SponsorSegmentLookup(cache()) { throw IOException("Offline") }
                .load(source()) { fail("Expired markers must not be applied") }
            assertEquals(SponsorLookupResult.Failed(null), result)
        }
    }
}
