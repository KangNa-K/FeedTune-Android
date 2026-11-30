package cc.feedtune.android.ui

import android.animation.ValueAnimator
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext

internal val PlayerEaseOut = CubicBezierEasing(.23f, 1f, .32f, 1f)
internal const val PlayerEffectDuration = 200
internal const val MotionNavigationDuration = 180
internal const val MotionPanelDuration = 240
internal const val MotionFadeDuration = 100

internal val LocalMotionPolicy = staticCompositionLocalOf { MotionPolicy(systemAnimations = true, reduced = false) }
internal const val MotionStateDuration = 140
internal const val MotionPressDuration = 100
internal const val MotionReleaseDuration = 160
internal val MotionPanelSlide = 24.dp

internal val MotionPressSpring = spring<Float>(
    dampingRatio = Spring.DampingRatioMediumBouncy,
    stiffness = Spring.StiffnessMediumLow,
)

internal val MotionSettleSpring = spring<Float>(
    dampingRatio = Spring.DampingRatioLowBouncy,
    stiffness = Spring.StiffnessMedium,
)

@Composable
internal fun motionListFadeSpec(): FiniteAnimationSpec<Float> =
    tween(MotionFadeDuration, easing = PlayerEaseOut)

@Composable
internal fun motionListPlacementSpec(): FiniteAnimationSpec<IntOffset> =
    if (LocalMotionPolicy.current.enabled) {
        spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)
    } else snap()

@Immutable
internal data class MotionPolicy(
    val systemAnimations: Boolean,
    val reduced: Boolean,
) {
    val enabled: Boolean get() = systemAnimations && !reduced
    // Structural motion is removed in reduced-motion mode. Short fades remain
    // available for state changes that would otherwise look like a visual jump.
    val stateDuration: Int get() = if (enabled) MotionStateDuration else MotionFadeDuration
    val navigationDuration: Int get() = if (enabled) MotionNavigationDuration else 0
    val panelDuration: Int get() = if (enabled) MotionPanelDuration else 0
}

@Composable
internal fun rememberMotionPolicy(): MotionPolicy {
    val systemAnimations = rememberSystemAnimatorEnabled()
    val reduced = LocalAppSettings.current.reducedMotion || !systemAnimations
    return remember(systemAnimations, reduced) { MotionPolicy(systemAnimations, reduced) }
}

/** A single press layer for semantic cards and primary controls. */
@Composable
internal fun Modifier.motionPress(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
): Modifier {
    val policy = LocalMotionPolicy.current
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (enabled && policy.enabled && pressed) .98f else 1f,
        animationSpec = if (policy.enabled) {
            tween(if (pressed) MotionPressDuration else MotionReleaseDuration, easing = PlayerEaseOut)
        } else snap(),
        label = "motion_press",
    )
    return this
        .graphicsLayer { scaleX = scale; scaleY = scale }
}

@Composable
internal fun rememberSystemAnimatorEnabled(): Boolean {
    val context = LocalContext.current
    var animatorEnabled by remember { mutableStateOf(ValueAnimator.areAnimatorsEnabled()) }
    DisposableEffect(context) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { animatorEnabled = ValueAnimator.areAnimatorsEnabled() }
        }
        val resolver = context.contentResolver
        resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return animatorEnabled
}

@Composable
internal fun rememberPlayerMotion(active: Boolean, playing: Boolean): Boolean {
    val policy = LocalMotionPolicy.current
    // Observe lifecycle events even below STARTED, so stopping the host cancels frame producers.
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    return active && playing && policy.enabled &&
        LocalWindowInfo.current.isWindowFocused && lifecycle.isAtLeast(Lifecycle.State.RESUMED)
}

/** No infinite transition remains scheduled when paused, hidden, backgrounded or motion is disabled. */
@Composable
internal fun rememberPlayerPhase(running: Boolean, speed: Float = 1f): State<Float> {
    val phase = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(running, speed) {
        if (!running) return@LaunchedEffect
        var previous = 0L
        while (coroutineContext.isActive) {
            withFrameNanos { now ->
                if (previous != 0L) {
                    phase.floatValue = (phase.floatValue + ((now - previous).coerceAtMost(64_000_000) / 1_000_000_000f) * speed.coerceIn(.1f, 3f)) % 3600f
                }
                previous = now
            }
        }
    }
    return phase
}
