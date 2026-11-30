package cc.feedtune.android.updates

import android.content.Context
import cc.feedtune.android.BuildConfig
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class UpdateControllerTest {
    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var client: UpdateClient
    private lateinit var scope: CoroutineScope
    private lateinit var controller: UpdateController
    private val requestedSources = CopyOnWriteArrayList<String>()
    private val next get() = UpdateManifest(BuildConfig.VERSION_CODE + 1L, "0.3.0", server.url("/update.apk").toString(), "ab".repeat(32), 1234)
    @Before fun prepare() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("app_updates", Context.MODE_PRIVATE).edit().clear().commit()
        val cert = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        val host = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        server = MockWebServer().apply { useHttps(host.sslSocketFactory(), false); start() }
        client = UpdateClient(context, OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
            .addInterceptor { chain ->
                val request = chain.request()
                requestedSources += request.url.toString()
                chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
            }.build())
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        controller = UpdateController(context, scope, client)
    }
    @After fun clean() { scope.cancel(); server.shutdown() }
    private suspend fun checked(manifest: UpdateManifest = next) {
        server.enqueue(MockResponse().setBody(manifest.toJson()))
        controller.check()
        withTimeout(5000) { controller.state.first { !it.checking } }
    }
    @Test fun checksPublicGitHubRepositoryWithoutConfiguration() = runBlocking {
        checked()
        assertEquals(listOf("https://raw.githubusercontent.com/KangNa-K/FeedTune-Android-updates/main/update/version.json"), requestedSources)
        assertEquals(next, controller.state.value.manifest)
    }
    @Test fun legacyEmptyAndCustomSourcesAreRetiredBeforeRestoringCandidates() = runBlocking {
        val prefs = context.getSharedPreferences("app_updates", Context.MODE_PRIVATE)
        listOf("", "https://old.example.com/update.json").forEach { legacy ->
            prefs.edit().putString("source", legacy).putString("manifest", next.toJson())
                .putLong("last_checked", System.currentTimeMillis()).putLong("last_attempt", System.currentTimeMillis())
                .putLong("dismissed_version", next.versionCode).putBoolean("auto_check", false).commit()
            controller = UpdateController(context, scope, client)
            assertFalse(prefs.contains("source"))
            assertNull(controller.state.value.manifest)
            assertEquals(0L, controller.state.value.lastChecked)
            assertFalse(prefs.contains("last_attempt"))
            assertFalse(prefs.contains("dismissed_version"))
            assertFalse(controller.state.value.autoCheck)
            checked()
            assertTrue(controller.state.value.dialogVisible)
        }
        assertEquals(List(2) { BuildConfig.UPDATE_MANIFEST_URL }, requestedSources)
    }
    @Test fun retiringAnOverrideAlreadyPointingToGitHubKeepsItsUpdateState() {
        val prefs = context.getSharedPreferences("app_updates", Context.MODE_PRIVATE)
        prefs.edit().putString("source", BuildConfig.UPDATE_MANIFEST_URL).putString("manifest", next.toJson())
            .putLong("last_checked", 1234L).putLong("dismissed_version", next.versionCode).commit()
        val restored = UpdateController(context, scope, client)
        assertFalse(prefs.contains("source"))
        assertEquals(next, restored.state.value.manifest)
        assertEquals(1234L, restored.state.value.lastChecked)
        assertEquals(next.versionCode, prefs.getLong("dismissed_version", 0))
        assertEquals(0, server.requestCount)
    }
    @Test fun newVersionPersistsAndManualCheckOverridesDismissal() = runBlocking {
        checked()
        assertTrue(controller.state.value.dialogVisible)
        assertEquals(next, controller.state.value.manifest)
        controller.dismiss()
        controller.onForeground()
        assertEquals(1, server.requestCount)
        assertFalse(controller.state.value.dialogVisible)
        val restored = UpdateController(context, scope, client)
        assertEquals(next, restored.state.value.manifest)
        assertFalse(restored.state.value.dialogVisible)
        checked()
        assertTrue(controller.state.value.dialogVisible)
    }
    @Test fun equalAndOlderCodesAreLatestRegardlessOfDisplayVersion() = runBlocking {
        listOf(BuildConfig.VERSION_CODE.toLong(), BuildConfig.VERSION_CODE - 1L).forEach { code ->
            checked(next.copy(versionCode = code, versionName = "99.0"))
            assertNull(controller.state.value.manifest)
            assertEquals("已是最新版本", controller.state.value.message)
        }
    }
    @Test fun unsupportedSystemIsExplainedAndNeverOffersDownload() = runBlocking {
        checked(next.copy(minSdk = 36))
        assertNull(controller.state.value.manifest)
        assertFalse(controller.state.value.dialogVisible)
        assertTrue(controller.state.value.message!!.contains("36"))
    }
    @Test fun networkFailurePreservesExistingUpdateAndAllowsManualRetry() = runBlocking {
        checked()
        server.enqueue(MockResponse().setResponseCode(503))
        controller.check()
        withTimeout(5000) { controller.state.first { !it.checking } }
        assertEquals(next, controller.state.value.manifest)
        assertTrue(controller.state.value.message!!.contains("503"))
        checked()
        assertNull(controller.state.value.message)
    }
    @Test fun disablingAutomaticChecksPersistsAndManualChecksRemainAvailable() = runBlocking {
        checked()
        controller.setAutoCheck(false)
        controller.onForeground()
        assertEquals(1, server.requestCount)
        controller = UpdateController(context, scope, client)
        assertFalse(controller.state.value.autoCheck)
        assertEquals(next, controller.state.value.manifest)
        checked()
        assertEquals(2, server.requestCount)
    }
}
