package cc.feedtune.android.accounts

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class BilibiliCookiePolicyTest {
    @Test fun credentialsOnlyGoToHttpsPlatformHostsOnTheStandardPort() {
        for (url in listOf("https://api.bilibili.com/", "https://app.bilibili.com/", "https://biliapi.com/")) {
            assertTrue(BilibiliCookiePolicy.allowed(url.toHttpUrl()))
        }
        for (url in listOf("http://api.bilibili.com/", "https://bilibili.com.attacker.test/", "https://evilbilibili.com/",
            "https://api.bilibili.com:8443/", "https://upos.bilivideo.com/", "https://example.com/")) {
            assertFalse(BilibiliCookiePolicy.allowed(url.toHttpUrl()))
        }
    }

    @Test fun invalidCookieValuesCannotInjectHeadersOrOtherCookies() {
        val result = BilibiliCookiePolicy.header(mapOf("SESSDATA" to "safe", "x\r\nEvil" to "secret", "bili_jct" to "a;b=evil", "newline" to "a\nb"))
        assertEquals("SESSDATA=safe", result)
    }

    @Test fun authenticatedHeaderPreservesTheAnonymousDeviceCookie() {
        val request = applyPolicy("https://app.bilibili.com/x/v2/space", "buvid3=device", "SESSDATA=secret; DedeUserID=1")
        assertEquals("DedeUserID=1; SESSDATA=secret; buvid3=device", request.header("Cookie"))
    }

    @Test fun redirectedForeignRequestCannotCarryTheAccountCookie() {
        val request = applyPolicy("https://audio.example.test/", "SESSDATA=secret; bili_jct=csrf; DedeUserID=1; sitePreference=dark", "SESSDATA=secret; DedeUserID=1")
        assertEquals("sitePreference=dark", request.header("Cookie"))
    }

    @Test fun freshRequestAfterLogoutHasNoAccountCookie() {
        assertNull(applyPolicy("https://api.bilibili.com/nav", null, null).header("Cookie"))
    }

    private fun applyPolicy(url: String, cookie: String?, account: String?): Request {
        var observed: Request? = null
        val client = OkHttpClient.Builder().addInterceptor(BilibiliCookiePolicy.interceptor { account }).addInterceptor { chain ->
            observed = chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("{}".toResponseBody()).build()
        }.build()
        try {
            val request = Request.Builder().url(url).apply { cookie?.let { header("Cookie", it) } }.build()
            client.newCall(request).execute().close()
            return requireNotNull(observed)
        } finally { client.dispatcher.executorService.shutdown(); client.connectionPool.evictAll() }
    }
}
