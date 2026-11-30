package cc.feedtune.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import cc.feedtune.android.settings.AppSettings
import cc.feedtune.android.settings.SeedSource
import cc.feedtune.android.settings.ThemeMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Record every committed composition, including the first one before a producer can run. */
@RunWith(AndroidJUnit4::class)
class CoverThemeTransitionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val files = mutableListOf<File>()
    private val originalSeed = PlayerCoverTheme.seed
    private val samples = CopyOnWriteArrayList<Sample>()

    @After fun cleanUp() {
        compose.runOnIdle { PlayerCoverTheme.publish(originalSeed) }
        files.forEach(File::delete)
    }

    @Test fun cachedPlayerRemountsKeepTheCoverAndApplicationColorsFromTheirFirstComposition() {
        val fixture = fixture(Color(0xFF2060D0))
        var route by mutableStateOf(0)
        var overlay by mutableStateOf(false)
        compose.setContent {
            AppTheme {
                key(route) { Probe("mini:$route", fixture.url, publish = !overlay) }
                if (overlay) Probe("full", fixture.url)
            }
        }
        awaitSeed(fixture.seed)
        for (next in 1..4) {
            compose.runOnIdle { samples.clear(); overlay = true }
            compose.waitForIdle()
            assertStable(fixture.seed)
            compose.runOnIdle { samples.clear(); overlay = false; route = next }
            compose.waitForIdle()
            assertStable(fixture.seed)
        }
    }

    @Test fun cachedArtworkChangesNeverRenderThePreviousOrDefaultPalette() {
        val blue = fixture(Color(0xFF2060D0))
        val green = fixture(Color(0xFF168458))
        var stage by mutableStateOf(0)
        var url by mutableStateOf(blue.url)
        compose.setContent {
            AppTheme {
                if (stage == 0) {
                    Probe("warm-blue", blue.url, publish = false)
                    Probe("warm-green", green.url, publish = false)
                } else Probe("player", url)
            }
        }
        compose.waitUntil(15_000) {
            samples.any { it.consumer == "warm-blue" && it.cover == blue.seed } &&
                samples.any { it.consumer == "warm-green" && it.cover == green.seed }
        }
        compose.runOnIdle { samples.clear(); stage = 1 }
        awaitSeed(blue.seed)
        compose.runOnIdle { samples.clear(); url = green.url }
        compose.waitForIdle()
        assertTrue(samples.isNotEmpty())
        assertTrue("Cached artwork must be correct in the first composition: $samples", samples.all { it.cover == green.seed })
        assertTrue("Cached artwork must publish only its resolved color: $samples", samples.all { it.global == green.seed })
    }

    @Test fun loadingNewArtworkKeepsThePreviousPaletteIncludingNewPlayerConsumers() {
        val blue = fixture(Color(0xFF2060D0))
        val green = fixture(Color(0xFF168458))
        GateServer(green.file.readBytes()).use { server ->
            var url by mutableStateOf(blue.url)
            var overlay by mutableStateOf(false)
            compose.setContent {
                AppTheme {
                    Probe("mini", url, publish = !overlay)
                    if (overlay) Probe("full", url)
                }
            }
            awaitSeed(blue.seed)
            compose.runOnIdle { samples.clear(); url = server.url }
            compose.waitUntil(10_000) { server.requested.count == 0L }
            compose.runOnIdle { overlay = true }
            compose.waitForIdle()
            assertStable(blue.seed)
            server.release.countDown()
            awaitSeed(green.seed)
            assertTrue("A placeholder must never become the application seed: $samples",
                samples.all { it.global == blue.seed || it.global == green.seed })
            compose.runOnIdle { samples.clear() }
            compose.waitForIdle()
            compose.runOnIdle { overlay = false }
            compose.waitForIdle()
            assertStable(green.seed)
        }
    }

    @Test fun browsingAnotherCoverDoesNotPublishItsPalette() {
        val blue = fixture(Color(0xFF2060D0))
        val green = fixture(Color(0xFF168458))
        var detail by mutableStateOf(false)
        compose.setContent {
            AppTheme {
                Probe("player", blue.url)
                if (detail) Probe("detail", green.url, publish = false)
            }
        }
        awaitSeed(blue.seed)
        compose.runOnIdle { samples.clear(); detail = true }
        compose.waitUntil(15_000) { samples.any { it.consumer == "detail" && it.cover == green.seed } }
        compose.runOnIdle {
            assertTrue("Channel browsing must not recolor the application: $samples", samples.all { it.global == blue.seed })
            assertEquals(blue.seed, PlayerCoverTheme.seed)
        }
    }

    @Composable private fun AppTheme(content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalAppSettings provides AppSettings(
            theme = ThemeMode.LIGHT, seedSource = SeedSource.COVER, useMiSans = false,
        )) {
            FeedTuneTheme {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primaryContainer).testTag("app_card")) {
                    content()
                }
            }
        }
    }

    @Composable private fun Probe(name: String, url: String?, publish: Boolean = true) {
        val cover by rememberCoverTheme(url, publish)
        val seed = cover.seed
        val appCard = MaterialTheme.colorScheme.primaryContainer
        SideEffect { samples += Sample(name, seed, PlayerCoverTheme.seed, appCard) }
    }

    private fun awaitSeed(seed: Color) {
        try {
            compose.waitUntil(15_000) { PlayerCoverTheme.seed == seed }
        } catch (error: Exception) {
            throw AssertionError("Expected $seed, actual ${PlayerCoverTheme.seed}; samples=$samples", error)
        }
        compose.waitForIdle()
    }

    private fun assertStable(seed: Color) {
        val card = coverColorScheme(seed, dark = false).primaryContainer
        compose.runOnIdle {
            assertTrue("At least one committed composition must be inspected", samples.isNotEmpty())
            assertTrue("Player palette changed during navigation: $samples", samples.all { it.cover == seed })
            assertTrue("Global seed changed during navigation: $samples", samples.all { it.global == seed })
            assertTrue("Application card changed during navigation: $samples", samples.all { it.appCard == card })
        }
    }

    private fun fixture(color: Color): Fixture {
        val bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply { eraseColor(color.toArgb()) }
        val file = File.createTempFile("transition-cover-", ".png", compose.activity.cacheDir).also(files::add)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val seed = extractCoverTheme(bitmap).seed
        bitmap.recycle()
        return Fixture(file, seed)
    }

    private data class Fixture(val file: File, val seed: Color) { val url: String get() = file.toURI().toString() }
    private data class Sample(val consumer: String, val cover: Color, val global: Color, val appCard: Color)

    private class GateServer(private val image: ByteArray) : AutoCloseable {
        private val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        val requested = CountDownLatch(1)
        val release = CountDownLatch(1)
        val url = "http://127.0.0.1:${server.localPort}/cover.png"
        private val worker = thread(name = "cover-theme-gate", isDaemon = true) {
            try {
                while (!server.isClosed) server.accept().use { socket ->
                    socket.soTimeout = 10_000
                    val input = socket.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrEmpty()) { /* Read request headers. */ }
                    requested.countDown()
                    check(release.await(15, TimeUnit.SECONDS))
                    socket.getOutputStream().use { output ->
                        output.write("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: ${image.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        output.write(image)
                    }
                }
            } catch (_: java.net.SocketException) {
                // Closing the fixture also unblocks accept after an earlier assertion failure.
            }
        }
        override fun close() {
            release.countDown()
            server.close()
            worker.join(2_000)
        }
    }
}
