package cc.feedtune.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import cc.feedtune.android.core.PlaybackActions
import cc.feedtune.android.core.PlayerSnapshot
import kotlin.math.PI
import kotlin.math.sin

internal val PlayerProgressTrackHeight = 16.dp

@Composable
internal fun PlayerSeekThumb(width: Dp, height: Dp, color: Color) {
    // Material Slider reserves at least the track height for its top-aligned thumb slot.
    // Center small handles within that slot, so circles share the track's center line.
    Box(Modifier.heightIn(min = PlayerProgressTrackHeight), contentAlignment = Alignment.Center) {
        Box(Modifier.size(width, height).background(color, CircleShape).testTag("player_seek_thumb"))
    }
}

@Composable
internal fun WaveProgress(fraction: Float, wave: Boolean, running: Boolean, modifier: Modifier = Modifier, compact: Boolean = false, cirrus: Boolean = false) {
    val primary = MaterialTheme.colorScheme.primary
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = if (cirrus) .24f else .18f)
    var visible by remember { mutableStateOf(false) }
    val motion = LocalMotionPolicy.current.enabled
    // Cirrus WavySeek/WaveLine (MIT): mode-independent, 40dp / 20dp per second;
    // the mini player uses 32dp / 16dp per second. Pause and drag flatten the wave.
    val amplitude = animateFloatAsState(
        targetValue = if (wave && running && visible && motion) 1f else 0f,
        animationSpec = if (motion && wave && visible) MotionSettleSpring else snap(),
        label = "player_wave_amplitude",
    )
    val phase = rememberPlayerPhase(wave && visible && motion && running)
    val path = remember { Path() }
    Canvas(modifier.testTag("player_seek_track").onGloballyPositioned { coordinates ->
        val bounds = coordinates.boundsInWindow()
        visible = coordinates.isAttached && bounds.width > 0f && bounds.height > 0f
    }) {
        val stroke = (if (compact) 4.dp else 8.dp).toPx()
        val mid = size.height / 2
        val end = size.width * fraction.coerceIn(0f, 1f)
        if (!wave || amplitude.value <= .01f) {
            drawLine(track, Offset(end, mid), Offset(size.width, mid), stroke, StrokeCap.Round)
            if (end > 0f) drawLine(primary, Offset(0f, mid), Offset(end, mid), stroke, StrokeCap.Round)
        } else {
            // Long books can have less than one pixel of played progress. Animate the
            // whole track; color and the thumb still mark the exact playback position.
            path.rewind()
            val wavelength = (if (compact) 32.dp else 40.dp).toPx()
            val peak = (if (compact) 3.dp else 4.dp).toPx() * amplitude.value.coerceIn(0f, 1f)
            val taperWidth = 12.dp.toPx()
            var x = 0f
            fun point(x: Float): Float {
                // Flatten both ends and the thumb without moving any of them.
                val taper = minOf(x, size.width - x, kotlin.math.abs(end - x)).div(taperWidth).coerceIn(0f, 1f)
                return mid + sin((x / wavelength - phase.value * .5f) * (2 * PI).toFloat()) * peak * taper
            }
            while (x < size.width) {
                val y = point(x)
                if (x == 0f) path.moveTo(x, y) else path.lineTo(x, y)
                x += 2.dp.toPx()
            }
            path.lineTo(size.width, mid)
            val style = Stroke(stroke, cap = StrokeCap.Round)
            drawPath(path, track, style = style)
            if (end > 0f) clipRect(right = end) { drawPath(path, primary, style = style) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerSeekBar(state: PlayerSnapshot, playback: PlaybackActions, active: Boolean = true, tagged: Boolean = true, compact: Boolean = false, cirrus: Boolean = false) {
    var dragging by remember(state.episodeId) { mutableStateOf(false) }
    var dragged by remember(state.episodeId) { mutableFloatStateOf(0f) }
    var held by remember(state.episodeId) { mutableStateOf<Long?>(null) }
    LaunchedEffect(held) { if (held != null) { kotlinx.coroutines.delay(1500); held = null } }
    LaunchedEffect(state.positionMs) { held?.let { if (kotlin.math.abs(it - state.positionMs) <= 1000L) held = null } }
    val settings = LocalAppSettings.current
    val duration = state.durationMs.coerceAtLeast(0)
    val shownPosition = if (cirrus) held ?: state.positionMs else state.positionMs
    val fraction = if (dragging) dragged else if (duration > 0) (shownPosition.toDouble() / duration).toFloat().coerceIn(0f, 1f) else 0f
    val running = rememberPlayerMotion(active && !dragging, state.isPlaying)
    val wave = settings.miniWave
    val seek: @Composable () -> Unit = {
        Slider(
            value = fraction,
            onValueChange = { dragging = true; dragged = it },
            onValueChangeFinished = {
                if (dragging && duration > 0) {
                    val target = (dragged.toDouble() * duration).toLong().coerceIn(0, duration)
                    if (cirrus) held = target
                    playback.seekTo(target)
                }
                dragging = false
            },
            enabled = duration > 0 && (!cirrus || state.seekable),
            modifier = Modifier.fillMaxWidth().height(48.dp).then(if (tagged) Modifier.testTag("player_seek") else Modifier).semantics { contentDescription = "播放进度" },
            thumb = { PlayerSeekThumb(if (compact && !cirrus) 8.dp else 4.dp, if (cirrus) 32.dp else if (compact) 8.dp else 22.dp, MaterialTheme.colorScheme.primary) },
            track = {
                WaveProgress(fraction, wave, running, Modifier.fillMaxWidth().height(PlayerProgressTrackHeight), cirrus = cirrus)
            },
        )
    }
    val times: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            val position = if (dragging) (fraction.toDouble() * duration).toLong() else shownPosition
            Text(durationLabel(position), style = if (cirrus) MaterialTheme.typography.labelLarge else MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                when {
                    duration <= 0 -> "--:--"
                    settings.remainingTime -> "−${durationLabel((duration - position).coerceAtLeast(0))}"
                    else -> durationLabel(duration)
                }, style = if (cirrus) MaterialTheme.typography.labelLarge else MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (compact || cirrus) Box(Modifier.fillMaxWidth().height(56.dp)) {
        Box(Modifier.align(Alignment.TopCenter).fillMaxWidth()) { seek() }
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) { times() }
    } else Column { seek(); times() }
}
