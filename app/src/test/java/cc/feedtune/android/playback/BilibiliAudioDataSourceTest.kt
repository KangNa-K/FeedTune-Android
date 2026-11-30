package cc.feedtune.android.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class BilibiliAudioDataSourceTest {
    @Test fun switchesToBackupAndKeepsRangeHeadersAndCacheKey() {
        val primary = "https://primary.bilivideo.com/audio.m4s?deadline=4102444800"
        val backup = "https://backup.bilivideo.com/audio.m4s?deadline=4102444800"
        val opened = mutableListOf<DataSpec>()
        val resolver = resolverFor(primary, backup)
        val factory = RecordingDataSourceFactory(opened) { uri ->
            if (uri == primary) IOException("primary CDN unavailable") else null
        }
        val source = BilibiliAudioDataSource(factory, resolver)
        val stable = "https://www.bilibili.com/video/BV1xx411c7mD?cid=7788"
        val spec = DataSpec.Builder().setUri(Uri.parse(stable)).setPosition(2).setLength(4)
            .setKey("episode-cache-key")
            .setHttpRequestHeaders(mapOf("Range" to "bytes=2-5", "X-Test" to "preserve"))
            .build()

        assertEquals(4L, source.open(spec))
        val result = ByteArray(4)
        assertEquals(4, source.read(result, 0, result.size))
        assertArrayEquals(byteArrayOf(2, 3, 4, 5), result)
        source.close()

        assertEquals(listOf(primary, backup), opened.map { it.uri.toString() })
        opened.forEach { request ->
            assertEquals(2L, request.position)
            assertEquals(4L, request.length)
            assertEquals("episode-cache-key", request.key)
            assertEquals("bytes=2-5", request.httpRequestHeaders["Range"])
            assertEquals("preserve", request.httpRequestHeaders["X-Test"])
            assertEquals(BilibiliAudioRequestPolicy.USER_AGENT, request.httpRequestHeaders["User-Agent"])
            assertEquals(BilibiliAudioRequestPolicy.REFERER, request.httpRequestHeaders["Referer"])
            assertEquals(BilibiliAudioRequestPolicy.ORIGIN, request.httpRequestHeaders["Origin"])
            assertEquals("*/*", request.httpRequestHeaders["Accept"])
            assertEquals("identity", request.httpRequestHeaders["Accept-Encoding"])
        }
    }

    @Test fun refreshesTheStableSourceOnceAfterCdn403() {
        val first = "https://first.bilivideo.com/audio.m4s?deadline=4102444800"
        val backup = "https://backup.bilivideo.com/audio.m4s?deadline=4102444800"
        val fresh = "https://fresh.bilivideo.com/audio.m4s?deadline=4102444800"
        val opened = mutableListOf<DataSpec>()
        var playurlCalls = 0
        val resolver = BilibiliAudioUrlResolver(requestOverride = { url, _ ->
            when {
                url.startsWith("https://api.bilibili.com/x/web-interface/nav") -> wbiNav()
                url.startsWith("https://api.bilibili.com/x/player/wbi/playurl") -> {
                    playurlCalls += 1
                    val primary = if (playurlCalls == 1) first else fresh
                    JSONObject().put("code", 0).put("data", JSONObject().put("dash", JSONObject().put("audio", JSONArray()
                        .put(JSONObject().put("id", 30280).put("bandwidth", 192_000)
                            .put("base_url", primary)
                            .put("backup_url", JSONArray().put(if (playurlCalls == 1) backup else fresh))))))
                }
                else -> error("Unexpected Bilibili endpoint: ${url.substringBefore('?')}")
            }
        })
        val factory = RecordingDataSourceFactory(opened) { uri ->
            if (uri == first || uri == backup) {
                HttpDataSource.InvalidResponseCodeException(
                    403,
                    "Forbidden",
                    null,
                    emptyMap(),
                    DataSpec(Uri.parse(uri)),
                    ByteArray(0),
                )
            } else null
        }
        val source = BilibiliAudioDataSource(factory, resolver)
        val stable = "https://www.bilibili.com/video/BV1xx411c7mD?cid=7788"
        val spec = DataSpec.Builder().setUri(Uri.parse(stable)).setKey("episode-cache-key").build()

        assertEquals(6L, source.open(spec))
        assertTrue(opened.map { it.uri.toString() }.containsAll(listOf(first, backup, fresh)))
        assertEquals(2, playurlCalls)
        source.close()
    }

    private fun resolverFor(primary: String, backup: String) = BilibiliAudioUrlResolver(requestOverride = { url, _ ->
        when {
            url.startsWith("https://api.bilibili.com/x/web-interface/nav") -> wbiNav()
            url.startsWith("https://api.bilibili.com/x/player/wbi/playurl") -> JSONObject()
                .put("code", 0).put("data", JSONObject().put("dash", JSONObject().put("audio", JSONArray()
                    .put(JSONObject().put("id", 30280).put("bandwidth", 192_000)
                        .put("base_url", primary).put("backup_url", JSONArray().put(backup))))))
            else -> error("Unexpected Bilibili endpoint: ${url.substringBefore('?')}")
        }
    })

    private fun wbiNav(): JSONObject = JSONObject()
        .put("code", -101)
        .put("data", JSONObject().put("wbi_img", JSONObject()
            .put("img_url", "https://i0.hdslb.com/bfs/wbi/0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.jpg")
            .put("sub_url", "https://i0.hdslb.com/bfs/wbi/abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789abcdefghijklmnop.png")))

    private class RecordingDataSourceFactory(
        private val opened: MutableList<DataSpec>,
        private val failure: (String) -> IOException?,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = object : BaseDataSource(true) {
            private var payload = ByteArray(0)
            private var position = 0
            private var uri: Uri? = null

            override fun open(dataSpec: DataSpec): Long {
                opened += dataSpec
                failure(dataSpec.uri.toString())?.let { throw it }
                uri = dataSpec.uri
                payload = ByteArray(6) { it.toByte() }
                position = dataSpec.position.toInt()
                transferInitializing(dataSpec)
                transferStarted(dataSpec)
                return (payload.size - position).coerceAtLeast(0).toLong()
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (position >= payload.size) return C.RESULT_END_OF_INPUT
                val count = minOf(length, payload.size - position)
                payload.copyInto(buffer, offset, position, position + count)
                position += count
                return count
            }

            override fun getUri(): Uri? = uri
            override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()
            override fun close() = Unit
        }
    }
}
