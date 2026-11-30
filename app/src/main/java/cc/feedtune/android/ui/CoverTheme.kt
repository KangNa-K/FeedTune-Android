package cc.feedtune.android.ui

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.drawable.toBitmap
import coil.imageLoader
import coil.request.ImageRequest
import com.materialkolor.dynamiccolor.DynamicColor
import com.materialkolor.dynamiccolor.MaterialDynamicColors
import com.materialkolor.hct.Hct
import com.materialkolor.quantize.QuantizerCelebi
import com.materialkolor.scheme.SchemeMonochrome
import com.materialkolor.scheme.SchemeTonalSpot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Small software bitmap shared by the backdrop and palette; never retain full resolution art. */
internal data class CoverTheme(
    val seed: Color,
    val accents: List<Color>,
    val bitmap: Bitmap? = null,
    val monochrome: Boolean = false,
)
private val BrandSeed = Color(0xFFB94235)
private val DefaultCover = CoverTheme(BrandSeed, listOf(BrandSeed, Color(0xFF6A647E), Color(0xFF80724D)))
private val CoverCache = object : LruCache<String, CoverTheme>(12) {}

// Owned here, rather than coupling the theme to the shell's optional LocalCoverSeed contract.
internal object PlayerCoverTheme {
    var seed by mutableStateOf(DefaultCover.seed)
        private set
    fun publish(color: Color) { if (seed != color) seed = color }
}

@Composable
internal fun rememberCoverTheme(url: String?, publish: Boolean = true): State<CoverTheme> {
    val context = LocalContext.current.applicationContext
    // Navigation can recreate a mini, side, full or detail consumer. A cache hit must
    // already be present in its first composition, before any loading effect runs.
    val resolved = remember(url, context) {
        mutableStateOf(if (url.isNullOrBlank()) DefaultCover else CoverCache.get(url))
    }
    val previous = remember {
        val fallback = if (publish) {
            val seed = PlayerCoverTheme.seed
            DefaultCover.copy(seed = seed, accents = listOf(seed))
        } else DefaultCover
        mutableStateOf(fallback)
    }
    LaunchedEffect(url, context) {
        if (url.isNullOrBlank() || resolved.value != null) return@LaunchedEffect
        resolved.value = withContext(Dispatchers.IO) {
            try {
                val drawable = context.imageLoader.execute(
                    ImageRequest.Builder(context).data(url).size(128).allowHardware(false).build(),
                ).drawable ?: return@withContext null
                val bitmap = drawable.toBitmap(128, 128, Bitmap.Config.ARGB_8888)
                extractCoverTheme(bitmap).also { CoverCache.put(url, it) }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                null
            }
        }
    }
    // Keep the last palette while loading (or after a failed request). Only a result
    // owned by this URL may publish; an unresolved placeholder is never a new theme.
    val result = rememberUpdatedState(resolved.value ?: previous.value)
    SideEffect {
        resolved.value?.let { cover ->
            previous.value = cover
            if (publish) PlayerCoverTheme.publish(cover.seed)
        }
    }
    return result
}

/**
 * Celebi quantization and CirrusMusic's HCT scoring run off the composition thread.
 * Adapted from CirrusMusic ui/theme/cover_palette.cpp (MIT; res/raw/cirrus_notice.txt).
 */
internal fun extractCoverTheme(bitmap: Bitmap): CoverTheme {
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    val opaque = pixels.asSequence().filter { android.graphics.Color.alpha(it) >= 128 }
        .map { it or 0xFF000000.toInt() }.toList().toIntArray()
    if (opaque.isEmpty()) return DefaultCover.copy(bitmap = bitmap)
    val populations = QuantizerCelebi.quantize(opaque, 128)
    if (populations.isEmpty()) return DefaultCover.copy(bitmap = bitmap)

    val ranked = rankCoverColors(populations, desired = 4)
    val total = populations.values.sumOf(Int::toLong)
    var colorfulPixels = 0L
    var weightedTone = 0.0
    populations.forEach { (argb, count) ->
        val hct = Hct.fromInt(argb)
        weightedTone += hct.tone * count
        if (hct.chroma >= 15.0) colorfulPixels += count
    }
    val monochrome = total == 0L || colorfulPixels.toDouble() / total < .10
    val accents = ranked.map(::Color).ifEmpty { DefaultCover.accents }
    val seed = if (monochrome) {
        Color(Hct.from(0.0, 0.0, if (total == 0L) 50.0 else weightedTone / total.toDouble()).toInt())
    } else {
        accents.firstOrNull() ?: BrandSeed
    }
    return CoverTheme(seed, accents, bitmap, monochrome)
}

/** Cirrus-style hue scoring: ignore neutral hue noise, reward shared cover hues, and separate accents. */
private fun rankCoverColors(populations: Map<Int, Int>, desired: Int): List<Int> {
    data class Candidate(val argb: Int, val hct: Hct, val score: Double)

    val total = populations.values.sumOf { it.toDouble() }
    if (total <= 0.0) return emptyList()
    val colors = populations.map { (argb, count) -> Triple(argb, Hct.fromInt(argb), count) }
    val huePopulation = DoubleArray(360)
    colors.forEach { (_, hct, count) ->
        if (hct.chroma >= 5.0) huePopulation[Math.floorMod(hct.hue.toInt(), 360)] += count
    }
    val excitedPopulation = DoubleArray(360)
    for (hue in 0 until 360) {
        val share = huePopulation[hue] / total
        if (share == 0.0) continue
        for (offset in -14..15) excitedPopulation[Math.floorMod(hue + offset, 360)] += share
    }

    val scored = colors.map { (argb, hct, _) ->
        val hue = Math.floorMod((hct.hue + .5).toInt(), 360)
        val excitedShare = excitedPopulation[hue]
        val chromaWeight = if (hct.chroma < 48.0) .1 else .3
        val score = excitedShare * 100.0 * .7 + (hct.chroma - 48.0) * chromaWeight
        Candidate(argb, hct, score)
    }.sortedByDescending(Candidate::score)
    val filtered = scored.filter {
        it.hct.chroma >= 5.0 && excitedPopulation[Math.floorMod((it.hct.hue + .5).toInt(), 360)] > .01
    }
    // Cirrus retries the same ranking without the cut when the cover is near-gray.
    val rankedCandidates = filtered.ifEmpty { scored }
    var chosen = mutableListOf<Candidate>()
    for (minimumHueDistance in 90 downTo 15) {
        chosen = mutableListOf()
        rankedCandidates.forEach { candidate ->
            val near = chosen.any { existing ->
                val difference = kotlin.math.abs(candidate.hct.hue - existing.hct.hue)
                minOf(difference, 360.0 - difference) < minimumHueDistance
            }
            if (!near) chosen += candidate
            if (chosen.size == desired) return chosen.map(Candidate::argb)
        }
    }
    return chosen.map(Candidate::argb)
}

/** Actual Material HCT roles, shared by shell, mini, side and full player. */
internal fun coverColorScheme(seed: Color, dark: Boolean, expressive: Boolean = false): ColorScheme {
    val source = Hct.fromInt(seed.toArgb())
    val scheme = if (expressive && source.chroma < 5.0) SchemeMonochrome(source, dark, 0.0)
    else SchemeTonalSpot(source, dark, 0.0)
    val roles = MaterialDynamicColors()
    fun DynamicColor.color() = Color(getArgb(scheme))
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val neutralPlayer = expressive && source.chroma < 5.0
    val background = when {
        neutralPlayer -> Color(Hct.from(0.0, 0.0, if (dark) 26.0 else 91.0).toInt())
        expressive -> roles.primaryContainer.color()
        else -> roles.background.color()
    }
    val foreground = when {
        neutralPlayer -> Color(Hct.from(0.0, 0.0, if (dark) 95.0 else 12.0).toInt())
        expressive -> readableInk(background, roles.onPrimaryContainer.color())
        else -> roles.onSurface.color()
    }
    // PlayerTones.qml mixes sRGB channels, while Compose's lerp mixes in Oklab.
    val quietSurface = if (expressive) mixCoverTones(background, roles.surfaceContainerLowest.color(), .4f) else roles.surfaceContainerLow.color()
    val raised = if (expressive) mixCoverTones(background, foreground, .12f) else roles.secondaryContainer.color()
    val trayButton = if (expressive) mixCoverTones(quietSurface, foreground, .08f) else roles.surfaceContainerHigh.color()
    val secondaryInk = if (expressive) readableInkAcross(
        listOf(background, quietSurface, raised, trayButton), readableInkVariant(background, foreground),
    ) else roles.onSurfaceVariant.color()
    return base.copy(
        primary = if (expressive) foreground else roles.primary.color(),
        onPrimary = if (expressive) background else roles.onPrimary.color(),
        primaryContainer = if (neutralPlayer) background else roles.primaryContainer.color(),
        onPrimaryContainer = if (expressive) foreground else roles.onPrimaryContainer.color(),
        secondary = roles.secondary.color(), onSecondary = roles.onSecondary.color(),
        secondaryContainer = if (expressive) raised else roles.secondaryContainer.color(),
        onSecondaryContainer = if (expressive) foreground else roles.onSecondaryContainer.color(),
        tertiary = roles.tertiary.color(), onTertiary = roles.onTertiary.color(),
        tertiaryContainer = roles.tertiaryContainer.color(), onTertiaryContainer = roles.onTertiaryContainer.color(),
        background = background, onBackground = foreground, surface = background, onSurface = foreground,
        // Expressive players use primaryContainer as their surface. Its paired ink keeps
        // secondary labels readable there, including pale or highly saturated cover colors.
        surfaceVariant = roles.surfaceVariant.color(), onSurfaceVariant = secondaryInk,
        surfaceDim = roles.surfaceDim.color(), surfaceBright = roles.surfaceBright.color(),
        surfaceContainerLowest = if (expressive) quietSurface else roles.surfaceContainerLowest.color(),
        surfaceContainerLow = if (expressive) quietSurface else roles.surfaceContainerLow.color(),
        surfaceContainer = if (expressive) quietSurface else roles.surfaceContainer.color(),
        surfaceContainerHigh = if (expressive) quietSurface else roles.surfaceContainerHigh.color(),
        surfaceContainerHighest = if (expressive) trayButton else roles.surfaceContainerHighest.color(),
        outline = roles.outline.color(), outlineVariant = roles.outlineVariant.color(),
        inverseSurface = roles.inverseSurface.color(), inverseOnSurface = roles.inverseOnSurface.color(), inversePrimary = roles.inversePrimary.color(),
        surfaceTint = roles.surfaceTint.color(), scrim = roles.scrim.color(),
        error = roles.error.color(), onError = roles.onError.color(), errorContainer = roles.errorContainer.color(), onErrorContainer = roles.onErrorContainer.color(),
    )
}

/** Cover-seeded surface shared by the bottom mini player, right player pane and detail card. */
internal fun coverPlayerColorScheme(seed: Color, dark: Boolean): ColorScheme =
    coverColorScheme(seed, dark, expressive = true)

/** Cirrus Material page keeps real primary/onPrimary for selected and transport buttons. */
internal fun cirrusFullPlayerColorScheme(seed: Color, dark: Boolean): ColorScheme {
    val player = coverPlayerColorScheme(seed, dark)
    val roles = coverColorScheme(seed, dark)
    return player.copy(primary = roles.primary, onPrimary = roles.onPrimary,
        surfaceContainerLowest = roles.surfaceContainerLowest)
}

internal fun sidePlayerColorScheme(seed: Color, dark: Boolean): ColorScheme =
    coverPlayerColorScheme(seed, dark)

/** Keep the scheme's hue/chroma, adjusting only tone when a library role is too weak. */
private fun readableInk(background: Color, candidate: Color): Color {
    if (contrastRatio(background, candidate) >= 4.5f) return candidate
    val source = Hct.fromInt(candidate.toArgb())
    val backgroundIsLight = contrastRatio(background, Color.Black) >= contrastRatio(background, Color.White)
    val lower = if (backgroundIsLight) 0.0 else source.tone
    val upper = if (backgroundIsLight) source.tone else 100.0
    var best = if (backgroundIsLight) Color.Black else Color.White
    var low = lower
    var high = upper
    repeat(16) {
        val tone = (low + high) / 2.0
        val adjusted = Color(Hct.from(source.hue, source.chroma, tone).toInt())
        if (contrastRatio(background, adjusted) >= 4.5f) {
            best = adjusted
            if (backgroundIsLight) low = tone else high = tone
        } else if (backgroundIsLight) {
            high = tone
        } else {
            low = tone
        }
    }
    return best
}

/** Keep the Cirrus secondary-ink treatment while meeting normal small-text contrast. */
private fun readableInkVariant(background: Color, foreground: Color): Color {
    if (contrastRatio(background, mixCoverTones(background, foreground, .72f)) >= 4.5f) return mixCoverTones(background, foreground, .72f)
    var low = .72f
    var high = 1f
    repeat(12) {
        val middle = (low + high) / 2f
        if (contrastRatio(background, mixCoverTones(background, foreground, middle)) >= 4.5f) high = middle else low = middle
    }
    return mixCoverTones(background, foreground, high)
}

/** Opaque sRGB equivalent of Cirrus Theme.mix / an ink alpha composited over its surface. */
private fun mixCoverTones(background: Color, foreground: Color, amount: Float): Color = Color(
    red = background.red + (foreground.red - background.red) * amount,
    green = background.green + (foreground.green - background.green) * amount,
    blue = background.blue + (foreground.blue - background.blue) * amount,
)

private fun contrastRatio(background: Color, foreground: Color): Float {
    val high = maxOf(background.luminance(), foreground.luminance())
    val low = minOf(background.luminance(), foreground.luminance())
    return (high + .05f) / (low + .05f)
}

/** Labels occur on raised chips as well as the page; meet contrast on every containing surface. */
private fun readableInkAcross(backgrounds: List<Color>, foreground: Color): Color {
    if (backgrounds.all { contrastRatio(it, foreground) >= 4.5f }) return foreground
    val source = Hct.fromInt(foreground.toArgb())
    return (0..100).map { Color(Hct.from(source.hue, source.chroma, it.toDouble()).toInt()) }
        .filter { candidate -> backgrounds.all { contrastRatio(it, candidate) >= 4.5f } }
        .minByOrNull { kotlin.math.abs(Hct.fromInt(it.toArgb()).tone - source.tone) }
        ?: listOf(Color.Black, Color.White).maxBy { candidate -> backgrounds.minOf { contrastRatio(it, candidate) } }
}
