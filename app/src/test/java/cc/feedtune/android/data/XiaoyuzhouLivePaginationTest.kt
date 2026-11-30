package cc.feedtune.android.data

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/** Opt in explicitly; normal test runs never depend on a third-party network service. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = android.app.Application::class)
class XiaoyuzhouLivePaginationTest {
    @Test fun publicProgrammeInitialBatchComesDirectlyFromXiaoyuzhou() =
        assertPublicProgrammeInitialBatch("63834041f7bba5282e405ea2")

    private fun assertPublicProgrammeInitialBatch(podcastID: String) = runBlocking {
        assumeTrue(System.getenv("FEEDTUNE_LIVE_XIAOYUZHOU") == "true")
        val source = "https://www.xiaoyuzhoufm.com/podcast/$podcastID"
        val resolver = HttpPlatformFeedResolver(OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build())
        val initial = resolver.resolveForImport(source, null)!!
        assertTrue(initial.episodes.isNotEmpty())
        assertTrue((initial.sourceEpisodeCount ?: 0) >= initial.xiaoyuzhouCatalogue!!.entries.size)
        assertEquals(XIAOYUZHOU_HISTORY_START,
            initial.nextPage.takeIf { (initial.sourceEpisodeCount ?: 0) > initial.xiaoyuzhouCatalogue.entries.size })
    }
}
