package cc.feedtune.android.accounts

import kotlinx.coroutines.*
import okhttp3.Headers
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AccountContentStoreTest {
    private val eid = "0123456789abcdef01234567"
    private class MemoryStorage : AccountStorage {
        private var text: String? = null
        override fun read() = text
        override fun write(value: String) { text = value }
    }

    @Test fun repositoryFacingTranscriptUsesSharedRefreshAndPersistsRotatedToken() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var refreshes = 0
            val transport = AccountTransport { request ->
                when {
                    request.url.encodedPath == "/app_auth_tokens.refresh" -> {
                        refreshes++
                        AccountResponse(200, Headers.headersOf("x-jike-access-token", "new"), JSONObject())
                    }
                    request.header("x-jike-access-token") == "old" -> AccountResponse(401, Headers.headersOf(), JSONObject())
                    else -> AccountResponse(200, Headers.headersOf(), JSONObject("""{"data":{"eid":"$eid"}}"""))
                }
            }
            val store = PlatformAccountStore(MemoryStorage(), scope, xiaoyuzhouClient = XiaoyuzhouLoginClient(transport),
                transcriptClient = AccountTranscriptClient(transport, budget = XiaoyuzhouContentBudget(0)))
            store.saveXiaoyuzhou(XiaoyuzhouAccount("old", "refresh", "device"))
            assertEquals(AccountContentOutcome.Absent, store.transcript(XiaoyuzhouTranscriptSource("xiaoyuzhou:$eid", "")))
            assertEquals(1, refreshes)
            assertEquals("new", store.state.value.xiaoyuzhou!!.accessToken)
            assertEquals("refresh", store.state.value.xiaoyuzhou!!.refreshToken)
        } finally { scope.cancel() }
    }

    @Test fun logoutDuringContentLookupRejectsLateDataAndCannotRestoreTheAccount() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val started = CompletableDeferred<Unit>()
            val proceed = CompletableDeferred<Unit>()
            val transport = AccountTransport {
                started.complete(Unit); proceed.await()
                AccountResponse(200, Headers.headersOf(), JSONObject("""{"data":{"eid":"$eid"}}"""))
            }
            val store = PlatformAccountStore(MemoryStorage(), scope,
                transcriptClient = AccountTranscriptClient(transport, budget = XiaoyuzhouContentBudget(0)))
            store.saveXiaoyuzhou(XiaoyuzhouAccount("old", "refresh", "device"))
            val request = async { store.transcript(XiaoyuzhouTranscriptSource("xiaoyuzhou:$eid", "")) }
            withTimeout(5000) { started.await() }
            store.logoutXiaoyuzhou(); proceed.complete(Unit)
            try { request.await(); fail("Stale account result must be cancelled") } catch (_: CancellationException) { }
            assertNull(store.state.value.xiaoyuzhou)
        } finally { scope.cancel() }
    }

    @Test fun audioLookupRefreshesExpiredPrivateGrantWithTheSameSessionGeneration() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var refreshes = 0
            val detailTokens = mutableListOf<String>()
            val grantTokens = mutableListOf<String>()
            val full = "https://pmedia.xyzcdn.net/show/full.m4a?auth_key=fixture-new"
            val transport = AccountTransport { request ->
                val token = request.header("x-jike-access-token").orEmpty()
                when (request.url.encodedPath) {
                    "/app_auth_tokens.refresh" -> {
                        refreshes++
                        AccountResponse(200, Headers.headersOf("x-jike-access-token", "new"), JSONObject())
                    }
                    "/v1/episode/get" -> {
                        detailTokens += token
                        AccountResponse(200, Headers.headersOf(), JSONObject("""{"data":{"eid":"$eid","status":"NORMAL","payType":"PAY_EPISODE","isPrivateMedia":true,"media":{"source":{"mode":"PRIVATE","key":"show/full.m4a"}}}}"""))
                    }
                    "/v1/private-media/get" -> {
                        grantTokens += token
                        if (token == "old") AccountResponse(401, Headers.headersOf(), JSONObject())
                        else AccountResponse(200, Headers.headersOf(), JSONObject("""{"data":{"key":"show/full.m4a","ttl":14400,"url":"$full"}}"""))
                    }
                    else -> error("Unexpected request")
                }
            }
            val storage = MemoryStorage()
            val store = PlatformAccountStore(storage, scope, xiaoyuzhouClient = XiaoyuzhouLoginClient(transport),
                audioClient = XiaoyuzhouAudioClient(transport, XiaoyuzhouContentBudget(0)))
            store.saveXiaoyuzhou(XiaoyuzhouAccount("old", "refresh", "device"))
            assertEquals(AccountContentOutcome.Available(full), store.resolveAudio(eid))
            assertEquals(1, refreshes)
            assertEquals(listOf("old", "new"), detailTokens)
            assertEquals(listOf("old", "new"), grantTokens)
            assertEquals("new", store.state.value.xiaoyuzhou!!.accessToken)
            assertEquals("refresh", store.state.value.xiaoyuzhou!!.refreshToken)
            assertFalse(storage.read().orEmpty().contains("auth_key"))
        } finally { scope.cancel() }
    }

    @Test fun audioResultFromLoggedOutOrReplacedAccountIsCancelled() = runBlocking {
        for (replaceAccount in listOf(false, true)) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val started = CompletableDeferred<Unit>()
                val proceed = CompletableDeferred<Unit>()
                val transport = AccountTransport { request ->
                    if (request.url.encodedPath == "/v1/episode/get")
                        AccountResponse(200, Headers.headersOf(), JSONObject("""{"data":{"eid":"$eid","payType":"PAY_EPISODE","isPrivateMedia":true}}"""))
                    else {
                        started.complete(Unit); proceed.await()
                        AccountResponse(200, Headers.headersOf(), JSONObject("""{"data":{"key":"show/full.m4a","ttl":14400,"url":"https://pmedia.xyzcdn.net/full?auth_key=old-account"}}"""))
                    }
                }
                val store = PlatformAccountStore(MemoryStorage(), scope,
                    audioClient = XiaoyuzhouAudioClient(transport, XiaoyuzhouContentBudget(0)))
                store.saveXiaoyuzhou(XiaoyuzhouAccount("old", "refresh", "device"))
                val lookup = async { store.resolveAudio(eid) }
                withTimeout(5000) { started.await() }
                if (replaceAccount) store.saveXiaoyuzhou(XiaoyuzhouAccount("other", "other-refresh", "device"))
                else store.logoutXiaoyuzhou()
                proceed.complete(Unit)
                try { lookup.await(); fail("Old account grant must not reach playback") }
                catch (_: CancellationException) { }
                assertEquals(if (replaceAccount) "other" else null, store.state.value.xiaoyuzhou?.accessToken)
            } finally { scope.cancel() }
        }
    }

    @Test fun audioLookupWithoutLoginOrAfterFailedRefreshReturnsLoginRequired() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var requests = 0
            val transport = AccountTransport { requests++; AccountResponse(401, Headers.headersOf(), JSONObject()) }
            val store = PlatformAccountStore(MemoryStorage(), scope, xiaoyuzhouClient = XiaoyuzhouLoginClient(transport),
                audioClient = XiaoyuzhouAudioClient(transport, XiaoyuzhouContentBudget(0)))
            assertEquals(AccountContentOutcome.UnrecognizedSource, store.resolveAudio("invalid"))
            assertEquals(AccountContentOutcome.LoginRequired, store.resolveAudio(eid))
            assertEquals(0, requests)
            store.saveXiaoyuzhou(XiaoyuzhouAccount("old", "refresh", "device"))
            assertEquals(AccountContentOutcome.LoginRequired, store.resolveAudio(eid))
            assertEquals(2, requests) // Detail and one refresh; no private-media retry.
        } finally { scope.cancel() }
    }
}
