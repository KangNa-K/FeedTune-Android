package cc.feedtune.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WaveProgressVisibilityTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun longBookStartMovesAtTrueProgressAndStopsWithMotionControls() {
        compose.mainClock.autoAdvance = false
        val fraction = mutableFloatStateOf(0f)
        val running = mutableStateOf(false)
        val wave = mutableStateOf(true)
        val reduced = mutableStateOf(false)
        val compact = mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(true, reduced.value)) {
                    WaveProgress(fraction.floatValue, wave.value, running.value,
                        Modifier.width(280.dp).height(PlayerProgressTrackHeight).background(Color.White), compact = compact.value)
                }
            }
        }
        fun settle() { compose.mainClock.advanceTimeBy(1_600); compose.waitForIdle() }
        fun frame() = compose.onNodeWithTag("player_seek_track").captureToImage().toPixelMap()
        fun difference(a: PixelMap, b: PixelMap): Int {
            var changes = 0
            for (x in 0 until a.width) for (y in 0 until a.height) if (a[x, y] != b[x, y]) changes++
            return changes
        }
        for (mini in listOf(false, true)) for (progress in listOf(0f, .0005f, .5f, 1f)) {
            compose.runOnIdle { compact.value = mini; fraction.floatValue = progress; running.value = false }
            settle()
            val flat = frame()
            compose.runOnIdle { running.value = true }
            settle()
            val first = frame()
            val label = "compact=$mini progress=$progress"
            assertTrue("$label unfolds even at the start of a long book", difference(flat, first) > 16)
            compose.mainClock.advanceTimeBy(256); compose.waitForIdle()
            assertTrue("$label keeps flowing without advancing playback position", difference(first, frame()) > 16)
            compose.runOnIdle { reduced.value = true }
            settle()
            assertEquals("$label reduced motion is flat", 0, difference(flat, frame()))
            compose.runOnIdle { reduced.value = false; wave.value = false }
            settle()
            assertEquals("$label switch off is flat", 0, difference(flat, frame()))
            compose.runOnIdle { wave.value = true; running.value = false }
            settle()
            assertEquals("$label paused or dragging is flat", 0, difference(flat, frame()))
            val paused = frame()
            compose.mainClock.advanceTimeBy(256); compose.waitForIdle()
            assertEquals("$label stays still when paused", 0, difference(paused, frame()))
        }
    }
}
