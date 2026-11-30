package cc.feedtune.android

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import androidx.test.ext.junit.runners.AndroidJUnit4
import cc.feedtune.android.settings.AppSettings
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AccountSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application as FeedTuneApplication
    private lateinit var previous: AppSettings

    @Before fun prepare() {
        previous = runBlocking { app.settings.awaitLoaded() }
        app.settings.update { it.copy(xiaoyuzhouLoginEnabled = false) }
        compose.waitUntil(10_000) { !app.settings.settings.value.xiaoyuzhouLoginEnabled }
        runBlocking { app.accounts.awaitLoaded() }
    }
    @After fun restore() { app.settings.update { previous } }

    @Test fun xiaoyuzhouIsHiddenUntilSevenVersionTapsAndUnlockSurvivesRecreation() {
        compose.onNodeWithTag("navigation_settings").performClick()
        compose.onNodeWithTag("settings_category:账号").performClick()
        compose.onNodeWithTag("settings_bilibili_account").assertExists()
        compose.onNodeWithTag("settings_xiaoyuzhou_account").assertDoesNotExist()
        category("关于")
        repeat(6) { compose.onNodeWithText("版本", substring = false).performScrollTo().performClick() }
        category("账号")
        compose.onNodeWithTag("settings_xiaoyuzhou_account").assertDoesNotExist()
        category("关于")
        compose.onNodeWithText("版本", substring = false).performScrollTo().performClick()
        compose.waitUntil(10_000) { app.settings.settings.value.xiaoyuzhouLoginEnabled }
        category("账号")
        compose.onNodeWithText("小宇宙登录账号").performClick()
        compose.onNodeWithTag("xiaoyuzhou_account_settings").assertExists()
        compose.onNodeWithTag("xiaoyuzhou_login").performClick()
        compose.onNodeWithTag("xiaoyuzhou_submit").assertIsNotEnabled()
        compose.onNodeWithTag("xiaoyuzhou_send_code").assertIsNotEnabled()
        compose.onNodeWithTag("xiaoyuzhou_area_code").performTextReplacement("+44")
        compose.onNodeWithTag("xiaoyuzhou_phone").performTextInput("7700900123")
        compose.onNodeWithTag("xiaoyuzhou_send_code").assertIsNotEnabled()
        compose.onNodeWithTag("xiaoyuzhou_agreement_checkbox").performClick()
        compose.onNodeWithTag("xiaoyuzhou_send_code").assertIsEnabled()
        compose.onNodeWithTag("xiaoyuzhou_user_agreement").assertExists()
        compose.onNodeWithTag("xiaoyuzhou_privacy_policy").assertExists()
        compose.onNodeWithTag("xiaoyuzhou_code").performTextInput("123456")
        compose.onNodeWithTag("xiaoyuzhou_submit").assertIsNotEnabled()
        // No CAPTCHA completion or SMS request is performed by UI automation.
        compose.onNodeWithText("取消", substring = false).performClick()
        compose.activityRule.scenario.recreate()
        compose.waitForIdle()
        compose.onNodeWithTag("xiaoyuzhou_account_settings").assertExists()
        compose.onNodeWithContentDescription("返回账号").performClick()
        compose.onNodeWithTag("settings_xiaoyuzhou_account").assertExists()
        capture("accounts-unlocked")
    }

    @Test fun bilibiliPageCanGenerateARealQrCodeAndStopsWhenLeaving() {
        compose.onNodeWithTag("navigation_settings").performClick()
        compose.onNodeWithTag("settings_category:账号").performClick()
        compose.onNodeWithText("B 站账号", substring = false).performClick()
        compose.onNodeWithTag("bilibili_account_settings").assertExists()
        compose.waitUntil(30_000) {
            compose.onAllNodesWithTag("bilibili_login_qr").fetchSemanticsNodes().isNotEmpty() ||
                compose.onAllNodesWithTag("account_error").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("bilibili_login_qr").assertExists()
        capture("bilibili-qr")
        compose.onNodeWithContentDescription("返回账号").performClick()
        compose.onNodeWithTag("bilibili_login_qr").assertDoesNotExist()
        compose.onNodeWithTag("settings_bilibili_account").assertExists()
    }

    @Test fun compactSettingsUsesOnePageTitleAndReturnsThroughEachLevel() {
        org.junit.Assume.assumeTrue(compose.activity.resources.configuration.screenWidthDp < 600)
        compose.onNodeWithTag("navigation_settings").performClick()
        compose.onNodeWithTag("compact_page_title").assertTextEquals("设置")
        compose.onNodeWithTag("mode_picker").assertDoesNotExist()
        compose.onNodeWithTag("settings_category:账号").performClick()
        compose.onNodeWithTag("compact_page_title").assertTextEquals("账号")
        assertEquals(1, compose.onAllNodesWithText("账号", substring = false, useUnmergedTree = true).fetchSemanticsNodes().size)
        capture("compact-single-header-account-category")
        compose.onNodeWithText("B 站账号", substring = false).performClick()
        compose.onNodeWithTag("compact_page_title").assertTextEquals("B 站账号")
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("compact_page_title").assertTextEquals("B 站账号")
        compose.onNodeWithContentDescription("返回账号").performClick()
        compose.onNodeWithTag("compact_page_title").assertTextEquals("账号")
        compose.onNodeWithContentDescription("返回设置分类").performClick()
        compose.onNodeWithTag("compact_page_title").assertTextEquals("设置")
        capture("compact-single-header-accounts")
        listOf("外观", "播放", "播放页", "歌词与文本", "资料库与存储", "自动化与下载", "诊断", "关于").forEach { name ->
            compose.onNodeWithTag("settings_category:$name").performScrollTo().performClick()
            compose.onNodeWithTag("compact_page_title").assertTextEquals(name)
            compose.onNodeWithTag("mode_picker").assertDoesNotExist()
            compose.onNodeWithContentDescription("返回设置分类").performClick()
        }
    }

    private fun category(name: String) {
        if (compose.activity.resources.configuration.screenWidthDp < 760) {
            compose.onNodeWithContentDescription("返回设置分类").performClick()
        }
        compose.onNodeWithTag("settings_category:$name").performScrollTo().performClick()
    }
    private fun capture(name: String) {
        compose.waitForIdle()
        val image = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        java.io.File(compose.activity.getExternalFilesDir(null), "$name.png").outputStream().use {
            image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        image.recycle()
    }
}
