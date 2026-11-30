package cc.feedtune.android.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.QueueMusic
import androidx.compose.material.icons.automirrored.outlined.Subject
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.feedtune.android.core.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@Composable
internal fun SidePlayer(
    playback: PlaybackActions,
    downloads: DownloadActions,
    library: LibrarySnapshot,
    offlineIds: Set<String>,
    controller: LibraryUiController,
    onOpen: () -> Unit,
    onQueue: () -> Unit,
    onCollapse: (() -> Unit)? = null,
) {
    val state by playback.state.collectAsStateWithLifecycle()
    val settings = LocalAppSettings.current
    val active = LocalWindowInfo.current.isWindowFocused
    val episode = library.episodes.firstOrNull { it.id == state.episodeId }
    val feed = library.feeds.firstOrNull { it.id == episode?.feedId }
    val mode = feed?.mode ?: PlaybackMode.PODCAST
    val music = mode == PlaybackMode.MUSIC
    val coverUrl = state.artworkUrl ?: episode?.artworkUrl ?: feed?.artworkUrl
    val cover by rememberCoverTheme(coverUrl, publish = active)
    val dark = playerDarkTheme(settings.playerTheme)
    val colors = remember(cover.seed, dark) { coverPlayerColorScheme(cover.seed, dark) }
    val repository = LocalContentRepository.current
    val episodeId = state.episodeId
    val documentFlow = remember(repository, episodeId) { repository.features.map { it.documents[episodeId] }.distinctUntilChanged() }
    val initialDocument = remember(repository, episodeId) { repository.features.value.documents[episodeId] }
    val document by documentFlow.collectAsStateWithLifecycle(initialValue = initialDocument)
    val hasText = !document?.cues.isNullOrEmpty()
    var showDescription by rememberSaveable(mode) { mutableStateOf(!music) }
    var menuOpen by remember { mutableStateOf(false) }
    var speedOpen by rememberSaveable { mutableStateOf(false) }
    var sleepOpen by rememberSaveable { mutableStateOf(false) }
    val collapseEnabled = onCollapse != null && active && !menuOpen && !speedOpen && !sleepOpen
    val latestCollapse by rememberUpdatedState(onCollapse)
    val dragMotion = active && LocalMotionPolicy.current.enabled
    val collapseThreshold = with(LocalDensity.current) { 64.dp.toPx() }
    val scope = rememberCoroutineScope()
    var dragging by remember { mutableStateOf(false) }
    var dragDistance by remember { mutableFloatStateOf(0f) }
    val slideOffset = remember { Animatable(0f) }
    LaunchedEffect(collapseEnabled) {
        if (!collapseEnabled) { dragging = false; dragDistance = 0f; slideOffset.snapTo(0f) }
    }
    // Attach only to the header, cover and title: seek and queue keep their own gestures.
    val collapseGesture = if (collapseEnabled) Modifier.pointerInput(collapseThreshold) {
        val velocity = VelocityTracker()
        detectHorizontalDragGestures(
            onDragStart = {
                velocity.resetTracking()
                dragDistance = slideOffset.value
                dragging = true
                scope.launch { slideOffset.stop() }
            },
            onHorizontalDrag = { change, amount ->
                change.consume()
                velocity.addPosition(change.uptimeMillis, change.position)
                dragDistance = (dragDistance + amount).coerceAtLeast(0f)
            },
            onDragEnd = {
                val distance = dragDistance
                val releaseVelocity = velocity.calculateVelocity().x
                val collapse = distance >= collapseThreshold || releaseVelocity > 1_000f
                dragging = false
                if (collapse) {
                    latestCollapse?.invoke()
                } else {
                    scope.launch {
                        slideOffset.snapTo(distance)
                        if (dragMotion) slideOffset.animateTo(
                            0f,
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                stiffness = Spring.StiffnessMediumLow,
                            ),
                            initialVelocity = releaseVelocity,
                        ) else slideOffset.snapTo(0f)
                    }
                }
            },
            onDragCancel = {
                dragging = false
                val distance = dragDistance
                scope.launch {
                    slideOffset.snapTo(distance)
                    if (dragMotion) slideOffset.animateTo(0f, spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow)) else slideOffset.snapTo(0f)
                }
            },
        )
    } else Modifier
    val taskFlow = remember(downloads, episode?.id) { downloads.downloads.map { it[episode?.id] }.distinctUntilChanged() }
    val task by taskFlow.collectAsStateWithLifecycle(initialValue = null)
    MaterialTheme(colorScheme = colors) {
        Surface(Modifier.fillMaxSize().graphicsLayer { translationX = if (dragMotion) (if (dragging) dragDistance else slideOffset.value) else 0f }.cirrusSourcePanel(corner = LibraryShapes.CardRadius).testTag("side_player"), color = colors.primaryContainer, contentColor = colors.onPrimaryContainer, shape = LibraryShapes.Card) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val paneHeight = maxHeight
                val paneWidth = maxWidth
                val fontScale = LocalDensity.current.fontScale
                val scrollAll = fontScale > 1.4f || paneHeight < 620.dp
                val coverSize = minOf(
                    paneWidth - 40.dp,
                    320.dp,
                    if (scrollAll) 240.dp else (paneHeight - 520.dp).coerceAtLeast(120.dp),
                ).coerceAtLeast(64.dp)
                Column(
                    Modifier.fillMaxSize().then(if (scrollAll) Modifier.verticalScroll(rememberScrollState()) else Modifier).padding(horizontal = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).then(collapseGesture).testTag("side_player_header"), verticalAlignment = Alignment.CenterVertically) {
                        Text("正在播放", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
                        Box {
                            IconButton({ menuOpen = true }, Modifier.size(48.dp)) { Icon(Icons.Outlined.MoreVert, "更多播放选项", Modifier.size(22.dp)) }
                            FeedTuneDropdownMenu(menuOpen, { menuOpen = false }) {
                                DropdownMenuItem(text = { Text("播放速度 · ${playerSpeedLabel(state.speed)}×") }, leadingIcon = { Icon(Icons.Outlined.Speed, null) }, onClick = { menuOpen = false; speedOpen = true })
                                DropdownMenuItem(text = { Text(if (state.sleepEndAt == null) "睡眠定时" else "睡眠定时已开启") }, leadingIcon = { Icon(Icons.Outlined.Timer, null) }, onClick = { menuOpen = false; sleepOpen = true })
                                if (!music) {
                                    DropdownMenuItem(text = { Text(if (state.shuffle) "关闭随机播放" else "随机播放") }, leadingIcon = { Icon(Icons.Outlined.Shuffle, null) }, onClick = { menuOpen = false; playback.setShuffle(!state.shuffle) })
                                    DropdownMenuItem(text = { Text(when (state.repeatMode) { 1 -> "单集循环"; 2 -> "列表循环"; else -> "不循环" }) }, leadingIcon = { Icon(Icons.Outlined.Repeat, null) }, onClick = { menuOpen = false; playback.setRepeatMode(when (state.repeatMode) { 0 -> 2; 2 -> 1; else -> 0 }) })
                                }
                                if (episode != null) DropdownMenuItem(
                                    text = { Text(if (episode.played) "标记为未播放" else "标记为已播完") },
                                    leadingIcon = { Icon(if (episode.played) Icons.Outlined.Refresh else Icons.Outlined.CheckCircle, null) },
                                    onClick = { menuOpen = false; controller.setPlayed(episode, !episode.played) },
                                    modifier = Modifier.testTag("side_player_played"),
                                )
                                DropdownMenuItem(text = { Text("文本、章节与播放页设置") }, leadingIcon = { Icon(Icons.AutoMirrored.Outlined.Subject, null) }, onClick = { menuOpen = false; onOpen() })
                            }
                        }
                    }
                    if (state.episodeId == null) {
                        Text("选择一集，开始聆听", Modifier.fillMaxWidth().padding(vertical = 40.dp), style = MaterialTheme.typography.titleMedium)
                    } else {
                        PlayerCookieCover(coverUrl, state.title, state.isPlaying && !state.isBuffering, active && !menuOpen && !speedOpen && !sleepOpen,
                            Modifier.size(coverSize).cirrusSourceCover(coverUrl, state.title, corner = LibraryShapes.CardRadius, shaped = true).then(collapseGesture), onOpen)
                        Spacer(Modifier.height(16.dp))
                        Column(Modifier.fillMaxWidth().then(collapseGesture).clickable(role = Role.Button, onClickLabel = "打开完整播放器", onClick = onOpen).heightIn(min = 48.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(state.title.ifBlank { episode?.title ?: "当前音频" }, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = if (scrollAll) 3 else 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                state.error?.let { "播放失败 · $it" } ?: if (state.isBuffering) "正在缓冲…" else state.author.ifBlank { episode?.author?.ifBlank { feed?.author.orEmpty() }.orEmpty() },
                                style = MaterialTheme.typography.bodyMedium, color = if (state.error != null) colors.error else colors.onSurfaceVariant, maxLines = if (scrollAll) 3 else 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        PlayerSeekBar(state, playback, active = active && !menuOpen && !speedOpen && !sleepOpen, tagged = active, compact = !scrollAll)
                        Spacer(Modifier.height(8.dp))
                        SideTransport(state, playback, active)
                        Spacer(Modifier.height(12.dp))
                        Surface(Modifier.fillMaxWidth().testTag("side_action_tray"), color = colors.surfaceContainerHigh, contentColor = colors.onPrimaryContainer, shape = CircleShape) {
                            Row(Modifier.fillMaxWidth().padding(3.dp), horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (music) {
                                    SideTrayCell(selected = state.shuffle, first = true) {
                                        IconToggleButton(state.shuffle, playback::setShuffle, Modifier.size(48.dp)) { Icon(Icons.Outlined.Shuffle, if (state.shuffle) "关闭随机播放" else "随机播放", Modifier.size(21.dp)) }
                                    }
                                    SideTrayCell(selected = state.repeatMode != 0) {
                                        IconToggleButton(state.repeatMode != 0, { playback.setRepeatMode(when (state.repeatMode) { 0 -> 2; 2 -> 1; else -> 0 }) }, Modifier.size(48.dp)) {
                                            Icon(if (state.repeatMode == 1) Icons.Outlined.RepeatOne else Icons.Outlined.Repeat, when (state.repeatMode) { 1 -> "单集循环"; 2 -> "列表循环"; else -> "不循环" }, Modifier.size(21.dp))
                                        }
                                    }
                                } else {
                                    SideTrayCell(first = true) { PlayerSeekStep(playback, -settings.rewindSeconds) }
                                    SideTrayCell { PlayerSeekStep(playback, settings.forwardSeconds) }
                                }
                                if (episode != null) {
                                    SideTrayCell(selected = episode.favorite) {
                                        IconButton({ controller.favorite(episode) }, Modifier.size(48.dp).semantics { contentDescription = if (episode.favorite) "取消收藏" else "收藏当前单集" }) {
                                            Icon(if (episode.favorite) Icons.Outlined.Favorite else Icons.Outlined.FavoriteBorder, null, Modifier.size(22.dp), tint = colors.onSurface)
                                        }
                                    }
                                    SideTrayCell { PlayerDownloadButton(episode, task, episode.id in offlineIds, downloads) }
                                }
                                SideTrayCell(last = true) {
                                    IconButton(onQueue, Modifier.size(48.dp).then(if (active) Modifier.testTag("open_queue") else Modifier)) { Icon(Icons.AutoMirrored.Outlined.QueueMusic, "打开播放队列", Modifier.size(22.dp)) }
                                }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            SideSectionTab("简介", showDescription, true, Modifier.weight(1f).testTag("side_description_tab")) { showDescription = true }
                            SideSectionTab(if (music) "歌词" else "章节", !showDescription, true,
                                Modifier.weight(1f).testTag(if (music) "side_text_tab" else "side_chapters_tab")) { showDescription = false }
                        }
                        Spacer(Modifier.height(8.dp))
                        Box(if (scrollAll) Modifier.fillMaxWidth().height(240.dp) else Modifier.fillMaxWidth().weight(1f)) {
                            if (showDescription) Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 12.dp)) {
                                if (episode?.description.isNullOrBlank()) Text("当前来源未提供单集简介", color = colors.onSurfaceVariant)
                                else EpisodeDescription(episode!!.description, state.durationMs.takeIf { it > 0 } ?: episodeDuration(episode),
                                    playback::seekTo, style = MaterialTheme.typography.bodyMedium)
                            }
                            else if (!music) ChapterList(document?.chapters.orEmpty(), state.positionMs, playback, Modifier.fillMaxSize())
                            else if (hasText && document != null) SideTextPreview(document!!, state, playback, active && !menuOpen && !speedOpen && !sleepOpen)
                            else Column(Modifier.fillMaxWidth().padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("暂无歌词", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                                TextButton(onOpen) { Text("打开播放器") }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                    }
                }
            }
        }
        if (speedOpen) PlayerPlaybackPreferencesDialog(state, playback) { speedOpen = false }
        if (sleepOpen) PlayerSleepDialog(state.sleepTimer, { sleepOpen = false }) { playback.setSleepTimerSelection(it); sleepOpen = false }
    }
}

@Composable
private fun RowScope.SideTrayCell(selected: Boolean = false, first: Boolean = false, last: Boolean = false, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(
        topStart = if (first) 24.dp else 8.dp,
        bottomStart = if (first) 24.dp else 8.dp,
        topEnd = if (last) 24.dp else 8.dp,
        bottomEnd = if (last) 24.dp else 8.dp,
    )
    Surface(Modifier.weight(1f).height(48.dp), color = if (selected) colors.secondaryContainer else colors.surfaceContainerHighest, shape = shape) {
        Box(contentAlignment = Alignment.Center) { content() }
    }
}

@Composable
private fun SideTransport(state: PlayerSnapshot, playback: PlaybackActions, active: Boolean) {
    val colors = MaterialTheme.colorScheme
    val mainColors = IconButtonDefaults.filledIconButtonColors(containerColor = colors.surfaceContainerLowest, contentColor = colors.onSurface)
    val previousInteraction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val playInteraction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val nextInteraction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        FilledTonalIconButton(playback::previous, Modifier.weight(1f).height(56.dp).motionPress(previousInteraction, enabled = active), shape = CircleShape, interactionSource = previousInteraction) { Icon(Icons.Outlined.SkipPrevious, "上一集", Modifier.size(26.dp)) }
        FilledIconButton(playback::toggle, Modifier.weight(1.35f).height(56.dp)
            .then(if (active) Modifier.testTag("player_toggle") else Modifier)
            .motionPress(playInteraction, enabled = active),
            shape = RoundedCornerShape(if (state.isPlaying) 20.dp else 28.dp), colors = mainColors, interactionSource = playInteraction,
        ) {
            PlayerPlayIcon(state.isPlaying, Modifier.size(30.dp))
        }
        val index = state.queueIds.indexOf(state.episodeId)
        FilledTonalIconButton(playback::next, Modifier.weight(1f).height(56.dp).motionPress(nextInteraction, enabled = active), enabled = index >= 0 && (index < state.queueIds.lastIndex || state.repeatMode == 2), shape = CircleShape, interactionSource = nextInteraction) { Icon(Icons.Outlined.SkipNext, "下一集", Modifier.size(26.dp)) }
    }
}

@Composable
private fun SideSectionTab(label: String, selected: Boolean, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(modifier.heightIn(min = 48.dp).background(if (selected) colors.surfaceContainerHighest else colors.surfaceContainerHigh, CircleShape)
        .selectable(selected = selected, enabled = enabled, role = Role.Tab, onClick = onClick), contentAlignment = Alignment.Center) {
        Text(label, color = colors.onSurface.copy(alpha = if (enabled) 1f else .55f), style = MaterialTheme.typography.labelLarge)
    }
}

