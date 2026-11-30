package cc.feedtune.android

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import cc.feedtune.android.settings.AppSettings
import cc.feedtune.android.settings.ThemeMode
import cc.feedtune.android.settings.SeedSource
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppUpdateUiTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application as FeedTuneApplication
    private lateinit var settings: AppSettings
    private var auto = true

    @Before fun prepare() {
        settings = runBlocking { app.settings.awaitLoaded() }
        auto = app.updates.state.value.autoCheck
        compose.runOnIdle { app.updates.setAutoCheck(false) }
        app.settings.update { it.copy(theme = ThemeMode.DARK, seedSource = SeedSource.SYSTEM, reducedMotion = true) }
        compose.waitUntil(10_000) { app.settings.settings.value.theme == ThemeMode.DARK }
    }
    @After fun restore() {
        compose.runOnIdle { app.updates.setAutoCheck(auto) }
        app.settings.update { settings }
    }
    @Test fun aboutChecksGitHubDirectlyWithoutAnUpdateSourceEditor() {
        compose.onNodeWithTag("navigation_settings").performClick()
        compose.onNodeWithText("关于", substring = false).performScrollTo().performClick()
        if (compose.activity.resources.configuration.screenWidthDp >= 760 && android.os.Build.VERSION.SDK_INT >= 31) {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNode(hasText("关于") and hasAnyAncestor(hasTestTag("settings_category:关于")), useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertEquals(androidx.compose.material3.dynamicDarkColorScheme(compose.activity).onSecondaryContainer,
                layouts.single().layoutInput.style.color)
        }
        compose.onNodeWithTag("check_app_update").performScrollTo()
        compose.onNodeWithTag("check_app_update").assertTextContains("检查更新")
        compose.onNodeWithTag("edit_update_source").assertDoesNotExist()
        compose.onNodeWithTag("update_source_input").assertDoesNotExist()
        compose.onNodeWithTag("auto_check_app_update").performScrollTo().assertIsEnabled().assertIsOff()
        capture("update-about-dark")
        compose.onNodeWithTag("check_app_update").performScrollTo().performClick()
        compose.onNodeWithTag("update_source_input").assertDoesNotExist()
        compose.waitUntil(45_000) { !app.updates.state.value.checking }
        compose.onNodeWithTag("app_update_message").performScrollTo().assertTextContains("已是最新版本")
        capture("update-github-check-dark")
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("update_source_input").assertDoesNotExist()
        compose.onNodeWithTag("check_app_update").performScrollTo().assertIsEnabled()
        compose.onNodeWithTag("auto_check_app_update").performScrollTo().assertIsOff()
    }
    private fun capture(name: String) {
        compose.waitForIdle()
        val bitmap = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        java.io.File(compose.activity.getExternalFilesDir(null), "$name.png").outputStream().use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }
}
