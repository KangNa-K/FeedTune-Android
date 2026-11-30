package cc.feedtune.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Lyrics
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import cc.feedtune.android.core.EpisodeDocument
import cc.feedtune.android.core.PlaybackActions
import cc.feedtune.android.core.PlayerSnapshot
import cc.feedtune.android.core.TextCue
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/*
 * Adapted from CirrusMusic (MIT, copyright 2026 guang233), commit
 * fb22d386e74a5eca2c237f1d5d000a4e1110285f, ui/player/LyricsView.qml,
 * LyricLine.qml, LyricSegment.qml, InterludeDots.qml and ui/theme/tokens.cpp.
 * Full license: res/raw/cirrus_notice.txt.
 *
 * Keep only visible Compose rows, rather than the QML Repeater's whole track.
 * TextCue has no ruby ranges: romanization is a separate wrapping row. Interlude
 * gaps require real endpoints; the timeline's inferred ends are never evidence.
 */
private const val CirrusAnchor = .3f
private const val CirrusBrowseTimeout = 3_000L
private const val CirrusWaterfallDelay = 24L
private const val CirrusSpatialStiffness = 380f
private const val CirrusSpatialDamping = .8f
private const val CirrusEffectsStiffness = 1_600f
// tokens.cpp defaultEffects: the unit spring settles at 0.001 in 231 ms.
private const val CirrusJumpFadeDuration = 231
private val CirrusOutCubic = Easing { t -> 1f - (1f - t) * (1f - t) * (1f - t) }

@Composable
internal fun CirrusLyrics(
    document: EpisodeDocument,
    state: PlayerSnapshot,
    playback: PlaybackActions,
    active: Boolean,
    modifier: Modifier = Modifier,
    expressive: Boolean = true,
) {
    // Reset every controller, lazy-list saveable key, timer and pending seek on song changes.
    key(document.episodeId) {
        CirrusLyricsContent(document, state, playback, active, modifier, expressive)
    }
}

@Composable
private fun CirrusLyricsContent(
    document: EpisodeDocument,
    state: PlayerSnapshot,
    playback: PlaybackActions,
    active: Boolean,
    modifier: Modifier,
    expressive: Boolean,
) {
    val settings = LocalAppSettings.current
    val context = LocalContext.current
    val density = LocalDensity.current
    val list = rememberLazyListState()
    val timeline = remember(document.cues) { CirrusLyricTimeline(document.cues) }
    val plain = timeline.plain
    var browsing by remember { mutableStateOf(false) }
    var browseRevision by remember { mutableIntStateOf(0) }
    var returnRevision by remember { mutableIntStateOf(0) }
    var keyboardIndex by remember { mutableIntStateOf(-1) }
    var keyboardFocus by remember { mutableStateOf(false) }
    var menuIndex by remember { mutableStateOf<Int?>(null) }
    val keyboardFocusRequester = remember { FocusRequester() }
    var pendingSeek by remember { mutableStateOf<CirrusLyricSeek?>(null) }
    var visible by remember { mutableStateOf(false) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    var layoutRevision by remember { mutableIntStateOf(0) }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    // A focusable menu is our own window, not the player going into the background.
    val foreground = active && visible && (LocalWindowInfo.current.isWindowFocused || menuIndex != null) &&
        lifecycle.isAtLeast(Lifecycle.State.RESUMED) && state.episodeId == document.episodeId
    val motion = foreground && LocalMotionPolicy.current.enabled && !settings.reducedMotion
    val hasVisibleWords by remember(list, document.cues) {
        derivedStateOf {
            list.layoutInfo.visibleItemsInfo.any {
                document.cues.getOrNull(it.index)?.let { cue ->
                    cue.startMs >= 0 && timedWordSpans(cue).isNotEmpty()
                } == true
            }
        }
    }
    val hasVisibleInterlude by remember(list, timeline, state.positionMs, document.offsetMs) {
        derivedStateOf {
            val gap = timeline.at(state.positionMs - document.offsetMs).interlude
            gap != null && list.layoutInfo.visibleItemsInfo.any { it.index == gap.index }
        }
    }
    // Reduced motion snaps row effects and disables word lift/scale; real fill still follows time.
    // This is the only repeating clock, and it is stopped offscreen, paused or backgrounded.
    val clock = rememberUpdatedState(
        rememberTextClock(
            state,
            foreground && state.isPlaying && !state.isBuffering &&
                ((settings.wordHighlight && hasVisibleWords) || hasVisibleInterlude),
        ) - document.offsetMs,
    )
    val selection by remember(timeline, clock) { derivedStateOf { timeline.at(clock.value) } }
    val anchor = pendingSeek?.index ?: selection.anchor
    val dragged by list.interactionSource.collectIsDraggedAsState()
    val scrolling by remember { derivedStateOf { list.isScrollInProgress } }
    val browser = remember(plain) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (!plain && source == NestedScrollSource.UserInput && available.y != 0f) {
                    browsing = true
                    browseRevision++
                }
                if (source == NestedScrollSource.UserInput && available.y != 0f) keyboardIndex = -1
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(list, plain) {
        list.interactionSource.interactions.collect {
            if (!plain && it is DragInteraction.Start) {
                browsing = true
                browseRevision++
            }
            if (it is DragInteraction.Start) keyboardIndex = -1
        }
    }
    LaunchedEffect(foreground, plain, browsing, dragged, scrolling, browseRevision, menuIndex) {
        if (foreground && !plain && browsing && !dragged && !scrolling && menuIndex == null) {
            // Start after the fling settles, not three seconds after the first touch.
            delay(CirrusBrowseTimeout)
            browsing = false
            keyboardIndex = -1
            returnRevision++
        }
    }
    LaunchedEffect(active, visible, lifecycle, state.episodeId, document.episodeId) {
        // Popup dismissal briefly changes window focus; that must not discard browsing.
        if (!active || !visible || !lifecycle.isAtLeast(Lifecycle.State.RESUMED) ||
            state.episodeId != document.episodeId
        ) {
            browsing = false
            pendingSeek = null
            keyboardIndex = -1
            menuIndex = null
        }
    }
    LaunchedEffect(document.cues) {
        keyboardIndex = -1
        menuIndex = null
    }
    LaunchedEffect(pendingSeek) {
        if (pendingSeek != null) {
            delay(1_500)
            pendingSeek = null
        }
    }
    LaunchedEffect(state.positionMs, pendingSeek) {
        val request = pendingSeek ?: return@LaunchedEffect
        if (abs(state.positionMs - request.positionMs) <= 800 &&
            (state.positionMs != request.observedMs || abs(request.positionMs - request.observedMs) <= 50)
        ) pendingSeek = null
    }

    val fontSize = (settings.playerLyricSize.takeIf { it.isFinite() } ?: 40f).coerceIn(16f, 96f)
    val spacing = (settings.playerLyricSpacing.takeIf { it.isFinite() } ?: 9f).coerceIn(0f, 20f)
    val alignment = settings.playerLyricAlign.coerceIn(0, 2)
    val lineStyle = MaterialTheme.typography.headlineSmall.copy(
        fontSize = fontSize.sp,
        lineHeight = TextUnit.Unspecified,
        fontWeight = FontWeight(settings.playerLyricWeight.coerceIn(100, 900)),
        textAlign = when (alignment) { 1 -> TextAlign.Center; 2 -> TextAlign.Right; else -> TextAlign.Left },
    )
    // Geometry, including family/weight/density, participates in the snap key.
    val geometry = listOf(
        viewport, density.density, density.fontScale, lineStyle, spacing, layoutRevision,
        settings.showRomanization, settings.showTranslation, document.cues,
    )
    val controller = remember { CirrusLyricController() }
    var flight by remember { mutableStateOf(CirrusLyricFlight()) }
    val following = !plain && !browsing && menuIndex == null
    val trackAlpha = remember(flight.serial) { Animatable(if (flight.jump) 0f else 1f) }
    val blockGlide = remember(flight.serial) { Animatable(flight.blockOffset) }
    LaunchedEffect(trackAlpha, motion, following) {
        if (motion && following && flight.jump) {
            trackAlpha.animateTo(1f, tween(CirrusJumpFadeDuration, easing = CirrusOutCubic))
        } else trackAlpha.snapTo(1f)
    }
    LaunchedEffect(blockGlide, motion, following) {
        if (motion && following && blockGlide.value != 0f) {
            blockGlide.animateTo(0f, spring(dampingRatio = CirrusSpatialDamping, stiffness = CirrusSpatialStiffness))
        } else blockGlide.snapTo(0f)
    }
    LaunchedEffect(keyboardIndex, foreground, geometry, menuIndex) {
        // Subcomposition can launch effects during measure; scrollToItem forces remeasurement.
        withFrameNanos { }
        if (foreground && menuIndex == null && keyboardIndex in document.cues.indices) {
            // QML moveKey() browses immediately; it does not seek or animate over intervening rows.
            list.scrollToItem(keyboardIndex, 0)
        }
    }
    LaunchedEffect(anchor, following, foreground, motion, geometry, document.offsetMs, returnRevision, expressive) {
        // Leave the current measure pass before sampling offsets or forcing the next layout.
        withFrameNanos { }
        if (!foreground || viewport.height <= 0 || document.cues.isEmpty()) {
            controller.lastAnchor = -1
            flight = CirrusLyricFlight(flight.serial + 1)
            return@LaunchedEffect
        }
        if (!following) {
            // Browsing freezes the source anchor. Keep it for a subsequent Enter/click seek.
            flight = CirrusLyricFlight(flight.serial + 1)
            return@LaunchedEffect
        }
        val target = anchor.coerceIn(document.cues.indices)
        val oldItems = list.layoutInfo.visibleItemsInfo
        val oldOffsets = oldItems.associate {
            it.index to (it.offset + blockGlide.value + (controller.glides[it.index]?.value ?: 0f))
        }
        val oldTarget = oldItems.firstOrNull { it.index == target }
        val adjacent = controller.lastAnchor >= 0 && abs(target - controller.lastAnchor) in 1..2
        val sameGeometry = controller.geometry == geometry
        val animate = motion && sameGeometry && oldTarget != null &&
            (adjacent || controller.returnRevision != returnRevision)
        // beforeContentPadding is the anchor itself. Lazy item offsets exclude it:
        // offset 0 places the row at 30% (a negative offset would double the inset).
        list.scrollToItem(target, 0)
        val newItems = list.layoutInfo.visibleItemsInfo
        val measuredDelta = newItems.firstOrNull { it.index == target }?.let { after ->
            oldOffsets[target]?.minus(after.offset)
        } ?: newItems.firstNotNullOfOrNull { item -> oldOffsets[item.index]?.minus(item.offset) }
        val jumpOffset = cirrusLyricJumpOffset(
            controller.lastAnchor, target, viewport.height, motion && sameGeometry, measuredDelta,
        )
        val blockDelta = measuredDelta ?: 0f
        flight = CirrusLyricFlight(
            serial = flight.serial + 1,
            anchor = target,
            jump = jumpOffset != null,
            // Spoken transcripts move as one readable block; music can trail nearby lines.
            blockOffset = jumpOffset ?: if (animate && !expressive) blockDelta else 0f,
            offsets = if (animate && expressive && jumpOffset == null) newItems.associate { item ->
                val delta = oldOffsets[item.index]?.minus(item.offset) ?: blockDelta
                item.index to if (adjacent) delta else delta.coerceIn(-viewport.height * .6f, viewport.height * .6f)
            } else emptyMap(),
        )
        // Position directly, then fade/slide the new block without traversing distant rows.
        controller.lastAnchor = target
        controller.geometry = geometry
        controller.returnRevision = returnRevision
    }

    val fontPx = with(density) { fontSize.sp.toPx() }
    val viewportDp = with(density) { viewport.height.toDp() }
    val glowOpacity = if (playerDarkTheme(settings.playerTheme)) .7f else .35f
    Box(modifier.testTag("player_text_keyboard").focusRequester(keyboardFocusRequester)
        .onFocusChanged {
            keyboardFocus = it.hasFocus
            if (!it.hasFocus) keyboardIndex = -1
        }.onPreviewKeyEvent { event ->
            if (!foreground || menuIndex != null || document.cues.isEmpty() ||
                event.type != KeyEventType.KeyDown || event.isCtrlPressed || event.isAltPressed || event.isMetaPressed
            ) false else when (event.key) {
                Key.DirectionUp, Key.DirectionDown -> {
                    val from = if (keyboardIndex >= 0) keyboardIndex else anchor
                    keyboardIndex = (from + if (event.key == Key.DirectionUp) -1 else 1)
                        .coerceIn(document.cues.indices)
                    if (!plain) browsing = true
                    browseRevision++
                    true
                }
                Key.Enter, Key.NumPadEnter -> {
                    val cue = document.cues.getOrNull(keyboardIndex)
                    if (plain || cue == null || cue.startMs < 0) false else {
                        val target = (cue.startMs + document.offsetMs).coerceAtLeast(0)
                        playback.seekTo(target)
                        pendingSeek = CirrusLyricSeek(keyboardIndex, target, state.positionMs)
                        browsing = false
                        keyboardIndex = -1
                        returnRevision++
                        true
                    }
                }
                Key.Escape -> {
                    if (!browsing && keyboardIndex < 0) false else {
                        browsing = false
                        keyboardIndex = -1
                        returnRevision++
                        true
                    }
                }
                else -> false
            }
        }.focusable(enabled = active && document.cues.isNotEmpty())
        .onSizeChanged { viewport = it }.onGloballyPositioned {
        val bounds = it.boundsInWindow()
        visible = it.isAttached && bounds.width > 0f && bounds.height > 0f
    }) {
        LazyColumn(
            state = list,
            modifier = Modifier.fillMaxSize().nestedScroll(browser)
                .graphicsLayer { alpha = if (motion && following) trackAlpha.value else 1f }
                .cirrusLyricEdgeFade(fontPx).testTag("player_timed_text"),
            contentPadding = PaddingValues(
                top = if (plain) 24.dp else viewportDp * CirrusAnchor,
                // Enough trailing room to anchor even a one-line final cue.
                bottom = if (plain) 24.dp else viewportDp * (1f - CirrusAnchor),
            ),
            // lyricSpacing defaults to 9 in Cirrus: lineGap = fontSize * spacing / 10.
            verticalArrangement = Arrangement.spacedBy(with(density) { (fontSize.sp.toPx() * spacing / 10f).toDp() }),
        ) {
            itemsIndexed(document.cues, key = { i, _ -> "${document.episodeId}:$i" }) { i, cue ->
                val selected = cue.startMs < 0 || if (pendingSeek != null) i == pendingSeek?.index
                    else i in selection.highlighted
                CirrusLyricRow(
                    cue = cue, index = i, anchor = anchor, selected = selected,
                    browsing = browsing || plain, following = following,
                    motion = motion, expressive = expressive, flight = flight, controller = controller,
                    blockOffset = blockGlide.asState(), glowOpacity = glowOpacity,
                    lineStyle = lineStyle, fontSize = fontSize, clock = clock,
                    wordFill = settings.wordHighlight && cue.startMs >= 0 && selected,
                    showRomanization = settings.showRomanization,
                    showTranslation = settings.showTranslation,
                    alignment = alignment,
                    blurEnabled = settings.playerLyricBlur && expressive,
                    interlude = selection.interlude?.takeIf { pendingSeek == null && it.index == i },
                    keyboardSelected = keyboardFocus && keyboardIndex == i,
                    menuOpen = menuIndex == i,
                    copySongAvailable = state.episodeId == document.episodeId &&
                        (state.title.isNotBlank() || state.author.isNotBlank()),
                    onOpenMenu = { menuIndex = i; browseRevision++ },
                    onDismissMenu = { menuIndex = null; browseRevision++ },
                    onGeometryChanged = { layoutRevision++ },
                    onSeek = {
                        if (cue.startMs >= 0 && state.episodeId == document.episodeId) {
                            keyboardFocusRequester.requestFocus()
                            val target = (cue.startMs + document.offsetMs).coerceAtLeast(0)
                            playback.seekTo(target)
                            pendingSeek = CirrusLyricSeek(i, target, state.positionMs)
                            browsing = false
                            keyboardIndex = -1
                            returnRevision++
                        }
                    },
                    onCopyLine = {
                        (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
                            ?.setPrimaryClip(ClipData.newPlainText("歌词", cue.text))
                        menuIndex = null
                        browseRevision++
                    },
                    onCopySong = {
                        val info = listOf(state.title, state.author).filter(String::isNotBlank).joinToString(" — ")
                        (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
                            ?.setPrimaryClip(ClipData.newPlainText("歌曲信息", info))
                        menuIndex = null
                        browseRevision++
                    },
                )
            }
        }
        if (browsing && !plain && document.cues.isNotEmpty()) {
            FilledTonalButton(
                onClick = { browsing = false; keyboardIndex = -1; returnRevision++ },
                modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp)
                    .heightIn(min = 48.dp).testTag("player_text_follow"),
            ) {
                Icon(Icons.Outlined.MyLocation, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("回到正在播放")
            }
        }
    }
    // Register after this component's content. A popup handles its own Back first;
    // inactive/covered lyric panels must not intercept the player's Back handling.
    BackHandler(
        enabled = active && visible && state.episodeId == document.episodeId &&
            menuIndex == null && (browsing || keyboardIndex >= 0),
    ) {
        browsing = false
        keyboardIndex = -1
        returnRevision++
    }
}

@Composable
private fun CirrusLyricRow(
    cue: TextCue,
    index: Int,
    anchor: Int,
    selected: Boolean,
    browsing: Boolean,
    following: Boolean,
    motion: Boolean,
    expressive: Boolean,
    flight: CirrusLyricFlight,
    controller: CirrusLyricController,
    blockOffset: State<Float>,
    glowOpacity: Float,
    lineStyle: TextStyle,
    fontSize: Float,
    clock: State<Long>,
    wordFill: Boolean,
    showRomanization: Boolean,
    showTranslation: Boolean,
    alignment: Int,
    blurEnabled: Boolean,
    interlude: CirrusLyricGap?,
    keyboardSelected: Boolean,
    menuOpen: Boolean,
    copySongAvailable: Boolean,
    onOpenMenu: () -> Unit,
    onDismissMenu: () -> Unit,
    onGeometryChanged: () -> Unit,
    onSeek: () -> Unit,
    onCopyLine: () -> Unit,
    onCopySong: () -> Unit,
) {
    val ink = MaterialTheme.colorScheme.onSurface
    val variant = MaterialTheme.colorScheme.onSurfaceVariant
    val emphasis = remember { Animatable(if (selected) 1f else 0f) }
    val dim = remember { Animatable(if (browsing) .6f else .4f) }
    val blur = remember { Animatable(0f) }
    LaunchedEffect(selected, motion) {
        if (motion) emphasis.animateTo(if (selected) 1f else 0f, cirrusLyricEffects())
        else emphasis.snapTo(if (selected) 1f else 0f)
    }
    LaunchedEffect(browsing, motion) {
        if (motion) dim.animateTo(if (browsing) .6f else .4f, cirrusLyricEffects())
        else dim.snapTo(if (browsing) .6f else .4f)
    }
    // Reduced motion snaps effects to their targets; distance blur is still meaningful.
    val blurTarget = if (!blurEnabled || browsing || selected || cue.startMs < 0) 0f
        else min(5f, abs(index - anchor) * 1.2f)
    LaunchedEffect(blurTarget, motion) {
        if (motion) blur.animateTo(blurTarget, cirrusLyricEffects()) else blur.snapTo(blurTarget)
    }
    val glide = remember(flight.serial) { Animatable(flight.offsets[index] ?: 0f) }
    DisposableEffect(glide) {
        controller.glides[index] = glide
        onDispose { if (controller.glides[index] === glide) controller.glides.remove(index) }
    }
    LaunchedEffect(glide, following, motion) {
        if (!motion || !following) glide.snapTo(0f)
        else if (glide.value != 0f) {
            if (expressive) delay((index - flight.anchor).coerceIn(0, 3) * CirrusWaterfallDelay)
            glide.animateTo(0f, spring(dampingRatio = CirrusSpatialDamping, stiffness = CirrusSpatialStiffness))
        }
    }
    val fontPx = with(LocalDensity.current) { fontSize.sp.toPx() }
    val room = remember { Animatable(if (interlude != null) fontPx * .8f else 0f) }
    LaunchedEffect(interlude != null, fontPx, motion) {
        val target = if (interlude != null) fontPx * .8f else 0f
        if (motion) room.animateTo(target, spring(dampingRatio = CirrusSpatialDamping, stiffness = CirrusSpatialStiffness))
        else room.snapTo(target)
    }
    val textAlignment = when (alignment) {
        1 -> Alignment.CenterHorizontally
        2 -> AbsoluteAlignment.Right
        else -> AbsoluteAlignment.Left
    }
    var measuredSize by remember(cue) { mutableStateOf<IntSize?>(null) }
    var measuredTextSize by remember(cue) { mutableStateOf<IntSize?>(null) }
    var menuPoint by remember { mutableStateOf(Offset.Zero) }
    val openMenu by rememberUpdatedState(onOpenMenu)
    Column(
        Modifier.fillMaxWidth().onSizeChanged { size ->
            // Menu placement includes the room; animated room height is not a font change.
            measuredSize = size
        }.graphicsLayer {
            translationY = if (motion && following) glide.value + blockOffset.value else 0f
        }.then(if (keyboardSelected) Modifier.border(2.dp, ink, RoundedCornerShape(24.dp)) else Modifier)
        .semantics { this.selected = keyboardSelected }
        .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitPointerEvent(PointerEventPass.Initial)
                if (down.type != PointerEventType.Press) return@awaitEachGesture
                val pointer = down.changes.firstOrNull() ?: return@awaitEachGesture
                menuPoint = pointer.position
                if (!down.buttons.isSecondaryPressed) return@awaitEachGesture
                // Consume secondary clicks before combinedClickable can interpret them as seek.
                down.changes.forEach { it.consume() }
                var moved = false
                var released = false
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == pointer.id }
                    if (change != null && (change.position - pointer.position).getDistance() > viewConfiguration.touchSlop) moved = true
                    event.changes.forEach { it.consume() }
                    if (!event.buttons.isSecondaryPressed) {
                        released = event.type == PointerEventType.Release
                        break
                    }
                }
                if (released && !moved) openMenu()
            }
        }.combinedClickable(
            role = if (cue.startMs >= 0) Role.Button else null,
            onClickLabel = if (cue.startMs >= 0) "从此句播放" else null,
            onClick = onSeek,
            onLongClickLabel = "打开歌词菜单",
            onLongClick = onOpenMenu,
        ).testTag("player_text_cue:$index"),
    ) {
        // Blur just the text, leaving the Material press/hover indication crisp.
        Column(
            Modifier.fillMaxWidth().graphicsLayer {
                alpha = if (cue.startMs < 0) 1f else dim.value + (1f - dim.value) * emphasis.value
                val scale = if (expressive && cue.startMs >= 0) .96f + .04f * emphasis.value else 1f
                scaleX = scale
                scaleY = scale
                transformOrigin = TransformOrigin(alignment * .5f, 0f)
            }.then(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && blur.value > .1f)
                    Modifier.blur(blur.value.dp, BlurredEdgeTreatment.Unbounded)
                else Modifier,
            ).heightIn(min = 48.dp),
            horizontalAlignment = textAlignment,
            verticalArrangement = Arrangement.spacedBy(with(LocalDensity.current) { (fontPx * .15f).toDp() }),
        ) {
            // Like QML's visible:false, a closed room contributes no Column spacing.
            if (room.value > .5f) Box(
                Modifier.fillMaxWidth().height(with(LocalDensity.current) { room.value.toDp() })
                    .clipToBounds().testTag("player_text_interlude_room:$index"),
            ) {
                // Dots disappear at the genuine endpoint even while their empty room closes.
                if (interlude != null) CirrusLyricInterlude(interlude, clock, motion, fontPx, ink, alignment)
            }
            Column(
                Modifier.fillMaxWidth().onSizeChanged { size ->
                    // Catch resolved-font/line-wrap changes without restarting follow each room frame.
                    if (measuredTextSize != null && measuredTextSize != size) onGeometryChanged()
                    measuredTextSize = size
                },
                horizontalAlignment = textAlignment,
                verticalArrangement = Arrangement.spacedBy(with(LocalDensity.current) { (fontPx * .15f).toDp() }),
            ) {
                if (cue.speaker.isNotBlank()) Text(
                    cue.speaker, Modifier.testTag("player_text_speaker:$index"),
                    style = MaterialTheme.typography.labelLarge, color = variant,
                )
                CirrusLyricWords(cue, index, clock, wordFill, motion && expressive, lineStyle, ink, fontPx, glowOpacity)
                if (showRomanization && cue.romanization.isNotBlank()) Text(
                    cue.romanization, Modifier.fillMaxWidth(), color = variant,
                    // TextCue supplies a standalone romanization row, not aligned ruby units.
                    style = lineStyle.copy(fontSize = (fontSize * .6f).sp, lineHeight = (fontSize * .6f * 1.35f).sp),
                )
                if (showTranslation && cue.translation.isNotBlank()) Text(
                    cue.translation, Modifier.fillMaxWidth(), color = variant,
                    style = lineStyle.copy(fontSize = (fontSize * .6f).sp, lineHeight = (fontSize * .6f * 1.35f).sp),
                )
            }
        }
        // A real, focusable Material popup; both pointer paths share the same menu.
        DropdownMenu(
            expanded = menuOpen,
            onDismissRequest = onDismissMenu,
            offset = with(LocalDensity.current) {
                DpOffset(menuPoint.x.toDp(), (menuPoint.y - (measuredSize?.height ?: 0)).toDp())
            },
            modifier = Modifier.testTag("player_text_menu:$index"),
        ) {
            DropdownMenuItem(
                text = { Text("复制这一行") },
                leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) },
                onClick = onCopyLine,
                modifier = Modifier.testTag("player_text_copy_line:$index"),
            )
            DropdownMenuItem(
                text = { Text("复制歌曲信息") },
                leadingIcon = { Icon(Icons.Outlined.Lyrics, null) },
                enabled = copySongAvailable,
                onClick = onCopySong,
                modifier = Modifier.testTag("player_text_copy_song:$index"),
            )
        }
    }
}

/** Source InterludeDots.qml geometry and timing, driven by the shared visible playback clock. */
@Composable
private fun CirrusLyricInterlude(
    gap: CirrusLyricGap,
    clock: State<Long>,
    motion: Boolean,
    fontPx: Float,
    ink: Color,
    alignment: Int,
) {
    Canvas(
        Modifier.fillMaxSize().testTag("player_text_interlude:${gap.index}"),
    ) {
        val now = clock.value
        val progress = ((now - gap.fromMs).toDouble() / (gap.toMs - gap.fromMs)).toFloat().coerceIn(0f, 1f)
        val ending = ((now - gap.toMs + 500) / 500f).coerceIn(0f, 1f)
        val breath = if (motion) 1f + .03f * (1f - cos(2 * Math.PI * (now - gap.fromMs) / 2_400).toFloat()) else 1f
        val dotScale = if (!motion) 1f else breath * if (ending < .4f) 1f + .25f * ending / .4f
            else 1.25f * (1f - (ending - .4f) / .6f)
        val alpha = if (ending < .6f) 1f else 1f - (ending - .6f) / .4f
        val dot = fontPx * .3f
        val dotsWidth = fontPx * 1.38f
        val left = (size.width - dotsWidth) * alignment * .5f
        val centerY = size.height - fontPx * .4f // Bottom-anchored with a .25F bottom margin.
        withTransform({ scale(dotScale, dotScale, Offset(left + dotsWidth * alignment * .5f, centerY)) }) {
            repeat(3) { i ->
                drawCircle(
                    color = ink,
                    radius = dot * .5f,
                    center = Offset(left + dot * (.5f + i * 1.8f), centerY),
                    alpha = alpha * (.4f + .6f * (progress * 3 - i).coerceIn(0f, 1f)),
                )
            }
        }
    }
}

/** One real Text layout preserves wrapping, shaping, font fallback and accessibility. */
@Composable
private fun CirrusLyricWords(
    cue: TextCue,
    index: Int,
    clock: State<Long>,
    filling: Boolean,
    motion: Boolean,
    style: TextStyle,
    ink: Color,
    fontPx: Float,
    glowOpacity: Float,
) {
    val spans = remember(cue) { timedWordSpans(cue) }
    var layout by remember(cue.text, style) { mutableStateOf<TextLayoutResult?>(null) }
    val textLayout = layout
    val pieces = remember(cue, textLayout, spans, filling) {
        if (filling && textLayout != null) cirrusLyricPieces(cue, textLayout, spans) else emptyList()
    }
    Box(Modifier.fillMaxWidth()) {
        if (motion && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            textLayout != null && pieces.any { it.longNote }
        ) Canvas(
            Modifier.matchParentSize().blur(24.dp, BlurredEdgeTreatment.Unbounded)
                .testTag("player_text_glow:$index"),
        ) {
            // A separate content-colored glyph layer behind Text, blurred by RenderEffect.
            // No bitmap copies or extra clock; clipping precedes blur so its halo can escape.
            val now = clock.value
            pieces.forEach { piece ->
                val grow = cirrusLyricGrow(piece, now, motion)
                if (grow > 0f) {
                    val rise = cirrusLyricRise(piece, now)
                    piece.runs.forEach { run ->
                        val rect = run.bounds
                        withTransform({
                            translate(top = -fontPx * .05f * rise)
                            scale(1f + .08f * grow, 1f + .08f * grow, Offset(rect.center.x, rect.bottom))
                        }) {
                            clipRect(rect.left, rect.top, rect.right, rect.bottom) {
                                drawText(textLayout, color = ink.copy(alpha = ink.alpha * grow * glowOpacity))
                            }
                        }
                    }
                }
            }
        }
        Text(
            cue.text,
            modifier = Modifier.fillMaxWidth().drawWithCache {
                onDrawWithContent {
                    if (textLayout == null || pieces.isEmpty()) {
                        drawContent()
                    } else {
                        val now = clock.value
                        pieces.forEach { piece ->
                            val progress = if (piece.endMs <= piece.startMs) {
                                if (now >= piece.startMs) 1f else 0f
                            } else ((now - piece.startMs).toDouble() / (piece.endMs - piece.startMs)).toFloat().coerceIn(0f, 1f)
                            val rise = if (motion) cirrusLyricRise(piece, now) else 0f
                            val grow = cirrusLyricGrow(piece, now, motion)
                            val width = piece.runs.sumOf { it.bounds.width.toDouble() }.toFloat()
                            val edge = min(width, fontPx * .5f).coerceAtLeast(.01f)
                            val front = -edge + (width + edge) * progress
                            var distance = 0f
                            piece.runs.forEach { run ->
                                val rect = run.bounds
                                val from = front - distance
                                withTransform({
                                    translate(top = -fontPx * .05f * rise)
                                    scale(1f + .08f * grow, 1f + .08f * grow, Offset(rect.center.x, rect.bottom))
                                }) {
                                    clipRect(rect.left, rect.top, rect.right, rect.bottom) {
                                        drawText(textLayout, color = ink.copy(alpha = ink.alpha * .4f))
                                        if (progress >= 1f) drawText(textLayout, color = ink)
                                        else if (progress > 0f && from + edge > 0f && from < rect.width) {
                                            val direction = if (run.rtl) -1f else 1f
                                            val origin = if (run.rtl) rect.right else rect.left
                                            drawText(
                                                textLayout,
                                                brush = Brush.linearGradient(
                                                    *Array(9) { step ->
                                                        val t = step / 8f
                                                        t to ink.copy(alpha = ink.alpha * (1f - cirrusSmoothStep(t)))
                                                    },
                                                    start = Offset(origin + direction * from, 0f),
                                                    end = Offset(origin + direction * (from + edge), 0f),
                                                ),
                                            )
                                        } else if (progress > 0f && from >= rect.width) drawText(textLayout, color = ink)
                                    }
                                }
                                distance += rect.width
                            }
                        }
                    }
                }
            },
            color = ink,
            style = style,
            onTextLayout = { layout = it },
        )
    }
}

/** LyricSegment.grow: true short held notes only, with a 600 ms release. */
internal fun cirrusLyricGrow(piece: CirrusLyricPiece, now: Long, motion: Boolean): Float {
    if (!motion || !piece.longNote || piece.endMs <= piece.startMs) return 0f
    if (now >= piece.endMs) return (1f - (now - piece.endMs) / 600f).coerceIn(0f, 1f)
    val progress = ((now - piece.startMs).toDouble() / (piece.endMs - piece.startMs)).coerceIn(0.0, 1.0)
    return sin(progress * Math.PI * .5).toFloat()
}

private fun cirrusLyricRise(piece: CirrusLyricPiece, now: Long): Float {
    val t = ((now - piece.startMs + 300).toFloat() /
        ((piece.endMs - piece.startMs).coerceAtLeast(250) + 300)).coerceIn(0f, 1f)
    return (1f - cos(Math.PI * t).toFloat()) * .5f
}

internal data class CirrusLyricRun(val bounds: Rect, val rtl: Boolean)
internal data class CirrusLyricPiece(
    val startMs: Long, val endMs: Long, val longNote: Boolean, val runs: List<CirrusLyricRun>,
)

internal fun cirrusLyricPieces(
    cue: TextCue,
    layout: TextLayoutResult,
    spans: List<Pair<Int, cc.feedtune.android.core.TimedWord>>,
): List<CirrusLyricPiece> {
    if (spans.isEmpty()) return emptyList()
    fun piece(from: Int, to: Int, start: Long, end: Long): CirrusLyricPiece {
        val runs = mutableListOf<CirrusLyricRun>()
        var previousLine = -1
        for (offset in from until to) {
            if (Character.isLowSurrogate(cue.text[offset])) continue
            val bounds = layout.getBoundingBox(offset)
            if (bounds.width <= 0f || bounds.height <= 0f) continue
            val line = layout.getLineForOffset(offset)
            val rtl = layout.getBidiRunDirection(offset) == ResolvedTextDirection.Rtl
            val previous = runs.lastOrNull()
            if (previous != null && line == previousLine && rtl == previous.rtl) {
                val p = previous.bounds
                runs[runs.lastIndex] = CirrusLyricRun(
                    Rect(minOf(p.left, bounds.left), minOf(p.top, bounds.top), maxOf(p.right, bounds.right), maxOf(p.bottom, bounds.bottom)), rtl,
                )
            } else runs += CirrusLyricRun(bounds, rtl)
            previousLine = line
        }
        val text = cue.text.substring(from, to).trim()
        return CirrusLyricPiece(start, end, end - start >= 1_000 && text.isNotEmpty() && text.length <= 3, runs)
    }
    return buildList {
        var cursor = 0
        var lastEnd = cue.startMs
        spans.forEach { (start, word) ->
            // Punctuation/whitespace follows the preceding genuine timestamp, as in buildPieces().
            if (start > cursor) add(piece(cursor, start, lastEnd, lastEnd))
            val end = start + word.text.length
            add(piece(start, end, word.startMs, word.endMs))
            cursor = end
            lastEnd = word.endMs
        }
        if (cursor < cue.text.length) add(piece(cursor, cue.text.length, lastEnd, lastEnd))
    }
}

/** Smoothstep mask, rather than painting an opaque approximation of the background. */
private fun Modifier.cirrusLyricEdgeFade(fontPx: Float): Modifier =
    graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithCache {
        val top = min(.4f, fontPx * 1.5f / size.height.coerceAtLeast(1f))
        val bottom = min(.4f, fontPx * 2.5f / size.height.coerceAtLeast(1f))
        val stops = buildList {
            for (i in 0..16) {
                val t = i / 16f
                add(top * t to Color.White.copy(alpha = cirrusSmoothStep(t)))
            }
            for (i in 0..16) {
                val t = i / 16f
                add(1f - bottom + bottom * t to Color.White.copy(alpha = 1f - cirrusSmoothStep(t)))
            }
        }.toTypedArray()
        val mask = Brush.verticalGradient(*stops, endY = size.height)
        onDrawWithContent { drawContent(); drawRect(mask, blendMode = BlendMode.DstIn) }
    }

private fun cirrusSmoothStep(t: Float): Float = t * t * (3f - 2f * t)
private fun cirrusLyricEffects() = spring<Float>(dampingRatio = 1f, stiffness = CirrusEffectsStiffness)

/** A distant target need not have been visible. Null means no jump transition. */
internal fun cirrusLyricJumpOffset(
    previousAnchor: Int,
    anchor: Int,
    viewportHeight: Int,
    animate: Boolean,
    measuredDelta: Float?,
): Float? {
    if (!animate || previousAnchor < 0 || anchor < 0 || viewportHeight <= 0 ||
        abs(anchor.toLong() - previousAnchor) <= 2
    ) return null
    val limit = viewportHeight * .6f
    // Unmeasured lazy rows cannot supply the whole track's height. Use its direction
    // and the source's cap, then prefer real overlapping geometry whenever available.
    val delta = measuredDelta?.takeIf { it.isFinite() } ?: if (anchor > previousAnchor) limit else -limit
    return delta.coerceIn(-limit, limit)
}

private data class CirrusLyricSeek(val index: Int, val positionMs: Long, val observedMs: Long)
private data class CirrusLyricFlight(
    val serial: Int = 0,
    val anchor: Int = 0,
    val offsets: Map<Int, Float> = emptyMap(),
    val jump: Boolean = false,
    val blockOffset: Float = 0f,
)
private class CirrusLyricController {
    var lastAnchor = -1
    var geometry: List<Any>? = null
    var returnRevision = 0
    val glides = mutableMapOf<Int, Animatable<Float, AnimationVector1D>>()
}

internal data class CirrusLyricGap(val index: Int, val fromMs: Long, val toMs: Long)

/** Only authentic row/word ends can establish silence; unknown ends can only block it. */
internal fun cirrusLyricGaps(cues: List<TextCue>): List<CirrusLyricGap> {
    val timed = cues.withIndex().filter { it.value.startMs >= 0 }.sortedBy { it.value.startMs }
    val actualEnds = timed.map { (_, cue) ->
        val explicit = cue.endMs.takeIf { it > 0 && it > cue.startMs }
        val words = timedWordSpans(cue).maxOfOrNull { it.second.endMs }
            ?.takeIf { it > cue.startMs }
        listOfNotNull(explicit, words).maxOrNull()
    }
    // An unknown end extends at least to the next distinct start for exclusion only.
    // This also blocks a false gap after overlapping/simultaneous lines of unknown length.
    val blockers = LongArray(timed.size)
    var nextStart = Long.MAX_VALUE
    for (i in timed.indices.reversed()) {
        if (i < timed.lastIndex && timed[i + 1].value.startMs > timed[i].value.startMs)
            nextStart = timed[i + 1].value.startMs
        blockers[i] = actualEnds[i] ?: nextStart
    }
    return buildList {
        var coveredUntil = -1L
        for (i in 0 until timed.lastIndex) {
            coveredUntil = maxOf(coveredUntil, blockers[i])
            val next = timed[i + 1]
            if (actualEnds[i] != null && next.index == timed[i].index + 1 &&
                next.value.startMs >= coveredUntil && next.value.startMs - coveredUntil >= 4_000
            ) add(CirrusLyricGap(next.index, coveredUntil, next.value.startMs))
        }
    }
}

internal data class CirrusLyricSelection(
    val anchor: Int,
    val highlighted: Set<Int>,
    val interlude: CirrusLyricGap? = null,
)

/** Binary lookup plus a bounded overlap scan; never walk every lyric on each clock tick. */
internal class CirrusLyricTimeline(cues: List<TextCue>) {
    private val timed = cues.withIndex().filter { it.value.startMs >= 0 }.sortedBy { it.value.startMs }
    private val gaps = cirrusLyricGaps(cues).associateBy { it.index }
    val plain = timed.isEmpty()
    private val ends = LongArray(timed.size).also { result ->
        var nextStart = Long.MAX_VALUE
        for (i in timed.indices.reversed()) {
            val cue = timed[i].value
            if (i < timed.lastIndex && timed[i + 1].value.startMs > cue.startMs) {
                nextStart = timed[i + 1].value.startMs
            }
            result[i] = if (cue.endMs > cue.startMs) cue.endMs else nextStart
        }
    }
    private val prefixEnd = LongArray(ends.size).also { array ->
        ends.forEachIndexed { i, end -> array[i] = if (i == 0) end else maxOf(array[i - 1], end) }
    }

    fun at(position: Long): CirrusLyricSelection {
        var low = 0
        var high = timed.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (timed[mid].value.startMs <= position) low = mid + 1 else high = mid
        }
        val gap = timed.getOrNull(low)?.let { gaps[it.index] }
        if (gap != null && position >= gap.fromMs && position < gap.toMs)
            return CirrusLyricSelection(gap.index, emptySet(), gap)
        val last = low - 1
        val lit = linkedSetOf<Int>()
        var i = last
        var first = last
        while (i >= 0 && prefixEnd[i] > position) {
            if (position < ends[i]) { lit += timed[i].index; first = i }
            i--
        }
        // Cirrus keeps the last line lit between timed lines, except its separate interlude mode.
        if (lit.isEmpty() && last >= 0) lit += timed[last].index
        return CirrusLyricSelection(timed.getOrNull(first)?.index ?: timed.firstOrNull()?.index ?: 0, lit)
    }
}
