package cc.feedtune.android.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.automirrored.outlined.QueueMusic
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.feedtune.android.core.*

/** Original shell/test entry point remains source-compatible. The richer overload adds library actions. */
@Composable
internal fun MiniPlayer(playback: PlaybackActions, modifier: Modifier = Modifier, active: Boolean = true, onOpen: () -> Unit, onQueue: () -> Unit) {
    MiniPlayerContent(playback, null, null, modifier, active, onOpen, onQueue)
}

@Composable
internal fun MiniPlayer(
    playback: PlaybackActions,
    downloads: DownloadActions,
    library: LibrarySnapshot,
    offlineIds: Set<String>,
    controller: LibraryUiController,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    onOpen: () -> Unit,
    onQueue: () -> Unit,
    onDock: (() -> Unit)? = null,
    shadowElevation: Dp = 3.dp,
    alwaysVisible: Boolean = false,
) {
    val state by playback.state.collectAsStateWithLifecycle()
    val episode = library.episodes.firstOrNull { it.id == state.episodeId }
    val feed = library.feeds.firstOrNull { it.id == episode?.feedId }
    MiniPlayerContent(playback, episode, controller, modifier, active, onOpen, onQueue, state.artworkUrl ?: episode?.artworkUrl ?: feed?.artworkUrl, onDock, shadowElevation, feed?.mode ?: PlaybackMode.PODCAST, alwaysVisible)
}

@Composable
private fun MiniPlayerContent(playback: PlaybackActions, episode: Episode?, controller: LibraryUiController?, modifier: Modifier, active: Boolean, onOpen: () -> Unit, onQueue: () -> Unit, artworkUrl: String? = null, onDock: (() -> Unit)? = null, shadowElevation: Dp = 3.dp, mode: PlaybackMode = PlaybackMode.PODCAST, alwaysVisible: Boolean = false) {
    val state by playback.state.collectAsStateWithLifecycle()
    val hasPlayback = state.episodeId != null
    if (!hasPlayback && !alwaysVisible) return
    val controlsActive = active && hasPlayback
    val title = if (hasPlayback) state.title else "还未开始播放"
    val author = if (hasPlayback) state.author else "选择节目开始收听"
    val ambientDensity = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(ambientDensity.density, 1f)) {
        val settings = LocalAppSettings.current
        val coverUrl = artworkUrl ?: state.artworkUrl ?: episode?.artworkUrl
        val cover by rememberCoverTheme(coverUrl, publish = controlsActive)
        val dark = playerDarkTheme(settings.theme)
        val scheme = remember(cover.seed, dark) { cirrusFullPlayerColorScheme(cover.seed, dark) }
        val duration = state.durationMs.takeIf { it > 0 } ?: episode?.let(::episodeDuration) ?: 0L
        val running = rememberPlayerMotion(controlsActive, state.isPlaying && !state.isBuffering)
        MaterialTheme(colorScheme = scheme) {
            CirrusMiniPlayerBar(state, playback, episode, controller, title, author, coverUrl, duration, mode,
                active, controlsActive, running, modifier, shadowElevation, onOpen, onQueue, onDock)
        }
    }
}

@Composable
internal fun MiniMotionIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    IconButton(
        onClick = onClick,
        modifier = modifier.motionPress(interaction, enabled),
        enabled = enabled,
        interactionSource = interaction,
        colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onPrimaryContainer),
        content = content,
    )
}

@Composable
private fun MiniMotionTonalIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: androidx.compose.ui.graphics.Shape = CircleShape,
    content: @Composable () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    FilledTonalIconButton(
        onClick = onClick,
        modifier = modifier.motionPress(interaction, enabled),
        enabled = enabled,
        shape = shape,
        interactionSource = interaction,
        content = content,
    )
}

@Composable
private fun MiniPlayerArtworkAndTitle(
    artworkUrl: String?, title: String, author: String, buffering: Boolean, modifier: Modifier, artworkSize: androidx.compose.ui.unit.Dp = 48.dp,
    showArtworkTitle: Boolean = true,
    rotation: () -> Float = { 0f },
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Artwork(artworkUrl, if (showArtworkTitle) title else "", Modifier.size(artworkSize)
            .graphicsLayer { rotationZ = rotation() }
            .cirrusSourceCover(artworkUrl, title, artworkSize / 2), corner = artworkSize / 2)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title.ifBlank { "当前音频" }, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (buffering) "正在缓冲…" else author.ifBlank { "继续聆听" }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private data class MiniPlayerTrackState(
    val episodeId: String?,
    val artworkUrl: String?,
    val title: String,
    val author: String,
    val buffering: Boolean,
)

@Composable
internal fun MiniPlayerTrack(
    episodeId: String?, artworkUrl: String?, title: String, author: String, buffering: Boolean,
    modifier: Modifier, artworkSize: androidx.compose.ui.unit.Dp = 48.dp, running: Boolean = false,
) {
    val policy = LocalMotionPolicy.current
    val phase = key(episodeId) { rememberPlayerPhase(running) }
    AnimatedContent(
        targetState = MiniPlayerTrackState(episodeId, artworkUrl, title, author, buffering),
        modifier = modifier,
        transitionSpec = {
            if (!policy.enabled) fadeIn(tween(policy.stateDuration, easing = PlayerEaseOut)) togetherWith fadeOut(tween(policy.stateDuration, easing = PlayerEaseOut))
            else (fadeIn(tween(MotionStateDuration, easing = PlayerEaseOut)) + scaleIn(initialScale = .98f, animationSpec = tween(MotionStateDuration, easing = PlayerEaseOut))) togetherWith
                (fadeOut(tween(MotionStateDuration, easing = PlayerEaseOut)) + scaleOut(targetScale = .98f, animationSpec = tween(MotionStateDuration, easing = PlayerEaseOut)))
        },
        label = "mini_player_track",
    ) { track ->
        MiniPlayerArtworkAndTitle(track.artworkUrl, track.title, track.author, track.buffering, Modifier.fillMaxWidth(), artworkSize,
            showArtworkTitle = track.episodeId != null,
            rotation = { if (policy.enabled) (phase.value * (360f / 24f)) % 360f else 0f })
    }
}

@Composable
internal fun PlayerPlayIcon(isPlaying: Boolean, modifier: Modifier = Modifier) {
    val policy = LocalMotionPolicy.current
    AnimatedContent(
        targetState = isPlaying,
        modifier = modifier,
        transitionSpec = {
            if (!policy.enabled) fadeIn(tween(policy.stateDuration, easing = PlayerEaseOut)) togetherWith fadeOut(tween(policy.stateDuration, easing = PlayerEaseOut))
            else (fadeIn(tween(MotionStateDuration, easing = PlayerEaseOut)) + scaleIn(initialScale = .86f, animationSpec = tween(MotionStateDuration, easing = PlayerEaseOut))) togetherWith
                (fadeOut(tween(MotionStateDuration, easing = PlayerEaseOut)) + scaleOut(targetScale = .86f, animationSpec = tween(MotionStateDuration, easing = PlayerEaseOut)))
        },
        label = "mini_player_play_icon",
    ) { playing ->
        Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (playing) "暂停播放" else "继续播放")
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun MiniPlayerTimeline(
    state: PlayerSnapshot, playback: PlaybackActions, duration: Long, wave: Boolean, running: Boolean, modifier: Modifier,
    showTimes: Boolean = true, active: Boolean = true,
) {
    var dragging by remember(state.episodeId) { mutableStateOf(false) }
    var dragged by remember(state.episodeId) { mutableFloatStateOf(0f) }
    val fraction = if (dragging) dragged else if (duration > 0) (state.positionMs.toDouble() / duration).toFloat().coerceIn(0f, 1f) else 0f
    val position = if (dragging) (fraction * duration).toLong() else state.positionMs
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (showTimes) Text(durationLabel(position), style = MaterialTheme.typography.labelSmall, maxLines = 1, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Slider(
            value = fraction,
            onValueChange = { dragging = true; dragged = it },
            onValueChangeFinished = {
                if (dragging && duration > 0) playback.seekTo((dragged * duration).toLong().coerceIn(0, duration))
                dragging = false
            },
            enabled = active && state.seekable && duration > 0,
            modifier = Modifier.weight(1f).height(44.dp).testTag("mini_player_seek"),
            thumb = { PlayerSeekThumb(12.dp, 16.dp, MaterialTheme.colorScheme.primary) },
            track = { WaveProgress(fraction, wave, running && !dragging, Modifier.fillMaxWidth().height(PlayerProgressTrackHeight), compact = true) },
        )
        if (showTimes) Text("−${durationLabel((duration - position).coerceAtLeast(0))}", style = MaterialTheme.typography.labelSmall, maxLines = 1,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun FullPlayer(
    playback: PlaybackActions,
    downloads: DownloadActions,
    library: LibrarySnapshot,
    offlineIds: Set<String>,
    controller: LibraryUiController,
    snackbar: SnackbarHostState,
    onDismiss: () -> Unit,
) {
    val state by playback.state.collectAsStateWithLifecycle()
    val episode = library.episodes.firstOrNull { it.id == state.episodeId }
    val feed = library.feeds.firstOrNull { it.id == episode?.feedId }
    val settings = LocalAppSettings.current
    val dark = playerDarkTheme(settings.playerTheme)
    val coverUrl = state.artworkUrl ?: episode?.artworkUrl ?: feed?.artworkUrl
    val cover by rememberCoverTheme(coverUrl)
    val colors = remember(cover.seed, dark) { cirrusFullPlayerColorScheme(cover.seed, dark) }
    var textShown by rememberSaveable { mutableStateOf(false) }
    val settingsRepository = LocalSettingsRepository.current
    val startsWide = LocalWindowInfo.current.containerSize.width >= with(LocalDensity.current) { 900.dp.toPx() }
    var lyricsShown by rememberSaveable { mutableStateOf(settings.playerLyricsShown ?: startsWide) }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var speedOpen by rememberSaveable { mutableStateOf(false) }
    var sleepOpen by rememberSaveable { mutableStateOf(false) }
    var queueShown by rememberSaveable { mutableStateOf(false) }
    val queueBackgroundFocus = remember { FocusRequester() }
    var queueFocusSaved by remember { mutableStateOf(false) }
    val openQueue = {
        settingsOpen = false
        queueFocusSaved = queueBackgroundFocus.saveFocusedChild()
        queueShown = true
    }
    val restoreQueueFocus = {
        if (queueFocusSaved && !queueBackgroundFocus.restoreFocusedChild()) queueBackgroundFocus.requestFocus()
        queueFocusSaved = false
    }
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    val closePlayer = {
        when {
            queueShown -> queueShown = false
            settingsOpen -> settingsOpen = false
            else -> closing = true
        }
    }
    Dialog(onDismissRequest = closePlayer, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        MaterialTheme(colorScheme = colors) {
            PlayerSystemBars(dark)
            PlayerExpansion(closing, closePlayer, onDismiss) { dragToDismiss ->
                Surface(Modifier.fillMaxSize().then(if (queueShown || settingsOpen) Modifier else dragToDismiss).testTag("full_player"), color = colors.surface) {
                    val active = !closing && !settingsOpen && !speedOpen && !sleepOpen && !queueShown && !menuOpen
                    Box(Modifier.fillMaxSize().onKeyEvent { event ->
                        // Bubble after the focused lyric/volume/slider handles its own keys.
                        if (event.type != KeyEventType.KeyDown || event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) false
                        else when (event.key) {
                            Key.Spacebar -> { playback.toggle(); true }
                            Key.DirectionLeft, Key.DirectionRight -> {
                                if (!state.seekable) false else {
                                    val delta = if (event.key == Key.DirectionLeft) -5_000L else 5_000L
                                    val target = (state.positionMs + delta).coerceAtLeast(0)
                                    playback.seekTo(if (state.durationMs > 0) target.coerceAtMost(state.durationMs) else target)
                                    true
                                }
                            }
                            Key.L -> {
                                lyricsShown = !lyricsShown
                                settingsRepository.update { it.copy(playerLyricsShown = lyricsShown) }
                                true
                            }
                            Key.Q -> { if (queueShown) queueShown = false else openQueue(); true }
                            Key.Escape -> { closePlayer(); true }
                            else -> false
                        }
                    }) {
                        Box(Modifier.fillMaxSize().focusRequester(queueBackgroundFocus).focusGroup().semantics { if (queueShown || settingsOpen) hideFromAccessibility() }) {
                            CirrusPlayerLayout(state, playback, episode, feed, coverUrl, downloads, offlineIds,
                                controller, snackbar, active, lyricsShown, { shown -> lyricsShown = shown; settingsRepository.update { it.copy(playerLyricsShown = shown) } }, textShown, { textShown = it },
                                queueShown, { if (queueShown) queueShown = false else openQueue() },
                                menuOpen, { menuOpen = it },
                                closePlayer, { speedOpen = true }, { sleepOpen = true },
                                settingsShown = settingsOpen, onSettings = { queueShown = false; menuOpen = false; settingsOpen = true })
                        }
                        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).widthIn(max = 680.dp).safeDrawingPadding())
                        PlayerQueueOverlay(queueShown, playback, library, { queueShown = false }, queueBackgroundFocus, queueFocusSaved, restoreQueueFocus, cirrus = true)
                        CirrusSettingsOverlay(settingsOpen, playback) { settingsOpen = false }
                    }
                }
            }
            if (speedOpen) PlayerPlaybackPreferencesDialog(state, playback) { speedOpen = false }
            if (sleepOpen) PlayerSleepDialog(state.sleepTimer, { sleepOpen = false }) { playback.setSleepTimerSelection(it); sleepOpen = false }
        }
    }
}
