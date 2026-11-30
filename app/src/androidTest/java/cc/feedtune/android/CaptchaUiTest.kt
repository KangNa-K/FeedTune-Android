package cc.feedtune.android

import android.webkit.WebView
import android.view.MotionEvent
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import cc.feedtune.android.ui.FeedTuneTheme
import cc.feedtune.android.ui.XiaoyuzhouCaptchaDialog
import cc.feedtune.android.accounts.XiaoyuzhouAccountException
import cc.feedtune.android.accounts.XiaoyuzhouFailure
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject

/** Renders the live security widget with an inert verifier; it can never request SMS. */
@RunWith(AndroidJUnit4::class)
class CaptchaUiTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun rejectedCaptchaStaysOpenAndAcceptsOnlyAFreshProofOnRetry() {
        val attempts = AtomicInteger()
        val succeeded = AtomicBoolean(false)
        val error = AtomicReference<String?>(null)
        val webView = AtomicReference<WebView?>(null)
        showLocalChallenge(webView, verify = { _, scene ->
            assertEquals("h5", scene)
            if (attempts.incrementAndGet() == 1) throw XiaoyuzhouAccountException(
                XiaoyuzhouFailure.CAPTCHA, "安全验证失败（错误码 1037），请重新验证。")
        }, onSuccess = { succeeded.set(true) }, onError = error::set)

        submitLocalProof(webView.get()!!, "first-proof")
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("captcha_error").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("xiaoyuzhou_captcha_web").assertIsDisplayed()
        assertNull(error.get())
        assertFalse(succeeded.get())
        assertEquals(1, attempts.get())
        val callbackResult = AtomicReference<String?>(null)
        val callbackRead = CountDownLatch(1)
        compose.activity.runOnUiThread {
            webView.get()!!.evaluateJavascript("window.lastResult") {
                callbackResult.set(it)
                callbackRead.countDown()
            }
        }
        assertTrue(callbackRead.await(5, TimeUnit.SECONDS))
        assertEquals("false", callbackResult.get())
        capture("xiaoyuzhou-captcha-retry")

        // Replaying a consumed proof must not create a second SMS request.
        submitLocalProof(webView.get()!!, "first-proof")
        compose.waitForIdle()
        assertEquals(1, attempts.get())
        submitLocalProof(webView.get()!!, "fresh-proof")
        compose.waitUntil(5_000) { succeeded.get() }
        assertEquals(2, attempts.get())
        assertNull(error.get())
    }

    @Test fun sms1013LeavesTheChallengeWithItsPlatformExplanation() {
        val calls = AtomicInteger()
        val succeeded = AtomicBoolean(false)
        val error = AtomicReference<String?>(null)
        val webView = AtomicReference<WebView?>(null)
        val message = "短信发送未获平台确认（错误码 1013）：平台暂时无法发送短信"
        showLocalChallenge(webView, verify = { _, _ ->
            calls.incrementAndGet()
            throw XiaoyuzhouAccountException(XiaoyuzhouFailure.OTHER, message)
        }, onSuccess = { succeeded.set(true) }, onError = error::set)
        submitLocalProof(webView.get()!!, "one-time-proof")
        compose.waitUntil(5_000) { error.get() != null }
        assertEquals(message, error.get())
        assertEquals(1, calls.get())
        assertFalse(succeeded.get())
        compose.onNodeWithText("验证已关闭").assertExists()
    }

    private fun showLocalChallenge(
        webView: AtomicReference<WebView?>,
        verify: suspend (String, String) -> Unit,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
    ) {
        compose.activity.runOnUiThread {
            compose.activity.setContent {
                FeedTuneTheme {
                    var showing by remember { mutableStateOf(true) }
                    if (showing) XiaoyuzhouCaptchaDialog(verify = verify,
                        onSuccess = { onSuccess(); showing = false },
                        onError = { onError(it); showing = false }, onDismiss = { showing = false },
                        onWebViewCreated = webView::set,
                        captchaHtml = """<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
                            <p>本地安全验证测试，不连接短信接口</p><script>
                            window.__completeCaptcha=function(result){window.lastResult=result;};
                            window.FeedTuneCaptcha.postMessage(JSON.stringify({type:'ready'}));
                            </script>""".trimIndent())
                    else Text("验证已关闭")
                }
            }
        }
        compose.waitUntil(30_000) {
            webView.get() != null && compose.onAllNodesWithTag("captcha_loading").fetchSemanticsNodes().isEmpty()
        }
    }

    private fun submitLocalProof(webView: WebView, proof: String) {
        val submitted = CountDownLatch(1)
        val payload = JSONObject().put("type", "token").put("verifyParam", proof).put("scene", "h5").toString()
        compose.activity.runOnUiThread {
            webView.evaluateJavascript("window.FeedTuneCaptcha.postMessage(${JSONObject.quote(payload)})") {
                submitted.countDown()
            }
        }
        assertTrue("Local proof must reach the test bridge", submitted.await(5, TimeUnit.SECONDS))
    }

    @Test fun securityWidgetLoadsAndCanBeDismissedWithoutAnySmsRequest() {
        var error: String? = null
        val verifierCalled = AtomicBoolean(false)
        val accepted = AtomicBoolean(false)
        val verifierUnavailable = "测试验证服务未连接"
        val captchaWebView = AtomicReference<WebView?>(null)
        compose.activity.runOnUiThread {
            compose.activity.setContent {
                FeedTuneTheme {
                    var showing by remember { mutableStateOf(true) }
                    if (showing) XiaoyuzhouCaptchaDialog(verify = { _, _ ->
                        verifierCalled.set(true)
                        throw IllegalStateException(verifierUnavailable)
                    },
                        onSuccess = { accepted.set(true); showing = false }, onError = { error = it; showing = false }, onDismiss = { showing = false },
                        onWebViewCreated = captchaWebView::set)
                    else Text("验证已关闭")
                }
            }
        }
        compose.onNodeWithTag("xiaoyuzhou_captcha_web").assertIsDisplayed()
        compose.waitUntil(30_000) {
            error != null || compose.onAllNodesWithTag("captcha_loading").fetchSemanticsNodes().isEmpty()
        }
        assertNull(error)
        compose.onNodeWithTag("xiaoyuzhou_captcha_web").assertIsDisplayed()
        capture("xiaoyuzhou-captcha")
        assertFalse("Rendering the initial challenge must not submit a verification token", verifierCalled.get())
        // Tap the real WebView control without solving the challenge or connecting an SMS client.
        assertTrue("Captcha WebView must be present in the dialog", captchaWebView.get() != null)
        tapWebViewButton(captchaWebView.get()!!)
        android.os.SystemClock.sleep(3_000) // Allow the remote challenge to paint for visual inspection.
        assertFalse("An unconnected verifier must never accept a challenge", accepted.get())
        if (verifierCalled.get()) {
            // The provider may immediately return a failover token. Reject it locally:
            // the widget callback alone never proves a successful human verification.
            compose.waitUntil(5_000) { error != null }
            assertEquals(verifierUnavailable, error)
            println("CAPTCHA_OUTCOME=provider_callback_rejected_without_sms")
            capture("xiaoyuzhou-captcha-rejected")
        } else {
            assertNull(error)
            compose.onNodeWithTag("xiaoyuzhou_captcha_web").assertIsDisplayed()
            capture("xiaoyuzhou-captcha-challenge")
            compose.onNodeWithText("取消", substring = false).performClick()
            println("CAPTCHA_OUTCOME=challenge_displayed_without_solving")
        }
        compose.onNodeWithText("验证已关闭").assertExists()
    }

    private fun capture(name: String) {
        val image = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        java.io.File(compose.activity.getExternalFilesDir(null), "$name.png").outputStream().use {
            image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        image.recycle()
    }

    private fun tapWebViewButton(webView: WebView) {
        val result = AtomicReference<String?>(null)
        val evaluated = CountDownLatch(1)
        var location = IntArray(2)
        var density = 1f
        compose.activity.runOnUiThread {
            webView.getLocationOnScreen(location)
            density = webView.resources.displayMetrics.density
            webView.evaluateJavascript("""JSON.stringify((function(){var r=document.getElementById('start').getBoundingClientRect();return {x:r.left+r.width/2,y:r.top+r.height/2}})())""") {
                result.set(it)
                evaluated.countDown()
            }
        }
        assertTrue("Captcha start button bounds must be available", evaluated.await(5, TimeUnit.SECONDS))
        val bounds = JSONObject(JSONArray("[${result.get()}]").getString(0))
        val x = location[0] + bounds.getDouble("x") * density
        val y = location[1] + bounds.getDouble("y") * density
        val automation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation
        val downTime = android.os.SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat(), 0).apply {
            source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        }
        val up = MotionEvent.obtain(downTime, downTime + 80, MotionEvent.ACTION_UP, x.toFloat(), y.toFloat(), 0).apply {
            source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        }
        try {
            assertTrue("Captcha start tap must be injected", automation.injectInputEvent(down, true))
            assertTrue("Captcha start release must be injected", automation.injectInputEvent(up, true))
        } finally {
            down.recycle()
            up.recycle()
        }
    }

}
