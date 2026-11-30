package cc.feedtune.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.PlaybackActions
import cc.feedtune.android.data.FeedText
import cc.feedtune.android.text.DescriptionChapterParser
import kotlinx.coroutines.CancellationException

internal val LocalEpisodePlayback = staticCompositionLocalOf<PlaybackActions?> { null }

/** Retains paragraph boundaries and makes real timestamp ranges independently accessible links. */
@Composable
internal fun EpisodeDescription(
    description: String,
    durationMs: Long,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyLarge,
) {
    val text = remember(description) { FeedText.clean(description) }
    val times = remember(text, durationMs) { DescriptionChapterParser.timestamps(text, durationMs) }
    val latestSeek by rememberUpdatedState(onSeek)
    val color = MaterialTheme.colorScheme.primary
    val annotated = remember(text, times, color) {
        buildAnnotatedString {
            var cursor = 0
            for (time in times) {
                append(text.substring(cursor, time.range.first))
                withLink(LinkAnnotation.Clickable(
                    "episode-time:${time.startMs}",
                    TextLinkStyles(SpanStyle(color = color, textDecoration = TextDecoration.Underline)),
                ) { latestSeek(time.startMs) }) { append(text.substring(time.range)) }
                cursor = time.range.last + 1
            }
            append(text.substring(cursor))
        }
    }
    Text(annotated, modifier.testTag("episode_description"), style = style)
}

@Composable
internal fun EpisodeDetailsDialog(
    episode: Episode, feed: Feed?, onPlay: () -> Unit, onDismiss: () -> Unit,
    onRefresh: (() -> Unit)? = null, refreshing: Boolean = false,
) {
    val repository = LocalContentRepository.current
    val features by repository.features.collectAsStateWithLifecycle()
    val playback = LocalEpisodePlayback.current
    val player = playback?.state?.collectAsStateWithLifecycle()?.value
    val duration = if (player?.episodeId == episode.id && player.durationMs > 0) player.durationMs else episodeDuration(episode)
    var issue by remember(episode.id) { mutableStateOf<String?>(null) }
    var loading by remember(episode.id) { mutableStateOf(false) }
    var pendingSeek by remember(episode.id) { mutableStateOf<Long?>(null) }
    LaunchedEffect(episode.id, player?.episodeId, player?.durationMs, pendingSeek) {
        val target = pendingSeek
        if (target != null && player?.episodeId == episode.id && player.durationMs > 0) {
            playback?.seekTo(target)
            pendingSeek = null
        }
    }
    LaunchedEffect(episode.id, episode.description, episode.audioUrl, episode.chaptersUrl, duration) {
        loading = true
        issue = null
        try { repository.loadChapters(episode.id, duration) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: java.io.IOException) { issue = error.message ?: "章节暂时无法载入" }
        finally { loading = false }
    }
    // Timestamp links can be read before playback resolves duration; do not publish unknown end times to storage.
    val descriptionChapters = remember(episode.description, duration) {
        DescriptionChapterParser.parse(episode.description, duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
    }
    val chapters = features.documents[episode.id]?.chapters?.takeIf { it.isNotEmpty() } ?: descriptionChapters
    fun seek(position: Long) {
        // onPlay preserves the exact list/order from which this detail was opened.
        pendingSeek = position
        onPlay()
    }
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = MaterialTheme.shapes.extraLarge, modifier = Modifier.fillMaxWidth().heightIn(max = 720.dp).testTag("episode_details")) {
            Column(Modifier.padding(24.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("单集详情", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    TextButton(onDismiss) { Text("关闭") }
                }
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(episode.title, style = MaterialTheme.typography.headlineSmall)
                    Text(listOfNotNull(feed?.title, shortDate(episode.publishedAt).takeIf(String::isNotBlank),
                        duration.takeIf { it > 0 }?.let(::durationLabel)).joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(onClick = onPlay) { Text("播放这一集") }
                    Row(Modifier.fillMaxWidth()) {
                        Text("节目简介", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        if (onRefresh != null) TextButton(onClick = onRefresh, enabled = !refreshing) {
                            Text(if (refreshing) "正在刷新…" else "刷新简介")
                        }
                    }
                    if (episode.description.isBlank()) Text("当前来源未提供单集简介", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else EpisodeDescription(episode.description, duration, ::seek)
                    Text("章节 · ${chapters.size}", style = MaterialTheme.typography.titleMedium)
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (chapters.isEmpty() && !loading) Text("当前来源未提供可识别的章节时间轴", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    issue?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    chapters.forEachIndexed { index, chapter ->
                        TextButton(onClick = { seek(chapter.startMs) }, modifier = Modifier.fillMaxWidth().testTag("episode_detail_chapter:$index")) {
                            Text(chapter.title, Modifier.weight(1f))
                            Text(durationLabel(chapter.startMs))
                        }
                    }
                }
            }
        }
    }
}
