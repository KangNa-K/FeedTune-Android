package cc.feedtune.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlayerCookieCoverTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun pauseRestoresSquareAndResumeRestoresCookieAcrossMotionPolicies() {
        compose.mainClock.autoAdvance = false
        val playing = mutableStateOf(true)
        val policy = mutableStateOf(MotionPolicy(systemAnimations = true, reduced = false))
        var opens = 0
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides policy.value) {
                MaterialTheme(colorScheme = lightColorScheme(surfaceVariant = Color.Red)) {
                    Box(Modifier.background(Color.Black)) {
                        PlayerCookieCover(null, "", playing.value, active = true, Modifier.size(200.dp)) { opens++ }
                    }
                }
            }
        }

        var frame = 0
        fun assertCorners(expected: Color) {
            compose.mainClock.advanceTimeByFrame()
            val image = compose.onNodeWithTag("side_player_cover").captureToImage()
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            java.io.File(context.getExternalFilesDir(null), "cover-state-${frame++}.png").outputStream().use {
                image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            val pixels = image.toPixelMap()
            listOf(.1f to .1f, .9f to .1f, .1f to .9f, .9f to .9f).forEach { (x, y) ->
                val actual = pixels[(pixels.width * x).toInt(), (pixels.height * y).toInt()]
                // Allow display rounding and the faint tail of the click ripple.
                assertEquals("Playback state controls the red channel", expected.red, actual.red, .02f)
                assertEquals("Playback state controls the green channel", expected.green, actual.green, .02f)
                assertEquals("Playback state controls the blue channel", expected.blue, actual.blue, .02f)
            }
        }

        assertCorners(Color.Black)
        compose.mainClock.advanceTimeBy(3_000)
        compose.runOnIdle { playing.value = false }
        assertCorners(Color.Red)
        compose.mainClock.advanceTimeBy(1_000)
        assertCorners(Color.Red)
        compose.onNodeWithTag("side_player_cover").performClick()
        compose.runOnIdle { assertEquals(1, opens); playing.value = true }
        assertCorners(Color.Black)
        compose.runOnIdle { policy.value = MotionPolicy(systemAnimations = false, reduced = true) }
        assertCorners(Color.Black)
        compose.runOnIdle { playing.value = false }
        assertCorners(Color.Red)
    }
}
