package cc.feedtune.android.accounts

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

internal class XiaoyuzhouRateLimitException(val retryAfterSeconds: Long?) : IOException("小宇宙请求过于频繁，请稍后重试。")
internal class XiaoyuzhouContentFormatException : IOException("小宇宙返回的内容格式无效，请稍后重试。")
internal class XiaoyuzhouContentHttpException(val status: Int) : IOException("小宇宙内容请求失败（HTTP $status）。")

/** One budget for all content clients; no automatic transcript or catalogue request retries. */
internal class XiaoyuzhouContentBudget(private val minimumIntervalMs: Long = 1_000L) {
    private val mutex = Mutex()
    private var nextAt = 0L
    private var stoppedUntil = 0L

    suspend fun <T> send(block: suspend () -> T): T = mutex.withLock {
        val now = System.nanoTime() / 1_000_000
        if (now < stoppedUntil) throw XiaoyuzhouRateLimitException((stoppedUntil - now + 999) / 1000)
        val wait = nextAt - now
        if (wait > 0) delay(wait)
        currentCoroutineContext().ensureActive()
        nextAt = System.nanoTime() / 1_000_000 + minimumIntervalMs
        try { block() } catch (error: XiaoyuzhouRateLimitException) {
            stoppedUntil = System.nanoTime() / 1_000_000 + (error.retryAfterSeconds ?: 30).coerceIn(1, 86_400) * 1000
            throw error
        }
    }

    companion object { val shared = XiaoyuzhouContentBudget() }
}

internal class XiaoyuzhouContentApi(
    private val transport: AccountTransport,
    private val budget: XiaoyuzhouContentBudget,
) {
    private val protocol = XiaoyuzhouLoginClient(transport)

    suspend fun request(account: XiaoyuzhouAccount, path: String, body: JSONObject? = null): JSONObject = budget.send {
        if (account.accessToken.isBlank()) throw XiaoyuzhouAccountException(XiaoyuzhouFailure.LOGIN_REQUIRED, "请先登录小宇宙账号。")
        val request = protocol.appRequest(path, account).apply {
            body?.let { post(it.toString().toRequestBody("application/json;charset=utf-8".toMediaType())) }
        }.build()
        val response = transport.send(request)
        currentCoroutineContext().ensureActive()
        if (response.status == 429) throw XiaoyuzhouRateLimitException(retryAfter(response.headers["Retry-After"]))
        protocol.checkStatus(response, authorized = true)
        if (response.status !in 200..299) throw XiaoyuzhouContentHttpException(response.status)
        val json = response.json
        if (json.opt("success") == false || json.opt("error")?.let { it != JSONObject.NULL && it != false && it != "" } == true ||
            json.opt("code")?.let { it != JSONObject.NULL && it.toString() != "0" } == true) {
            throw XiaoyuzhouContentFormatException()
        }
        json
    }

    private fun retryAfter(raw: String?): Long? {
        raw?.trim()?.toLongOrNull()?.takeIf { it >= 0 }?.let { return it }
        return runCatching {
            val date = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
            ((date - System.currentTimeMillis() + 999) / 1000).coerceAtLeast(0)
        }.getOrNull()
    }
}
