package cc.feedtune.android.ui

import android.view.WindowManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.DialogWindowProvider
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** The player has an independent theme, so the dialog must also own system-bar icon contrast. */
@Composable
internal fun PlayerSystemBars(dark: Boolean) {
    // Keep the dialog transparent so the expansion/dismissal still reveals the library.
    ThemeSystemBars(dark, Color.Transparent)
}

/** Buttons and gestures drive the same expansion, including Material's shared cover. */
@Composable
internal fun PlayerExpansion(
    closing: Boolean,
    onCloseRequest: () -> Unit,
    onClosed: () -> Unit,
    content: @Composable (dragToDismiss: Modifier) -> Unit,
) {
    val progress = remember { Animatable(0f) }
    val flight = rememberCirrusPlayerFlight()
    val scope = rememberCoroutineScope()
    val motionPolicy = LocalMotionPolicy.current
    val spatial = motionPolicy.enabled
    val duration = if (motionPolicy.enabled) motionPolicy.panelDuration else motionPolicy.stateDuration
    val currentOnClosed by rememberUpdatedState(onClosed)
    val currentRequestClose by rememberUpdatedState(onCloseRequest)
    val latestClosing by rememberUpdatedState(closing)
    val currentDuration by rememberUpdatedState(duration)
    val currentSpatial by rememberUpdatedState(spatial)
    var dragging by remember { mutableStateOf(false) }
    var dragAmount by remember { mutableFloatStateOf(0f) }
    var dragStartProgress by remember { mutableFloatStateOf(1f) }
    var settleJob by remember { mutableStateOf<Job?>(null) }
    var closeInitialVelocity by remember { mutableFloatStateOf(0f) }

    // The Compose transition owns timing; a second platform window animation would fight it.
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.parent as? DialogWindowProvider)?.window
        val oldAnimations = window?.attributes?.windowAnimations
        val oldDim = window?.attributes?.dimAmount
        val oldFlags = window?.attributes?.flags
        window?.setWindowAnimations(0)
        window?.setDimAmount(0f)
        window?.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        onDispose {
            if (oldAnimations != null) window.setWindowAnimations(oldAnimations)
            if (oldDim != null) window.setDimAmount(oldDim)
            if (oldFlags != null && oldFlags and WindowManager.LayoutParams.FLAG_DIM_BEHIND != 0) window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
    }
    LaunchedEffect(closing, duration) {
        settleJob?.cancel()
        if (dragging) {
            progress.snapTo((dragStartProgress - dragAmount).coerceIn(0f, 1f))
            dragging = false
        }
        if (spatial && flight != null) {
            if (!flight.prepared) {
                // The Dialog and the final-sized Artwork must both have laid out. Never wait
                // indefinitely for a cover: narrow lyrics intentionally has no target.
                var previousTarget: CirrusFlightGeometry? = null
                var stableFrames = 0
                for (frame in 0 until 5) {
                    withFrameNanos { }
                    if (flight.capture()) {
                        val target = flight.path?.targetGeometry
                        stableFrames = if (target == previousTarget) stableFrames + 1 else 0
                        previousTarget = target
                        // The measured controls can resize the cover after the first layout.
                        if (frame >= 2 && stableFrames >= 1) break
                    }
                }
                flight.prepared = true
            } else if (closing && progress.value >= .999f) {
                // Re-read after resizing, scrolling, song swaps or docking while fully open.
                // An interrupted opening instead keeps its original path for continuity.
                flight.capture()
            }
        }
        // Retarget from the present value on reverse, repeated dismissal or a motion-setting change.
        val initialCloseVelocity = closeInitialVelocity
        closeInitialVelocity = 0f
        if (spatial) {
            progress.animateTo(
                if (closing) 0f else 1f,
                spring(dampingRatio = .8f, stiffness = if (closing) 380f else 200f, visibilityThreshold = .001f),
                initialVelocity = if (closing) initialCloseVelocity else progress.velocity,
            )
        } else {
            progress.animateTo(if (closing) 0f else 1f, tween(duration, easing = PlayerEaseOut))
        }
        if (closing) currentOnClosed()
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val availableHeight = maxHeight
        val heightPx = with(LocalDensity.current) { availableHeight.toPx() }.coerceAtLeast(1f)
        val velocityThreshold = with(LocalDensity.current) { 800f * density }
        val shown = if (dragging) (dragStartProgress - dragAmount).coerceIn(0f, 1f) else progress.value
        val gesture = if (!closing) Modifier.pointerInput(heightPx, velocityThreshold) {
            val velocity = VelocityTracker()
            fun settle(dismiss: Boolean, releaseVelocity: Float = 0f) {
                val start = (dragStartProgress - dragAmount).coerceIn(0f, 1f)
                settleJob?.cancel()
                settleJob = scope.launch {
                    progress.snapTo(start)
                    dragging = false
                    if (dismiss) {
                        closeInitialVelocity = if (currentSpatial) -releaseVelocity / heightPx else 0f
                        currentRequestClose()
                    } else if (!latestClosing) {
                        if (currentSpatial) progress.animateTo(
                            1f,
                            spring(dampingRatio = Spring.DampingRatioLowBouncy, stiffness = Spring.StiffnessMedium),
                            initialVelocity = -releaseVelocity / heightPx,
                        ) else progress.animateTo(1f, tween(currentDuration, easing = PlayerEaseOut))
                    }
                }
            }
            detectVerticalDragGestures(
                onDragStart = {
                    settleJob?.cancel()
                    velocity.resetTracking()
                    dragStartProgress = progress.value
                    dragAmount = 0f
                    // Capture only at rest, just as the collapse button does. A resumed drag
                    // keeps its existing endpoints so interrupting a spring cannot jump.
                    if (currentSpatial && dragStartProgress >= .999f) flight?.capture()
                    dragging = true
                    scope.launch { progress.stop() }
                },
                onDragCancel = { settle(false) },
                onDragEnd = {
                    val releaseVelocity = velocity.calculateVelocity().y
                    settle(dragAmount > .16f || (dragAmount > 0f && releaseVelocity > velocityThreshold), releaseVelocity)
                },
                onVerticalDrag = { change, amount ->
                    velocity.addPosition(change.uptimeMillis, change.position)
                    dragAmount = (dragAmount + amount / heightPx).coerceIn(0f, 1f)
                    change.consume()
                },
            )
        } else Modifier
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .25f * shown.coerceIn(0f, 1f)))) {
            val accessibility = if (closing) Modifier.semantics { hideFromAccessibility() } else Modifier
            CirrusPlayerFlightFrame(
                session = flight,
                progress = shown,
                spatial = spatial,
                transitioning = dragging || progress.isRunning || shown > .001f && shown < .999f,
                modifier = accessibility,
            ) { content(gesture) }
        }
    }
}
