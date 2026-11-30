package cc.feedtune.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.feedtune.android.core.EpisodeDocument
import cc.feedtune.android.core.PlaybackActions
import cc.feedtune.android.core.PlayerSnapshot

/** Compact, real document preview; imports and detailed controls live in the expanded player. */
@Composable
internal fun SideTextPreview(document: EpisodeDocument, state: PlayerSnapshot, playback: PlaybackActions, active: Boolean) {
    val settings = LocalAppSettings.current
    val list = key(document.episodeId) { rememberLazyListState() }
    var follow by rememberSaveable(document.episodeId) { mutableStateOf(true) }
    var visible by remember { mutableStateOf(false) }
    val motion = rememberPlayerMotion(active && visible, state.isPlaying && !state.isBuffering)
    val hasWords = remember(document.cues) { document.cues.any { it.words.isNotEmpty() } }
    val position = rememberTextClock(state, motion && hasWords && settings.wordHighlight) - document.offsetMs
    val current = document.cues.indexOfLast { it.startMs >= 0 && it.startMs <= position && (it.endMs < 0 || position < it.endMs) }
    val browser = remember(document.episodeId) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y != 0f) follow = false
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(list) { list.interactionSource.interactions.collect { if (it is DragInteraction.Start) follow = false } }
    LaunchedEffect(current, follow, active, visible, motion) {
        if (active && visible && follow && current >= 0) {
            val target = (current - 1).coerceAtLeast(0)
            if (motion) list.animateScrollToItem(target) else list.scrollToItem(target)
        }
    }
    Box(Modifier.fillMaxSize().onGloballyPositioned { coordinates ->
        val bounds = coordinates.boundsInWindow()
        visible = coordinates.isAttached && bounds.width > 0f && bounds.height > 0f
    }) {
        LazyColumn(
            state = list, modifier = Modifier.fillMaxSize().nestedScroll(browser).testTag("side_text_preview"),
            contentPadding = PaddingValues(top = 8.dp, bottom = 64.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            itemsIndexed(document.cues, key = { index, _ -> "${document.episodeId}:$index" }) { index, cue ->
                val selected = index == current
                val timed = cue.startMs >= 0
                val ink = MaterialTheme.colorScheme.onSurface
                val mutedInk = MaterialTheme.colorScheme.onSurfaceVariant
                val words = remember(cue) { timedWordSpans(cue) }
                Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).then(if (timed) Modifier.clickable(role = Role.Button, onClickLabel = "从此句播放") {
                    playback.seekTo((cue.startMs + document.offsetMs).coerceAtLeast(0)); follow = true
                } else Modifier), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (settings.showRomanization && cue.romanization.isNotBlank()) Text(cue.romanization, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    val annotated = buildAnnotatedString {
                        if (selected && settings.wordHighlight && words.isNotEmpty()) {
                            var cursor = 0
                            words.forEach { (start, word) ->
                                append(cue.text.substring(cursor, start))
                                withStyle(SpanStyle(color = if (position >= word.startMs) ink else mutedInk)) { append(word.text) }
                                cursor = start + word.text.length
                            }
                            append(cue.text.substring(cursor))
                        } else append(cue.text)
                    }
                    val size = settings.textSize.coerceIn(14f, 48f)
                    Text(
                        annotated, Modifier.fillMaxWidth(), color = if (selected || !timed) ink else mutedInk,
                        fontWeight = if (selected || settings.textBold) FontWeight.SemiBold else FontWeight.Normal,
                        fontSize = size.sp, lineHeight = (size * settings.textLineHeight.coerceIn(1.1f, 2.5f)).sp,
                        textAlign = if (settings.textCentered) TextAlign.Center else TextAlign.Start,
                    )
                    if (settings.showTranslation && cue.translation.isNotBlank()) Text(cue.translation, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (!follow && current >= 0) FilledTonalButton({ follow = true }, Modifier.align(Alignment.BottomCenter).heightIn(min = 48.dp)) { Text("回到当前句") }
    }
}
