package cc.feedtune.android.data

import cc.feedtune.android.text.MetadataHttpResponse
import cc.feedtune.android.text.PublicMetadataTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AudiobookMetadataClientTest {
    @Test fun ximalayaMapsSearchAndDetailWithoutTreatingNarratorAsAuthor() = runBlocking {
        val result = AudiobookMetadataClient(PublicMetadataTransport { request ->
            assertNull(request.header("Cookie")); assertNull(request.header("Authorization"))
            if (request.url.encodedPath == "/revision/search") {
                assertEquals("书 & 名", request.url.queryParameter("kw"))
                assertEquals("album", request.url.queryParameter("core"))
                ok(XIMALAYA)
            } else {
                assertEquals("123", request.url.queryParameter("albumId"))
                ok("""{"ret":200,"data":{"mainInfo":{"detailRichIntro":"<p>第一段 &amp; &#x4E66;</p><p>第二段</p>购买须知：不保留"}}}""")
            }
        }).search(AudiobookMetadataSource.XIMALAYA, "书 & 名").single()
        assertEquals("书名", result.title)
        assertNull(result.author)
        assertEquals("演播者", result.narrator)
        assertEquals("副标题", result.subtitle)
        assertEquals(2023, result.publishedYear)
        assertEquals("https://image.example/cover.jpg", result.cover)
        assertEquals(listOf("小说", "悬疑"), result.tags)
        assertEquals(listOf("有声书"), result.genres)
        assertTrue(result.description.orEmpty().contains("第一段 & 书"))
        assertFalse(result.description.orEmpty().contains("购买须知"))
        assertFalse(result.detailUnavailable)
    }

    @Test fun dramaPulseMapsAuthorCvsTagsAndReleaseYear() = runBlocking {
        val result = AudiobookMetadataClient(PublicMetadataTransport { request ->
            assertEquals("1", request.header("X-Drama-Client"))
            assertEquals("https://www.dramapulse.cn/", request.header("Referer"))
            if (request.url.encodedPath == "/api/v1/search") {
                assertEquals("广播剧", request.url.queryParameter("q"))
                ok("""{"dramas":[{"id":9,"title":"摘要","main_cv_names":"旧演播","cover_image_url":"//image.example/summary.jpg"}]}""")
            } else {
                assertEquals("/api/v1/dramas/9", request.url.encodedPath)
                ok("""{"data":{"title":"作品 - 有声剧","author_info":{"name":"作者"},"cvs":[{"name":"甲"},{"name":"乙"}],"tags":[{"name":"剧情"}],"release_date":"2024-05-01","cover_image_url":"http://image.example/detail.jpg"}}""")
            }
        }).search(AudiobookMetadataSource.DRAMAPULSE, "广播剧").single()
        assertEquals("作品", result.title)
        assertEquals("作者", result.author)
        assertEquals("甲、乙", result.narrator)
        assertEquals(listOf("剧情"), result.tags)
        assertEquals(2024, result.publishedYear)
        assertEquals("https://image.example/detail.jpg", result.cover)
    }

    @Test fun failedDetailRetainsSearchSummaryAndFlagsMissingDetail() = runBlocking {
        val match = AudiobookMetadataClient(PublicMetadataTransport { request ->
            if (request.url.encodedPath == "/revision/search") ok(XIMALAYA) else MetadataHttpResponse(503, "unavailable")
        }).search(AudiobookMetadataSource.XIMALAYA, "书名").single()
        assertEquals("书名", match.title)
        assertEquals("摘要", match.description)
        assertTrue(match.detailUnavailable)
    }

    @Test fun rateLimitInvalidResponseAndEmptyResultsDiffer() = runBlocking {
        for ((code, body, reason) in listOf(
            Triple(429, "blocked", AudiobookMetadataFailure.RATE_LIMITED),
            Triple(412, "blocked", AudiobookMetadataFailure.RATE_LIMITED),
            Triple(503, "offline", AudiobookMetadataFailure.UNAVAILABLE),
            Triple(200, "{}", AudiobookMetadataFailure.INVALID_RESPONSE),
            Triple(200, "<html>login</html>", AudiobookMetadataFailure.INVALID_RESPONSE),
        )) {
            val error = runCatching { AudiobookMetadataClient(PublicMetadataTransport { MetadataHttpResponse(code, body) })
                .search(AudiobookMetadataSource.DRAMAPULSE, "书名") }.exceptionOrNull()
            assertTrue(error is AudiobookMetadataException)
            assertEquals(reason, (error as AudiobookMetadataException).reason)
        }
        val empty = AudiobookMetadataClient(PublicMetadataTransport { ok("""{"dramas":[]}""") })
            .search(AudiobookMetadataSource.DRAMAPULSE, "none")
        assertTrue(empty.isEmpty())
    }

    @Test fun cancellationDuringDetailIsNeverConvertedIntoFallbackSummary() = runBlocking {
        val error = runCatching {
            AudiobookMetadataClient(PublicMetadataTransport { request ->
                if (request.url.encodedPath == "/revision/search") ok(XIMALAYA) else throw CancellationException("cancel")
            }).search(AudiobookMetadataSource.XIMALAYA, "书名")
        }.exceptionOrNull()
        assertTrue(error is CancellationException)
    }

    @Test fun suggestedQueriesExtractQuotedTitlesAndRejectBlankQueryBeforeNetwork() = runBlocking {
        assertEquals("书名", AudiobookMetadataClient.suggestedQuery("《书名》有声小说全集"))
        assertEquals("书名", AudiobookMetadataClient.suggestedQuery("书名 有声书丨全本"))
        val error = runCatching { AudiobookMetadataClient(PublicMetadataTransport { error("no request") })
            .search(AudiobookMetadataSource.XIMALAYA, " ") }.exceptionOrNull()
        assertEquals(AudiobookMetadataFailure.EMPTY_QUERY, (error as AudiobookMetadataException).reason)
    }

    private fun ok(body: String) = MetadataHttpResponse(200, body)
    private companion object {
        const val XIMALAYA = """{"ret":200,"data":{"result":{"response":{"docs":[{"id":123,"title":"书名丨全集","custom_title":"副标题","nickname":"演播者","intro":"摘要","category_title":"有声书","created_at":1672531200000,"cover_path":"//image.example/cover.jpg!op_type=3","tags":"小说，悬疑"}]}}}}"""
    }
}
