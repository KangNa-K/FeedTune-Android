package cc.feedtune.android.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.Search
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
import cc.feedtune.android.core.*
import cc.feedtune.android.text.LyricsSelectionPersistence
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Composable
internal fun PlayerTextPanel(
    state: PlayerSnapshot,
    playback: PlaybackActions,
    episode: Episode?,
    snackbar: SnackbarHostState,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    initialTab: Int = 0,
    showTools: Boolean = true,
    onOpenTools: (() -> Unit)? = null,
    cirrus: Boolean = false,
    selectedTab: Int? = null,
    onTabSelected: ((Int) -> Unit)? = null,
) {
    val repository = LocalContentRepository.current
    val features by repository.features.collectAsStateWithLifecycle()
    val library = (repository as? LibraryRepository)?.library?.collectAsStateWithLifecycle()?.value
    val mode = library?.feeds?.firstOrNull { it.id == episode?.feedId }?.mode ?: PlaybackMode.PODCAST
    val isMusic = mode == PlaybackMode.MUSIC
    val document = features.documents[state.episodeId]
    val scope = rememberCoroutineScope()
    var localTab by rememberSaveable { mutableIntStateOf(initialTab) }
    val tab = selectedTab ?: localTab
    val selectTab: (Int) -> Unit = { value ->
        if (onTabSelected != null) onTabSelected(value) else localTab = value
    }
    // Pin the target while the search dialog is open, even if playback advances.
    var lyricsEpisode by remember { mutableStateOf<Episode?>(null) }
    var visible by remember { mutableStateOf(false) }
    Column(modifier.onGloballyPositioned { coordinates ->
        val bounds = coordinates.boundsInWindow()
        visible = coordinates.isAttached && bounds.width > 0f && bounds.height > 0f
    }) {
        if (showTools) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(tab == 2, { selectTab(2) }, { Text("简介") }, modifier = Modifier.heightIn(min = 48.dp).testTag("player_description_tab"))
            FilterChip(tab == 1, { selectTab(1) }, { Text("章节 · ${document?.chapters?.size ?: 0}") }, modifier = Modifier.heightIn(min = 48.dp).testTag("player_chapters_tab"))
            FilterChip(tab == 0, { selectTab(0) }, { Text(if (isMusic) "歌词" else "逐字稿") },
                modifier = Modifier.heightIn(min = 48.dp).testTag(if (isMusic) "player_lyrics_tab" else "player_transcript_tab"))
            if (isMusic) TextButton(onClick = { lyricsEpisode = episode },
                modifier = Modifier.heightIn(min = 48.dp).testTag("text_search_lyrics")) {
                Icon(Icons.Outlined.Search, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("匹配歌曲与歌词")
            }
        }
        if (showTools && document?.source?.isNotBlank() == true) Text(documentSourceLabel(document.source), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 4.dp), maxLines = 2)
        if (tab == 2) {
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("关于这一集", style = MaterialTheme.typography.titleMedium)
                if (episode?.description.isNullOrBlank()) Text("当前来源未提供单集简介", color = MaterialTheme.colorScheme.onSurfaceVariant)
                else EpisodeDescription(episode!!.description, state.durationMs.takeIf { it > 0 } ?: episodeDuration(episode), playback::seekTo)
            }
        } else if (tab == 0) {
            val timedLyrics = isMusic && document?.cues?.any { it.startMs >= 0 } == true
            if (timedLyrics || (showTools && !document?.cues.isNullOrEmpty())) {
                TextOffsetControls(document!!, snackbar, lyrics = timedLyrics)
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                if (document?.cues.isNullOrEmpty() && mode == PlaybackMode.PODCAST) {
                    Column(Modifier.fillMaxWidth().padding(vertical = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("暂无逐字稿，可在右上角菜单选择“匹配逐字稿”重试。", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (!showTools && onOpenTools != null) TextButton(onOpenTools, Modifier.heightIn(min = 48.dp)) { Text("查看简介与章节") }
                    }
                } else if (document?.cues.isNullOrEmpty() && cirrus && !showTools) {
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        Column(Modifier.fillMaxWidth().padding(top = maxHeight * .3f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Text("暂无歌词或文本", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (onOpenTools != null) TextButton(onOpenTools, Modifier.heightIn(min = 48.dp)) { Text("查看简介与章节") }
                        }
                    }
                } else if (document?.cues.isNullOrEmpty()) {
                    Column(Modifier.fillMaxWidth().padding(vertical = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("让声音，也能被阅读", style = MaterialTheme.typography.headlineSmall)
                        Text(if (isMusic) "可通过“匹配歌曲与歌词”选择歌词。有时间轴的段落可轻点跳转。" else "有时间轴的文本段落可轻点跳转。", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (!episode?.description.isNullOrBlank()) EpisodeDescription(episode!!.description,
                            state.durationMs.takeIf { it > 0 } ?: episodeDuration(episode), playback::seekTo,
                            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodyMedium)
                    }
                } else if (cirrus) CirrusLyrics(document!!, state, playback, active && visible, Modifier.fillMaxSize(), expressive = isMusic)
                else TimedText(document!!, state, playback, active && visible, Modifier.fillMaxSize())
            }
        } else {
            ChapterList(document?.chapters.orEmpty(), state.positionMs, playback, Modifier.fillMaxWidth().weight(1f))
        }
    }
    lyricsEpisode?.let { target ->
        key(target.id) {
            LyricsSearchDialog(target.title, target.author, target.durationSeconds.takeIf { it.isFinite() && it > 0 },
                onDismiss = { lyricsEpisode = null }, onApply = { selection ->
                    val persistence = repository as? LyricsSelectionPersistence
                        ?: error("当前资料库尚未支持保存歌曲信息，请更新后重试")
                    persistence.applyLyricsSelection(target.id, selection)
                    scope.launch { snackbar.showSnackbar("已应用所选歌词", withDismissAction = true) }
                })
        }
    }
}

internal fun documentSourceLabel(source: String): String = when {
    source.startsWith("local:", ignoreCase = true) -> {
        val filename = source.substringAfter(':').substringAfterLast('/').substringAfterLast('\\').trim()
        when {
            filename.startsWith("qq_music-") -> "QQ 音乐 · 已选歌词"
            filename.startsWith("netease-") -> "网易云音乐 · 已选歌词"
            filename.isBlank() -> "已导入的文本"
            else -> "已导入 · $filename"
        }
    }
    source.startsWith("https://", ignoreCase = true) || source.startsWith("http://", ignoreCase = true) || source.startsWith("publisher:", ignoreCase = true) -> "发布者提供"
    else -> "已保存的文本"
}

@Composable
internal fun TextOffsetControls(
    document: EpisodeDocument,
    snackbar: SnackbarHostState,
    lyrics: Boolean = false,
) {
    val repository = LocalContentRepository.current
    val scope = rememberCoroutineScope()
    val mutex = remember(document.episodeId) { Mutex() }
    fun adjust(delta: Long?) {
        scope.launch {
            try {
                mutex.withLock {
                    val current = repository.features.value.documents[document.episodeId]?.offsetMs ?: document.offsetMs
                    repository.setDocumentOffset(document.episodeId, if (delta == null) 0 else (current + delta).coerceIn(-86_400_000, 86_400_000))
                }
            }
            catch (error: Exception) {
                if (error is CancellationException) throw error
                snackbar.showSnackbar("时间偏移更新失败：${error.message.orEmpty().take(120)}")
            }
        }
    }
    val prefix = if (lyrics) "lyric_offset" else "text_offset"
    val subject = if (lyrics) "歌词" else "文本"
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).testTag("${prefix}_controls"),
        verticalAlignment = Alignment.CenterVertically) {
        Text("${if (lyrics) "歌词延迟" else "偏移"} ${if (document.offsetMs > 0) "+" else ""}${document.offsetMs} ms",
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        IconButton({ adjust(-100) }, Modifier.testTag("${prefix}_minus"), enabled = document.offsetMs > -86_400_000) {
            Icon(Icons.Outlined.Remove, "${subject}提前 100 毫秒")
        }
        IconButton({ adjust(100) }, Modifier.testTag("${prefix}_plus"), enabled = document.offsetMs < 86_400_000) {
            Icon(Icons.Outlined.Add, "${subject}延后 100 毫秒")
        }
        TextButton({ adjust(null) }, Modifier.heightIn(min = 48.dp).testTag("${prefix}_reset"),
            enabled = document.offsetMs != 0L) { Text("重置") }
    }
}

@Composable
private fun TimedText(document: EpisodeDocument, state: PlayerSnapshot, playback: PlaybackActions, active: Boolean, modifier: Modifier) {
    val settings = LocalAppSettings.current
    val listState = key(document.episodeId) { rememberLazyListState() }
    var following by rememberSaveable(document.episodeId) { mutableStateOf(true) }
    val hasTimedWords = remember(document.cues) { document.cues.any { it.words.isNotEmpty() } }
    val interpolate = rememberPlayerMotion(active && settings.wordHighlight, state.isPlaying && !state.isBuffering) && hasTimedWords
    val clock = rememberTextClock(state, interpolate)
    val position = clock - document.offsetMs
    val index = document.cues.indexOfLast { it.startMs >= 0 && it.startMs <= position && (it.endMs < 0 || position < it.endMs) }
    val motion = rememberPlayerMotion(active, true)
    val viewportHeight by remember(listState) { derivedStateOf { listState.layoutInfo.viewportSize.height } }
    val scrollConnection = remember(document.episodeId) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y != 0f) following = false
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { if (it is DragInteraction.Start) following = false }
    }
    LaunchedEffect(listState, index, following, active, motion, viewportHeight, settings.textSize, settings.textLineHeight) {
        if (active && following && index >= 0 && viewportHeight > 0) {
            if (motion && shouldAnimateTimedTextFollow(listState.firstVisibleItemIndex, index)) {
                val visibleTarget = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
                if (visibleTarget != null) {
                    listState.animateScrollBy(
                        visibleTarget.offset - viewportHeight / 4f,
                        spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMedium,
                        ),
                    )
                } else listState.animateScrollToItem(index, -viewportHeight / 4)
            }
            else listState.scrollToItem(index, -viewportHeight / 4)
        }
    }
    Box(modifier) {
        val fontSize = settings.textSize.coerceIn(14f, 48f)
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().nestedScroll(scrollConnection).testTag("player_timed_text"),
            contentPadding = PaddingValues(top = 24.dp, bottom = 160.dp),
            verticalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            itemsIndexed(document.cues, key = { i, _ -> "${document.episodeId}:$i" }) { i, cue ->
                val selected = i == index
                val timed = cue.startMs >= 0
                val ink = MaterialTheme.colorScheme.onSurface
                val mutedInk = MaterialTheme.colorScheme.onSurfaceVariant
                val style = MaterialTheme.typography.headlineSmall.copy(
                    fontSize = fontSize.sp,
                    lineHeight = (fontSize * settings.textLineHeight.coerceIn(1.1f, 2.5f)).sp,
                    fontWeight = if (settings.textBold || selected) FontWeight.Bold else FontWeight.Medium,
                    textAlign = if (settings.textCentered) TextAlign.Center else TextAlign.Start,
                )
                Column(
                    Modifier.fillMaxWidth().then(if (timed) Modifier.clickable(role = Role.Button, onClickLabel = "从此段播放") {
                        playback.seekTo((cue.startMs + document.offsetMs).coerceAtLeast(0)); following = true
                    } else Modifier).testTag("player_text_cue:$i").padding(vertical = 8.dp).heightIn(min = 48.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    horizontalAlignment = if (settings.textCentered) Alignment.CenterHorizontally else Alignment.Start,
                ) {
                    if (cue.speaker.isNotBlank()) Text(
                        cue.speaker, color = if (selected) MaterialTheme.colorScheme.primary else mutedInk,
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.testTag("player_text_speaker:$i"),
                    )
                    if (settings.showRomanization && cue.romanization.isNotBlank()) Text(cue.romanization, color = mutedInk, style = MaterialTheme.typography.bodyMedium)
                    // Highlight only genuine word timestamps. Never synthesize timing from line length.
                    val spans = remember(cue) { timedWordSpans(cue) }
                    val text = buildAnnotatedString {
                        if (selected && settings.wordHighlight && spans.isNotEmpty()) {
                            var cursor = 0
                            spans.forEach { (start, word) ->
                                append(cue.text.substring(cursor, start))
                                withStyle(SpanStyle(color = if (position >= word.startMs) ink else mutedInk)) { append(word.text) }
                                cursor = start + word.text.length
                            }
                            append(cue.text.substring(cursor))
                        } else append(cue.text)
                    }
                    Text(text, Modifier.fillMaxWidth(), style = style, color = if (selected || !timed) ink else mutedInk)
                    if (settings.showTranslation && cue.translation.isNotBlank()) Text(
                        cue.translation, Modifier.fillMaxWidth(), color = if (selected) ink else mutedInk,
                        style = MaterialTheme.typography.bodyLarge, textAlign = style.textAlign,
                    )
                }
            }
        }
        if (!following && index >= 0) FilledTonalButton({ following = true }, Modifier.align(Alignment.BottomCenter).padding(12.dp).heightIn(min = 48.dp)) {
            Icon(Icons.Outlined.MyLocation, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("回到正在播放")
        }
    }
}

internal const val TimedTextAnimatedFollowDistance = 2

internal fun shouldAnimateTimedTextFollow(firstVisibleItem: Int, targetItem: Int): Boolean =
    targetItem >= 0 && kotlin.math.abs(targetItem - firstVisibleItem) <= TimedTextAnimatedFollowDistance

/** Preserve untimed whitespace/punctuation in TTML; associate only exact, ordered word spans. */
internal fun timedWordSpans(cue: TextCue): List<Pair<Int, TimedWord>> {
    var cursor = 0
    return buildList {
        cue.words.forEach { word ->
            if (word.text.isEmpty() || word.startMs < 0 || word.endMs <= word.startMs) return@forEach
            val start = cue.text.indexOf(word.text, cursor)
            if (start < 0) return emptyList()
            add(start to word)
            cursor = start + word.text.length
        }
    }
}

/** Interpolate the service's 500 ms checkpoints only while timed words are visibly playing. */
@Composable
internal fun rememberTextClock(state: PlayerSnapshot, running: Boolean): Long {
    var position by remember(state.episodeId) { mutableLongStateOf(state.positionMs) }
    LaunchedEffect(state.episodeId, state.positionMs, state.speed, running) {
        position = state.positionMs
        if (running) {
            val origin = android.os.SystemClock.elapsedRealtime()
            while (true) {
                kotlinx.coroutines.delay(33)
                val elapsed = (android.os.SystemClock.elapsedRealtime() - origin).coerceAtMost(1000)
                val interpolated = state.positionMs + (elapsed * state.speed).toLong()
                position = if (state.durationMs > 0) interpolated.coerceAtMost(state.durationMs) else interpolated
            }
        }
    }
    return if (running) position else state.positionMs
}

@Composable
internal fun ChapterList(chapters: List<Chapter>, position: Long, playback: PlaybackActions, modifier: Modifier) {
    val current = chapters.indexOfLast { it.startMs <= position && (it.endMs < 0 || position < it.endMs) }
    LazyColumn(modifier.testTag("player_chapters"), contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (chapters.isEmpty()) item { Text("本期暂无章节时间轴。章节来自节目简介或发布者提供的章节，与小宇宙登录状态无关。", Modifier.padding(vertical = 24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        itemsIndexed(chapters, key = { index, _ -> index }) { index, chapter ->
            Surface(color = if (current == index) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface.copy(alpha = .35f), shape = RoundedCornerShape(18.dp)) {
                Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "跳转章节") { playback.seekTo(chapter.startMs.coerceAtLeast(0)) }.padding(16.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("${index + 1}".padStart(2, '0'), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    Text(chapter.title, Modifier.weight(1f).padding(horizontal = 16.dp), style = MaterialTheme.typography.titleMedium)
                    Text(durationLabel(chapter.startMs), style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}
