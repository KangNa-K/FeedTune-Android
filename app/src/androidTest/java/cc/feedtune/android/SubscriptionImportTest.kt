package cc.feedtune.android

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.settings.AppSettings
import cc.feedtune.android.settings.ThemeMode
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

@RunWith(AndroidJUnit4::class)
class SubscriptionImportTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application as FeedTuneApplication
    private lateinit var previous: AppSettings
    private lateinit var fixture: SubscriptionFixture
    private var autoCheck = true

    @Before fun prepare() {
        fixture = SubscriptionFixture()
        previous = runBlocking { app.settings.awaitLoaded() }
        autoCheck = app.updates.state.value.autoCheck
        compose.runOnIdle { app.updates.setAutoCheck(false) }
        app.settings.update { it.copy(reducedMotion = true, theme = ThemeMode.LIGHT) }
        compose.waitUntil(10_000) { app.settings.settings.value.reducedMotion && app.settings.settings.value.theme == ThemeMode.LIGHT }
    }

    @After fun restore() {
        if (::fixture.isInitialized) {
            runBlocking {
                app.repository.library.value.feeds.filter { it.sourceUrl.startsWith(fixture.baseUrl) }
                    .forEach { app.repository.deleteFeed(it.id) }
            }
            fixture.close()
        }
        compose.runOnIdle { app.updates.setAutoCheck(autoCheck) }
        if (::previous.isInitialized) app.settings.update { previous }
    }

    @Test fun addButtonDirectlyImportsIntoEachCurrentMode() {
        PlaybackMode.entries.forEach { mode ->
            chooseMode(mode)
            compose.onNodeWithTag("library_menu").performClick()
            compose.onNodeWithText("添加${mode.label}订阅").assertIsDisplayed()
            compose.onNodeWithText("加入哪个资料库").assertDoesNotExist()
            compose.onNodeWithTag("feed_source:RSS").assertIsSelected()
            compose.onNodeWithTag("library_import_opml").assertDoesNotExist()
            val url = "${fixture.baseUrl}/${mode.name}.xml"
            compose.onNodeWithTag("feed_url").performTextInput(url)
            capture("add-${mode.name.lowercase()}")
            compose.onNodeWithTag("confirm_import").performClick()
            compose.waitUntil(15_000) { app.repository.library.value.feeds.any { it.sourceUrl == url } }
            assertEquals(mode, app.repository.library.value.feeds.single { it.sourceUrl == url }.mode)
            compose.onNodeWithTag("add_subscription_dialog").assertDoesNotExist()
        }
    }

    @Test fun sourceCapsulesDetectLinksAndSurviveRecreation() {
        compose.onNodeWithTag("library_menu").performClick()
        compose.onNodeWithTag("feed_source:RSS").assertIsSelected()
        compose.onNodeWithTag("feed_source:BILIBILI").performClick().assertIsSelected()
        compose.onNodeWithText("支持 B 站视频、UP 主、合集、系列和公开收藏夹链接。").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("feed_url").performTextInput("https://music.163.com/#/djradio?id=123456")
        compose.onNodeWithTag("feed_source:NETEASE").assertIsSelected()
        capture("netease-source")
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("feed_source:NETEASE").assertIsSelected()
        compose.onNodeWithTag("feed_url").assertTextContains("https://music.163.com/#/djradio?id=123456")
        compose.onNodeWithTag("feed_url").performTextReplacement("https://www.xiaoyuzhoufm.com/podcast/123456789012345678901234")
        compose.onNodeWithTag("feed_source:RSS").assertIsSelected()
        compose.onNodeWithTag("feed_url").performTextReplacement("https://space.bilibili.com/123456/favlist?fid=789")
        compose.onNodeWithTag("feed_source:BILIBILI").assertIsSelected()
        compose.onNodeWithText("取消", substring = false).performClick()
    }

    @Test fun mismatchedSourceShowsInlineErrorWithoutImporting() {
        compose.onNodeWithTag("library_menu").performClick()
        val url = "${fixture.baseUrl}/wrong-source.xml"
        compose.onNodeWithTag("feed_url").performTextInput(url)
        compose.onNodeWithTag("feed_source:NETEASE").performClick()
        compose.onNodeWithTag("confirm_import").performClick()
        compose.onNodeWithTag("feed_url_error").performScrollTo().assertIsDisplayed()
        assertEquals(0, fixture.requestCount.get())
        compose.onNodeWithTag("feed_source:RSS").performScrollTo().performClick()
        compose.onNodeWithTag("feed_url_error").assertDoesNotExist()
        compose.onNodeWithTag("confirm_import").performClick()
        compose.waitUntil(15_000) { app.repository.library.value.feeds.any { it.sourceUrl == url } }
    }

    @Test fun otherImportOptionsLiveInStorageSettingsAndPreserveMode() {
        chooseMode(PlaybackMode.MUSIC)
        compose.onNodeWithTag("navigation_settings").performClick()
        compose.onNodeWithTag("settings_category:资料库与存储").performScrollTo().performClick()
        compose.onNodeWithTag("library_import_opml").performScrollTo().assertIsDisplayed().assertTextContains("音乐", substring = true)
        compose.onNodeWithTag("library_import_backup_zip").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("library_import_backup_directory").performScrollTo().assertIsDisplayed()
        capture("settings-import")
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("library_import_opml").performScrollTo().assertTextContains("音乐", substring = true)
    }

    @Test fun darkDialogKeepsCapsulesAndActionsReachable() {
        app.settings.update { it.copy(theme = ThemeMode.DARK) }
        compose.waitUntil(10_000) { app.settings.settings.value.theme == ThemeMode.DARK }
        compose.onNodeWithTag("library_menu").performClick()
        compose.onNodeWithTag("feed_source:NETEASE").performClick()
        compose.onNodeWithTag("feed_url").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("confirm_import").assertIsDisplayed()
        capture("dark-capsules")
        compose.onNodeWithText("取消", substring = false).performClick()
    }

    private fun chooseMode(mode: PlaybackMode) {
        compose.onNodeWithTag("mode_picker").performClick()
        compose.onNodeWithTag("mode_choice:${mode.name}").performClick()
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        val image = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        File(compose.activity.getExternalFilesDir(null), "subscription-$name.png").outputStream().use {
            image.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        image.recycle()
    }
}

private class SubscriptionFixture : AutoCloseable {
    private val server = ServerSocket(0)
    private val executor = Executors.newCachedThreadPool()
    val requestCount = java.util.concurrent.atomic.AtomicInteger()
    val baseUrl = "http://127.0.0.1:${server.localPort}"
    init {
        executor.execute {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                executor.execute { socket.use { runCatching { respond(it) } } }
            }
        }
    }

    private fun respond(socket: Socket) {
        socket.soTimeout = 5000
        val input = socket.getInputStream().bufferedReader()
        val path = input.readLine()?.split(' ')?.getOrNull(1) ?: return
        while (!input.readLine().isNullOrBlank()) { }
        requestCount.incrementAndGet()
        val body = """<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0"><channel><title>添加来源测试 $path</title><description>回归样例</description>
            <item><guid>$path-episode</guid><title>测试单集</title><enclosure url="https://example.invalid/audio.mp3" type="audio/mpeg" length="1000"/></item>
            </channel></rss>""".trimIndent().toByteArray()
        socket.getOutputStream().apply {
            write("HTTP/1.1 200 OK\r\nContent-Type: application/rss+xml\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(body)
            flush()
        }
    }

    override fun close() { server.close(); executor.shutdownNow() }
}
