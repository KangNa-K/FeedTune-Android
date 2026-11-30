package cc.feedtune.android

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.feedtune.android.settings.AppSettings
import cc.feedtune.android.settings.SeedSource
import cc.feedtune.android.settings.ThemeMode
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class SettingsLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application as FeedTuneApplication
    private lateinit var previous: AppSettings
    private var autoCheck = true

    @Before fun prepare() {
        previous = runBlocking { app.settings.awaitLoaded() }
        autoCheck = app.updates.state.value.autoCheck
        compose.runOnIdle { app.updates.setAutoCheck(false) }
        app.settings.update {
            it.copy(theme = ThemeMode.LIGHT, seedSource = SeedSource.SYSTEM, reducedMotion = false)
        }
        compose.waitUntil(10_000) {
            app.settings.settings.value.let {
                it.theme == ThemeMode.LIGHT && it.seedSource == SeedSource.SYSTEM && !it.reducedMotion
            }
        }
        compose.onNodeWithTag("navigation_settings").performClick()
    }

    @After fun restore() {
        compose.runOnIdle { app.updates.setAutoCheck(autoCheck) }
        if (::previous.isInitialized) app.settings.update { previous }
    }

    @Test fun appearanceGroupsDoNotOverlapAndConditionalColorStaysInItsGroup() {
        category("外观")
        capture("appearance-top")
        follows("随身的播放器", "减少动态效果")
        compose.onNodeWithText("主题颜色", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithText("固定颜色", substring = false).performClick()
        compose.onNodeWithText("自定义颜色 #", substring = true, useUnmergedTree = true).assertExists()
        follows("随身的播放器", "减少动态效果")
        compose.onNodeWithText("宽屏停靠播放器", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        capture("appearance-bottom")
    }

    @Test fun playbackGroupsStayBelowAllListeningControls() {
        category("播放")
        capture("playback-top")
        follows("按模式保存的播放设置", "启动时继续播放")
        compose.onNodeWithText("跳过静音", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        capture("playback-bottom")
    }

    @Test fun storageGroupsFollowBackupAndLibraryLayoutWithoutOverlap() {
        category("资料库与存储")
        capture("storage-top")
        follows("首页与资料库", "ZIP 迁回现有 iOS 前需先解压，选择其中的 .feedtunebackup 文件夹。OPML 仅包含 RSS 订阅。")
        follows("整理", "三列")
        follows("可清理缓存", "下载管理")
        compose.onNodeWithText("清除收听统计", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        capture("storage-bottom")
    }

    @Test fun automationGroupsKeepRefreshPolicyChannelsAndTasksInOrder() {
        category("自动化与下载")
        capture("automation-top")
        follows("下载策略", "订阅更新通知")
        follows("频道自动下载", "取消未完成任务")
        follows("下载任务", "搜索频道或书籍")
        compose.onNodeWithText("下载任务", substring = false, useUnmergedTree = true)
            .performScrollTo().assertIsDisplayed()
        capture("automation-bottom")
    }

    @Test fun aboutUpdateControlsFollowAppVersion() {
        category("关于")
        capture("about-top")
        follows("应用更新", "版本")
        compose.onNodeWithTag("check_app_update").performScrollTo().assertIsDisplayed()
    }

    @Test fun categorySwitchRecreationAndReducedMotionPreserveTheLayout() {
        category("播放")
        compose.onNodeWithText("跳过静音", useUnmergedTree = true).performScrollTo()
        category("外观", fromDetail = true)
        follows("随身的播放器", "减少动态效果")
        app.settings.update { it.copy(reducedMotion = true, theme = ThemeMode.DARK) }
        compose.waitUntil(10_000) { app.settings.settings.value.let { it.reducedMotion && it.theme == ThemeMode.DARK } }
        category("自动化与下载", fromDetail = true)
        follows("下载策略", "订阅更新通知")
        compose.activityRule.scenario.recreate()
        follows("频道自动下载", "取消未完成任务")
        compose.onNodeWithText("下载任务", substring = false, useUnmergedTree = true)
            .performScrollTo().assertIsDisplayed()
        capture("automation-dark-recreated")
    }

    private fun category(name: String, fromDetail: Boolean = false) {
        if (fromDetail && compose.activity.resources.configuration.screenWidthDp < 760) {
            val back = compose.onNodeWithContentDescription("返回设置分类")
            if (compose.activity.resources.configuration.screenWidthDp >= 600) back.performScrollTo()
            back.performClick()
        }
        compose.onNodeWithTag("settings_category:$name").performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun follows(nextHeading: String, previousControl: String) {
        // Unclipped coordinates also check groups below the viewport; existence alone
        // cannot catch AnimatedContent placing several groups at the same origin.
        val previous = compose.onNodeWithText(previousControl, substring = false, useUnmergedTree = true)
            .getUnclippedBoundsInRoot()
        val next = compose.onNodeWithText(nextHeading, substring = false, useUnmergedTree = true)
            .getUnclippedBoundsInRoot()
        assertTrue("$nextHeading must follow $previousControl: $previous / $next", next.top >= previous.bottom)
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        val image = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        File(compose.activity.getExternalFilesDir(null), "settings-layout-$name.png").outputStream().use {
            image.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        image.recycle()
    }
}
