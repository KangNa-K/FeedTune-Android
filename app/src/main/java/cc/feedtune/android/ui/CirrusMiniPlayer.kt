package cc.feedtune.android.ui

import android.content.Context
import android.media.AudioManager
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.PlaylistPlay
import androidx.compose.material.icons.automirrored.outlined.QueueMusic
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.PlaybackActions
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.core.PlayerSnapshot

// CirrusMusic ui/components/MiniPlayer.qml (MIT). Width tiers use the actual toolbar
// width, after reserving the separate 56dp dock FAB and its 8dp gap.
internal data class CirrusMiniLayout(val barWidth: Float, val tier: Int, val dock: Boolean) {
    val groupWidth: Float get() = barWidth + if (dock) 64f else 0f
}

internal fun cirrusMiniLayout(width: Float, dock: Boolean, favorite: Boolean, queue: Boolean): CirrusMiniLayout {
    val available = width.coerceAtLeast(0f)
    val maximum = (960f + (available - 1400f).coerceAtLeast(0f) / 2f).coerceAtMost(1240f)
    val dockVisible = dock && available >= 480f
    val bar = minOf(maximum, (available - if (dockVisible) 64f else 0f).coerceAtLeast(0f))
    // This client has no comments service: omit that slot, as Cirrus does when hidden.
    val savedMedium = 40f + if (favorite) 0f else 40f
    val savedWide = savedMedium + if (queue) 0f else 40f
    return CirrusMiniLayout(bar, when {
        bar >= 880f - savedWide -> 2
        bar >= 620f - savedMedium -> 1
        else -> 0
    }, dockVisible)
}

internal fun nextMiniPlaybackMode(repeat: Int, shuffle: Boolean): Pair<Int, Boolean> = when {
    shuffle -> 0 to false
    repeat == 2 -> 1 to false
    repeat == 1 -> 0 to true
    else -> 2 to false
}

@Composable
internal fun CirrusMiniPlayerBar(
    state: PlayerSnapshot, playback: PlaybackActions, episode: Episode?, controller: LibraryUiController?,
    title: String, author: String, coverUrl: String?, duration: Long, mode: PlaybackMode,
    active: Boolean, controlsActive: Boolean, running: Boolean, modifier: Modifier,
    shadowElevation: Dp, onOpen: () -> Unit, onQueue: () -> Unit, onDock: (() -> Unit)?,
) {
    val settings = LocalAppSettings.current
    val colors = MaterialTheme.colorScheme
    val bufferingMotion = rememberPlayerMotion(controlsActive, state.isBuffering)
    BoxWithConstraints(modifier) {
        val layout = cirrusMiniLayout(maxWidth.value, onDock != null, settings.miniFavorite, settings.miniQueue)
        Row(Modifier.width(layout.groupWidth.dp).align(Alignment.Center).testTag("mini_player_group"),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(Modifier.width(layout.barWidth.dp).height(64.dp).cirrusSourcePanel().testTag("mini_player_bar"),
                color = colors.primaryContainer, contentColor = colors.onPrimaryContainer,
                shape = CircleShape, tonalElevation = 0.dp, shadowElevation = shadowElevation) {
                Row(Modifier.fillMaxSize().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    MiniPlayerTrack(state.episodeId, coverUrl, title, author, state.isBuffering,
                        Modifier.weight(1f).testTag("mini_player").clickable(enabled = controlsActive, role = Role.Button, onClickLabel = "打开完整播放器", onClick = onOpen),
                        artworkSize = 48.dp, running = running)
                    if (layout.tier > 0 && settings.miniFavorite && episode != null && controller != null) {
                        MiniMotionIconButton({ controller.favorite(episode) }, Modifier.size(48.dp), enabled = controlsActive) {
                            Icon(if (episode.favorite) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                                if (episode.favorite) "取消收藏" else "收藏当前单集", Modifier.size(24.dp))
                        }
                    }
                    if (layout.tier > 0) {
                        Spacer(Modifier.width(8.dp))
                        MiniPlayerTimeline(state, playback, duration, settings.miniWave, running,
                            Modifier.weight(if (layout.tier == 2) 1.4f else .85f), showTimes = layout.tier == 2, active = controlsActive)
                        Spacer(Modifier.width(16.dp))
                    } else Spacer(Modifier.width(8.dp))
                    Row(Modifier.testTag("mini_player_transport"), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (layout.tier > 0) MiniMotionIconButton(playback::previous, Modifier.size(48.dp).testTag("mini_player_previous"),
                            enabled = controlsActive && (state.canGoPrevious ?: true)) {
                            Icon(Icons.Filled.SkipPrevious, "上一集", Modifier.size(24.dp))
                        }
                        Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                            if (layout.tier == 0 && duration > 0) CircularProgressIndicator(
                                progress = { (state.positionMs.toDouble() / duration).toFloat().coerceIn(0f, 1f) },
                                modifier = Modifier.size(52.dp).testTag("mini_player_progress_ring"),
                                color = colors.primary, trackColor = colors.onPrimaryContainer.copy(alpha = .3f), strokeWidth = 3.dp)
                            val interaction = remember { MutableInteractionSource() }
                            FilledIconButton(onClick = playback::toggle, enabled = controlsActive,
                                modifier = Modifier.size(if (layout.tier > 0) 56.dp else 40.dp, if (layout.tier > 0) 48.dp else 40.dp)
                                    .motionPress(interaction, controlsActive).then(if (active) Modifier.testTag("player_toggle") else Modifier),
                                interactionSource = interaction,
                                shape = if (layout.tier > 0 && (state.isPlaying || state.isBuffering)) RoundedCornerShape(12.dp) else CircleShape,
                                colors = IconButtonDefaults.filledIconButtonColors(containerColor = colors.primary, contentColor = colors.onPrimary)) {
                                if (state.isBuffering) {
                                    if (bufferingMotion) CircularProgressIndicator(Modifier.size(24.dp), color = colors.onPrimary, strokeWidth = 2.dp)
                                    else CircularProgressIndicator(progress = { .75f }, modifier = Modifier.size(24.dp), color = colors.onPrimary, strokeWidth = 2.dp)
                                } else PlayerPlayIcon(state.isPlaying, Modifier.size(24.dp))
                            }
                        }
                        val music = mode == PlaybackMode.MUSIC
                        MiniMotionIconButton(onClick = {
                            if (layout.tier > 0 || music) playback.next() else {
                                val live = playback.state.value
                                val target = live.positionMs.coerceIn(0, Long.MAX_VALUE - 60_000) + settings.forwardSeconds * 1000L
                                playback.seekTo(if (live.durationMs > 0) target.coerceAtMost(live.durationMs) else target)
                            }
                        }, modifier = Modifier.size(48.dp).testTag("mini_player_forward"),
                            enabled = controlsActive && (layout.tier == 0 && !music || (state.canGoNext ?: true))) {
                            Icon(if (layout.tier > 0 || music) Icons.Filled.SkipNext else Icons.Outlined.FastForward,
                                if (layout.tier > 0) "下一集" else if (music) "下一首" else "前进 ${settings.forwardSeconds} 秒", Modifier.size(24.dp))
                        }
                    }
                    if (layout.tier == 2) {
                        Spacer(Modifier.width(4.dp))
                        MiniPlaybackModeButton(state, playback, controlsActive)
                        MiniVolumeButton(controlsActive)
                        if (settings.miniQueue) MiniMotionIconButton(onQueue,
                            Modifier.size(48.dp).then(if (active) Modifier.testTag("open_queue") else Modifier), enabled = controlsActive) {
                            Icon(Icons.AutoMirrored.Outlined.QueueMusic, "打开播放队列", Modifier.size(24.dp))
                        }
                    }
                }
            }
            if (layout.dock && onDock != null) SmallFloatingActionButton(onClick = onDock,
                modifier = Modifier.size(56.dp).testTag("dock_player"), shape = RoundedCornerShape(16.dp),
                containerColor = colors.tertiaryContainer, contentColor = colors.onTertiaryContainer,
                elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 3.dp)) {
                Icon(Icons.Outlined.VerticalSplit, "在右侧显示播放器", Modifier.size(24.dp))
            }
        }
    }
}

@Composable
private fun MiniPlaybackModeButton(state: PlayerSnapshot, playback: PlaybackActions, enabled: Boolean) {
    val label = when { state.shuffle -> "随机播放"; state.repeatMode == 2 -> "列表循环"; state.repeatMode == 1 -> "单集循环"; else -> "顺序播放" }
    MiniMotionIconButton(onClick = {
        val (repeat, shuffle) = nextMiniPlaybackMode(state.repeatMode, state.shuffle)
        playback.setRepeatMode(repeat)
        playback.setShuffle(shuffle)
    }, modifier = Modifier.size(48.dp).testTag("mini_player_mode"), enabled = enabled) {
        Icon(when { state.shuffle -> Icons.Outlined.Shuffle; state.repeatMode == 1 -> Icons.Outlined.RepeatOne
            state.repeatMode == 2 -> Icons.Outlined.Repeat; else -> Icons.AutoMirrored.Outlined.PlaylistPlay }, "播放方式：$label", Modifier.size(24.dp))
    }
}

@Composable
private fun MiniVolumeButton(enabled: Boolean) {
    val context = LocalContext.current
    val audio = remember(context) { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    var open by remember { mutableStateOf(false) }
    var volume by remember(audio) { mutableStateOf(MiniPlayerMediaVolume()) }
    val visible = open && enabled
    LaunchedEffect(enabled) {
        if (!enabled) open = false
    }
    DisposableEffect(audio, context, visible) {
        val observation = if (visible) observeMiniPlayerMediaVolume(audio, context) { volume = it } else null
        onDispose { observation?.close() }
    }
    Box {
        MiniMotionIconButton(onClick = { open = true }, modifier = Modifier.size(48.dp).testTag("mini_player_volume"), enabled = enabled) {
            Icon(Icons.Outlined.VolumeUp, "媒体音量", Modifier.size(24.dp))
        }
        DropdownMenu(expanded = visible, onDismissRequest = { open = false }) {
            Column(Modifier.width(216.dp).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("媒体音量", style = MaterialTheme.typography.labelLarge)
                Slider(value = volume.value.toFloat(), onValueChange = {
                    volume = setMiniPlayerMediaVolume(audio, it)
                }, valueRange = 0f..volume.maximum.coerceAtLeast(1).toFloat(), steps = (volume.maximum - 1).coerceAtLeast(0),
                    enabled = visible && volume.maximum > 0,
                    modifier = Modifier.testTag("mini_player_volume_slider").semantics { contentDescription = "媒体音量" })
            }
        }
    }
}
