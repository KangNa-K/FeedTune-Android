package cc.feedtune.android.accounts

import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AccountClientsTest {
    @Test fun biliQrUsesTheSameSignedTvProtocolAndValidatesAuthenticatedIdentity() = runBlocking {
        val requests = mutableListOf<Request>()
        var poll = 0
        val client = BilibiliLoginClient { request ->
            requests += request
            when (request.url.encodedPath) {
                "/x/passport-tv-login/qrcode/auth_code" -> response("""{"code":0,"data":{"auth_code":"challenge","url":"https://passport.bilibili.com/qr?code=challenge"}}""")
                "/x/passport-tv-login/qrcode/poll" -> when (poll++) {
                    0 -> response("""{"code":86101}""")
                    1 -> response("""{"code":86090}""")
                    else -> response("""{"code":0,"data":{"cookie_info":{"cookies":[{"name":"SESSDATA","value":"session"},{"name":"DedeUserID","value":"123"}]}}}""")
                }
                "/x/web-interface/nav" -> {
                    assertEquals("DedeUserID=123; SESSDATA=session", request.header("Cookie"))
                    response("""{"code":0,"data":{"isLogin":true,"mid":123,"uname":"测试账号","face":"https://example.com/avatar.png"}}""")
                }
                else -> error("Unexpected request")
            }
        }
        val session = client.requestQrCode()
        val qrRequest = requests.single()
        assertEquals("POST", qrRequest.method)
        val unsigned = qrRequest.url.encodedQuery!!.split('&').filterNot { it.startsWith("sign=") }.joinToString("&")
        val signature = MessageDigest.getInstance("MD5").digest((unsigned + "b5475a8825547a4fc26c7d518eaaa02e").toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals(signature, qrRequest.url.queryParameter("sign"))
        assertEquals(BilibiliQrResult.Waiting, client.poll(session))
        assertEquals(BilibiliQrResult.Scanned, client.poll(session))
        val result = client.poll(session) as BilibiliQrResult.Authenticated
        assertEquals(123L, result.account.mid)
        assertEquals("测试账号", result.account.name)
    }

    @Test fun expiredBiliCodeIsNotAnAuthenticatedAccount() = runBlocking {
        val client = BilibiliLoginClient { response("""{"code":86038}""") }
        assertEquals(BilibiliQrResult.Expired, client.poll(BilibiliQrSession("test", "https://passport.bilibili.com/qr")))
    }

    @Test fun incompleteBiliCookiesAndForeignQrUrlsAreRejected() = runBlocking<Unit> {
        val incomplete = BilibiliLoginClient { response("""{"code":0,"data":{"cookie_info":{"cookies":[{"name":"DedeUserID","value":"1"}]}}}""") }
        expectIOException { incomplete.poll(BilibiliQrSession("test", "https://passport.bilibili.com/qr")) }
        val foreign = BilibiliLoginClient { response("""{"code":0,"data":{"auth_code":"test","url":"https://bilibili.com.attacker.test/qr"}}""") }
        expectIOException { foreign.requestQrCode() }
    }

    @Test fun smsUsesNestedOfficialWebCaptchaAndPreservesInternationalCountryCode() = runBlocking {
        var request: Request? = null
        val client = XiaoyuzhouLoginClient { incoming -> request = incoming; response("{}") }
        client.sendCode("+44", "7700900123", "one-time-proof", "h5", isAgreed = true)
        assertEquals("https://web-api.xiaoyuzhoufm.com/v1/auth/send-code", request!!.url.toString())
        val body = body(request!!)
        assertEquals("+44", body.getString("areaCode"))
        assertEquals("7700900123", body.getString("mobilePhoneNumber"))
        assertTrue(body.getBoolean("isAgreed"))
        assertEquals("h5", body.getJSONObject("captcha").getString("scene"))
        assertEquals("one-time-proof", body.getJSONObject("captcha").getString("verifyParam"))
        assertEquals("application/json, text/plain, */*", request!!.header("Accept"))
        assertNull(request!!.header("x-jike-access-token"))
        assertNull(request!!.header("x-jike-device-id"))
        assertEquals("true", request!!.header("x-jike-allow-app-token-in-cookie"))
    }

    @Test fun smsCaptchaSceneMatchesTheOfficialMobileAndDesktopVariants() = runBlocking {
        val scenes = mutableListOf<String>()
        val client = XiaoyuzhouLoginClient { request ->
            scenes += body(request).getJSONObject("captcha").getString("scene")
            response("{}")
        }
        client.sendCode("+86", "13800138000", "mobile-proof", "h5", isAgreed = true)
        client.sendCode("+86", "13800138000", "desktop-proof", "web", isAgreed = true)
        assertEquals(listOf("h5", "web"), scenes)
    }

    @Test fun unsupportedSmsCaptchaSceneIsRejectedBeforeSending() = runBlocking<Unit> {
        val client = XiaoyuzhouLoginClient { error("Must not request") }
        expectIOException { client.sendCode("+86", "13800138000", "proof", "unknown", isAgreed = true) }
    }

    @Test fun smsIsNotRequestedWithoutExplicitAgreement() = runBlocking {
        val client = XiaoyuzhouLoginClient { error("Must not request") }
        val error = expectIOException {
            client.sendCode("+86", "13800138000", "proof", "h5", isAgreed = false)
        }
        assertTrue(error.message!!.contains("阅读并同意"))
    }

    @Test fun smsLoginExchangesTokensThenProbesAccountBeforeAcceptance() = runBlocking {
        val paths = mutableListOf<String>()
        val client = XiaoyuzhouLoginClient { request ->
            paths += request.url.encodedPath
            when (request.url.encodedPath) {
                "/v1/auth/login-with-sms" -> {
                    assertEquals("true", request.header("x-jike-allow-app-token-in-cookie"))
                    assertEquals("123456", body(request).getString("verifyCode"))
                    response("""{"data":{"accessToken":"web-access","refreshToken":"web-refresh","user":{"nickname":"昵称"}}}""")
                }
                "/app_auth_tokens.refresh" -> {
                    assertEquals("web-refresh", request.header("x-jike-refresh-token"))
                    assertEquals("stable-device", request.header("x-jike-device-id"))
                    response("{}", headers = Headers.headersOf("x-jike-access-token", "app-access", "x-jike-refresh-token", "app-refresh"))
                }
                "/v1/subscription/list" -> {
                    assertEquals("app-access", request.header("x-jike-access-token"))
                    assertEquals("stable-device", request.header("x-jike-device-id"))
                    assertEquals("1", body(request).getString("limit"))
                    response("""{"data":[]}""")
                }
                else -> error("Unexpected path")
            }
        }
        val account = client.login("+86", "13800138000", "123456", "stable-device")
        assertEquals(listOf("/v1/auth/login-with-sms", "/app_auth_tokens.refresh", "/v1/subscription/list"), paths)
        assertEquals("app-access", account.accessToken)
        assertEquals("app-refresh", account.refreshToken)
        assertEquals("昵称", account.nickname)
    }

    @Test fun captchaRejectionExposesOnlyTheBusinessCode() = runBlocking {
        val client = XiaoyuzhouLoginClient { response("""{"error":{"code":1037,"message":"13800138000 123456 secret-proof"},"accessToken":"do-not-show"}""", 400) }
        val error = expectIOException { client.sendCode("+86", "13800138000", "secret-proof", "h5", isAgreed = true) }
        assertTrue(error is XiaoyuzhouAccountException && error.kind == XiaoyuzhouFailure.CAPTCHA)
        assertTrue(error.message!!.contains("1037"))
        for (secret in listOf("13800138000", "123456", "secret-proof", "do-not-show")) assertFalse(error.message!!.contains(secret))
    }

    @Test fun sms1013PreservesPlatformExplanationWithoutInventingCaptchaOrRestrictionMeaning() = runBlocking {
        var calls = 0
        val client = XiaoyuzhouLoginClient {
            calls++
            response("""{"code":1013,"toast":"暂时无法发送短信，请稍后重试"}""", 400)
        }
        val error = expectIOException { client.sendCode("+86", "13800138000", "secret-proof", "h5", isAgreed = true) } as XiaoyuzhouAccountException
        assertEquals(XiaoyuzhouFailure.OTHER, error.kind)
        assertTrue(error.message!!.contains("1013"))
        assertTrue(error.message!!.contains("暂时无法发送短信，请稍后重试"))
        assertFalse(error.message!!.contains("验证码未通过"))
        assertNull(error.retryAfterSeconds)
        assertEquals(1, calls)
    }

    @Test fun unknown1004IsReportedWithTheSmsSendStageWithoutGuessingItsMeaning() = runBlocking {
        val client = XiaoyuzhouLoginClient { response("""{"code":1004,"msg":"验证请求未通过"}""", 400) }
        val error = expectIOException { client.sendCode("+86", "13800138000", "proof", "web", isAgreed = true) } as XiaoyuzhouAccountException
        assertEquals(XiaoyuzhouFailure.OTHER, error.kind)
        assertTrue(error.message!!.contains("短信发送未获平台确认"))
        assertTrue(error.message!!.contains("1004"))
        assertTrue(error.message!!.contains("验证请求未通过"))
    }

    @Test fun unknown1004IsReportedWithTheSmsLoginStageWithoutGuessingItsMeaning() = runBlocking {
        val client = XiaoyuzhouLoginClient { response("""{"code":1004,"data":{"error":{"reason":"登录请求未通过"}}}""", 400) }
        val error = expectIOException { client.login("+86", "13800138000", "123456", "device") } as XiaoyuzhouAccountException
        assertEquals(XiaoyuzhouFailure.OTHER, error.kind)
        assertTrue(error.message!!.contains("短信登录未获平台确认"))
        assertTrue(error.message!!.contains("1004"))
        assertTrue(error.message!!.contains("登录请求未通过"))
    }

    @Test fun platformRateLimitReasonAndRetryAfterStopSmsWithoutRetrying() = runBlocking {
        for (status in listOf(200, 400, 429)) {
            var calls = 0
            val client = XiaoyuzhouLoginClient {
                calls++
                response("""{"code":1013,"toast":"短信发送过于频繁，请稍后再试"}""", status,
                    Headers.headersOf("Retry-After", "120"))
            }
            val error = expectIOException { client.sendCode("+44", "7700900123", "proof", "h5", isAgreed = true) } as XiaoyuzhouAccountException
            assertEquals(XiaoyuzhouFailure.RATE_LIMITED, error.kind)
            assertEquals(120, error.retryAfterSeconds)
            assertTrue(error.message!!.contains("频繁"))
            assertEquals(1, calls)
        }
    }

    @Test fun unknownSms1013ShowsActionableFallbackAndNeverClaimsItIsACaptchaFailure() = runBlocking {
        val client = XiaoyuzhouLoginClient { response("""{"error":{"code":1013}}""", 400) }
        val error = expectIOException { client.sendCode("+44", "7700900123", "proof", "h5", isAgreed = true) } as XiaoyuzhouAccountException
        assertEquals(XiaoyuzhouFailure.OTHER, error.kind)
        assertEquals("短信发送未获平台确认（错误码 1013）：请稍后重试。", error.message)
    }

    @Test fun platformReasonRedactsPhoneOtpCaptchaTokensAndLinks() = runBlocking {
        val client = XiaoyuzhouLoginClient { response("""{
            "code":1013,
            "toast":"发送失败 13800138000 123456 secret-proof access-secret refresh-secret https://example.test/?token=secret",
            "data":{"accessToken":"access-secret","nested":{"refreshToken":"refresh-secret"}}
        }""", 400) }
        val error = expectIOException { client.sendCode("+86", "13800138000", "secret-proof", "h5", isAgreed = true) }
        assertTrue(error.message!!.contains("发送失败"))
        for (secret in listOf("13800138000", "123456", "secret-proof", "access-secret", "refresh-secret", "example.test", "token=secret")) {
            assertFalse("Must not expose $secret", error.message!!.contains(secret))
        }
    }

    @Test fun httpAuthErrorsRetainTheirCodeAndSafePlatformReason() = runBlocking {
        for ((status, kind) in listOf(403 to XiaoyuzhouFailure.RESTRICTED, 412 to XiaoyuzhouFailure.CAPTCHA,
            429 to XiaoyuzhouFailure.RATE_LIMITED)) {
            val client = XiaoyuzhouLoginClient { response("""{"code":1013,"toast":"平台请求失败"}""", status) }
            val error = expectIOException { client.sendCode("+44", "7700900123", "proof", "h5", isAgreed = true) } as XiaoyuzhouAccountException
            assertEquals(kind, error.kind)
            assertTrue(error.message!!.contains("1013"))
            assertTrue(error.message!!.contains("平台请求失败"))
        }
    }

    @Test fun invalidRetryAfterIsNotUsedAsACooldown() = runBlocking {
        for (header in listOf("-1", "0", "86401", "invalid")) {
            val client = XiaoyuzhouLoginClient { response("""{"code":1013}""", 429,
                Headers.headersOf("Retry-After", header)) }
            val error = expectIOException { client.sendCode("+44", "7700900123", "proof", "h5", isAgreed = true) } as XiaoyuzhouAccountException
            assertEquals(XiaoyuzhouFailure.RATE_LIMITED, error.kind)
            assertNull(error.retryAfterSeconds)
        }
    }

    @Test fun restrictionAndRateLimitStopWithoutRetryingOrClearingCredentials() = runBlocking {
        for ((status, kind) in listOf(403 to XiaoyuzhouFailure.RESTRICTED, 429 to XiaoyuzhouFailure.RATE_LIMITED)) {
            var calls = 0
            val client = XiaoyuzhouLoginClient { calls++; response("{}", status) }
            val error = expectIOException { client.subscriptions(account()) }
            assertEquals(kind, (error as XiaoyuzhouAccountException).kind)
            assertEquals(1, calls)
        }
    }

    @Test fun tokenRefreshAcceptsCookiesAndRetainsUnrotatedRefreshToken() = runBlocking {
        val client = XiaoyuzhouLoginClient { request ->
            assertEquals("application/x-www-form-urlencoded; charset=utf-8", request.header("content-type"))
            assertEquals("refresh", request.header("x-jike-refresh-token"))
            response("{}", headers = Headers.headersOf("Set-Cookie", "x-jike-access-token=new-access; Path=/; Secure"))
        }
        val next = client.refresh(account())
        assertEquals("new-access", next.accessToken)
        assertEquals("refresh", next.refreshToken)
        assertEquals("stable-device", next.deviceId)
    }

    @Test fun appApiUsesTheSameAndroid28XiaomiIdentityAsIos() {
        val request = XiaoyuzhouLoginClient { error("No request expected") }
            .appRequest("/v1/episode/get", account()).build()
        val expected = mapOf(
            "os" to "android",
            "os-version" to "28",
            "manufacturer" to "Xiaomi",
            "model" to "MI 6",
            "resolution" to "1080x1920",
            "market" to "xiaomi",
            "applicationid" to "app.podcast.cosmos",
            "app-version" to "2.99.1",
            "app-buildno" to "1362",
            "webviewversion" to "138.0.7204.179",
            "User-Agent" to "Xiaoyuzhou/2.99.1(android 28)",
            "app-permissions" to "100100",
            "wificonnected" to "false",
            "timezone" to "Asia/Shanghai",
            "content-type" to "application/json;charset=utf-8",
            "x-jike-device-id" to "stable-device",
            "x-jike-access-token" to "access",
            "abtest-info" to "{}",
        )
        expected.forEach { (name, value) -> assertEquals(name, value, request.header(name)) }
        assertTrue(request.header("local-time").orEmpty().matches(Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}[+-]\\d{4}")))
    }

    @Test fun subscriptionPaginationPreservesObjectCursorsAndDeduplicatesShows() = runBlocking {
        val pid = "0123456789abcdef01234567"
        var calls = 0
        val client = XiaoyuzhouLoginClient { request ->
            if (calls++ == 0) response("""{"data":[{"pid":"$pid","title":"节目"}],"loadMoreKey":{"id":"cursor","offset":2}}""")
            else {
                assertEquals(2, body(request).getJSONObject("loadMoreKey").getInt("offset"))
                response("""{"data":[{"pid":"$pid","title":"节目"}],"loadMoreKey":null}""")
            }
        }
        assertEquals(listOf(XiaoyuzhouSubscription(pid, "节目")), client.subscriptions(account()))
        assertEquals(2, calls)
    }

    @Test fun repeatedCursorsDoNotSilentlyProduceAnIncompleteSubscriptionList() = runBlocking {
        var calls = 0
        val client = XiaoyuzhouLoginClient {
            calls++
            response("""{"data":[{"pid":"0123456789abcdef01234567","title":"节目"}],"loadMoreKey":{"offset":1}}""")
        }
        assertTrue(expectIOException { client.subscriptions(account()) }.message!!.contains("分页"))
        assertEquals(2, calls)
    }

    @Test fun phoneAndVerificationCodeValidationDoesNotSendInvalidRequests() = runBlocking<Unit> {
        val client = XiaoyuzhouLoginClient { error("Must not request") }
        expectIOException { client.sendCode("86", "13800138000", "proof", "h5", isAgreed = true) }
        expectIOException { client.sendCode("+86", "123", "proof", "h5", isAgreed = true) }
        expectIOException { client.login("+44", "7700900123", "abc", "device") }
    }

    private fun response(json: String, status: Int = 200, headers: Headers = Headers.headersOf()) = AccountResponse(status, headers, JSONObject(json))
    private fun body(request: Request): JSONObject = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8().let(::JSONObject)
    private fun account() = XiaoyuzhouAccount("access", "refresh", "stable-device")
    private suspend fun expectIOException(block: suspend () -> Any?): IOException {
        try { block() } catch (exception: IOException) { return exception }
        throw AssertionError("Expected IOException")
    }
}
