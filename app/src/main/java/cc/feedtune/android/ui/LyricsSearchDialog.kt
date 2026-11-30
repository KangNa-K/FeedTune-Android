package cc.feedtune.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import cc.feedtune.android.text.LyricsSearchClient
import cc.feedtune.android.text.LyricsSearchResult
import cc.feedtune.android.text.LyricsSelection
import coil.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Applying is delegated so the library can commit lyrics and song metadata together. */
@Composable
internal fun LyricsSearchDialog(
    title: String,
    artist: String = "",
    durationSeconds: Double? = null,
    onDismiss: () -> Unit,
    onApply: suspend (LyricsSelection) -> Unit,
    client: LyricsSearchClient? = null,
) {
    val service = client ?: remember { LyricsSearchClient() }
    val scope = rememberCoroutineScope()
    var query by rememberSaveable(title) { mutableStateOf(LyricsSearchClient.suggestedQuery(title)) }
    var result by remember { mutableStateOf<LyricsSearchResult?>(null) }
    var selected by remember { mutableStateOf<LyricsSelection?>(null) }
    var searching by remember { mutableStateOf(false) }
    var applying by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var searchJob by remember { mutableStateOf<Job?>(null) }
    fun search() {
        searchJob?.cancel()
        searchJob = scope.launch {
            searching = true; error = null; selected = null; result = null
            try {
                result = withContext(Dispatchers.IO) { service.search(query, title, artist, durationSeconds) }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                error = failure.message?.take(180) ?: "歌词搜索失败，请检查网络后重试"
            } finally { searching = false }
        }
    }
    FeedTuneAlertDialog(
        onDismissRequest = { if (!applying) onDismiss() },
        title = { Text("查找歌词与歌曲信息") },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = dialogScrollMaxHeight(560.dp)).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(query, { query = it.take(500); selected = null; result = null; error = null }, label = { Text("歌名或歌手") }, singleLine = true,
                    enabled = !searching && !applying, modifier = Modifier.fillMaxWidth().testTag("lyrics_search_query"))
                Button(onClick = ::search, enabled = query.isNotBlank() && !searching && !applying,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("lyrics_search_submit")) { Text(if (searching) "正在查找…" else "搜索 QQ 音乐与网易云") }
                if (searching) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                result?.errors?.forEach { (provider, message) ->
                    Text("${provider.label}：$message", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                if (!searching && result?.candidates?.isEmpty() == true) {
                    Text(if (result?.errors.isNullOrEmpty()) "没有找到可用歌词，试试调整歌名或歌手。" else "暂未获取到歌词，可调整关键词或稍后重试。")
                }
                result?.candidates?.forEach { candidate ->
                    Surface(shape = MaterialTheme.shapes.medium, color = if (selected?.id == candidate.id) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer) {
                        Row(Modifier.fillMaxWidth().clickable(enabled = !searching && !applying, role = Role.RadioButton) { selected = candidate }
                            .padding(10.dp).heightIn(min = 64.dp).testTag("lyrics_candidate:${candidate.id}"), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected?.id == candidate.id, onClick = null)
                            AsyncImage(candidate.artworkUrl, "${candidate.title}封面", Modifier.padding(horizontal = 8.dp).size(56.dp), contentScale = ContentScale.Crop)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(candidate.title, style = MaterialTheme.typography.titleSmall)
                                if (candidate.artist.isNotBlank()) Text(candidate.artist, style = MaterialTheme.typography.bodyMedium)
                                Text(listOf(candidate.album, candidate.provider.label).filter(String::isNotBlank).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                                candidate.durationSeconds?.let { Text(durationLabel((it * 1000).toLong()), style = MaterialTheme.typography.labelSmall) }
                            }
                        }
                    }
                }
                if (selected != null) Text("确认后使用所选歌词、歌曲名称、歌手和封面。可用的逐字时间与翻译会一并保留。", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(enabled = selected != null && !searching && !applying, modifier = Modifier.testTag("lyrics_search_apply"), onClick = {
                val candidate = selected ?: return@TextButton
                scope.launch {
                    applying = true; error = null
                    try { onApply(candidate); onDismiss() }
                    catch (failure: Exception) {
                        if (failure is CancellationException) throw failure
                        error = failure.message?.take(180) ?: "应用失败，请重试"
                    } finally { applying = false }
                }
            }) { Text(if (applying) "正在应用…" else "使用此候选") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !applying) { Text("取消") } },
    )
}
