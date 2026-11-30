package cc.feedtune.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Sort
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ClearAll
import androidx.compose.material.icons.outlined.DragHandle
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material.icons.outlined.Shuffle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.feedtune.android.core.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.math.abs

private data class QueuePresentation(val ids: List<String>, val currentId: String?, val playing: Boolean, val shuffle: Boolean, val repeat: Int)
private data class PlayerQueueEntry(val id: String, val occurrence: Int) { val key get() = "$id:$occurrence" }

@Composable
internal fun PlayerQueueOverlay(
    visible: Boolean,
    playback: PlaybackActions,
    library: LibrarySnapshot,
    onDismiss: () -> Unit,
    backgroundFocus: FocusRequester,
    focusWasSaved: Boolean = false,
    onRestoreFocus: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    cirrus: Boolean = false,
) {
    BackHandler(enabled = visible, onBack = onDismiss)
    val motionPolicy = LocalMotionPolicy.current
    val slidePx = with(LocalDensity.current) { MotionPanelSlide.toPx() }
    val sidebarExpanded = LocalAppSettings.current.sidebarExpanded
    val closeFocus = remember { FocusRequester() }
    val visibilityState = remember { MutableTransitionState(false) }
    visibilityState.targetState = visible
    var restoreFocus by remember { mutableStateOf(false) }
    LaunchedEffect(visibilityState.currentState, visibilityState.targetState, visibilityState.isIdle, restoreFocus, onRestoreFocus) {
        if (!visible && visibilityState.isIdle && restoreFocus) {
            if (onRestoreFocus != null) onRestoreFocus()
            else if (!backgroundFocus.restoreFocusedChild()) backgroundFocus.requestFocus()
            restoreFocus = false
        }
    }
    AnimatedVisibility(
        visibleState = visibilityState, modifier = modifier.fillMaxSize(),
        enter = if (cirrus) EnterTransition.None else fadeIn(tween(motionPolicy.stateDuration, easing = PlayerEaseOut)),
        exit = if (cirrus) ExitTransition.None else fadeOut(tween(motionPolicy.stateDuration, easing = PlayerEaseOut)),
    ) {
        val panelMotion = if (cirrus) {
            val slide by transition.animateFloat(transitionSpec = {
                tween(
                    if (motionPolicy.enabled && targetState == EnterExitState.Visible) motionPolicy.panelDuration
                    else motionPolicy.stateDuration,
                    easing = PlayerEaseOut,
                )
            }, label = "cirrus_queue_slide") { phase -> if (phase == EnterExitState.Visible) 1f else 0f }
            Modifier.graphicsLayer {
                translationX = if (motionPolicy.enabled) (1f - slide) * slidePx else 0f
                alpha = slide.coerceIn(0f, 1f)
            }
        } else Modifier.animateEnterExit(
            enter = if (motionPolicy.enabled) slideInHorizontally(
                spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow),
            ) { it / 8 } else EnterTransition.None,
            exit = if (motionPolicy.enabled) slideOutHorizontally(
                spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
            ) { it / 8 } else ExitTransition.None,
        )
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().testTag("player_queue_overlay")) {
            val panelWidth = if (cirrus) minOf(440.dp, (maxWidth - 48.dp).coerceAtLeast(0.dp)) else playerPanelWidth(maxWidth, sidebarExpanded)
            LaunchedEffect(visible, focusWasSaved) {
                if (visible) {
                    restoreFocus = focusWasSaved || backgroundFocus.saveFocusedChild()
                    closeFocus.requestFocus()
                }
            }
            Box(Modifier.matchParentSize().testTag("player_queue_dismiss").clickable(
                interactionSource = remember { MutableInteractionSource() }, indication = null,
                onClickLabel = "关闭播放队列", onClick = onDismiss,
            ))
            Box(
                Modifier.align(AbsoluteAlignment.CenterRight)
                    .absolutePadding(top = if (cirrus) 72.dp else PlayerPanelVerticalInset,
                        bottom = if (cirrus) 24.dp else PlayerPanelVerticalInset, right = if (cirrus) 24.dp else PlayerPanelOuterInset)
                    .width(panelWidth).fillMaxHeight().then(panelMotion),
            ) {
                PlayerQueuePanel(playback, library, onDismiss, closeFocus, Modifier.fillMaxSize().focusProperties {
                    onExit = { if (visible) cancelFocusChange() }
                }.focusGroup().onPreviewKeyEvent {
                    // Handle dismiss keys before focus navigation can consume them.
                    if (visible && (it.key == Key.Back || it.key == Key.Escape)) {
                        if (it.type == KeyEventType.KeyUp) onDismiss()
                        true
                    } else false
                }.semantics {
                    paneTitle = "播放队列"
                    isTraversalGroup = true
                    dismiss { onDismiss(); true }
                }, cirrus = cirrus)
            }
        }
    }
}

@Composable
private fun PlayerQueuePanel(playback: PlaybackActions, library: LibrarySnapshot, onDismiss: () -> Unit, closeFocus: FocusRequester, modifier: Modifier = Modifier, cirrus: Boolean = false) {
    Surface(modifier.testTag("player_queue_panel"), shape = RoundedCornerShape(28.dp),
        color = if (cirrus) cirrusPlayerTones().tray else MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = .96f),
        shadowElevation = if (cirrus) 0.dp else 4.dp) {
        PlayerQueueContent(playback, library, onDismiss, closeFocus, Modifier.fillMaxSize().padding(12.dp), cirrus)
    }
}

@Composable
private fun PlayerQueueContent(playback: PlaybackActions, library: LibrarySnapshot, onDismiss: () -> Unit, closeFocus: FocusRequester, modifier: Modifier, cirrus: Boolean = false) {
    val queueFlow = remember(playback) { playback.state.map { QueuePresentation(it.queueIds, it.episodeId, it.isPlaying, it.shuffle, it.repeatMode) }.distinctUntilChanged() }
    val initialQueue = remember(playback) {
        playback.state.value.let { QueuePresentation(it.queueIds, it.episodeId, it.isPlaying, it.shuffle, it.repeatMode) }
    }
    val queue by queueFlow.collectAsStateWithLifecycle(initialValue = initialQueue)
    val episodeById = remember(library.episodes) { library.episodes.associateBy { it.id } }
    val feeds = remember(library.feeds) { library.feeds.associateBy { it.id } }
    val entries = remember(queue.ids) {
        val occurrences = HashMap<String, Int>()
        queue.ids.map { id -> val count = occurrences[id] ?: 0; occurrences[id] = count + 1; PlayerQueueEntry(id, count) }
    }
    val source = remember(queue.ids, episodeById) { queue.ids.mapNotNull(episodeById::get) }
    var preview by remember { mutableStateOf<List<PlayerQueueEntry>?>(null) }
    var dragKey by remember { mutableStateOf<String?>(null) }
    var dragY by remember { mutableFloatStateOf(0f) }
    var dragStartIds by remember { mutableStateOf(emptyList<String>()) }
    var dragFrom by remember { mutableIntStateOf(-1) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var pendingOrder by remember { mutableStateOf<List<String>?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val latestQueue by rememberUpdatedState(queue)
    val latestEntries by rememberUpdatedState(entries)
    val edgePx = with(LocalDensity.current) { 64.dp.toPx() }
    val handleWidthPx = with(LocalDensity.current) { 52.dp.toPx() }
    fun cancelDrag() { dragKey = null; preview = null; dragFrom = -1; pendingOrder = null }
    fun finishDrag() {
        val target = preview?.indexOfFirst { it.key == dragKey } ?: -1
        val live = playback.state.value
        if (dragStartIds == live.queueIds && dragFrom >= 0 && target >= 0 && target != dragFrom && (cirrus || live.queueIds.getOrNull(dragFrom) != live.episodeId)) {
            pendingOrder = preview?.map { it.id }
            playback.moveQueueItem(dragFrom, target)
            dragKey = null
            dragFrom = -1
        } else {
            if (dragStartIds != live.queueIds) feedback = "队列已变化，请重新拖动"
            cancelDrag()
        }
    }
    fun moveAccessible(entry: PlayerQueueEntry, delta: Int): Boolean {
        if (dragKey != null || pendingOrder != null) return false
        val live = playback.state.value
        val from = latestEntries.indexOf(entry)
        val to = from + delta
        if (live.queueIds != latestQueue.ids || from !in live.queueIds.indices || to !in live.queueIds.indices || (!cirrus && entry.id == live.episodeId)) return false
        playback.moveQueueItem(from, to)
        return true
    }
    fun removeEntry(entry: PlayerQueueEntry): Boolean {
        if (dragKey != null || pendingOrder != null) return false
        val live = playback.state.value
        val index = latestEntries.indexOf(entry)
        if (live.queueIds != latestQueue.ids || index !in live.queueIds.indices || (!cirrus && entry.id == live.episodeId)) return false
        if (cirrus) playback.removeQueueItem(index, allowCurrent = true) else playback.removeFromQueue(index)
        return true
    }
    fun updateTarget() {
        val dragged = dragKey ?: return
        val draft = preview ?: return
        val currentIndex = draft.indexOfFirst { it.key == dragged }
        val targetInfo = listState.layoutInfo.visibleItemsInfo.firstOrNull { dragY >= it.offset && dragY <= it.offset + it.size }
        val target = draft.indexOfFirst { it.key == targetInfo?.key }
        if (target >= 0 && currentIndex >= 0 && target != currentIndex) {
            preview = draft.toMutableList().apply { add(target, removeAt(currentIndex)) }
        }
    }
    LaunchedEffect(queue.ids, queue.currentId) {
        if (dragKey != null && (queue.ids != dragStartIds || (!cirrus && dragStartIds.getOrNull(dragFrom) == queue.currentId))) cancelDrag()
    }
    LaunchedEffect(queue.ids, pendingOrder) {
        val pending = pendingOrder ?: return@LaunchedEffect
        if (queue.ids == dragStartIds && queue.ids != pending) delay(1500)
        preview = null
        pendingOrder = null
    }
    LaunchedEffect(dragKey) {
        if (dragKey != null) while (true) {
            val info = listState.layoutInfo
            val delta = when {
                dragY < info.viewportStartOffset + edgePx -> -12f
                dragY > info.viewportEndOffset - edgePx -> 12f
                else -> 0f
            }
            if (delta != 0f) { listState.scrollBy(delta); updateTarget() }
            delay(16)
        }
    }
    if (cirrus && confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("清空播放队列？") },
        text = { Text("正在播放的歌也会停下。") },
        confirmButton = {
            TextButton({
                confirmClear = false
                cancelDrag()
                playback.clearQueue()
            }, Modifier.testTag("queue_clear_confirm")) { Text("清空") }
        },
        dismissButton = {
            TextButton({ confirmClear = false }, Modifier.testTag("queue_clear_cancel")) { Text("取消") }
        },
    )
    Column(modifier) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("播放队列", style = MaterialTheme.typography.titleLarge)
                }
                if (cirrus) {
                    if (entries.isNotEmpty()) IconButton(
                        { confirmClear = true },
                        enabled = dragKey == null && pendingOrder == null,
                        modifier = Modifier.testTag("queue_clear_all"),
                    ) { Icon(Icons.Outlined.ClearAll, "清空播放队列") }
                } else Box {
                    var optionsOpen by remember { mutableStateOf(false) }
                    IconButton({ optionsOpen = true }, Modifier.testTag("queue_options")) { Icon(Icons.AutoMirrored.Outlined.Sort, "队列播放选项") }
                    FeedTuneDropdownMenu(optionsOpen, { optionsOpen = false }) {
                        DropdownMenuItem(
                            text = { Text(if (queue.shuffle) "关闭随机播放" else "开启随机播放") },
                            leadingIcon = { Icon(Icons.Outlined.Shuffle, null) },
                            onClick = { optionsOpen = false; playback.setShuffle(!queue.shuffle) },
                        )
                        DropdownMenuItem(
                            text = { Text(when (queue.repeat) { 1 -> "单集循环 · 切换为列表循环"; 2 -> "列表循环 · 关闭循环"; else -> "循环关闭 · 切换为单集循环" }) },
                            leadingIcon = { Icon(Icons.Outlined.Repeat, null) },
                            onClick = { optionsOpen = false; playback.setRepeatMode((queue.repeat + 1) % 3) },
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text("清空待播") }, leadingIcon = { Icon(Icons.Outlined.ClearAll, null) },
                            enabled = dragKey == null && pendingOrder == null && queue.ids.lastIndex > queue.ids.indexOf(queue.currentId),
                            modifier = Modifier.testTag("queue_clear_upcoming"), onClick = { optionsOpen = false; playback.clearUpcoming() },
                        )
                    }
                }
                IconButton(onDismiss, Modifier.focusRequester(closeFocus).testTag("queue_close")) { Icon(Icons.Outlined.Close, "关闭播放队列") }
            }
            if (feedback != null) Text(feedback!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        LazyColumn(state = listState, modifier = Modifier.fillMaxWidth().weight(1f).testTag("player_queue").pointerInput(playback, handleWidthPx, cirrus) {
            // Own the gesture at the list, so moving the dragged row outside the viewport
            // cannot dispose its pointer input and cancel the reorder. Other touches scroll normally.
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (down.position.x < size.width - handleWidthPx || pendingOrder != null) return@awaitEachGesture
                val info = listState.layoutInfo.visibleItemsInfo.firstOrNull { down.position.y >= it.offset && down.position.y <= it.offset + it.size } ?: return@awaitEachGesture
                val from = latestEntries.indexOfFirst { it.key == info.key }
                if (from < 0 || (!cirrus && latestEntries[from].id == playback.state.value.episodeId)) return@awaitEachGesture
                val requestedKey = latestEntries[from].key
                // Claim only the handle in Initial pass, before LazyColumn's scrollable
                // consumes the movement. The rest of each row continues to scroll normally.
                down.consume()
                var started = false
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        // A platform cancellation is delivered as an already-consumed up.
                        // Inspect it before consuming our own event; cancellation never commits.
                        if (change.isConsumed) break
                        if (!change.pressed) {
                            change.consume()
                            if (started && dragKey != null) finishDrag()
                            break
                        }
                        change.consume()
                        if (!started && abs(change.position.y - down.position.y) > viewConfiguration.touchSlop) {
                            val freshEntries = latestEntries
                            val freshFrom = freshEntries.indexOfFirst { it.key == requestedKey }
                            val live = playback.state.value
                            if (freshFrom < 0 || live.queueIds != latestQueue.ids || (!cirrus && freshEntries[freshFrom].id == live.episodeId)) break
                            dragStartIds = latestQueue.ids
                            dragFrom = freshFrom
                            preview = freshEntries
                            dragKey = requestedKey
                            feedback = null
                            started = true
                        }
                        if (started && dragKey != null) {
                            dragY = change.position.y
                            updateTarget()
                        }
                    }
                } finally {
                    if (dragKey == requestedKey) cancelDrag()
                }
            }
        }, contentPadding = PaddingValues(top = 8.dp, bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (entries.isEmpty()) item { EmptyLibraryState("队列还是空的", "在单集菜单中选择「加入待播」，安排接下来想听的内容。") }
            items(preview ?: entries, key = { it.key }, contentType = { "queue_episode" }) { entry ->
                val episode = episodeById[entry.id]
                val current = entry.id == queue.currentId
                val dragging = dragKey == entry.key
                val index = entries.indexOf(entry)
                val editable = cirrus || !current
                val actions = buildList {
                    if (editable && index > 0) add(CustomAccessibilityAction("向上移动") { moveAccessible(entry, -1) })
                    if (editable && index >= 0 && index < entries.lastIndex) add(CustomAccessibilityAction("向下移动") { moveAccessible(entry, 1) })
                    if (editable && index >= 0) add(CustomAccessibilityAction("移出队列") { removeEntry(entry) })
                }
                Row(
                    Modifier.fillMaxWidth().animateItem(
                        fadeInSpec = motionListFadeSpec(),
                        placementSpec = if (LocalMotionPolicy.current.enabled) spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow) else snap(),
                        fadeOutSpec = motionListFadeSpec(),
                    ).zIndex(if (dragging) 1f else 0f).graphicsLayer {
                        if (dragging) {
                            val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == entry.key }
                            translationY = if (item != null) dragY - item.offset - item.size / 2f else 0f
                            clip = false
                            shadowElevation = 8.dp.toPx()
                        }
                    }.background(if (current || dragging) MaterialTheme.colorScheme.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent, RoundedCornerShape(12.dp))
                        .testTag("queue_entry:${entry.key}")
                        .semantics { customActions = actions }
                        .then(if (cirrus) Modifier.onPreviewKeyEvent { event ->
                            when {
                                event.key == Key.Delete -> {
                                    if (event.type == KeyEventType.KeyDown) removeEntry(entry)
                                    true
                                }
                                event.isAltPressed && event.key == Key.DirectionUp -> {
                                    if (event.type == KeyEventType.KeyDown) moveAccessible(entry, -1)
                                    true
                                }
                                event.isAltPressed && event.key == Key.DirectionDown -> {
                                    if (event.type == KeyEventType.KeyDown) moveAccessible(entry, 1)
                                    true
                                }
                                else -> false
                            }
                        } else Modifier)
                        .then(if (episode != null) Modifier.clickable(role = Role.Button, onClickLabel = "播放${episode.title}") { if (dragKey == null && pendingOrder == null) playback.play(episode, source) } else Modifier)
                        .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Artwork(episode?.artworkUrl ?: feeds[episode?.feedId]?.artworkUrl, episode?.title.orEmpty(), Modifier.size(40.dp), corner = 8.dp)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(episode?.title ?: "内容已不在资料库", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (current) { if (queue.playing) "正在播放" else "当前单集" } else feeds[episode?.feedId]?.title ?: episode?.author.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (current) Box(Modifier.size(48.dp).testTag("queue_current"), contentAlignment = Alignment.Center) {
                        Icon(Icons.Outlined.GraphicEq, if (queue.playing) "正在播放" else "当前单集", Modifier.size(22.dp))
                    }
                    if (editable) {
                        IconButton({ removeEntry(entry) }, enabled = dragKey == null && pendingOrder == null, modifier = Modifier.size(48.dp)) { Icon(Icons.Outlined.Close, "将${episode?.title ?: "此项"}移出队列") }
                        Box(Modifier.size(48.dp).testTag("queue_drag_${entry.key}").semantics {
                            contentDescription = "拖动调整${episode?.title ?: "此项"}的播放顺序"
                            customActions = actions
                        }, contentAlignment = Alignment.Center) { Icon(Icons.Outlined.DragHandle, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
            }
        }
    }
}
