package cc.feedtune.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.feedtune.android.FeedTuneApplication
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.settings.LibraryLayoutStore
import cc.feedtune.android.settings.orderedFeeds

internal val homeSectionLabels = mapOf("continue" to "继续收听", "updates" to "最近更新", "pending" to "待播清单",
    "favorites" to "收藏", "statistics" to "收听统计", "playlists" to "播放列表")

@Composable
internal fun LibraryLayoutSettings() {
    val context = LocalContext.current
    val app = context.applicationContext as FeedTuneApplication
    val store = remember { LibraryLayoutStore.get(context) }
    val layouts by store.layouts.collectAsStateWithLifecycle()
    val library by app.repository.library.collectAsStateWithLifecycle()
    var mode by remember { mutableStateOf(PlaybackMode.PODCAST) }
    val layout = layouts.getValue(mode)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("首页与资料库", style = MaterialTheme.typography.titleMedium)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(PlaybackMode.entries.size) { index -> val choice = PlaybackMode.entries[index]
                FilterChip(mode == choice, { mode = choice }, label = { Text(choice.label) })
            }
        }
        Row { Checkbox(layout.customizedHome, { checked -> store.update(mode) { it.copy(customizedHome = checked) } }); Text("使用自定首页板块") }
        layout.sections.forEachIndexed { index, section ->
            Row(Modifier.fillMaxWidth()) {
                Checkbox(section !in layout.hiddenSections, { checked -> store.update(mode) {
                    it.copy(hiddenSections = if (checked) it.hiddenSections - section else it.hiddenSections + section)
                } })
                Text(homeSectionLabels[section] ?: section, Modifier.weight(1f).padding(top = 12.dp))
                TextButton(enabled = index > 0, onClick = { store.update(mode) {
                    it.copy(sections = it.sections.toMutableList().apply { add(index - 1, removeAt(index)) })
                } }) { Text("上移") }
            }
        }
        Text("资料库入口", style = MaterialTheme.typography.labelLarge)
        for ((key, label) in listOf("quick" to "收藏、最近与下载", "playlists" to "播放列表")) Row {
            Checkbox(key !in layout.hiddenEntries, { checked -> store.update(mode) {
                it.copy(hiddenEntries = if (checked) it.hiddenEntries - key else it.hiddenEntries + key)
            } }); Text(label, Modifier.padding(top = 12.dp))
        }
        Text("订阅排序与显示", style = MaterialTheme.typography.labelLarge)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((key, label) in listOf("title" to "名称", "recent" to "最近刷新", "manual" to "手动")) item {
                FilterChip(layout.feedSort == key, { store.update(mode) { it.copy(feedSort = key) } }, label = { Text(label) })
            }
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((count, label) in listOf(0 to "自适应网格", 1 to "列表", 2 to "两列", 3 to "三列")) item {
                FilterChip(layout.columns == count, { store.update(mode) { it.copy(columns = count) } }, label = { Text(label) })
            }
        }
        if (layout.feedSort == "manual") {
            val feeds = orderedFeeds(library.feeds.filter { it.mode == mode }, layout)
            feeds.forEachIndexed { index, feed -> Row(Modifier.fillMaxWidth()) {
                Text(feed.title, Modifier.weight(1f).padding(top = 12.dp))
                TextButton(enabled = index > 0, onClick = { store.update(mode) {
                    it.copy(feedOrder = feeds.map { row -> row.id }.toMutableList().apply { add(index - 1, removeAt(index)) })
                } }) { Text("上移") }
            } }
        }
    }
}
