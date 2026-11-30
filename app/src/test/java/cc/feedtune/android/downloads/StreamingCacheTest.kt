package cc.feedtune.android.downloads

import android.app.Application
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import org.robolectric.RuntimeEnvironment
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
// Exercise real cache/index storage without starting FeedTuneApplication's Room,
// WorkManager, DownloadManager or MediaController jobs in this cache-only test.
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
// The legacy sqlite4java backend does not support the host's aarch64 CPU.
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class StreamingCacheTest {
    @Test fun tighteningLimitEvictsStreamingSpansAndLeavesDurableDownloadsAlone() {
        val context = RuntimeEnvironment.getApplication()
        assertEquals(Application::class.java, context.javaClass)
        val token = System.nanoTime()
        val root = File(context.cacheDir, "cache-test-$token").apply { mkdirs() }
        val durableRoot = File(context.filesDir, "download-test-$token").apply { mkdirs() }
        val offline = File(durableRoot, "offline-song").apply { writeText("my offline song") }
        val evictor = StreamingCacheEvictor(100)
        val database = StandaloneDatabaseProvider(context)
        val cache = SimpleCache(File(root, "stream"), evictor, database)
        // Match DownloadCoordinator's separate non-evicting durable cache, using
        // the same database provider but its own cache directory and index UID.
        val durable = SimpleCache(File(durableRoot, "audio_cache"), NoOpCacheEvictor(), database)
        try {
            cache.checkInitialization()
            durable.checkInitialization()
            fun write(target: SimpleCache, key: String, byte: Byte) {
                val hole = target.startReadWrite(key, 0, 40)
                try {
                    val file = target.startFile(key, 0, 40)
                    file.writeBytes(ByteArray(40) { byte })
                    target.commitFile(file, 40)
                } finally { target.releaseHoleSpan(hole) }
            }
            write(cache, "first", 1); write(cache, "second", 2)
            write(durable, "first", 3) // Same identity must remain isolated by cache.
            assertEquals(80L, cache.cacheSpace)
            evictor.setLimit(cache, 45)
            assertEquals(40L, cache.cacheSpace)
            assertFalse(cache.isCached("first", 0, 40))
            assertTrue(cache.isCached("second", 0, 40))
            cache.keys.toList().forEach(cache::removeResource)
            assertEquals(0L, cache.cacheSpace)
            assertEquals(40L, durable.cacheSpace)
            assertTrue(durable.isCached("first", 0, 40))
            assertArrayEquals(ByteArray(40) { 3 }, durable.getCachedSpans("first").single().file!!.readBytes())
            assertEquals("my offline song", offline.readText())
        } finally {
            try { cache.release() } finally {
                try { durable.release() } finally {
                    database.close()
                    root.deleteRecursively(); durableRoot.deleteRecursively()
                }
            }
        }
    }
}
