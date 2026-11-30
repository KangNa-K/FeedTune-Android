package cc.feedtune.android.accounts

import kotlinx.coroutines.*
import okhttp3.Headers
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class PlatformAccountStoreTest {
    private class MemoryStorage : AccountStorage {
        var value: String? = null
        var fail = false
        override fun read() = value
        override fun write(value: String) { if (fail) throw IOException("disk"); this.value = value }
    }

    @Test fun accountsAndDeviceIdentitySurviveReloadAndLogoutIsIndependent() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val storage = MemoryStorage()
            val first = PlatformAccountStore(storage, scope)
            first.awaitLoaded()
            val device = first.state.value.deviceId
            first.saveBilibili(BilibiliAccount(1, "B站", null, mapOf("SESSDATA" to "secret", "DedeUserID" to "1")))
            first.saveXiaoyuzhou(XiaoyuzhouAccount("access", "refresh", device))
            val restored = PlatformAccountStore(storage, scope)
            restored.awaitLoaded()
            assertEquals(device, restored.state.value.deviceId)
            assertEquals(first.state.value, restored.state.value)
            restored.logoutBilibili()
            assertNull(restored.bilibiliCookie())
            assertNotNull(restored.state.value.xiaoyuzhou)
            restored.logoutXiaoyuzhou()
            val loggedOut = PlatformAccountStore(storage, scope)
            loggedOut.awaitLoaded()
            assertNull(loggedOut.state.value.bilibili)
            assertNull(loggedOut.state.value.xiaoyuzhou)
            assertEquals(device, loggedOut.state.value.deviceId)
        } finally { scope.cancel() }
    }

    @Test fun failedStorageWriteDoesNotPretendLogoutSucceeded() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val storage = MemoryStorage()
            val store = PlatformAccountStore(storage, scope)
            store.saveBilibili(BilibiliAccount(1, "test", null, mapOf("SESSDATA" to "secret")))
            storage.fail = true
            try { store.logoutBilibili(); fail("Expected failure") } catch (_: IOException) { }
            assertNotNull(store.state.value.bilibili)
        } finally { scope.cancel() }
    }

    @Test fun concurrentExpiredRequestsShareOneRefreshAndKeepTheRefreshToken() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val refreshStarted = CompletableDeferred<Unit>()
            val continueRefresh = CompletableDeferred<Unit>()
            var refreshes = 0
            val client = XiaoyuzhouLoginClient { request ->
                if (request.url.encodedPath == "/app_auth_tokens.refresh") {
                    refreshes++; refreshStarted.complete(Unit); continueRefresh.await()
                    AccountResponse(200, Headers.headersOf("x-jike-access-token", "new"), JSONObject())
                } else if (request.header("x-jike-access-token") == "old") AccountResponse(401, Headers.headersOf(), JSONObject())
                else AccountResponse(200, Headers.headersOf(), JSONObject("""{"data":[]}"""))
            }
            val store = PlatformAccountStore(MemoryStorage(), scope, xiaoyuzhouClient = client)
            store.saveXiaoyuzhou(XiaoyuzhouAccount("old", "refresh", "device"))
            val first = async { store.subscriptions() }
            withTimeout(5000) { refreshStarted.await() }
            val second = async { store.subscriptions() }
            yield(); continueRefresh.complete(Unit)
            assertTrue(first.await().isEmpty()); assertTrue(second.await().isEmpty())
            assertEquals(1, refreshes)
            assertEquals("refresh", store.state.value.xiaoyuzhou!!.refreshToken)
        } finally { scope.cancel() }
    }

    @Test fun logoutWhileRefreshIsInFlightCannotResurrectTheOldAccount() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val refreshStarted = CompletableDeferred<Unit>()
            val continueRefresh = CompletableDeferred<Unit>()
            val client = XiaoyuzhouLoginClient { request ->
                if (request.url.encodedPath == "/app_auth_tokens.refresh") {
                    refreshStarted.complete(Unit); continueRefresh.await()
                    AccountResponse(200, Headers.headersOf("x-jike-access-token", "new"), JSONObject())
                } else AccountResponse(401, Headers.headersOf(), JSONObject())
            }
            val store = PlatformAccountStore(MemoryStorage(), scope, xiaoyuzhouClient = client)
            store.saveXiaoyuzhou(XiaoyuzhouAccount("old", "refresh", "device"))
            val pending = async { store.subscriptions() }
            withTimeout(5000) { refreshStarted.await() }
            store.logoutXiaoyuzhou()
            continueRefresh.complete(Unit)
            try { pending.await(); fail("Old request must be cancelled") } catch (_: CancellationException) { }
            assertNull(store.state.value.xiaoyuzhou)
        } finally { scope.cancel() }
    }
}
