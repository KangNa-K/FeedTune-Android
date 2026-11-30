package cc.feedtune.android.playback

import androidx.media3.datasource.DataSpec
import cc.feedtune.android.accounts.AccountContentOutcome
import cc.feedtune.android.accounts.XiaoyuzhouAudioException
import cc.feedtune.android.core.XiaoyuzhouPaidAudio
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class XiaoyuzhouAudioResolverTest {
    private val eid = "222222222222222222222222"
    private fun spec() = DataSpec.Builder().setUri(XiaoyuzhouPaidAudio.locator(eid))
        .setKey("stable-episode").setPosition(123).setLength(456)
        .setHttpRequestHeaders(mapOf("X-Test" to "retain")).build()

    @Test fun entitledPlaybackResolvesFullAudioAndRetainsSeekAndCacheIdentity() {
        val resolver = XiaoyuzhouAudioResolver { id ->
            assertEquals(eid, id)
            AccountContentOutcome.Available("https://media.example/full.m4a?expires=123")
        }
        val result = resolver.resolveDataSpec(spec())
        assertEquals("https://media.example/full.m4a?expires=123", result.uri.toString())
        assertEquals("stable-episode", result.key)
        assertEquals(123L, result.position)
        assertEquals(456L, result.length)
        assertEquals("retain", result.httpRequestHeaders["X-Test"])
    }

    @Test fun everyNewMediaOpenUsesTheCurrentAccountRatherThanAPersistedSignedUrl() {
        var allowed = true
        var requests = 0
        val resolver = XiaoyuzhouAudioResolver {
            requests++
            if (allowed) AccountContentOutcome.Available("https://media.example/full.mp3")
            else AccountContentOutcome.LoginRequired
        }
        resolver.resolveDataSpec(spec())
        allowed = false
        val error = assertThrows(XiaoyuzhouAudioException::class.java) { resolver.resolveDataSpec(spec()) }
        assertTrue(error.message!!.contains("登录"))
        assertEquals(2, requests)
    }

    @Test fun deniedAndUnavailableAudioNeverBecomesAPlayablePreview() {
        listOf(AccountContentOutcome.Forbidden, AccountContentOutcome.NetworkFailure,
            AccountContentOutcome.InvalidResponse, AccountContentOutcome.RateLimited(60)).forEach { failure ->
            assertThrows(XiaoyuzhouAudioException::class.java) {
                XiaoyuzhouAudioResolver { failure }.resolveDataSpec(spec())
            }
        }
    }

    @Test fun ordinaryAudioDoesNotCallTheAccountApi() {
        val input = DataSpec.Builder().setUri("https://audio.example/public.mp3").build()
        val resolver = XiaoyuzhouAudioResolver { error("Public audio must not request account credentials") }
        assertSame(input, resolver.resolveDataSpec(input))
    }

    @Test fun media3OpensPaidSchemeThroughTheAccountResolverAndCanSeek() {
        var opened: DataSpec? = null
        val bytes = androidx.media3.datasource.ByteArrayDataSource(ByteArray(2048) { it.toByte() })
        val upstream = androidx.media3.datasource.DataSource.Factory {
            object : androidx.media3.datasource.DataSource by bytes {
                override fun open(dataSpec: DataSpec): Long { opened = dataSpec; return bytes.open(dataSpec) }
            }
        }
        val resolver = XiaoyuzhouAudioResolver { AccountContentOutcome.Available("https://media.example/full.m4a") }
        val factory = androidx.media3.datasource.DefaultDataSource.Factory(org.robolectric.RuntimeEnvironment.getApplication(),
            androidx.media3.datasource.ResolvingDataSource.Factory(upstream, resolver))
        val source = factory.createDataSource()
        try {
            assertEquals(456L, source.open(spec()))
            val buffer = ByteArray(4)
            assertEquals(4, source.read(buffer, 0, buffer.size))
            assertArrayEquals(byteArrayOf(123, 124, 125, 126), buffer)
            assertEquals("https://media.example/full.m4a", opened?.uri.toString())
            assertEquals("stable-episode", opened?.key)
        } finally { source.close() }
    }

    @Test fun playerErrorPreservesTheAccountSpecificExplanation() {
        val error = java.io.IOException("outer", XiaoyuzhouAudioException(AccountContentOutcome.Forbidden, "当前账号没有收听权限"))
        assertEquals("当前账号没有收听权限", error.xiaoyuzhouPlaybackMessage())
        assertNull(java.io.IOException("network").xiaoyuzhouPlaybackMessage())
    }

    @Test fun accountErrorSurvivesMediaControllerBundleTransport() {
        val source = androidx.media3.common.PlaybackException("Source error",
            XiaoyuzhouAudioException(AccountContentOutcome.LoginRequired, "请登录小宇宙后重试"),
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        val remote = androidx.media3.common.PlaybackException.fromBundle(source.toBundle())
        assertEquals("请登录小宇宙后重试", remote.xiaoyuzhouPlaybackMessage())
    }
}
