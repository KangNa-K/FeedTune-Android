package cc.feedtune.android.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.drawable.toBitmap
import coil.imageLoader
import coil.request.ImageRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.pow

private val PendingArtworkFallback = Color(.18f, .18f, .18f)
private val PendingArtworkColors = LruCache<String, Color>(48)

@Composable
internal fun rememberPendingCardBackground(url: String?): State<Color> {
    val context = LocalContext.current.applicationContext
    return produceState(PendingArtworkFallback, url, context) {
        value = PendingArtworkFallback
        if (url.isNullOrBlank()) return@produceState
        value = PendingArtworkColors.get(url) ?: withContext(Dispatchers.IO) {
            try {
                val drawable = context.imageLoader.execute(
                    ImageRequest.Builder(context).data(url).size(128).allowHardware(false).build(),
                ).drawable ?: return@withContext PendingArtworkFallback
                pendingCardBackground(drawable.toBitmap()).also { PendingArtworkColors.put(url, it) }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                PendingArtworkFallback
            }
        }
    }
}

/** Match iOS PendingCardArtworkSurface, independently of the player's HCT theme. */
private fun pendingCardBackground(source: Bitmap): Color {
    val side = minOf(source.width, source.height)
    val left = (source.width - side) / 2
    val top = (source.height - side) / 2
    val sample = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
    val pixels = IntArray(48 * 48)
    try {
        Canvas(sample).drawBitmap(
            source, Rect(left, top, left + side, top + side), Rect(0, 0, 48, 48),
            Paint(Paint.FILTER_BITMAP_FLAG),
        )
        sample.getPixels(pixels, 0, 48, 0, 0, 48, 48)
    } finally {
        sample.recycle()
    }
    val bins = IntArray(4096)
    val vividBins = IntArray(4096)
    pixels.forEach { pixel ->
        val alpha = android.graphics.Color.alpha(pixel)
        if (alpha > 20) {
            // iOS samples premultiplied RGBA; Bitmap.getPixels returns straight RGB.
            val red = (android.graphics.Color.red(pixel) * alpha / 255) shr 4
            val green = (android.graphics.Color.green(pixel) * alpha / 255) shr 4
            val blue = (android.graphics.Color.blue(pixel) * alpha / 255) shr 4
            val key = (red shl 8) or (green shl 4) or blue
            bins[key]++
            val brightness = (red * 299 + green * 587 + blue * 114) / 1000
            if (maxOf(red, green, blue) - minOf(red, green, blue) >= 2 && brightness in 1..14) {
                vividBins[key]++
            }
        }
    }
    val candidates = if (vividBins.any { it > 0 }) vividBins else bins
    val key = candidates.indices.maxBy { candidates[it] }
    val dominant = if (candidates[key] == 0) Color(.76f, .75f, .73f) else Color(
        (((key shr 8) and 15) * 16 + 8) / 255f,
        (((key shr 4) and 15) * 16 + 8) / 255f,
        ((key and 15) * 16 + 8) / 255f,
    )
    val hsv = FloatArray(3)
    android.graphics.Color.RGBToHSV(
        (dominant.red * 255).toInt(), (dominant.green * 255).toInt(), (dominant.blue * 255).toInt(), hsv,
    )
    val softened = Color.hsv(hsv[0], hsv[1] * .78f, hsv[2])
    val luminance = softened.luminance()
    val scale = if (luminance > .30f) (.30f / luminance).pow(1f / 2.2f) else 1f
    return Color(softened.red * scale, softened.green * scale, softened.blue * scale)
}

internal fun Modifier.pendingCardScrim(color: Color): Modifier = drawWithCache {
    // Artwork stays square at the top; the card may be taller in a fitted dashboard.
    val artworkBottom = minOf(size.width, size.height)
    val brush = Brush.verticalGradient(
        0f to color.copy(alpha = 0f),
        .18f to color.copy(alpha = .12f),
        .40f to color.copy(alpha = .42f),
        .64f to color.copy(alpha = .78f),
        .84f to color.copy(alpha = .96f),
        1f to color,
        startY = artworkBottom * .52f,
        endY = artworkBottom,
    )
    val diffusion = Brush.radialGradient(
        colors = listOf(lerp(color, Color.White, .22f).copy(alpha = .45f), Color.Transparent),
        center = Offset(size.width * .15f, size.height + size.width * .12f),
        radius = maxOf(size.width * .9f, size.height - artworkBottom),
    )
    onDrawBehind {
        drawRect(brush)
        drawRect(diffusion)
    }
}
