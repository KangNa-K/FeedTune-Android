package cc.feedtune.android.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import cc.feedtune.android.FeedTuneApplication
import cc.feedtune.android.accounts.*
import cc.feedtune.android.core.PlaybackMode
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun BilibiliAccountSettings(store: PlatformAccountStore) {
    val accounts by store.state.collectAsStateWithLifecycle()
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var switching by rememberSaveable { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var qr by remember { mutableStateOf<Bitmap?>(null) }
    var status by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var confirmLogout by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val showQr = accounts.loaded && (accounts.bilibili == null || switching)

    LaunchedEffect(attempt, showQr, owner) {
        if (!showQr) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            qr = null; error = null; loading = true; status = "正在获取二维码…"
            try {
                val session = store.bilibiliClient.requestQrCode()
                val image = withContext(Dispatchers.Default) {
                    val matrix = QRCodeWriter().encode(session.url, BarcodeFormat.QR_CODE, 660, 660, mapOf(EncodeHintType.MARGIN to 4))
                    val pixels = IntArray(matrix.width * matrix.height) { i -> if (matrix[i % matrix.width, i / matrix.width]) 0xff000000.toInt() else 0xffffffff.toInt() }
                    Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
                }
                qr = image; loading = false; status = "等待扫码"
                val expiresAt = android.os.SystemClock.elapsedRealtime() + 180_000
                while (android.os.SystemClock.elapsedRealtime() < expiresAt) {
                    delay(2000)
                    when (val result = store.bilibiliClient.poll(session)) {
                        BilibiliQrResult.Waiting -> status = "等待扫码"
                        BilibiliQrResult.Scanned -> status = "已扫码，请在 Bilibili App 内确认登录"
                        BilibiliQrResult.Expired -> { status = "二维码已过期，请刷新"; return@repeatOnLifecycle }
                        is BilibiliQrResult.Authenticated -> {
                            currentCoroutineContext().ensureActive()
                            store.saveBilibili(result.account)
                            switching = false; qr = null; status = "登录成功"
                            return@repeatOnLifecycle
                        }
                    }
                }
                status = "二维码已过期，请刷新"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (exception: Exception) { error = exception.message ?: "B 站登录失败，请重试。"; status = "登录已暂停，请刷新二维码重试" }
            finally { loading = false }
        }
    }
    Column(Modifier.fillMaxWidth().widthIn(max = 620.dp).testTag("bilibili_account_settings"), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        accounts.storageError?.let { AccountError(it) }
        if (!accounts.loaded) CircularProgressIndicator()
        accounts.bilibili?.takeUnless { switching }?.let { account ->
            Text(account.name, style = MaterialTheme.typography.titleLarge)
            Text("UID ${account.mid}", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = { switching = true }, enabled = !saving) { Text("切换账号") }
            OutlinedButton(onClick = { confirmLogout = true }, enabled = !saving) { Text("退出登录") }
        }
        if (showQr) {
            if (loading) CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
            qr?.let { image ->
                Image(image.asImageBitmap(), contentDescription = "B 站登录二维码",
                    modifier = Modifier.sizeIn(maxWidth = 260.dp, maxHeight = 260.dp).aspectRatio(1f).align(Alignment.CenterHorizontally).testTag("bilibili_login_qr"))
                Text("使用 Bilibili App 扫描二维码", modifier = Modifier.align(Alignment.CenterHorizontally))
            }
            Text(status, Modifier.testTag("bilibili_login_status"), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = { attempt++ }, enabled = !loading, modifier = Modifier.testTag("bilibili_refresh_qr")) { Text("刷新二维码") }
            if (accounts.bilibili != null) TextButton(onClick = { switching = false; error = null }) { Text("取消切换") }
            Text("登录状态加密保存在本机。登录后请求 B 站频道和音源时会使用此账号，可访问内容取决于账号权限。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        error?.let { AccountError(it) }
    }
    if (confirmLogout) FeedTuneAlertDialog(onDismissRequest = { confirmLogout = false }, title = { Text("退出 B 站账号？") },
        text = { Text("已导入的频道、下载和播放进度会保留。") },
        confirmButton = { TextButton(onClick = {
            confirmLogout = false; saving = true
            scope.launch {
                try { store.logoutBilibili(); switching = false; error = null; attempt++ }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (exception: Exception) { error = exception.message }
                finally { saving = false }
            }
        }) { Text("退出登录") } }, dismissButton = { TextButton(onClick = { confirmLogout = false }) { Text("取消") } })
}

@Composable
internal fun XiaoyuzhouAccountSettings(app: FeedTuneApplication) {
    val store = app.accounts
    val accounts by store.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var showsLogin by rememberSaveable { mutableStateOf(false) }
    var confirmsLogout by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var syncJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth().widthIn(max = 620.dp).testTag("xiaoyuzhou_account_settings"), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        accounts.storageError?.let { AccountError(it) }
        if (!accounts.loaded) CircularProgressIndicator()
        else if (accounts.xiaoyuzhou == null) {
            Button(onClick = { showsLogin = true }, modifier = Modifier.testTag("xiaoyuzhou_login")) { Text("登录小宇宙账号") }
        } else {
            Text(accounts.xiaoyuzhou!!.nickname, style = MaterialTheme.typography.titleLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = { showsLogin = true }, enabled = !working) { Text("切换账号") }
                TextButton(onClick = { confirmsLogout = true }, enabled = !working) { Text("退出登录") }
            }
            Button(onClick = {
                working = true; error = null; status = "正在读取订阅…"
                syncJob = scope.launch {
                    try {
                        val subscriptions = store.subscriptions()
                        var added = 0; var existing = 0; var failed = 0
                        for ((index, show) in subscriptions.withIndex()) {
                            currentCoroutineContext().ensureActive()
                            status = "正在同步 ${index + 1}/${subscriptions.size}：${show.title}"
                            try {
                                val imported = app.repository.importFeed("https://www.xiaoyuzhoufm.com/podcast/${show.id}", PlaybackMode.PODCAST)
                                if (imported.alreadyExists) existing++ else added++
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { failed++ }
                        }
                        status = "同步完成：新增 $added 个，已有 $existing 个，失败 $failed 个频道。"
                    } catch (_: CancellationException) { status = "同步已取消，已完成的频道会保留。" }
                    catch (exception: Exception) { error = exception.message ?: "同步失败，请重试。" }
                    finally { working = false; syncJob = null }
                }
            }, enabled = !working, modifier = Modifier.testTag("xiaoyuzhou_sync")) { Text("同步小宇宙订阅") }
            if (working) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton(onClick = { syncJob?.cancel() }) { Text("取消同步") }
            }
            Text("订阅会加入播客资料库；同一小宇宙节目链接不会重复导入。当前通过公开目录导入可播放单集。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text("使用手机号与短信验证码登录，登录状态加密保存在本机。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        status?.let { Text(it) }
        error?.let { AccountError(it) }
    }
    if (showsLogin) XiaoyuzhouLoginDialog(store) { showsLogin = false }
    if (confirmsLogout) FeedTuneAlertDialog(onDismissRequest = { confirmsLogout = false }, title = { Text("退出小宇宙账号？") },
        text = { Text("已同步的频道、下载和播放进度会保留。") },
        confirmButton = { TextButton(onClick = {
            confirmsLogout = false
            scope.launch {
                try { store.logoutXiaoyuzhou(); status = null; error = null }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (exception: Exception) { error = exception.message }
            }
        }) { Text("退出登录") } }, dismissButton = { TextButton(onClick = { confirmsLogout = false }) { Text("取消") } })
}

@Composable
private fun XiaoyuzhouLoginDialog(store: PlatformAccountStore, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    // Phone, OTP and challenge results deliberately do not enter saved-instance state.
    var area by remember { mutableStateOf("+86") }
    var phone by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var sentDestination by remember { mutableStateOf<String?>(null) }
    var sendUntil by remember { mutableLongStateOf(0L) }
    var remaining by remember { mutableIntStateOf(0) }
    var submitting by remember { mutableStateOf(false) }
    var agreed by remember { mutableStateOf(false) }
    var captcha by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loginJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val uriHandler = LocalUriHandler.current
    val destination = "${area.trim()}:$phone"
    LaunchedEffect(destination) { code = ""; sentDestination = null; status = null }
    LaunchedEffect(sendUntil) {
        while (true) {
            remaining = ((sendUntil - android.os.SystemClock.elapsedRealtime() + 999) / 1000).toInt().coerceAtLeast(0)
            if (remaining == 0) break
            delay(250)
        }
    }
    FeedTuneAlertDialog(onDismissRequest = { loginJob?.cancel(); onDismiss() }, title = { Text("登录小宇宙") },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = dialogScrollMaxHeight(460.dp)).verticalScroll(rememberScrollState()).testTag("xiaoyuzhou_login_form"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(area, { area = it.filter { char -> char in '0'..'9' || char == '+' }.take(5) }, label = { Text("国家或地区代码") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone), singleLine = true, enabled = !submitting && !captcha,
                    modifier = Modifier.fillMaxWidth().testTag("xiaoyuzhou_area_code"))
                OutlinedTextField(phone, { phone = it.filter { char -> char in '0'..'9' }.take(15) }, label = { Text("手机号") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone), singleLine = true, enabled = !submitting && !captcha,
                    modifier = Modifier.fillMaxWidth().testTag("xiaoyuzhou_phone"))
                OutlinedTextField(code, { code = it.filter { char -> char in '0'..'9' }.take(10) }, label = { Text("短信验证码") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), singleLine = true, enabled = !submitting,
                    modifier = Modifier.fillMaxWidth().testTag("xiaoyuzhou_code"))
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().testTag("xiaoyuzhou_agreement")) {
                    Checkbox(checked = agreed, onCheckedChange = { agreed = it }, enabled = !submitting && !captcha,
                        modifier = Modifier.testTag("xiaoyuzhou_agreement_checkbox"))
                    Text("我已阅读并同意", modifier = Modifier.clickable(enabled = !submitting && !captcha) { agreed = !agreed })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                    TextButton(onClick = { uriHandler.openUri("https://post.xiaoyuzhoufm.com/podcast-agreement/") },
                        enabled = !submitting && !captcha, modifier = Modifier.testTag("xiaoyuzhou_user_agreement")) {
                        Text("《用户协议》")
                    }
                    TextButton(onClick = { uriHandler.openUri("https://post.xiaoyuzhoufm.com/podcast-privacy/") },
                        enabled = !submitting && !captcha, modifier = Modifier.testTag("xiaoyuzhou_privacy_policy")) {
                        Text("《隐私政策》")
                    }
                }
                OutlinedButton(onClick = {
                    try {
                        store.xiaoyuzhouClient.validatePhone(area.trim(), phone)
                        error = null; status = null; code = ""; sentDestination = null; captcha = true
                    }
                    catch (exception: Exception) { error = exception.message }
                }, enabled = agreed && !submitting && !captcha && remaining == 0 && phone.length >= 6, modifier = Modifier.testTag("xiaoyuzhou_send_code")) {
                    Text(if (remaining > 0) "重新获取（${remaining}s）" else "获取验证码")
                }
                if (submitting) LinearProgressIndicator(Modifier.fillMaxWidth())
                status?.let { Text(it) }
                error?.let { AccountError(it) }
            }
        },
        confirmButton = { TextButton(onClick = {
            submitting = true; error = null
            loginJob = scope.launch {
                try {
                    store.awaitLoaded()
                    val account = store.xiaoyuzhouClient.login(area.trim(), phone, code, store.state.value.deviceId)
                    currentCoroutineContext().ensureActive()
                    store.saveXiaoyuzhou(account)
                    onDismiss()
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (exception: Exception) { error = exception.message ?: "登录失败，请重试。" }
                finally { submitting = false }
            }
        }, enabled = agreed && !submitting && !captcha && sentDestination == destination && code.length >= 4, modifier = Modifier.testTag("xiaoyuzhou_submit")) { Text("登录") } },
        dismissButton = { TextButton(onClick = { loginJob?.cancel(); onDismiss() }) { Text("取消") } })
    if (captcha) XiaoyuzhouCaptchaDialog(
        verify = { token, scene ->
            try { store.xiaoyuzhouClient.sendCode(area.trim(), phone, token, scene, isAgreed = agreed) }
            catch (exception: XiaoyuzhouAccountException) {
                if (exception.kind == XiaoyuzhouFailure.RATE_LIMITED) {
                    sendUntil = android.os.SystemClock.elapsedRealtime() + (exception.retryAfterSeconds ?: 60) * 1_000L
                }
                throw exception
            }
            sentDestination = destination; code = ""; sendUntil = android.os.SystemClock.elapsedRealtime() + 60_000
            status = "验证码已发送，请注意查收短信。"
        },
        onSuccess = { captcha = false },
        onError = { error = it; captcha = false },
        onDismiss = { captcha = false },
    )
}

@Composable
private fun AccountError(message: String) { Text(message, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("account_error")) }
