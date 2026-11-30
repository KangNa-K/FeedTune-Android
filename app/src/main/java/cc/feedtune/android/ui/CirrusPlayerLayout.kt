package cc.feedtune.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.QueueMusic
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.feedtune.android.core.*
import cc.feedtune.android.text.LyricsSelectionPersistence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** Port of Cirrus ExpressivePlayer.qml (MIT), fixed reference fb22d386. */
@Composable
internal fun CirrusPlayerLayout(
    state: PlayerSnapshot, playback: PlaybackActions, episode: Episode?, feed: Feed?, coverUrl: String?,
    downloads: DownloadActions, offlineIds: Set<String>, controller: LibraryUiController,
    snackbar: SnackbarHostState, active: Boolean,
    lyricsShown: Boolean, onLyrics: (Boolean) -> Unit,
    toolsShown: Boolean, onTools: (Boolean) -> Unit,
    queueShown: Boolean, onQueue: () -> Unit,
    menuOpen: Boolean, onMenu: (Boolean) -> Unit,
    onClose: () -> Unit, onSpeed: () -> Unit, onSleep: () -> Unit,
    settingsShown: Boolean, onSettings: () -> Unit,
) {
    val policy = LocalMotionPolicy.current
    val density = LocalDensity.current
    val tones = cirrusPlayerTones()
    val repository = LocalContentRepository.current
    val features by repository.features.collectAsStateWithLifecycle()
    val document = features.documents[state.episodeId]
    var textTab by rememberSaveable { mutableIntStateOf(0) }
    var offsetEpisodeId by rememberSaveable { mutableStateOf<String?>(null) }
    val selectTextTab: (Int) -> Unit = { tab -> textTab = tab; onLyrics(true) }
    val music = feed?.mode == PlaybackMode.MUSIC
    val textLabel = if (music) "歌词" else "逐字稿"
    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().background(tones.background)
        .testTag("cirrus_player")) {
        val viewportWidth = maxWidth
        val viewportHeight = maxHeight
        val wide = maxWidth >= 900.dp
        val split = wide && lyricsShown
        val lyricsOnly = !wide && lyricsShown
        val area = if (split) maxWidth * .46f else maxWidth
        val columnWidth = minOf(440.dp, (area - if (split) 64.dp else 48.dp).coerceAtLeast(0.dp))
        val coverLimit = if (viewportWidth < 600.dp) (columnWidth - 16.dp).coerceAtLeast(0.dp) else minOf(columnWidth, 400.dp)
        var controlsHeight by remember { mutableStateOf(338.dp) }
        val coverSize = minOf(coverLimit, (maxHeight - 96.dp - 32.dp - controlsHeight).coerceAtLeast(minOf(176.dp, coverLimit)))
        val targetLeft = (area - columnWidth) / 2
        val targetTop = 72.dp + ((maxHeight - 96.dp - coverSize - 32.dp - controlsHeight) / 2).coerceAtLeast(0.dp)
        // Only view changes glide. A resize snaps, as in ExpressivePlayer.Follow.
        var previousSize by remember { mutableStateOf(maxWidth to maxHeight) }
        val resized = previousSize != (maxWidth to maxHeight)
        SideEffect { previousSize = maxWidth to maxHeight }
        val spatial = if (policy.enabled && !resized) spring<Dp>(dampingRatio = .8f, stiffness = 380f) else snap()
        val left by animateDpAsState(targetLeft, spatial, label = "cirrus_column_left")
        val top by animateDpAsState(targetTop, spatial, label = "cirrus_column_top")
        val effects = if (policy.enabled) spring<Float>(dampingRatio = 1f, stiffness = 1600f) else snap()
        val columnAlpha by animateFloatAsState(if (lyricsOnly) 0f else 1f,
            effects, label = "cirrus_column_fade")
        val lyricAlpha by animateFloatAsState(if (lyricsShown) 1f else 0f,
            effects, label = "cirrus_lyrics_fade")
        Box(Modifier.fillMaxSize().then(if (wide) Modifier.testTag("wide_player") else Modifier)) {
            if (lyricAlpha > .001f) {
                val lyricLeft = if (split) area + 16.dp else 32.dp
                val lyricRight = if (split) 48.dp else 32.dp
                PlayerTextPanel(state, playback, episode, snackbar,
                    Modifier.padding(start = lyricLeft, end = lyricRight, top = 72.dp,
                        bottom = if (split) 24.dp else 112.dp).fillMaxSize()
                        .graphicsLayer { alpha = lyricAlpha }.testTag("wide_player_text")
                        .cirrusPlayerEntrance(CirrusEntranceGroup.Heading)
                        .then(if (!lyricsShown) Modifier.semantics { hideFromAccessibility() } else Modifier),
                    active = active && lyricsShown, showTools = false,
                    onOpenTools = { selectTextTab(2) }, cirrus = true, selectedTab = textTab,
                    onTabSelected = selectTextTab)
            }
            if (columnAlpha > .001f) {
                val scroll = rememberScrollState()
                Column(Modifier.offset(x = left, y = top).width(columnWidth)
                    .heightIn(max = (viewportHeight - top - 24.dp).coerceAtLeast(0.dp))
                    .graphicsLayer { alpha = columnAlpha }
                    .then(if (lyricsOnly) Modifier.semantics { hideFromAccessibility() } else Modifier)
                    .verticalScroll(scroll, enabled = !lyricsOnly && scroll.maxValue > 0)
                    .testTag("wide_player_listening"), horizontalAlignment = Alignment.CenterHorizontally) {
                    CirrusPlayerCover(coverUrl, state, active && !lyricsOnly, Modifier.size(coverSize))
                    Spacer(Modifier.height(32.dp))
                    CirrusNowPlayingControls(state, playback, episode, controller, active && !lyricsOnly,
                        onSpeed = onSpeed, onSleep = onSleep,
                        modifier = Modifier.fillMaxWidth().onSizeChanged { controlsHeight = with(density) { it.height.toDp() } })
                }
            }
            if (!wide && columnAlpha < .999f) CirrusLyricsPill(state, playback, active && lyricsOnly,
                Modifier.align(Alignment.BottomCenter).padding(horizontal = 24.dp, vertical = 24.dp)
                    .graphicsLayer { alpha = 1f - columnAlpha }
                    .cirrusPlayerEntrance(CirrusEntranceGroup.Secondary)
                    .then(if (!lyricsOnly) Modifier.semantics { hideFromAccessibility() } else Modifier))
            Row(Modifier.fillMaxWidth().height(72.dp).padding(horizontal = 16.dp)
                .cirrusPlayerEntrance(CirrusEntranceGroup.Toolbar)
                .testTag("cirrus_player_toolbar"), verticalAlignment = Alignment.CenterVertically) {
                CirrusToolbarButton(Icons.Outlined.ExpandMore, "收起播放器", false, onClose)
                if (viewportWidth >= 600.dp) Text("正在播放", Modifier.weight(1f).padding(start = 16.dp),
                    style = MaterialTheme.typography.titleLarge, color = tones.ink,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                else Spacer(Modifier.weight(1f))
                val hasDirectTextTabs = viewportWidth >= 600.dp
                val showChapters = feed?.mode == PlaybackMode.PODCAST
                val toolbarInteractions = remember { List(3) { MutableInteractionSource() } }
                val toolbarWidths = cirrusGroupWeights(toolbarInteractions,
                    List(toolbarInteractions.size) { true }, 52.dp, policy.enabled)
                val textInteractions = remember(showChapters) {
                    List(if (showChapters) 2 else 1) { MutableInteractionSource() }
                }
                val textWidths = cirrusGroupWeights(textInteractions,
                    List(textInteractions.size) { true }, 52.dp, policy.enabled)
                val groupStart = if (hasDirectTextTabs) textInteractions.size else 0
                val groupEnd = groupStart + toolbarInteractions.size - 1
                CirrusToolbarCapsule(Modifier.testTag("cirrus_toolbar_capsule")) {
                    if (hasDirectTextTabs) {
                        CirrusToolbarButton(Icons.Outlined.Subject, "简介", lyricsShown && textTab == 2,
                            { if (lyricsShown && textTab == 2) onLyrics(false) else selectTextTab(2) }, Modifier.testTag("player_description_tab")
                                .semantics { selected = lyricsShown && textTab == 2 }, groupPosition = 0,
                            interaction = textInteractions[0], width = textWidths[0].dp, groupEndPosition = groupEnd)
                        if (showChapters) {
                            CirrusToolbarButton(Icons.Outlined.List, "章节 · ${document?.chapters?.size ?: 0}", lyricsShown && textTab == 1,
                                { if (lyricsShown && textTab == 1) onLyrics(false) else selectTextTab(1) }, Modifier.testTag("player_chapters_tab")
                                    .semantics { selected = lyricsShown && textTab == 1 }, groupPosition = 1,
                                interaction = textInteractions[1], width = textWidths[1].dp, groupEndPosition = groupEnd)
                        }
                    }
                    CirrusToolbarButton(Icons.Outlined.Lyrics, if (lyricsShown && textTab == 0) "显示封面" else textLabel, lyricsShown && textTab == 0,
                        { if (lyricsShown && textTab == 0) onLyrics(false) else selectTextTab(0) },
                        Modifier.testTag("cirrus_lyrics_toggle").semantics { selected = lyricsShown && textTab == 0 },
                        groupPosition = groupStart,
                        interaction = toolbarInteractions[0], width = toolbarWidths[0].dp, groupEndPosition = groupEnd)
                    CirrusToolbarButton(Icons.AutoMirrored.Outlined.QueueMusic, "打开播放队列", queueShown,
                        onQueue, Modifier.testTag("open_queue"), groupPosition = groupStart + 1,
                        interaction = toolbarInteractions[1], width = toolbarWidths[1].dp, groupEndPosition = groupEnd)
                    CirrusToolbarButton(Icons.Outlined.Tune, "调整设置", settingsShown,
                        onSettings, Modifier.testTag("open_player_settings").semantics { selected = settingsShown }, groupPosition = groupStart + 2,
                        interaction = toolbarInteractions[2], width = toolbarWidths[2].dp, groupEndPosition = groupEnd)
                }
                Spacer(Modifier.width(8.dp))
                Box {
                    CirrusToolbarButton(Icons.Outlined.MoreVert, "更多播放选项", false,
                        { onMenu(true) }, Modifier.testTag("wide_player_more"))
                    CirrusPlayerMenu(menuOpen, { onMenu(false) }, state, playback, episode, feed,
                        downloads, offlineIds, snackbar, onSpeed, onSleep,
                        { offsetEpisodeId = state.episodeId; onTools(true) }, textTab, lyricsShown, selectTextTab, viewportWidth < 600.dp,
                        showPlaybackActions = lyricsOnly)
                }
            }
        }
    }
    val offsetDocument = features.documents[offsetEpisodeId]
    if (toolsShown && offsetDocument != null) {
        AlertDialog(onDismissRequest = { onTools(false) },
            title = { Text("文本时间校准") },
            text = { TextOffsetControls(offsetDocument, snackbar) },
            confirmButton = { TextButton({ onTools(false) }) { Text("完成") } })
    }
}

/** Shared shell for the player and detail-page segmented toolbar controls. */
@Composable
internal fun CirrusToolbarCapsule(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Row(modifier,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically, content = content)
}

@Composable
internal fun CirrusToolbarButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String,
    selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, groupPosition: Int = -1,
    interaction: MutableInteractionSource? = null, width: Dp? = null, groupEndPosition: Int = 2) {
    val tones = cirrusPlayerTones()
    val colors = MaterialTheme.colorScheme
    val policy = LocalMotionPolicy.current
    val source = interaction ?: remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val corner by animateDpAsState(if (groupPosition < 0) {
        if (pressed) 8.dp else 20.dp
    } else if (selected) 20.dp else 4.dp,
        if (policy.enabled) spring(dampingRatio = if (groupPosition < 0) 1f else .6f,
            stiffness = if (groupPosition < 0) 1600f else 800f) else snap(), label = "cirrus_toolbar_corner")
    val selection by animateFloatAsState(if (selected) 1f else 0f,
        if (policy.enabled) spring(dampingRatio = 1f, stiffness = 1600f) else snap(), label = "cirrus_toolbar_selection")
    val shape = if (groupPosition < 0) RoundedCornerShape(corner) else RoundedCornerShape(
        topStart = if (groupPosition == 0) 20.dp else corner,
        bottomStart = if (groupPosition == 0) 20.dp else corner,
        topEnd = if (groupPosition == groupEndPosition) 20.dp else corner,
        bottomEnd = if (groupPosition == groupEndPosition) 20.dp else corner)
    Box(modifier.size(width ?: if (groupPosition < 0) 48.dp else 52.dp, 48.dp)
        .clip(shape).clickable(interactionSource = source, indication = ripple(color = tones.ink),
            role = androidx.compose.ui.semantics.Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Box(Modifier.size(if (groupPosition < 0) 40.dp else width ?: 52.dp, 40.dp).background(
            mixCirrusPlayerColor(tones.tray, colors.primary, selection), shape), contentAlignment = Alignment.Center) {
            Icon(icon, label, Modifier.size(24.dp), tint = mixCirrusPlayerColor(tones.ink, colors.onPrimary, selection))
        }
    }
}

@Composable
private fun CirrusPlayerCover(url: String?, state: PlayerSnapshot, active: Boolean, modifier: Modifier) {
    val policy = LocalMotionPolicy.current
    val slideDistance = with(LocalDensity.current) { MotionPanelSlide.toPx() }
    val incoming = CirrusCoverIdentity(url, state.episodeId, state.title)
    val latest by rememberUpdatedState(incoming)
    var shown by remember { mutableStateOf(incoming) }
    var lastIndex by remember { mutableIntStateOf(state.queueIds.indexOf(state.episodeId)) }
    val fade = remember { Animatable(1f) }
    val offset = remember { Animatable(0f) }
    val motion = policy.enabled && active
    LaunchedEffect(incoming, motion) {
        val index = state.queueIds.indexOf(state.episodeId)
        val direction = if (index >= lastIndex) 1f else -1f
        lastIndex = index
        if (!motion || shown.id == incoming.id) {
            shown = incoming
            fade.snapTo(1f)
            offset.snapTo(0f)
        } else {
            coroutineScope {
                launch { fade.animateTo(0f, spring(dampingRatio = 1f, stiffness = 3800f)) }
                launch { offset.animateTo(-direction, spring(dampingRatio = 1f, stiffness = 3800f)) }
            }
            shown = latest
            offset.snapTo(direction)
            coroutineScope {
                launch { fade.animateTo(1f, spring(dampingRatio = 1f, stiffness = 1600f)) }
                launch { offset.animateTo(0f, spring(dampingRatio = .8f, stiffness = 380f)) }
            }
        }
    }
    val rest by animateFloatAsState(if (state.isPlaying || state.isBuffering) 0f else 1f,
        if (policy.enabled) spring(dampingRatio = .8f, stiffness = 380f) else snap(), label = "cirrus_cover_rest")
    Box(modifier.testTag("wide_player_cover").graphicsLayer {
        alpha = fade.value.coerceIn(0f, 1f)
        translationX = offset.value * slideDistance
    }) {
        Artwork(shown.url, shown.title, Modifier.fillMaxSize().graphicsLayer {
            val scale = if (policy.enabled) 1f - .04f * rest else 1f
            scaleX = scale; scaleY = scale
        }.cirrusTargetCover(shown.url, shown.title, (24 + rest * 4).dp), corner = (24 + rest * 4).dp, describe = true)
    }
}

private data class CirrusCoverIdentity(val url: String?, val id: String?, val title: String)

/** The narrow lyrics view uses one 72dp tray; it never becomes a second full player. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CirrusLyricsPill(state: PlayerSnapshot, playback: PlaybackActions, active: Boolean, modifier: Modifier) {
    val tones = cirrusPlayerTones()
    var dragging by remember(state.episodeId) { mutableStateOf(false) }
    var dragged by remember(state.episodeId) { mutableFloatStateOf(0f) }
    var held by remember(state.episodeId) { mutableStateOf<Long?>(null) }
    LaunchedEffect(held) { if (held != null) { kotlinx.coroutines.delay(1500); held = null } }
    LaunchedEffect(state.positionMs) { held?.let { if (kotlin.math.abs(it - state.positionMs) <= 1000L) held = null } }
    val duration = state.durationMs.coerceAtLeast(0)
    val shownPosition = held ?: state.positionMs
    val fraction = if (dragging) dragged else if (duration > 0) (shownPosition.toDouble() / duration).toFloat().coerceIn(0f, 1f) else 0f
    val position = if (dragging) (fraction.toDouble() * duration).toLong() else shownPosition
    val running = rememberPlayerMotion(active && !dragging, state.isPlaying)
    val policy = LocalMotionPolicy.current
    val roundness by animateDpAsState(if (state.isPlaying || state.isBuffering) 16.dp else 28.dp,
        if (policy.enabled) spring(dampingRatio = .8f, stiffness = 380f) else snap(), label = "cirrus_pill_play_shape")
    Surface(modifier.fillMaxWidth().height(72.dp).testTag("cirrus_lyrics_pill"),
        shape = CircleShape, color = tones.tray, contentColor = tones.ink) {
        BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 8.dp)) {
            val tight = maxWidth < 340.dp || LocalDensity.current.fontScale > 1.3f
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically,
                // Material's slider extends its touch region by 10dp on each side.
                // Keep 12dp even below Cirrus's 480dp desktop minimum, so it cannot
                // overlap the neighbouring play/next targets on an Android phone.
                horizontalArrangement = Arrangement.spacedBy(if (tight) 12.dp else 0.dp)) {
                FilledIconButton(playback::toggle, Modifier.size(56.dp).testTag("player_toggle"),
                    enabled = active, shape = RoundedCornerShape(roundness)) {
                    PlayerPlayIcon(state.isPlaying || state.isBuffering, Modifier.size(24.dp))
                }
                if (!tight) {
                    Spacer(Modifier.width(16.dp))
                    Text(durationLabel(position), style = MaterialTheme.typography.labelLarge)
                    Spacer(Modifier.width(12.dp))
                }
                Column(Modifier.weight(1f)) {
                    Slider(fraction, { dragging = true; dragged = it }, modifier = Modifier.fillMaxWidth().height(40.dp).testTag("player_seek"),
                        enabled = active && duration > 0 && state.seekable, onValueChangeFinished = {
                            if (dragging && duration > 0) {
                                held = (dragged.toDouble() * duration).toLong().coerceIn(0, duration)
                                playback.seekTo(held!!)
                            }
                            dragging = false
                        }, thumb = { PlayerSeekThumb(4.dp, 32.dp, MaterialTheme.colorScheme.primary) },
                        track = { WaveProgress(fraction, LocalAppSettings.current.miniWave, running,
                            Modifier.fillMaxWidth().height(PlayerProgressTrackHeight), cirrus = true) })
                    if (tight) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(durationLabel(position), style = MaterialTheme.typography.labelSmall)
                        Text(if (duration > 0) durationLabel(duration) else "--:--", style = MaterialTheme.typography.labelSmall)
                    }
                }
                if (!tight) {
                    Spacer(Modifier.width(12.dp))
                    Text(if (duration > 0) durationLabel(duration) else "--:--", style = MaterialTheme.typography.labelLarge)
                    Spacer(Modifier.width(16.dp))
                }
                val current = state.episodeId?.let(state.queueIds::indexOf) ?: -1
                FilledTonalIconButton(playback::next, Modifier.size(56.dp).testTag("cirrus_pill_next"),
                    enabled = active && (state.canGoNext ?: (current >= 0 && (current < state.queueIds.lastIndex || state.repeatMode == 2))),
                    colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = tones.trayButton, contentColor = tones.ink)) {
                    Icon(Icons.Outlined.SkipNext, "下一集", Modifier.size(24.dp))
                }
            }
        }
    }
}

@Composable
private fun CirrusPlayerMenu(expanded: Boolean, onDismiss: () -> Unit, state: PlayerSnapshot,
    playback: PlaybackActions, episode: Episode?, feed: Feed?, downloads: DownloadActions,
    offlineIds: Set<String>, snackbar: SnackbarHostState, onSpeed: () -> Unit, onSleep: () -> Unit,
    onTools: () -> Unit, textTab: Int, textShown: Boolean, onTextTab: (Int) -> Unit, compactTextTabs: Boolean,
    showPlaybackActions: Boolean) {
    val repository = LocalContentRepository.current
    val scope = rememberCoroutineScope()
    val settings = LocalAppSettings.current
    val features by repository.features.collectAsStateWithLifecycle()
    val document = features.documents[state.episodeId]
    val taskFlow = remember(downloads, episode?.id) { downloads.downloads.map { it[episode?.id] }.distinctUntilChanged() }
    val task by taskFlow.collectAsStateWithLifecycle(initialValue = null)
    // Keep these across episode changes: a request always belongs to the clicked episode.
    var matchingTranscript by remember { mutableStateOf(false) }
    var markingPlayed by remember { mutableStateOf(false) }
    var lyricsEpisode by remember { mutableStateOf<Episode?>(null) }
    FeedTuneDropdownMenu(expanded, onDismiss) {
        if (compactTextTabs) {
            val tabs = if (feed?.mode == PlaybackMode.PODCAST) listOf(2, 1, 0) else listOf(2, 0)
            tabs.forEach { tab ->
                val label = when (tab) {
                    2 -> "简介"
                    1 -> "章节 · ${document?.chapters?.size ?: 0}"
                    else -> if (feed?.mode == PlaybackMode.MUSIC) "歌词" else "逐字稿"
                }
                DropdownMenuItem(text = { Text(label) }, modifier = Modifier.testTag(when (tab) {
                    2 -> "player_description_tab"
                    1 -> "player_chapters_tab"
                    else -> if (feed?.mode == PlaybackMode.MUSIC) "player_lyrics_tab" else "player_transcript_tab"
                }).semantics { selected = textShown && textTab == tab },
                    leadingIcon = { Icon(when (tab) { 2 -> Icons.Outlined.Subject; 1 -> Icons.Outlined.List; else -> Icons.Outlined.Lyrics }, null) },
                    trailingIcon = { if (textShown && textTab == tab) Icon(Icons.Outlined.Check, null) },
                    onClick = { onDismiss(); onTextTab(tab) })
            }
            HorizontalDivider()
        }
        if (showPlaybackActions) {
            DropdownMenuItem(text = { Text("播放速度 · ${playerSpeedLabel(state.speed)}×") },
                modifier = Modifier.testTag("player_menu_speed"),
                leadingIcon = { Icon(Icons.Outlined.Speed, null) },
                onClick = { onDismiss(); onSpeed() })
            DropdownMenuItem(text = { Text("睡眠定时") }, modifier = Modifier.testTag("player_menu_sleep"),
                leadingIcon = { Icon(Icons.Outlined.Timer, null) },
                onClick = { onDismiss(); onSleep() })
            HorizontalDivider()
        }
        if (episode != null && feed?.mode == PlaybackMode.MUSIC) {
            DropdownMenuItem(text = { Text("匹配歌词") }, modifier = Modifier.testTag("player_match_lyrics"),
                leadingIcon = { Icon(Icons.Outlined.Search, null) }, onClick = { onDismiss(); lyricsEpisode = episode })
        }
        if (episode != null && feed?.mode == PlaybackMode.PODCAST) {
            DropdownMenuItem(text = { Text(if (matchingTranscript) "正在匹配逐字稿…" else "匹配逐字稿") },
                modifier = Modifier.testTag("player_match_transcript"), enabled = !matchingTranscript,
                leadingIcon = { Icon(Icons.Outlined.Search, null) }, onClick = {
                    if (matchingTranscript) return@DropdownMenuItem
                    val target = episode
                    matchingTranscript = true
                    onDismiss()
                    scope.launch {
                        val message = try {
                            repository.matchXiaoyuzhouTranscript(target.id)
                            "已匹配「${target.title}」的逐字稿"
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            "匹配逐字稿失败：${error.message ?: "未知错误"}"
                        } finally { matchingTranscript = false }
                        snackbar.showSnackbar(message, withDismissAction = true)
                    }
                })
        }
        DropdownMenuItem(text = { Text("文本时间校准") }, modifier = Modifier.testTag("player_text_tools"),
            enabled = !document?.cues.isNullOrEmpty(), leadingIcon = { Icon(Icons.Outlined.Tune, null) },
            onClick = { onDismiss(); onTools() })
        if (feed?.mode != PlaybackMode.MUSIC) {
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text("后退 ${settings.rewindSeconds} 秒") }, leadingIcon = { Icon(Icons.Outlined.FastRewind, null) },
                onClick = { onDismiss(); playback.seekTo((state.positionMs - settings.rewindSeconds * 1000L).coerceAtLeast(0)) },
            )
            DropdownMenuItem(
                text = { Text("前进 ${settings.forwardSeconds} 秒") }, leadingIcon = { Icon(Icons.Outlined.FastForward, null) },
                onClick = { onDismiss(); playback.seekTo((state.positionMs + settings.forwardSeconds * 1000L).let { if (state.durationMs > 0) it.coerceAtMost(state.durationMs) else it }) },
            )
        }
        if (episode != null) {
            HorizontalDivider()
            val offline = episode.id in offlineIds
            val working = task?.status in listOf(DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED)
            DropdownMenuItem(text = { Text(when { offline -> "删除下载"; working -> "暂停下载"; task?.status == DownloadStatus.PAUSED -> "继续下载"; else -> "下载单集" }) },
                leadingIcon = { Icon(if (offline) Icons.Outlined.CheckCircle else Icons.Outlined.CloudDownload, null) }, onClick = {
                    onDismiss(); when { offline -> downloads.remove(episode.id); working -> downloads.pause(episode.id); else -> downloads.download(episode) }
                })
            DropdownMenuItem(text = { Text("已播完") }, modifier = Modifier.testTag("player_mark_played"),
                enabled = !markingPlayed,
                leadingIcon = { Icon(Icons.Outlined.DoneAll, null) }, onClick = {
                    if (markingPlayed) return@DropdownMenuItem
                    val target = episode
                    markingPlayed = true
                    onDismiss()
                    scope.launch {
                        val message = try {
                            val libraryRepository = repository as? LibraryRepository
                                ?: error("当前资料库不支持更新播放状态")
                            libraryRepository.setPlayed(target.id, true)
                            "已将「${target.title}」标记为已播完"
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            "播放状态更新失败：${error.message ?: "未知错误"}"
                        } finally { markingPlayed = false }
                        snackbar.showSnackbar(message, withDismissAction = true)
                    }
                })
        }
    }
    lyricsEpisode?.let { target ->
        key(target.id) {
            LyricsSearchDialog(target.title, target.author, target.durationSeconds.takeIf { it.isFinite() && it > 0 },
                onDismiss = { lyricsEpisode = null }, onApply = { selection ->
                    val persistence = repository as? LyricsSelectionPersistence
                        ?: error("当前资料库不支持保存歌曲信息")
                    persistence.applyLyricsSelection(target.id, selection)
                    scope.launch { snackbar.showSnackbar("已更新歌曲名称、歌手、封面与歌词", withDismissAction = true) }
                })
        }
    }
}

@Composable
internal fun CirrusSettingsOverlay(visible: Boolean, playback: PlaybackActions, onDismiss: () -> Unit) {
    BackHandler(visible, onDismiss)
    val policy = LocalMotionPolicy.current
    val slideDistance = with(LocalDensity.current) { MotionPanelSlide.toPx() }
    val closeFocus = remember { FocusRequester() }
    val slide by animateFloatAsState(if (visible) 1f else 0f,
        tween(if (policy.enabled && visible) policy.panelDuration else policy.stateDuration, easing = PlayerEaseOut),
        label = "cirrus_settings_slide")
    if (visible || slide > .001f) {
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
            Box(Modifier.matchParentSize().testTag("cirrus_settings_dismiss").clickable(
                interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss))
            Surface(Modifier.align(Alignment.TopEnd).padding(top = 72.dp, end = 24.dp, bottom = 24.dp)
                .width(minOf(440.dp, (maxWidth - 48.dp).coerceAtLeast(0.dp))).fillMaxHeight()
                .graphicsLayer {
                    translationX = if (policy.enabled) (1f - slide) * slideDistance else 0f
                    alpha = slide.coerceIn(0f, 1f)
                }
                .focusRequester(closeFocus).focusGroup().semantics { paneTitle = "播放页设置" }
                .testTag("cirrus_settings_panel"), shape = RoundedCornerShape(28.dp), color = cirrusPlayerTones().tray) {
                Column { PlayerSettingsContent(playback, onDismiss) }
            }
            LaunchedEffect(Unit) { closeFocus.requestFocus() }
        }
    }
}
