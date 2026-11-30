package cc.feedtune.android.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import cc.feedtune.android.settings.ThemeMode
import com.materialkolor.hct.Hct
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.max
import kotlin.math.min

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ThemePaletteTest {
    private val seeds = listOf(
        0xFFB94235, 0xFF6750A4, 0xFF006A60, 0xFF38618C, 0xFF7C5800,
        0xFF000000, 0xFF777777, 0xFFFFFFFF, 0xFFFF00FF, 0xFF00FFFF, 0xFFFFFF00,
    ).map { Color(it) }

    @Test fun systemFollowsDeviceWhileExplicitChoicesOverrideIt() {
        for (systemDark in listOf(false, true)) {
            assertEquals(systemDark, resolveDarkTheme(ThemeMode.SYSTEM, systemDark))
            assertEquals(false, resolveDarkTheme(ThemeMode.LIGHT, systemDark))
            assertEquals(true, resolveDarkTheme(ThemeMode.DARK, systemDark))
        }
    }

    @Test fun libraryAndFullPlayerKeepReadableMaterialRolesAcrossCoverColors() {
        for (seed in seeds) for (dark in listOf(false, true)) for (expressive in listOf(false, true)) {
            val colors = coverColorScheme(seed, dark, expressive)
            val context = "seed=$seed dark=$dark expressive=$expressive"
            listOf(
                colors.primary to colors.onPrimary,
                colors.primaryContainer to colors.onPrimaryContainer,
                colors.secondary to colors.onSecondary,
                colors.secondaryContainer to colors.onSecondaryContainer,
                colors.tertiary to colors.onTertiary,
                colors.tertiaryContainer to colors.onTertiaryContainer,
                colors.error to colors.onError,
                colors.errorContainer to colors.onErrorContainer,
                colors.surface to colors.onSurface,
                colors.surface to colors.onSurfaceVariant,
                colors.surfaceContainerLow to colors.onSurface,
                colors.surfaceContainerHigh to colors.onSurfaceVariant,
                colors.surfaceContainerHighest to colors.onSurface,
                colors.secondaryContainer to colors.onSurfaceVariant,
            ).forEachIndexed { index, (background, foreground) ->
                assertReadable("$context rolePair=$index", background, foreground)
            }
            assertEquals(context, dark, colors.surface.luminance() < .5f)
        }
    }

    @Test fun dockControlsQueueAndTextStayReadableInBothModes() {
        for (seed in seeds) for (dark in listOf(false, true)) {
            val colors = coverPlayerColorScheme(seed, dark)
            val context = "dock seed=$seed dark=$dark"
            listOf(
                colors.primary to colors.onPrimary,
                colors.primaryContainer to colors.onPrimaryContainer,
                colors.secondaryContainer to colors.onSecondaryContainer,
                colors.surface to colors.onSurface,
                colors.surface to colors.onSurfaceVariant,
                colors.surfaceContainerLow to colors.onSurfaceVariant,
                colors.surfaceContainerLowest to colors.onSurface,
                colors.surfaceContainerHighest to colors.onSurface,
            ).forEach { (background, foreground) -> assertReadable(context, background, foreground) }
            assertEquals(context, dark, colors.surface.luminance() < .5f)
        }
    }

    @Test fun playerSurfacesUseOneCoverSeededContainerScheme() {
        for (seed in seeds) for (dark in listOf(false, true)) {
            val colors = coverPlayerColorScheme(seed, dark)
            assertEquals(colors.primaryContainer, colors.surface)
            assertEquals(colors.onPrimaryContainer, colors.onSurface)
            assertEquals(colors.onPrimaryContainer, colors.onSecondaryContainer)
            assertEquals(dark, colors.primaryContainer.luminance() < .5f)
        }
    }

    @Test fun smallColorPatchCannotHijackMostlyMonochromeCoverSeed() {
        val pixels = IntArray(100 * 100) { 0xFF777777.toInt() }
        for (index in 0 until 500) pixels[index] = 0xFFD02030.toInt()
        val bitmap = Bitmap.createBitmap(pixels, 100, 100, Bitmap.Config.ARGB_8888)

        val palette = extractCoverTheme(bitmap)

        assertTrue(palette.monochrome)
        assertTrue(Hct.fromInt(palette.seed.toArgb()).chroma < 5.0)
        assertTrue(palette.accents.isNotEmpty())
    }

    @Test fun colorfulCoverGetsAChromaticSeed() {
        val pixels = IntArray(100 * 100) { 0xFF777777.toInt() }
        for (index in 0 until 4_500) pixels[index] = 0xFFD02030.toInt()
        for (index in 4_500 until 8_000) pixels[index] = 0xFF2060D0.toInt()
        val bitmap = Bitmap.createBitmap(pixels, 100, 100, Bitmap.Config.ARGB_8888)

        val palette = extractCoverTheme(bitmap)

        assertFalse(palette.monochrome)
        assertTrue(Hct.fromInt(palette.seed.toArgb()).chroma >= 15.0)
    }

    @Test fun whiteBackgroundDoesNotVoteForTheHueOfAPaleCyanPatch() {
        val pixels = IntArray(128 * 128) { 0xFFFEFEFE.toInt() }
        for (y in 96 until 120) for (x in 0 until 128) pixels[y * 128 + x] = 0xFFE65451.toInt()
        for (y in 0 until 12) for (x in 0 until 32) pixels[y * 128 + x] = 0xFFA0CDCF.toInt()
        for (y in 0 until 12) for (x in 96 until 128) pixels[y * 128 + x] = 0xFFF7E5C8.toInt()
        val bitmap = Bitmap.createBitmap(pixels, 128, 128, Bitmap.Config.ARGB_8888)

        val palette = extractCoverTheme(bitmap)
        val hct = Hct.fromInt(palette.seed.toArgb())

        assertFalse(palette.monochrome)
        assertTrue("The red title should supply the hue, got ${hct.hue}", hct.hue < 45 || hct.hue > 340)
        assertTrue(hct.chroma >= 40)
    }

    @Test fun neutralCoverStaysNeutralOnAllThreePlayerSurfaces() {
        for (seed in listOf(Color.Black, Color(0xFF777777), Color.White)) for (dark in listOf(false, true)) {
            val colors = coverPlayerColorScheme(seed, dark)
            for (role in listOf(colors.surface, colors.onSurface, colors.secondaryContainer, colors.onSurfaceVariant)) {
                assertTrue("Neutral cover invented a hue: $role", Hct.fromInt(role.toArgb()).chroma < 5)
            }
        }
    }

    @Test fun transparentColorOutsideArtworkDoesNotChangeItsSeed() {
        val pixels = IntArray(100 * 100) { 0x0000FF00 }
        for (index in 0 until 4_000) pixels[index] = 0xFFE65451.toInt()
        val bitmap = Bitmap.createBitmap(pixels, 100, 100, Bitmap.Config.ARGB_8888)

        val palette = extractCoverTheme(bitmap)
        val hct = Hct.fromInt(palette.seed.toArgb())

        assertFalse(palette.monochrome)
        assertTrue(hct.hue < 45 || hct.hue > 340)
    }

    private fun assertReadable(context: String, background: Color, foreground: Color) {
        val a = background.luminance()
        val b = foreground.luminance()
        val ratio = (max(a, b) + .05f) / (min(a, b) + .05f)
        assertTrue("$context contrast=$ratio background=$background foreground=$foreground", ratio >= 4.5f)
    }
}
