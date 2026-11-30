package cc.feedtune.android.ui

import android.annotation.SuppressLint
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.RenderProcessGoneDetail
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import cc.feedtune.android.accounts.XiaoyuzhouAccountException
import cc.feedtune.android.accounts.XiaoyuzhouFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun XiaoyuzhouCaptchaDialog(
    verify: suspend (verifyParam: String, scene: String) -> Unit,
    onSuccess: () -> Unit,
    onError: (String) -> Unit,
    onDismiss: () -> Unit,
    onWebViewCreated: (WebView) -> Unit = {},
    captchaHtml: String = CAPTCHA_HTML,
) {
    val scope = rememberCoroutineScope()
    var webView by remember { mutableStateOf<WebView?>(null) }
    var verification by remember { mutableStateOf<Job?>(null) }
    var busy by remember { mutableStateOf(false) }
    var ready by remember { mutableStateOf(false) }
    var verificationError by remember { mutableStateOf<String?>(null) }
    val consumed = remember { AtomicBoolean(false) }
    val usedTokens = remember { HashSet<String>() }
    val currentVerify by rememberUpdatedState(verify)
    val currentSuccess by rememberUpdatedState(onSuccess)
    val currentError by rememberUpdatedState(onError)
    var renderFailed by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        onDispose {
            consumed.set(true); verification?.cancel()
            webView?.apply { stopLoading(); removeJavascriptInterface("FeedTuneCaptcha"); destroy() }
            webView = null
        }
    }
    FeedTuneAlertDialog(onDismissRequest = onDismiss, title = { Text("安全验证") },
        text = {
            Column {
                Text("验证通过后发送短信验证码。", style = MaterialTheme.typography.bodySmall)
                verificationError?.let { Text(it, color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("captcha_error")) }
                if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("captcha_loading"))
                AndroidView(factory = { context ->
                    WebView(context).apply {
                        webView = this
                        onWebViewCreated(this)
                        setBackgroundColor(android.graphics.Color.WHITE)
                        settings.apply {
                            javaScriptEnabled = true; domStorageEnabled = true
                            allowFileAccess = false; allowContentAccess = false
                            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            setSupportMultipleWindows(false)
                            javaScriptCanOpenWindowsAutomatically = false
                            cacheMode = WebSettings.LOAD_NO_CACHE
                        }
                        addJavascriptInterface(CaptchaBridge { raw ->
                            if (raw.length > 70000) return@CaptchaBridge
                            val payload = runCatching { JSONObject(raw) }.getOrNull() ?: return@CaptchaBridge
                            if (payload.optString("type") == "ready") {
                                scope.launch { ready = true }
                            } else if (payload.optString("type") == "error") {
                                scope.launch { currentError("安全验证组件加载失败，请检查网络后重试。") }
                            } else if (payload.optString("type") == "token") {
                                val token = payload.optString("verifyParam")
                                val scene = payload.optString("scene")
                                if (token.isBlank() || token.length > 65536 || scene !in setOf("h5", "web")) return@CaptchaBridge
                                val accepted = synchronized(usedTokens) {
                                    if (token in usedTokens || !consumed.compareAndSet(false, true)) false
                                    else usedTokens.add(token)
                                }
                                if (!accepted) return@CaptchaBridge
                                scope.launch {
                                    busy = true
                                    verificationError = null
                                    verification = launch {
                                        try {
                                            currentVerify(token, scene)
                                            completeCaptcha(webView, success = true)
                                            currentSuccess()
                                        } catch (cancelled: CancellationException) { throw cancelled }
                                        catch (exception: Exception) {
                                            val retryCaptcha = exception is XiaoyuzhouAccountException &&
                                                exception.kind == XiaoyuzhouFailure.CAPTCHA
                                            // A rejected SMS request does not itself mean the human challenge failed.
                                            completeCaptcha(webView, success = if (retryCaptcha) false else null)
                                            if (retryCaptcha) {
                                                verificationError = exception.message ?: "安全验证失败，请重新验证。"
                                                consumed.set(false)
                                            } else currentError(exception.message ?: "短信发送失败，请稍后重试。")
                                        } finally { busy = false }
                                    }
                                }
                            }
                        }, "FeedTuneCaptcha")
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                // The bridge belongs only to the bundled challenge page. Never navigate it to a third-party page.
                                return request.isForMainFrame || request.url.scheme != "https"
                            }
                            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                                if (request.isForMainFrame) scope.launch { currentError("安全验证页面加载失败，请检查网络后重试。") }
                            }
                            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                                if (!renderFailed) {
                                    renderFailed = true
                                    scope.launch { currentError("安全验证页面已停止，请重新打开验证。") }
                                }
                                return true
                            }
                        }
                        loadDataWithBaseURL("https://accounts.xiaoyuzhoufm.com/", captchaHtml, "text/html", "UTF-8", null)
                    }
                }, modifier = Modifier.fillMaxWidth().height(dialogScrollMaxHeight(400.dp)).testTag("xiaoyuzhou_captcha_web"))
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }, confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

private class CaptchaBridge(private val receive: (String) -> Unit) {
    @JavascriptInterface fun postMessage(value: String) { receive(value) }
}

private fun completeCaptcha(webView: WebView?, success: Boolean?) {
    val target = webView ?: return
    target.post {
        if (target.isAttachedToWindow) target.evaluateJavascript(
            "window.__completeCaptcha && window.__completeCaptcha($success)", null,
        )
    }
}

private val CAPTCHA_HTML = """
<!doctype html><html lang="zh-CN"><head>
<meta name="viewport" content="width=device-width,initial-scale=1">
<style>body{margin:0;padding:16px 0;background:white;color:#222;font-family:sans-serif}main{display:grid;gap:16px;justify-items:center}#captcha{width:100%;min-height:56px}#start{width:100%;min-height:48px;border:0;border-radius:12px;background:#1683ff;color:white;font-size:16px}.aliyun-captcha{margin:auto}</style>
<script>window.AliyunCaptchaConfig={region:'cn',prefix:'kn7vz1'};</script>
<script src="https://o.alicdn.com/captcha-frontend/aliyunCaptcha/AliyunCaptcha.js"></script>
</head><body><main><div id="captcha"></div><button id="start" type="button">开始验证</button></main>
<script>(function(){
 function send(payload){window.FeedTuneCaptcha.postMessage(JSON.stringify(payload));}
 if(typeof window.initAliyunCaptcha!=='function'){send({type:'error'});return;}
try{const isMobile=window.matchMedia('(max-width: 768px)').matches;window.initAliyunCaptcha({SceneId:isMobile?'kz7w3toc':'80c00qbb',mode:'embed',immediate:true,element:'#captcha',button:'#start',language:'cn',slideStyle:{width:Math.min(280,Math.max(200,document.documentElement.clientWidth-8)),height:48},
 captchaVerifyCallback:function(verifyParam){
  if(!verifyParam||!String(verifyParam).trim()){send({type:'error'});return Promise.resolve({captchaResult:false,bizResult:false});}
  return new Promise(function(resolve,reject){
   window.__completeCaptcha=function(success){window.__completeCaptcha=null;if(success===null){reject(new Error('SMS_REQUEST_FAILED'));return;}resolve({captchaResult:success,bizResult:true});};
   send({type:'token',verifyParam:String(verifyParam).trim(),scene:isMobile?'h5':'web'});
  });
 },onBizResultCallback:function(){},getInstance:function(){
   window.setTimeout(function(){window.requestAnimationFrame(function(){send({type:'ready'});});},600);
 }});}catch(error){send({type:'error'});}
})();</script></body></html>
""".trimIndent()
