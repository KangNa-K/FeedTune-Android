package cc.feedtune.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.feedtune.android.FeedTuneApplication
import cc.feedtune.android.core.Feed
import cc.feedtune.android.data.PlatformCatalogueIssue
import cc.feedtune.android.data.PlatformCatalogueProblem
import cc.feedtune.android.data.XiaoyuzhouAssociationPreview
import cc.feedtune.android.data.XiaoyuzhouAssociationPreviewOutcome
import cc.feedtune.android.data.XiaoyuzhouAssociationSkip
import cc.feedtune.android.data.XiaoyuzhouPodcastAssociation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** FeedEditor can insert this with enabled = !busy && source == feed.sourceUrl. */
@Composable
fun XiaoyuzhouAssociationEntry(feed: Feed, enabled: Boolean = true) {
    var open by rememberSaveable(feed.id) { mutableStateOf(false) }
    TextButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.testTag("xiaoyuzhou_association_entry")) {
        Text("关联小宇宙节目")
    }
    if (open) XiaoyuzhouAssociationDialog(feed) { open = false }
}

@Composable
fun XiaoyuzhouAssociationDialog(feed: Feed, onDismiss: () -> Unit) {
    val app = LocalContext.current.applicationContext as FeedTuneApplication
    val repository = app.repository.catalogue.associations
    val accounts by app.accounts.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var url by rememberSaveable(feed.id) { mutableStateOf("") }
    var linked by remember(feed.id, feed.sourceUrl) { mutableStateOf<XiaoyuzhouPodcastAssociation?>(null) }
    var preview by remember(feed.id, feed.sourceUrl) { mutableStateOf<XiaoyuzhouAssociationPreview?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var issue by remember { mutableStateOf<PlatformCatalogueIssue?>(null) }
    var accountOpen by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(repository, feed.id, feed.sourceUrl) {
        try {
            linked = repository.linkedPodcast(feed)
            if (url.isBlank()) url = linked?.officialUrl.orEmpty()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = "无法读取已有的关联，请重试。" }
    }

    FeedTuneAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("关联小宇宙节目") },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = dialogScrollMaxHeight(560.dp)).verticalScroll(rememberScrollState())
                .testTag("xiaoyuzhou_association"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("粘贴小宇宙官方节目链接，预览后确认关联。仅匹配免费目录中完整音频地址完全一致、且没有歧义的单集。")
                Text("RSS 订阅地址和已有文本来源会保留。付费条目仍通过小宇宙官方应用收听。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                linked?.let { saved ->
                    Text("上次确认：${saved.title} · ${saved.confirmedEpisodeCount} 集", style = MaterialTheme.typography.bodyMedium)
                    TextButton(enabled = !busy, onClick = {
                        busy = true; error = null; issue = null; preview = null
                        scope.launch {
                            try { repository.clear(feed); linked = null }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { error = "解除关联失败，请重试。" }
                            finally { busy = false }
                        }
                    }, modifier = Modifier.testTag("xiaoyuzhou_association_clear")) { Text("解除关联") }
                }
                OutlinedTextField(url, { url = it; preview = null; issue = null; error = null },
                    label = { Text("小宇宙官方节目链接") }, placeholder = { Text("https://www.xiaoyuzhoufm.com/podcast/…") },
                    singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("xiaoyuzhou_association_url"))
                if (!accounts.loaded) Text("正在读取登录状态…", style = MaterialTheme.typography.bodySmall)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton(enabled = !busy && accounts.loaded && url.isNotBlank(), onClick = {
                    busy = true; error = null; issue = null; preview = null
                    scope.launch {
                        try {
                            when (val result = repository.preview(feed, url, app.accounts::catalogue)) {
                                is XiaoyuzhouAssociationPreviewOutcome.Ready -> preview = result.preview
                                XiaoyuzhouAssociationPreviewOutcome.InvalidUrl -> error = "请粘贴 HTTPS 小宇宙官方节目链接（/podcast/…）。"
                                is XiaoyuzhouAssociationPreviewOutcome.Failed -> issue = result.issue
                            }
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { error = "匹配未完成，请重试。" }
                        finally { busy = false }
                    }
                }, modifier = Modifier.testTag("xiaoyuzhou_association_preview")) { Text(if (issue != null || error != null) "重试匹配" else "预览匹配") }
                issue?.let {
                    Text(catalogueIssueText(it), color = MaterialTheme.colorScheme.error)
                    if (it.problem == PlatformCatalogueProblem.LOGIN_REQUIRED) TextButton(enabled = !busy,
                        onClick = { accountOpen = true }) { Text("登录小宇宙") }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                preview?.let { ready ->
                    HorizontalDivider()
                    Text(ready.podcastTitle, fontWeight = FontWeight.Medium)
                    Text("可明确关联 ${ready.candidates.matches.size} 集", modifier = Modifier.testTag("xiaoyuzhou_association_count"))
                    if (ready.candidates.matches.isEmpty()) Text("没有音频地址完全一致的单集。请检查节目链接；当前资料库不会更改。",
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    ready.candidates.matches.take(10).forEach { match ->
                        Text("${match.title}\n→ ${match.platformTitle}", style = MaterialTheme.typography.bodySmall)
                    }
                    if (ready.candidates.matches.size > 10) Text("另有 ${ready.candidates.matches.size - 10} 集符合相同规则。")
                    ready.candidates.skipped.forEach { (reason, count) ->
                        Text("${associationSkipText(reason)}：$count 集", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = !busy && preview?.candidates?.matches?.isNotEmpty() == true, onClick = {
            val ready = preview ?: return@TextButton
            busy = true; error = null
            scope.launch {
                try { repository.confirm(feed, ready); onDismiss() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (exception: java.io.IOException) { error = exception.message ?: "保存关联失败，请重试。"; preview = null }
                catch (_: Exception) { error = "保存关联失败，请重试。"; preview = null }
                finally { busy = false }
            }
        }, modifier = Modifier.testTag("xiaoyuzhou_association_confirm")) { Text("确认关联") } },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("关闭") } },
    )
    if (accountOpen) FeedTuneAlertDialog(onDismissRequest = { accountOpen = false }, title = { Text("小宇宙账号") },
        text = { Column(Modifier.fillMaxWidth().heightIn(max = dialogScrollMaxHeight(560.dp)).verticalScroll(rememberScrollState())) {
            XiaoyuzhouAccountSettings(app)
        } }, confirmButton = { TextButton(onClick = { accountOpen = false }) { Text("返回匹配") } })
}

private fun associationSkipText(reason: XiaoyuzhouAssociationSkip): String = when (reason) {
    XiaoyuzhouAssociationSkip.INVALID_AUDIO -> "音频地址无法可靠比较"
    XiaoyuzhouAssociationSkip.NO_EXACT_AUDIO -> "目录中没有相同音频"
    XiaoyuzhouAssociationSkip.AMBIGUOUS_AUDIO -> "重复音频，关联有歧义"
    XiaoyuzhouAssociationSkip.EXISTING_TEXT -> "保留已有文本来源"
    XiaoyuzhouAssociationSkip.IDENTITY_CONFLICT -> "已有平台身份冲突"
}
