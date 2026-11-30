package cc.feedtune.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import cc.feedtune.android.data.AudiobookMatch
import cc.feedtune.android.data.AudiobookMetadataClient
import cc.feedtune.android.data.AudiobookMetadataSource
import coil.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** FeedEditor entry: selected fields fill its draft; its existing Save button owns persistence. */
@Composable
internal fun AudiobookMetadataButton(title: String, enabled: Boolean = true, onSelect: (AudiobookMatch) -> Unit) {
    AudiobookMetadataButton(title, enabled, client = null, onSelect = onSelect)
}

@Composable
internal fun AudiobookMetadataButton(
    title: String,
    enabled: Boolean = true,
    client: AudiobookMetadataClient?,
    onSelect: (AudiobookMatch) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp).testTag("audiobook_metadata_open")) {
        Text("搜刮书籍信息")
    }
    if (open) AudiobookMetadataDialog(title, onDismiss = { open = false }, onSelect = onSelect, client = client)
}

@Composable
internal fun AudiobookMetadataDialog(
    title: String,
    onDismiss: () -> Unit,
    onSelect: (AudiobookMatch) -> Unit,
    client: AudiobookMetadataClient? = null,
) {
    val service = client ?: remember { AudiobookMetadataClient() }
    val scope = rememberCoroutineScope()
    var query by rememberSaveable(title) { mutableStateOf(AudiobookMetadataClient.suggestedQuery(title)) }
    var source by rememberSaveable { mutableStateOf(AudiobookMetadataSource.XIMALAYA) }
    var results by remember { mutableStateOf<List<AudiobookMatch>?>(null) }
    var selected by remember { mutableStateOf<AudiobookMatch?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val effectiveQuery = query.trim().ifEmpty { AudiobookMetadataClient.suggestedQuery(title) }
    FeedTuneAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("搜刮书籍信息") },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = dialogScrollMaxHeight(560.dp)).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AudiobookMetadataSource.entries.forEach { choice ->
                        FilterChip(source == choice, onClick = {
                            if (source != choice) {
                                source = choice; selected = null; results = null; error = null
                            }
                        },
                            label = { Text(choice.label) }, enabled = !busy,
                            modifier = Modifier.testTag("audiobook_metadata_source:${choice.name}"))
                    }
                }
                OutlinedTextField(query, {
                    val updated = it.take(500)
                    if (query != updated) {
                        query = updated; selected = null; results = null; error = null
                    }
                }, label = { Text("书名或关键词") }, placeholder = { Text("留空则使用书名") }, enabled = !busy, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("audiobook_metadata_query"))
                Text("关键词留空时使用当前书名。选择结果只会回填草稿，仍需在编辑器点击保存。",
                    style = MaterialTheme.typography.bodySmall)
                Button(enabled = effectiveQuery.isNotBlank() && !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("audiobook_metadata_search"), onClick = {
                    val searchSource = source
                    val searchQuery = effectiveQuery
                    busy = true; selected = null; error = null; results = null
                    scope.launch {
                        try { results = withContext(Dispatchers.IO) { service.search(searchSource, searchQuery) } }
                        catch (failure: Exception) {
                            if (failure is CancellationException) throw failure
                            error = failure.message?.take(180) ?: "搜索失败，请重试"
                        } finally { busy = false }
                    }
                }) { Text(if (busy) "正在查找…" else "搜索${source.label}") }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (!busy && results?.isEmpty() == true) Text("没有找到匹配的书籍，可调整关键词或切换来源。")
                results?.forEach { match ->
                    Surface(shape = MaterialTheme.shapes.medium, color = if (selected?.id == match.id) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer) {
                        Row(Modifier.fillMaxWidth().clickable(enabled = !busy, role = Role.RadioButton) { selected = match }
                            .padding(10.dp).heightIn(min = 72.dp).testTag("audiobook_metadata_candidate:${match.id}"), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected?.id == match.id, onClick = null)
                            AsyncImage(match.cover, "${match.title}封面", Modifier.padding(horizontal = 8.dp).size(56.dp), contentScale = ContentScale.Crop)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(match.title, style = MaterialTheme.typography.titleSmall)
                                match.author?.let { Text("作者：$it", style = MaterialTheme.typography.bodySmall) }
                                match.narrator?.let { Text("演播：$it", style = MaterialTheme.typography.bodySmall) }
                                Text(listOfNotNull(match.publisher, match.publishedYear?.toString()).joinToString(" · "), style = MaterialTheme.typography.labelSmall)
                                if (match.detailUnavailable) Text("详情暂不可用，已保留搜索信息", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
                selected?.let { match ->
                    if (!match.cover.isNullOrBlank()) {
                        AsyncImage(match.cover, "${match.title}封面预览", Modifier.fillMaxWidth().height(160.dp), contentScale = ContentScale.Fit)
                    } else {
                        Text("此结果没有封面，将保留当前封面。", style = MaterialTheme.typography.bodySmall)
                    }
                    Text(match.title, style = MaterialTheme.typography.titleMedium)
                    match.subtitle?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    Text(match.description?.takeIf { it.isNotBlank() } ?: "此结果没有简介，将保留当前简介。",
                        style = MaterialTheme.typography.bodyMedium)
                    val categories = (match.genres + match.tags).distinct()
                    if (categories.isNotEmpty()) Text(categories.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                    match.language?.let { Text("语言：$it", style = MaterialTheme.typography.bodySmall) }
                    Text("使用后填入编辑草稿，确认保存后生效。", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { TextButton(enabled = selected != null && !busy, modifier = Modifier.testTag("audiobook_metadata_apply"), onClick = {
            selected?.let { onSelect(it); onDismiss() }
        }) { Text("使用此书籍信息") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
