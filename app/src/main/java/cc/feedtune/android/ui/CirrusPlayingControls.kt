package cc.feedtune.android.ui

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material.icons.outlined.RepeatOne
import androidx.compose.material.icons.outlined.Shuffle
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.PlaybackActions
import cc.feedtune.android.core.PlayerSnapshot
import cc.feedtune.android.core.SleepTimerKind
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// CirrusMusic@fb22d386: ui/theme/tokens.cpp (expressive spring tokens).
private val CirrusFastSpatial = spring<Float>(dampingRatio = .6f, stiffness = 800f, visibilityThreshold = .001f)
private val CirrusDefaultSpatial = spring<Float>(dampingRatio = .8f, stiffness = 380f, visibilityThreshold = .001f)
private val CirrusFastEffects = spring<Float>(dampingRatio = 1f, stiffness = 3800f, visibilityThreshold = .001f)
private val CirrusDefaultEffects = spring<Float>(dampingRatio = 1f, stiffness = 1600f, visibilityThreshold = .001f)

/** PlayerTones.qml, using the full player's cover scheme with its true Material roles. */
@Immutable
internal data class CirrusPlayerTones(
    val background: Color,
    val ink: Color,
    val inkVariant: Color,
    val raised: Color,
    val tray: Color,
    val trayButton: Color,
    val track: Color,
    val primary: Color,
    val onPrimary: Color,
)

@Composable
internal fun cirrusPlayerTones(): CirrusPlayerTones {
    val scheme = MaterialTheme.colorScheme
    return remember(scheme) {
        val background = scheme.primaryContainer
        val ink = scheme.onPrimaryContainer
        val tray = mixCirrusPlayerColor(background, scheme.surfaceContainerLowest, .4f)
        CirrusPlayerTones(
            background = background,
            ink = ink,
            inkVariant = ink.copy(alpha = .72f),
            raised = mixCirrusPlayerColor(background, ink, .08f),
            tray = tray,
            trayButton = mixCirrusPlayerColor(tray, ink, .025f),
            track = ink.copy(alpha = .24f),
            primary = scheme.primary,
            onPrimary = scheme.onPrimary,
        )
    }
}

// CoverTheme's equivalent is private. Compose's Color.lerp uses Oklab, not Theme.mix's sRGB.
internal fun mixCirrusPlayerColor(from: Color, to: Color, fraction: Float): Color {
    val a = from.convert(ColorSpaces.Srgb)
    val b = to.convert(ColorSpaces.Srgb)
    val t = fraction.coerceIn(0f, 1f)
    return Color(
        red = a.red + (b.red - a.red) * t,
        green = a.green + (b.green - a.green) * t,
        blue = a.blue + (b.blue - a.blue) * t,
        alpha = a.alpha + (b.alpha - a.alpha) * t,
    )
}

/** The shared controls only; the parent owns the cover, its 32dp gap, and scrolling. */
@Composable
internal fun CirrusNowPlayingControls(
    state: PlayerSnapshot,
    playback: PlaybackActions,
    episode: Episode?,
    controller: LibraryUiController,
    active: Boolean,
    onSpeed: () -> Unit,
    onSleep: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tones = cirrusPlayerTones()
    val motion = rememberPlayerMotion(active, true)
    Column(
        modifier.fillMaxWidth().testTag("wide_player_controls"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CirrusPlayingHeading(state, episode, tones, motion)
        Spacer(Modifier.height(16.dp))
        // cirrus keeps both time labels below the wave, in the shared 56dp seek layout.
        Box(Modifier.fillMaxWidth().cirrusPlayerEntrance(CirrusEntranceGroup.Controls)) {
            PlayerSeekBar(state, playback, active = active, cirrus = true)
        }
        Spacer(Modifier.height(16.dp))
        CirrusPlayingTransport(state, playback, tones, motion)
        Spacer(Modifier.height(16.dp))
        CirrusPlayingTray(state, playback, episode, controller, tones, motion, onSpeed, onSleep)
    }
}

private data class CirrusHeading(val id: String?, val title: String, val author: String, val queueIndex: Int)

@Composable
private fun CirrusPlayingHeading(state: PlayerSnapshot, episode: Episode?, tones: CirrusPlayerTones, motion: Boolean) {
    val incoming = CirrusHeading(
        state.episodeId ?: episode?.id,
        state.title.ifBlank { episode?.title ?: "当前音频" },
        state.author.ifBlank { episode?.author.orEmpty() },
        state.episodeId?.let(state.queueIds::indexOf) ?: -1,
    )
    val latest by rememberUpdatedState(incoming)
    var shown by remember { mutableStateOf(incoming) }
    var lastIndex by remember { mutableIntStateOf(incoming.queueIndex) }
    val fade = remember { Animatable(1f) }
    val offset = remember { Animatable(0f) }
    // SongSwap.qml: only metadata changes identity; the seek and buttons stay mounted.
    LaunchedEffect(incoming.id, incoming.title, incoming.author, motion) {
        val direction = if (incoming.queueIndex >= lastIndex) 1f else -1f
        lastIndex = incoming.queueIndex
        if (!motion || incoming.id == shown.id) {
            shown = incoming
            fade.snapTo(1f)
            offset.snapTo(0f)
        } else {
            coroutineScope {
                launch { fade.animateTo(0f, CirrusFastEffects) }
                launch { offset.animateTo(-direction, CirrusFastEffects) }
            }
            shown = latest
            offset.snapTo(direction)
            coroutineScope {
                launch { fade.animateTo(1f, CirrusDefaultEffects) }
                launch { offset.animateTo(0f, CirrusDefaultSpatial) }
            }
        }
    }
    val distance = with(LocalDensity.current) { 12.dp.toPx() }
    val headingHeight = with(LocalDensity.current) { 32.sp.toDp() * 2 + 20.sp.toDp() } + 6.dp
    Column(
        Modifier.fillMaxWidth().heightIn(min = headingHeight).cirrusPlayerEntrance(CirrusEntranceGroup.Heading)
            .testTag("wide_player_heading").graphicsLayer {
            alpha = fade.value.coerceIn(0f, 1f)
            translationX = offset.value * distance
        },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            shown.title,
            Modifier.fillMaxWidth().testTag("wide_player_title").semantics { heading() },
            color = tones.ink,
            style = MaterialTheme.typography.headlineSmall,
            fontSize = 26.sp,
            lineHeight = 32.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            shown.author,
            Modifier.fillMaxWidth().testTag("wide_player_author"),
            color = tones.inkVariant,
            style = MaterialTheme.typography.titleMedium,
            fontSize = 14.sp,
            lineHeight = 20.sp,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Natural widths cap at 128/72dp. Presses borrow 15% from adjacent padding, as in Cirrus. */
@Composable
internal fun cirrusGroupWeights(
    interactions: List<MutableInteractionSource>,
    enabled: List<Boolean>,
    naturalWidth: Dp,
    motion: Boolean,
): List<Float> {
    return cirrusGroupWidths(interactions, enabled, List(interactions.size) { naturalWidth }, motion)
}

/** Redistribute press space while keeping unequal controls and every touch width >=48dp. */
@Composable
private fun cirrusGroupWidths(
    interactions: List<MutableInteractionSource>,
    enabled: List<Boolean>,
    naturalWidths: List<Dp>,
    motion: Boolean,
): List<Float> {
    val pressed = interactions.map { it.collectIsPressedAsState().value }
    val down = if (motion) pressed.indices.firstOrNull { pressed[it] && enabled[it] } else null
    val bases = naturalWidths.map { it.value.coerceAtLeast(48f) }
    val deltas = MutableList(interactions.size) { 0f }
    if (down != null) {
        val neighbours = listOf(down - 1, down + 1).filter { it in interactions.indices }
        val share = bases[down] * .15f / neighbours.size.coerceAtLeast(1)
        neighbours.forEach { neighbour ->
            val borrowed = minOf(share, bases[neighbour] - 48f)
            deltas[neighbour] = -borrowed
            deltas[down] += borrowed
        }
    }
    val animated = deltas.mapIndexed { index, delta ->
        val value by animateFloatAsState(
            targetValue = bases[index] + delta - 48f,
            animationSpec = if (motion) CirrusFastSpatial else snap(),
            label = "cirrus_group_weight_$index",
        )
        value.coerceAtLeast(0f)
    }
    // Bound spring overshoot too: no neighbour's measured touch width drops below 48dp.
    val extra = bases.sum() - 48f * interactions.size
    val sum = animated.sum()
    return animated.map { 48f + if (sum > 0f) it * extra / sum else extra / interactions.size }
}

@Composable
private fun CirrusPlayingTransport(state: PlayerSnapshot, playback: PlaybackActions, tones: CirrusPlayerTones, motion: Boolean) {
    val interactions = remember { List(3) { MutableInteractionSource() } }
    val current = state.episodeId?.let(state.queueIds::indexOf) ?: -1
    val repeatAll = state.repeatMode == 2
    // Real Media3 capabilities include shuffled traversal; fallbacks support preview/fake players.
    val previous = state.canGoPrevious ?: (current >= 0 && (current > 0 || repeatAll || state.positionMs > 0))
    val next = state.canGoNext ?: (current >= 0 && (current < state.queueIds.lastIndex || repeatAll))
    val enabled = listOf(previous, current >= 0 || state.episodeId != null, next)
    val playingShape = state.isPlaying || state.isBuffering
    BoxWithConstraints(Modifier.fillMaxWidth().cirrusPlayerEntrance(CirrusEntranceGroup.Controls), contentAlignment = Alignment.Center) {
        val available = maxWidth.coerceAtMost(344.dp)
        val primaryWidth = (available * .36f).coerceIn(72.dp, 112.dp)
        val sideWidth = ((available - primaryWidth - 24.dp) / 2).coerceIn(48.dp, 72.dp)
        val naturalWidths = listOf(sideWidth, primaryWidth, sideWidth)
        val transportWidth = sideWidth * 2 + primaryWidth + 24.dp
        val weights = cirrusGroupWidths(interactions, enabled, naturalWidths, motion)
        // Keep all three targets reachable below the minimum 192dp transport layout.
        val overflowScroll = rememberScrollState()
        Box(Modifier.width(minOf(maxWidth, transportWidth)).then(
            if (maxWidth < transportWidth) Modifier.horizontalScroll(overflowScroll) else Modifier,
        )) {
            Row(
                Modifier.width(transportWidth).height(88.dp).testTag("wide_player_transport"),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                repeat(3) { index ->
                    val pressed by interactions[index].collectIsPressedAsState()
                    val corner by animateFloatAsState(
                        targetValue = if (pressed && enabled[index]) 20f else if (index == 1) {
                            if (playingShape) 26f else 32f
                        } else 32f,
                        animationSpec = if (motion) CirrusDefaultEffects else snap(),
                        label = "cirrus_transport_corner_$index",
                    )
                    val description = when (index) {
                        0 -> "上一集"
                        2 -> "下一集"
                        else -> if (state.isBuffering) "正在加载" else if (state.isPlaying) "暂停" else "播放"
                    }
                    CirrusPlayingButton(
                        onClick = when (index) { 0 -> playback::previous; 2 -> playback::next; else -> playback::toggle },
                        description = description,
                        stateLabel = if (index == 1) when {
                            state.error != null -> "播放失败：${state.error}"
                            state.isBuffering -> "正在缓冲"
                            state.isPlaying -> "正在播放"
                            else -> "已暂停"
                        } else if (enabled[index]) "可用" else "不可用",
                        modifier = Modifier.weight(weights[index]).height(if (index == 1) 88.dp else 64.dp)
                            .then(if (index == 1) Modifier.testTag("player_toggle") else Modifier),
                        shape = RoundedCornerShape(corner.coerceAtLeast(0f).dp),
                        container = if (index == 1) tones.primary else mixCirrusPlayerColor(tones.background, tones.ink, .065f),
                        ink = if (index == 1) tones.onPrimary else tones.ink,
                        interaction = interactions[index],
                        enabled = enabled[index],
                    ) {
                        if (index == 1 && state.isBuffering) {
                            if (motion) CircularProgressIndicator(Modifier.size(40.dp), color = tones.onPrimary, strokeWidth = 3.dp)
                            else CircularProgressIndicator(progress = { .75f }, modifier = Modifier.size(40.dp), color = tones.onPrimary, strokeWidth = 3.dp)
                        } else Icon(
                            when (index) { 0 -> Icons.Filled.SkipPrevious; 2 -> Icons.Filled.SkipNext; else -> if (state.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow },
                            contentDescription = null,
                            modifier = Modifier.size(if (index == 1) 32.dp else 26.dp),
                            tint = if (index == 1) tones.onPrimary else tones.ink.copy(alpha = if (enabled[index]) 1f else .38f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CirrusPlayingTray(
    state: PlayerSnapshot,
    playback: PlaybackActions,
    episode: Episode?,
    controller: LibraryUiController,
    tones: CirrusPlayerTones,
    motion: Boolean,
    onSpeed: () -> Unit,
    onSleep: () -> Unit,
) {
    val interactions = remember { List(5) { MutableInteractionSource() } }
    val currentEpisode = episode?.takeIf { it.id == state.episodeId }
    val enabled = listOf(true, true, currentEpisode != null, state.episodeId != null, state.episodeId != null)
    val checked = listOf<Boolean?>(state.shuffle, state.repeatMode != 0, currentEpisode?.favorite == true, null, null)
    val sleepActive = state.sleepTimer.kind != SleepTimerKind.OFF || state.sleepEndAt != null
    val repeatLabel = when (state.repeatMode) { 1 -> "单集循环"; 2 -> "列表循环"; else -> "不循环" }
    val favoritePress by interactions[2].collectIsPressedAsState()
    var armedAt by remember(currentEpisode?.id) { mutableLongStateOf(0L) }
    val pop = remember(currentEpisode?.id) { Animatable(1f) }
    LaunchedEffect(favoritePress) { if (favoritePress && currentEpisode?.favorite == false) armedAt = SystemClock.uptimeMillis() }
    LaunchedEffect(currentEpisode?.id, currentEpisode?.favorite, motion) {
        if (motion && currentEpisode?.favorite == true && armedAt > 0 && SystemClock.uptimeMillis() - armedAt <= 2000) {
            armedAt = 0
            coroutineScope {
                val rise = launch { pop.animateTo(1.2f, CirrusFastSpatial) }
                delay(90)
                rise.cancelAndJoin()
                pop.animateTo(1f, CirrusFastSpatial)
            }
        } else pop.snapTo(1f)
    }
    BoxWithConstraints(Modifier.fillMaxWidth().cirrusPlayerEntrance(CirrusEntranceGroup.Secondary), contentAlignment = Alignment.Center) {
        val width = maxWidth.coerceAtMost(380.dp)
        val natural = ((width - 16.dp) / 5).coerceIn(48.dp, 72.dp)
        val weights = cirrusGroupWeights(interactions, enabled, natural, motion)
        val overflowScroll = rememberScrollState()
        Box(
            Modifier.width(width).height(60.dp).clip(CircleShape).background(tones.tray)
                .testTag("player_action_tray")
                .then(if (width < 256.dp) Modifier.horizontalScroll(overflowScroll) else Modifier).padding(4.dp),
        ) {
            Row(Modifier.width(natural * 5 + 8.dp).height(52.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                repeat(5) { index ->
                    val pressed by interactions[index].collectIsPressedAsState()
                    val selected = checked[index] == true || index == 4 && sleepActive
                    val selection by animateFloatAsState(
                        if (selected) 1f else 0f,
                        if (motion) CirrusDefaultEffects else snap(),
                        label = "cirrus_tray_selection_$index",
                    )
                    val inner by animateFloatAsState(
                        if (selected) 28f else if (pressed && enabled[index]) 4f else 8f,
                        if (motion) CirrusFastSpatial else snap(),
                        label = "cirrus_tray_corner_$index",
                    )
                    val corner = inner.coerceAtLeast(0f).dp
                    val ink = mixCirrusPlayerColor(tones.ink, tones.onPrimary, selection)
                    val description = when (index) {
                        0 -> if (state.shuffle) "关闭随机播放" else "随机播放"
                        1 -> "循环方式：$repeatLabel"
                        2 -> if (currentEpisode?.favorite == true) "取消收藏" else "收藏当前单集"
                        3 -> "播放速度"
                        else -> "睡眠定时"
                    }
                    val stateLabel = when (index) {
                        0 -> if (state.shuffle) "随机播放已开启" else "随机播放已关闭"
                        1 -> repeatLabel
                        2 -> if (currentEpisode?.favorite == true) "已收藏" else "未收藏"
                        3 -> "${playerSpeedLabel(state.speed)} 倍速"
                        else -> when (state.sleepTimer.kind) {
                            SleepTimerKind.END_CURRENT -> "播完当前集后停止"
                            SleepTimerKind.AFTER_EPISODES -> "再播完 ${state.sleepTimer.remainingEpisodes} 集后停止"
                            else -> if (sleepActive) "已开启" else "未开启"
                        }
                    }
                    Box(Modifier.weight(weights[index]).height(52.dp)) {
                        CirrusPlayingButton(
                            onClick = {
                                when (index) {
                                    0 -> playback.setShuffle(!state.shuffle)
                                    1 -> playback.setRepeatMode(when (state.repeatMode) { 0 -> 2; 2 -> 1; else -> 0 })
                                    2 -> currentEpisode?.let {
                                        if (!it.favorite) armedAt = SystemClock.uptimeMillis()
                                        controller.favorite(it)
                                    }
                                    3 -> onSpeed()
                                    else -> onSleep()
                                }
                            },
                            description = description,
                            stateLabel = stateLabel,
                            modifier = Modifier.fillMaxSize().testTag(when (index) {
                                0 -> "player_shuffle"; 1 -> "player_repeat"; 2 -> "player_favorite"
                                3 -> "player_speed"; else -> "player_sleep"
                            }),
                            shape = RoundedCornerShape(
                                topStart = if (index == 0) 28.dp else corner,
                                bottomStart = if (index == 0) 28.dp else corner,
                                topEnd = if (index == 4) 28.dp else corner,
                                bottomEnd = if (index == 4) 28.dp else corner,
                            ),
                            container = mixCirrusPlayerColor(tones.trayButton, tones.primary, selection),
                            ink = ink,
                            interaction = interactions[index],
                            enabled = enabled[index],
                            checked = checked[index],
                        ) {
                            if (index == 3) Text("${playerSpeedLabel(state.speed)}×",
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                                color = ink.copy(alpha = if (enabled[index]) 1f else .38f))
                            else Icon(
                                when (index) {
                                    0 -> Icons.Outlined.Shuffle
                                    1 -> if (state.repeatMode == 1) Icons.Outlined.RepeatOne else Icons.Outlined.Repeat
                                    2 -> if (currentEpisode?.favorite == true) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder
                                    else -> Icons.Outlined.Timer
                                },
                                contentDescription = null,
                                modifier = Modifier.size(24.dp).graphicsLayer {
                                    if (index == 2) { scaleX = pop.value; scaleY = pop.value }
                                },
                                tint = ink.copy(alpha = if (enabled[index]) 1f else .38f),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CirrusPlayingButton(
    onClick: () -> Unit,
    description: String,
    stateLabel: String,
    modifier: Modifier,
    shape: Shape,
    container: Color,
    ink: Color,
    interaction: MutableInteractionSource,
    enabled: Boolean = true,
    checked: Boolean? = null,
    content: @Composable () -> Unit,
) {
    val indication = ripple(color = ink)
    val click = if (checked == null) Modifier.clickable(
        interactionSource = interaction, indication = indication, enabled = enabled, role = Role.Button, onClick = onClick,
    ) else Modifier.toggleable(
        value = checked, interactionSource = interaction, indication = indication, enabled = enabled,
        role = Role.Checkbox, onValueChange = { onClick() },
    )
    Box(
        modifier.clip(shape).background(if (enabled) container else container.copy(alpha = container.alpha * .5f))
            .then(click).semantics { contentDescription = description; stateDescription = stateLabel },
        contentAlignment = Alignment.Center,
    ) { content() }
}
