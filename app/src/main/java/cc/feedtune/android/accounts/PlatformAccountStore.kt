package cc.feedtune.android.accounts

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

internal class PlatformAccountStore(
    private val storage: AccountStorage,
    scope: CoroutineScope,
    val bilibiliClient: BilibiliLoginClient = BilibiliLoginClient(),
    val xiaoyuzhouClient: XiaoyuzhouLoginClient = XiaoyuzhouLoginClient(),
    val transcriptClient: AccountTranscriptClient = AccountTranscriptClient(xiaoyuzhouClient.transport),
    val catalogueClient: XiaoyuzhouCatalogueClient = XiaoyuzhouCatalogueClient(xiaoyuzhouClient.transport),
    val audioClient: XiaoyuzhouAudioClient = XiaoyuzhouAudioClient(xiaoyuzhouClient.transport),
) {
    private val mutableState = MutableStateFlow(PlatformAccounts())
    val state = mutableState.asStateFlow()
    private val mutation = Mutex()
    private val refreshLock = Mutex()
    @Volatile private var xiaoyuzhouGeneration = 0L
    private val loaded = scope.async(Dispatchers.IO) {
        mutableState.value = try {
            storage.read()?.let(AccountCodec::decode) ?: mutableState.value.copy(loaded = true).also { storage.write(AccountCodec.encode(it)) }
        }
        catch (_: Exception) { mutableState.value.copy(loaded = true, storageError = "无法读取本机登录状态，请重新登录。") }
    }

    fun bilibiliCookie(): String? = state.value.bilibili?.cookies?.let(BilibiliCookiePolicy::header)
    suspend fun awaitLoaded() { loaded.await() }

    suspend fun saveBilibili(account: BilibiliAccount) { update { it.copy(bilibili = account) } }
    suspend fun logoutBilibili() { update { it.copy(bilibili = null) } }
    suspend fun saveXiaoyuzhou(account: XiaoyuzhouAccount) {
        update(changeSession = true) { it.copy(xiaoyuzhou = account, deviceId = account.deviceId) }
    }
    suspend fun logoutXiaoyuzhou() { update(changeSession = true) { it.copy(xiaoyuzhou = null) } }

    suspend fun subscriptions(): List<XiaoyuzhouSubscription> = withXiaoyuzhouAccount { xiaoyuzhouClient.subscriptions(it) }

    suspend fun transcript(source: XiaoyuzhouTranscriptSource): AccountTranscriptOutcome {
        if (XiaoyuzhouIdentity.episode(source.identity, source.audioUrl, source.feedUrl, source.transcriptUrl) == null)
            return AccountContentOutcome.UnrecognizedSource
        return content { transcriptClient.fetch(it, source) }
    }

    suspend fun catalogue(podcastId: String): AccountContentOutcome<XiaoyuzhouCatalogue> =
        content { catalogueClient.fetch(it, podcastId) }

    /** Fresh account grant for xiaoyuzhou-paid://episode/<eid>; never cache its signed result. */
    suspend fun resolveAudio(episodeId: String): AccountContentOutcome<String> {
        if (!XiaoyuzhouIdentity.isId(episodeId)) return AccountContentOutcome.UnrecognizedSource
        return content { audioClient.resolve(it, episodeId) }
    }

    private suspend fun <T> content(action: suspend (XiaoyuzhouAccount) -> AccountContentOutcome<T>): AccountContentOutcome<T> {
        awaitLoaded()
        if (state.value.xiaoyuzhou == null) return AccountContentOutcome.LoginRequired
        return try {
            withXiaoyuzhouAccount { account ->
                action(account).also {
                    if (it == AccountContentOutcome.LoginRequired) throw XiaoyuzhouAccountException(
                        XiaoyuzhouFailure.LOGIN_REQUIRED, "小宇宙登录已失效，请重新登录。")
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (error: IOException) { accountContentOutcome { throw error } }
    }

    private suspend fun <T> withXiaoyuzhouAccount(action: suspend (XiaoyuzhouAccount) -> T): T {
        awaitLoaded()
        val generation = xiaoyuzhouGeneration
        val account = state.value.xiaoyuzhou ?: throw IOException("请先登录小宇宙账号。")
        val result = try { action(account) }
        catch (error: XiaoyuzhouAccountException) {
            if (error.kind != XiaoyuzhouFailure.LOGIN_REQUIRED) throw error
            val refreshed = refreshLock.withLock {
                checkSession(generation)
                val current = state.value.xiaoyuzhou ?: throw IOException("请先登录小宇宙账号。")
                if (current.accessToken != account.accessToken) current else {
                    val next = xiaoyuzhouClient.refresh(current)
                    update { checkSession(generation); it.copy(xiaoyuzhou = next) }
                    next
                }
            }
            action(refreshed)
        }
        currentCoroutineContext().ensureActive()
        checkSession(generation)
        return result
    }

    private fun checkSession(generation: Long) {
        if (generation != xiaoyuzhouGeneration) throw kotlinx.coroutines.CancellationException("账号已切换")
    }
    private suspend fun update(changeSession: Boolean = false, transform: (PlatformAccounts) -> PlatformAccounts) {
        awaitLoaded()
        withContext(Dispatchers.IO) {
            mutation.withLock {
                currentCoroutineContext().ensureActive()
                val next = transform(mutableState.value).copy(storageError = null)
                try { storage.write(AccountCodec.encode(next)) }
                catch (_: Exception) { throw IOException("无法安全保存登录状态，请重试。") }
                if (changeSession) xiaoyuzhouGeneration++
                mutableState.value = next
            }
        }
    }
}
