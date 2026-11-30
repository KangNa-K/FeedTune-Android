package cc.feedtune.android.ui

import android.view.View
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/** Owned by one FeedTuneApp composition; never retains an Activity, View or LayoutCoordinates. */
internal class CirrusPlayerFlightRegistry {
    internal val panels = mutableStateListOf<CirrusFlightPanel>()
    internal val covers = mutableStateListOf<CirrusFlightCover>()
    internal var session by mutableStateOf<CirrusPlayerFlightSession?>(null)
    private var interaction = 0L

    internal fun touched(panel: CirrusFlightPanel) { panel.interaction = ++interaction }
}

internal val LocalCirrusPlayerFlightRegistry = staticCompositionLocalOf<CirrusPlayerFlightRegistry?> { null }
private val LocalCirrusPlayerFlightSession = staticCompositionLocalOf<CirrusPlayerFlightSession?> { null }
private data class CirrusPlayerEntrance(val progress: Float, val spatial: Boolean)
private val LocalCirrusPlayerEntrance = staticCompositionLocalOf<CirrusPlayerEntrance?> { null }

internal enum class CirrusEntranceGroup(val from: Float, val to: Float) {
    Toolbar(.12f, .65f),
    Heading(.25f, .72f),
    Controls(.4f, .9f),
    Secondary(.45f, 1f),
}

/** Shares the gesture's live progress, so every group reverses immediately with the cover. */
@Composable
internal fun Modifier.cirrusPlayerEntrance(group: CirrusEntranceGroup): Modifier {
    val entrance = LocalCirrusPlayerEntrance.current ?: return this
    val distance = with(LocalDensity.current) { 6.dp.toPx() }
    return graphicsLayer {
        val visible = if (entrance.spatial) segment(entrance.progress, group.from, group.to) else 1f
        alpha = visible
        translationY = if (entrance.spatial) distance * (1f - visible) else 0f
    }
}

// Test-only metadata, deliberately without accessibility labels or actions. Keep the flight
// marker on the actual overlay; the root diagnostics must never stand in for a flying cover.
internal val CirrusFlightStateKey = SemanticsPropertyKey<String>("CirrusFlightState")
internal val CirrusFlightProgressKey = SemanticsPropertyKey<Float>("CirrusFlightProgress")
internal val CirrusFlightCaptureKey = SemanticsPropertyKey<String>("CirrusFlightCapture")

internal data class CirrusFlightGeometry(val screen: Rect, val radius: Float)

internal class CirrusFlightPanel {
    var geometry by mutableStateOf<CirrusFlightGeometry?>(null)
    var color by mutableStateOf(Color.Transparent)
    var attached by mutableStateOf(false)
    var interaction by mutableLongStateOf(0L)
}

internal class CirrusFlightCover(val url: String?, val title: String, val layer: GraphicsLayer, val shaped: Boolean) {
    var geometry by mutableStateOf<CirrusFlightGeometry?>(null)
    var layoutWidth = 0
    var attached by mutableStateOf(false)
    var recorded by mutableStateOf(false)
    val drawable: Boolean get() = attached && recorded && !layer.isReleased
    fun matches(other: CirrusFlightCover): Boolean = url == other.url && title == other.title
}

internal data class CirrusFlightPath(
    val source: CirrusFlightCover,
    val target: CirrusFlightCover,
    val panel: CirrusFlightPanel,
    val sourceGeometry: CirrusFlightGeometry,
    val targetGeometry: CirrusFlightGeometry,
    val panelGeometry: CirrusFlightGeometry,
    val panelColor: Color,
) {
    val available: Boolean get() = source.attached && target.attached && panel.attached
}

/** A fresh instance for each full-player composition: a previous page cannot donate a target. */
internal class CirrusPlayerFlightSession(private val registry: CirrusPlayerFlightRegistry) {
    internal val targets = mutableStateListOf<CirrusFlightCover>()
    internal var root by mutableStateOf<Rect?>(null)
    internal var path by mutableStateOf<CirrusFlightPath?>(null)
    internal var flying by mutableStateOf(false)
    internal var prepared by mutableStateOf(false)
    private var captureAttempts by mutableIntStateOf(0)
    private var captureResult by mutableStateOf("pending")
    internal val availablePath: CirrusFlightPath? get() = path?.takeIf { it.available && root != null }

    internal fun capture(): Boolean {
        captureAttempts++
        // AnimatedContent can temporarily contain outgoing artwork as well. Prefer the latest
        // matching, visible registration and the panel actually pressed by the user.
        val candidates = targets.asReversed().flatMap { target ->
            val end = target.geometry ?: return@flatMap emptyList()
            if (!target.attached) return@flatMap emptyList()
            registry.covers.asReversed().mapNotNull { source ->
                val start = source.geometry ?: return@mapNotNull null
                if (!source.attached || !source.matches(target)) return@mapNotNull null
                val panel = registry.panels.filter {
                    it.attached && it.geometry?.screen?.contains(start.screen.center) == true
                }.maxWithOrNull(compareBy<CirrusFlightPanel> { it.interaction }
                    .thenBy { -(it.geometry!!.screen.width * it.geometry!!.screen.height) })
                    ?: return@mapNotNull null
                CirrusFlightPath(source, target, panel, start, end, panel.geometry!!, panel.color)
            }
        }
        path = candidates.maxByOrNull { it.panel.interaction }
        captureResult = when {
            root == null -> "no-root"
            registry.panels.none { it.attached && it.geometry != null } -> "no-source-panel"
            registry.covers.none { it.attached && it.geometry != null } -> "no-source-cover"
            targets.none { it.attached && it.geometry != null } -> "no-target-cover"
            path == null -> "no-matching-endpoints"
            else -> "ready"
        }
        return availablePath != null
    }

    internal fun diagnostics(): String {
        val panels = registry.panels.filter { it.attached && it.geometry != null }
        val sources = registry.covers.filter { it.attached && it.geometry != null }
        val ends = targets.filter { it.attached && it.geometry != null }
        val matchingSources = sources.filter { source -> ends.any(source::matches) }
        val contained = matchingSources.any { source ->
            panels.any { it.geometry!!.screen.contains(source.geometry!!.screen.center) }
        }
        // Include live counts as well as the last capture outcome: endpoints arriving after the
        // bounded preparation can then be distinguished from an identity/containment mismatch.
        return "attempts=$captureAttempts;result=$captureResult;root=${root != null};" +
            "panels=${panels.size}/${registry.panels.size};sources=${sources.size}/${registry.covers.size};" +
            "targets=${ends.size}/${targets.size};matches=${matchingSources.size};contained=$contained;" +
            "path=${availablePath != null}"
    }

    internal fun hides(cover: CirrusFlightCover): Boolean = flying && availablePath?.let {
        it.source === cover || it.target === cover
    } == true
}

@Composable
internal fun rememberCirrusPlayerFlight(): CirrusPlayerFlightSession? {
    val registry = LocalCirrusPlayerFlightRegistry.current
    val session = remember(registry) { registry?.let(::CirrusPlayerFlightSession) }
    DisposableEffect(registry, session) {
        if (registry != null && session != null) registry.session = session
        onDispose {
            session?.flying = false
            session?.path = null
            if (registry?.session === session) registry?.session = null
        }
    }
    return session
}

/** Attach to the mini Surface itself, after its outer padding. */
@Composable
internal fun Modifier.cirrusSourcePanel(): Modifier = cirrusSourcePanel(corner = null)

/** SidePlayer has a 24dp card rather than the mini player's 28/32dp capsule. */
@Composable
internal fun Modifier.cirrusSourcePanel(corner: Dp?): Modifier {
    val registry = LocalCirrusPlayerFlightRegistry.current ?: return this
    val panel = remember(registry) { CirrusFlightPanel() }
    val view = LocalView.current
    val density = LocalDensity.current
    val color = MaterialTheme.colorScheme.primaryContainer
    SideEffect { panel.color = color }
    DisposableEffect(registry, panel) {
        registry.panels.add(panel)
        onDispose { panel.attached = false; registry.panels.remove(panel) }
    }
    return onGloballyPositioned { coordinates ->
        val rect = coordinates.flightBounds(view)
        panel.attached = rect != null && coordinates.boundsInWindow().usable()
        panel.geometry = rect?.let {
            val miniCorner = if (it.width / density.density >= 760f && density.fontScale <= 1.3f) 32.dp else 28.dp
            val radius = with(density) { (corner ?: miniCorner).toPx() }
            CirrusFlightGeometry(it, minOf(radius, it.height / 2f))
        }
    }.pointerInput(registry, panel) {
        // Observe without consuming: the panel's own click, scroll and drag handlers keep control.
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.changes.any { it.pressed && !it.previousPressed }) registry.touched(panel)
            }
        }
    }
}

@Composable
internal fun Modifier.cirrusSourceCover(url: String?, title: String, corner: Dp, shaped: Boolean = false): Modifier =
    cirrusFlightCover(url, title, corner, target = false, shaped = shaped)

@Composable
internal fun Modifier.cirrusTargetCover(url: String?, title: String, corner: Dp): Modifier =
    cirrusFlightCover(url, title, corner, target = true, shaped = false)

@Composable
private fun Modifier.cirrusFlightCover(url: String?, title: String, corner: Dp, target: Boolean, shaped: Boolean): Modifier {
    val registry = LocalCirrusPlayerFlightRegistry.current ?: return this
    val session = LocalCirrusPlayerFlightSession.current
    if (target && session == null) return this
    val layer = rememberGraphicsLayer()
    val cover = remember(registry, session, url, title, shaped) { CirrusFlightCover(url, title, layer, shaped) }
    val view = LocalView.current
    val radius = with(LocalDensity.current) { corner.toPx() }
    SideEffect {
        // A corner-only state change need not trigger positioning (for example playback
        // changes while reduced motion keeps the cover at the same size).
        val geometry = cover.geometry
        if (geometry != null && cover.layoutWidth > 0) {
            cover.geometry = geometry.copy(radius = radius * geometry.screen.width / cover.layoutWidth)
        }
    }
    DisposableEffect(registry, session, cover, target) {
        val entries = if (target) session!!.targets else registry.covers
        entries.add(cover)
        onDispose { cover.attached = false; entries.remove(cover) }
    }
    return onGloballyPositioned { coordinates ->
        val rect = coordinates.flightBounds(view)
        cover.layoutWidth = coordinates.size.width
        cover.attached = rect != null && coordinates.boundsInWindow().usable()
        cover.geometry = rect?.let {
            // Artwork can already be scaled (paused Material cover is 92%). Corners scale too.
            val scale = if (coordinates.size.width > 0) it.width / coordinates.size.width else 1f
            CirrusFlightGeometry(it, radius * scale)
        }
    }.drawWithContent {
        // Keep recording while hidden: layout, semantics, async images and both endpoint masks
        // stay alive. Only the final draw is withheld during an actual, valid cover flight.
        layer.record { this@drawWithContent.drawContent() }
        if (!cover.recorded) cover.recorded = true
        val owner = if (target) session else registry.session
        if (owner?.hides(cover) != true) drawLayer(layer)
    }
}

/** Convert Activity and Dialog window coordinates to the same physical screen space. */
private fun LayoutCoordinates.flightBounds(view: View): Rect? {
    if (!isAttached || !view.isAttachedToWindow) return null
    val bounds = boundsInWindow(clipBounds = false)
    if (!bounds.usable()) return null
    val screen = IntArray(2)
    val window = IntArray(2)
    view.getLocationOnScreen(screen)
    view.getLocationInWindow(window)
    return bounds.translate(Offset((screen[0] - window[0]).toFloat(), (screen[1] - window[1]).toFloat()))
}

private fun Rect.usable(): Boolean = left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() && width > 0f && height > 0f
private fun segment(value: Float, from: Float, to: Float): Float = ((value - from) / (to - from)).coerceIn(0f, 1f)
private fun lerp(from: Float, to: Float, progress: Float): Float = from + (to - from) * progress
private fun Rect.toward(other: Rect, progress: Float): Rect = Rect(
    lerp(left, other.left, progress), lerp(top, other.top, progress),
    lerp(right, other.right, progress), lerp(bottom, other.bottom, progress),
)

private class CirrusPanelOutline(private val path: Path) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline = Outline.Generic(path)
}

/** The cover remains shared; metadata and controls join its live progress in small groups. */
@Composable
internal fun CirrusPlayerFlightFrame(
    session: CirrusPlayerFlightSession?,
    progress: Float,
    spatial: Boolean,
    transitioning: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val view = LocalView.current
    val density = LocalDensity.current
    val path = if (spatial) session?.availablePath else null
    val shared = path != null
    val p = progress.coerceIn(0f, 1f)
    val origin = session?.root?.topLeft ?: Offset.Zero
    val background = MaterialTheme.colorScheme.primaryContainer
    SideEffect { session?.flying = shared && transitioning }
    CompositionLocalProvider(
        LocalCirrusPlayerFlightSession provides session,
        LocalCirrusPlayerEntrance provides CirrusPlayerEntrance(p, spatial),
    ) {
        Box(modifier.fillMaxSize().onGloballyPositioned { session?.root = it.flightBounds(view) }
            .semantics {
                testTag = "cirrus_player_flight"
                this[CirrusFlightStateKey] = when {
                    session == null -> "no-registry"
                    !spatial -> "reduced-motion"
                    shared && transitioning -> "flying"
                    !session.prepared -> "preparing"
                    !shared -> "fallback"
                    else -> "settled"
                }
                this[CirrusFlightProgressKey] = progress
                this[CirrusFlightCaptureKey] = session?.diagnostics() ?: "no-session"
            }) {
            // Clip only drawing, not measurement: full Artwork is laid out at its final size
            // even when the expanding mini panel has not reached it yet.
            val panel = path?.panelGeometry?.screen?.translate(-origin)
            val root = session?.root
            val panelRect = if (panel != null && root != null) panel.toward(Rect(Offset.Zero, root.size), progress) else null
            val panelRadius = if (panelRect != null) minOf(
                panelRect.height.coerceAtLeast(0f) / 2f, lerp(path!!.panelGeometry.radius, 0f, p),
            ) else 0f
            val clip = panelRect?.takeIf { it.usable() }?.let {
                Path().apply { addRoundRect(RoundRect(it, CornerRadius(panelRadius))) }
            }
            val panelAlpha = if (shared) segment(p, 0f, .08f) else p
            val panelOutline = clip?.let { CirrusPanelOutline(it) }
            Canvas(Modifier.matchParentSize().graphicsLayer {
                alpha = panelAlpha
                if (panelOutline != null) {
                    shape = panelOutline
                    shadowElevation = with(density) { 3.dp.toPx() } * (1f - segment(p, .1f, .4f))
                }
            }) {
                if (clip != null) clipPath(clip) {
                    drawRect(background)
                    drawRect(path!!.panelColor, alpha = 1f - segment(p, 0f, .5f))
                } else drawRect(background)
            }
            Box(Modifier.fillMaxSize().graphicsLayer {
                alpha = when {
                    !spatial -> p
                    else -> if (shared) panelAlpha else p
                }
                transformOrigin = TransformOrigin(.5f, 1f)
                translationY = when {
                    // Before capture, measure Artwork at its final position, not the fallback's
                    // translated position. Otherwise the flight would land 48dp too low.
                    spatial && !shared && session?.prepared != false -> with(density) { 48.dp.toPx() } * (1f - p)
                    else -> 0f
                }
            }.drawWithContent {
                if (clip != null) clipPath(clip) { this@drawWithContent.drawContent() }
                else drawContent()
            }, content = content)
            if (path != null && transitioning) CirrusFlyingCover(path, origin, progress)
        }
    }
}

@Composable
private fun BoxScope.CirrusFlyingCover(path: CirrusFlightPath, origin: Offset, progress: Float) {
    val density = LocalDensity.current
    val p = progress.coerceIn(0f, 1f)
    val rect = path.sourceGeometry.screen.toward(path.targetGeometry.screen, progress).translate(-origin)
    if (!rect.usable()) return
    val source = path.source
    val target = path.target
    // A recorded cookie/rotated shape fades to an ordinary interpolated rounded cover, then
    // to the actual target Artwork. This also preserves loaded image pixels at both handoffs.
    val sourceAlpha = if (source.shaped && source.drawable) 1f - segment(p, 0f, .4f) else 0f
    val targetAlpha = if (target.shaped && target.drawable) segment(p, .6f, 1f) else 0f
    val middleAlpha = (1f - sourceAlpha) * (1f - targetAlpha)
    val start = path.sourceGeometry
    val end = path.targetGeometry
    val normalizedRadius = lerp(start.radius / start.screen.width, end.radius / end.screen.width, p)
    Box(Modifier.matchParentSize().clearAndSetSemantics {
        // A following testTag modifier would be erased when this node's semantics collapse,
        // including in the unmerged tree. Set it inside the clearing block instead.
        testTag = "cirrus_cover_flight"
        this[CirrusFlightProgressKey] = progress
    }) {
        Canvas(Modifier.matchParentSize()) { drawCapturedCover(source, rect, sourceAlpha) }
        // Keep decoding/layout size fixed throughout the flight; only the draw transform moves.
        Artwork(target.url, target.title, Modifier.requiredSize(
            with(density) { end.screen.width.toDp() }, with(density) { end.screen.height.toDp() },
        ).graphicsLayer {
            transformOrigin = TransformOrigin(0f, 0f)
            translationX = rect.left
            translationY = rect.top
            scaleX = rect.width / end.screen.width
            scaleY = rect.height / end.screen.height
            alpha = middleAlpha
        }, corner = with(density) { (end.screen.width * normalizedRadius).toDp() })
        Canvas(Modifier.matchParentSize()) { drawCapturedCover(target, rect, targetAlpha) }
    }
}

private fun DrawScope.drawCapturedCover(cover: CirrusFlightCover, rect: Rect, alpha: Float) {
    if (alpha <= 0f || !cover.drawable) return
    val size = cover.layer.size
    if (size.width <= 0 || size.height <= 0) return
    val paint = Paint().apply { this.alpha = alpha }
    drawIntoCanvas { it.saveLayer(rect, paint) }
    withTransform({
        translate(rect.left, rect.top)
        scale(rect.width / size.width, rect.height / size.height, pivot = Offset.Zero)
    }) { drawLayer(cover.layer) }
    drawIntoCanvas { it.restore() }
}
