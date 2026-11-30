package cc.feedtune.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.PlaybackActions
import cc.feedtune.android.core.PlayerSnapshot
import cc.feedtune.android.settings.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlayerMotionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun miniArtworkRotatesOnlyDuringActivePlaybackAndResumesInPlace() {
        compose.mainClock.autoAdvance = false
        val artwork = java.io.File(compose.activity.cacheDir, "mini-rotation-fixture.png")
        val bitmap = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        val paint = android.graphics.Paint().apply { color = android.graphics.Color.RED }
        canvas.drawColor(android.graphics.Color.BLUE)
        canvas.drawRect(0f, 0f, 60f, 120f, paint)
        paint.color = android.graphics.Color.GREEN
        canvas.drawRect(60f, 60f, 120f, 120f, paint)
        artwork.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val playback = MotionPlayback(PlayerSnapshot(episodeId = "rotation", title = "封面旋转", author = "FeedTune",
            artworkUrl = artwork.toURI().toString(), durationMs = 180_000))
        var active by mutableStateOf(true)
        var policy by mutableStateOf(MotionPolicy(systemAnimations = true, reduced = false))
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides policy, LocalAppSettings provides AppSettings(miniWave = false)) {
                FeedTuneTheme {
                    Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) {
                        MiniPlayer(playback, Modifier.width(360.dp), active, onOpen = {}, onQueue = {})
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(600)
        fun frame(): IntArray {
            val image = compose.onNodeWithTag("mini_player").captureToImage().asAndroidBitmap()
            // Compare only the interior of the circular cover; its asynchronous palette
            // also recolors the title's background, which is unrelated to rotation.
            val side = image.height
            val radius = side * .42f
            return buildList {
                for (y in 0 until side) for (x in 0 until side) {
                    val dx = x - side / 2f
                    val dy = y - side / 2f
                    if (dx * dx + dy * dy < radius * radius) add(image.getPixel(x, y))
                }
            }.toIntArray()
        }
        fun difference(a: IntArray, b: IntArray): Int = a.indices.count { a[it] != b[it] }
        compose.waitUntil(10_000) {
            compose.mainClock.advanceTimeByFrame()
            frame().count { android.graphics.Color.red(it) > 245 && android.graphics.Color.green(it) < 10 && android.graphics.Color.blue(it) < 10 } > 100
        }
        val upright = frame()
        compose.runOnIdle { playback.state.value = playback.state.value.copy(isPlaying = true) }
        compose.mainClock.advanceTimeBy(6_080)
        val rotated = frame()
        assertTrue("Playing rotates the actual artwork pixels", difference(upright, rotated) > upright.size / 100)
        captureDeviceFrame("mini-cover-playing-rotated")

        compose.runOnIdle { playback.state.value = playback.state.value.copy(isPlaying = false) }
        compose.mainClock.advanceTimeBy(64)
        val paused = frame()
        compose.mainClock.advanceTimeBy(2_000)
        assertEquals("Paused artwork holds its angle", 0, difference(paused, frame()))
        compose.runOnIdle { playback.state.value = playback.state.value.copy(isPlaying = true) }
        compose.mainClock.advanceTimeBy(32)
        assertTrue("Resume continues from the paused angle rather than resetting", difference(paused, frame()) < difference(upright, paused) / 3)
        compose.mainClock.advanceTimeBy(3_000)
        assertTrue("Resumed playback keeps rotating", difference(paused, frame()) > upright.size / 100)

        compose.runOnIdle { playback.state.value = playback.state.value.copy(isBuffering = true) }
        compose.mainClock.advanceTimeBy(600)
        val buffering = frame()
        compose.mainClock.advanceTimeBy(2_000)
        assertEquals("Buffering does not spin the artwork", 0, difference(buffering, frame()))
        compose.runOnIdle { playback.state.value = playback.state.value.copy(isBuffering = false); active = false }
        compose.mainClock.advanceTimeBy(600)
        val inactive = frame()
        compose.mainClock.advanceTimeBy(2_000)
        assertEquals("Hidden or inactive mini player does not spin", 0, difference(inactive, frame()))

        compose.runOnIdle { active = true; policy = MotionPolicy(systemAnimations = true, reduced = true) }
        compose.mainClock.advanceTimeBy(600)
        val reduced = frame()
        compose.mainClock.advanceTimeBy(2_000)
        assertEquals("Reduced motion keeps the artwork upright", 0, difference(upright, reduced))
        assertEquals("Reduced motion schedules no rotation", 0, difference(reduced, frame()))
        captureDeviceFrame("mini-cover-reduced-motion")
        compose.runOnIdle { playback.state.value = playback.state.value.copy(isPlaying = false) }
        artwork.delete()
    }

    @Test fun pageTransitionRetargetsToTheLatestDestination() {
        compose.mainClock.autoAdvance = false
        var destination by mutableIntStateOf(0)
        setMotionContent(MotionPolicy(systemAnimations = true, reduced = false)) {
            AnimatedContent(
                targetState = destination,
                transitionSpec = {
                    (fadeIn(tween(MotionNavigationDuration, easing = PlayerEaseOut)) +
                        slideInHorizontally(tween(MotionNavigationDuration, easing = PlayerEaseOut)) { it / 18 }) togetherWith
                        (fadeOut(tween(MotionNavigationDuration, easing = PlayerEaseOut)) +
                            slideOutHorizontally(tween(MotionNavigationDuration, easing = PlayerEaseOut)) { -it / 18 })
                },
                label = "test_navigation",
            ) { target ->
                Box(Modifier.fillMaxSize().background(if (target == 0) Color.Red else Color.Blue).testTag("page:$target"))
            }
        }

        compose.runOnIdle { destination = 1 }
        compose.mainClock.advanceTimeBy(64)
        compose.onNodeWithTag("page:0", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("page:1", useUnmergedTree = true).assertExists()
        captureDeviceFrame("page-transition-mid")

        compose.runOnIdle { destination = 0 }
        compose.mainClock.advanceTimeBy(MotionNavigationDuration + 64L)
        compose.onNodeWithTag("page:0", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("page:1", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun pressFeedbackShrinksImmediatelyAndReturnsPromptly() {
        compose.mainClock.autoAdvance = false
        setMotionContent(MotionPolicy(systemAnimations = true, reduced = false)) {
            val interaction = remember { MutableInteractionSource() }
            Box(Modifier.fillMaxSize().background(Color.DarkGray), contentAlignment = androidx.compose.ui.Alignment.Center) {
                Box(
                    Modifier.size(120.dp).motionPress(interaction)
                        .clickable(interactionSource = interaction, indication = null, onClick = {})
                        .background(Color.Red).testTag("press_target"),
                )
            }
        }
        val target = compose.onNodeWithTag("press_target")
        val initialWidth = target.fetchSemanticsNode().boundsInRoot.width
        target.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(64)
        val pressedWidth = target.fetchSemanticsNode().boundsInRoot.width
        assertTrue("Press scale should be visible before release", pressedWidth < initialWidth)
        captureDeviceFrame("press-down")

        target.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(64)
        captureDeviceFrame("press-release-mid")
        compose.mainClock.advanceTimeBy(500)
        assertEquals(initialWidth, target.fetchSemanticsNode().boundsInRoot.width, 1f)
    }

    @Test fun playerShortDragSpringsBackAndFastDragCloses() {
        compose.mainClock.autoAdvance = false
        var closing by mutableStateOf(false)
        var closed by mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(systemAnimations = true, reduced = false)) {
                Box(Modifier.fillMaxSize().background(Color.DarkGray)) {
                    PlayerExpansion(
                        closing = closing,
                        onCloseRequest = { closing = true },
                        onClosed = { closed = true },
                    ) { drag ->
                        Box(Modifier.fillMaxSize().then(drag).background(Color.Red).testTag("drag_player_surface"))
                    }
                }
            }
        }
        // The shared-cover player now settles with a spring, including its
        // fallback when this isolated surface has no artwork endpoints.
        compose.mainClock.advanceTimeBy(1_600)
        val target = compose.onNodeWithTag("drag_player_surface")
        assertEquals(1f, compose.onNodeWithTag("cirrus_player_flight")
            .fetchSemanticsNode().config[CirrusFlightProgressKey], .001f)
        val expandedBounds = target.fetchSemanticsNode().boundsInRoot
        captureDeviceFrame("player-expanded")
        target.performTouchInput {
            down(center)
            moveBy(Offset(0f, expandedBounds.height * .12f), delayMillis = 300)
            up()
        }
        compose.mainClock.advanceTimeBy(16)
        compose.runOnIdle { assertTrue("A short drag stays below the close threshold", !closed) }
        val firstReturnTop = target.fetchSemanticsNode().boundsInRoot.top
        assertTrue("A short drag moves the player before its spring returns", firstReturnTop > expandedBounds.top + 2f)
        captureDeviceFrame("player-drag-return-mid")
        compose.mainClock.advanceTimeBy(64)
        val returningTop = target.fetchSemanticsNode().boundsInRoot.top
        assertTrue("The player spring travels back toward the expanded position", returningTop < firstReturnTop)
        compose.mainClock.advanceTimeBy(1_600)
        target.assertIsDisplayed()
        assertEquals("A short drag returns the player to the same layout bounds", expandedBounds, target.fetchSemanticsNode().boundsInRoot)
        captureDeviceFrame("player-drag-settled")
        compose.runOnIdle { assertTrue("A short drag must not dismiss the player", !closed) }

        val closeDistance = target.fetchSemanticsNode().boundsInRoot.height * .24f
        target.performTouchInput {
            down(center)
            moveBy(Offset(0f, closeDistance), delayMillis = 100)
            up()
        }
        compose.mainClock.advanceTimeBy(64)
        captureDeviceFrame("player-drag-close-mid")
        compose.mainClock.advanceTimeBy(1_600)
        compose.runOnIdle { assertTrue("A drag beyond the close threshold dismisses the player", closed) }
    }

    @Test fun playerDismissCanBeInterruptedAndReducedMotionClosesPromptly() {
        compose.mainClock.autoAdvance = false
        var closing by mutableStateOf(false)
        var closed by mutableStateOf(false)
        var policy by mutableStateOf(MotionPolicy(systemAnimations = true, reduced = false))
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides policy) {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.size(48.dp).clickable(onClick = { closing = true }).testTag("request_close"))
                Box(Modifier.weight(1f)) {
                    PlayerExpansion(
                        closing = closing,
                        onCloseRequest = { closing = true },
                        onClosed = { closed = true },
                    ) { drag ->
                        Box(Modifier.fillMaxSize().then(drag).background(Color.Red).testTag("player_surface"))
                    }
                }
            }
            }
        }
        compose.mainClock.advanceTimeBy(1_600)
        compose.onNodeWithTag("request_close").performClick()
        compose.mainClock.advanceTimeBy(48)
        compose.runOnIdle {
            closing = false
            closed = false
        }
        compose.mainClock.advanceTimeBy(1_600)
        compose.runOnIdle { assertTrue("Reopening should cancel the pending close callback", !closed) }
        assertEquals(1f, compose.onNodeWithTag("cirrus_player_flight")
            .fetchSemanticsNode().config[CirrusFlightProgressKey], .001f)

        compose.runOnIdle { policy = MotionPolicy(systemAnimations = false, reduced = true) }
        compose.mainClock.advanceTimeBy(32)
        captureDeviceFrame("reduced-motion-start")
        compose.onNodeWithTag("request_close").performClick()
        compose.mainClock.advanceTimeBy(32)
        captureDeviceFrame("reduced-motion-fade-mid")
        compose.mainClock.advanceTimeBy(MotionFadeDuration + 32L)
        compose.runOnIdle { assertTrue("Reduced motion should still deliver the close callback", closed) }
    }

    private fun setMotionContent(policy: MotionPolicy, content: @Composable () -> Unit) {
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides policy) { content() }
        }
    }

    private fun captureDeviceFrame(name: String) {
        val image = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        val directory = InstrumentationRegistry.getInstrumentation().targetContext
            .getExternalFilesDir("motion-acceptance")
            ?.apply { mkdirs() }
            ?: error("App external files directory is unavailable")
        java.io.File(directory, "$name.png").outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        image.recycle()
    }
}

private class MotionPlayback(override val state: MutableStateFlow<PlayerSnapshot>) : PlaybackActions {
    constructor(snapshot: PlayerSnapshot) : this(MutableStateFlow(snapshot))
    override fun play(episode: Episode, source: List<Episode>) = Unit
    override fun toggle() = Unit
    override fun next() = Unit
    override fun previous() = Unit
    override fun seekTo(positionMs: Long) = Unit
    override fun enqueue(episode: Episode) = Unit
    override fun removeFromQueue(index: Int) = Unit
    override fun setSpeed(speed: Float) = Unit
    override fun setSleepTimer(minutes: Int?) = Unit
    override fun clearError() = Unit
}
