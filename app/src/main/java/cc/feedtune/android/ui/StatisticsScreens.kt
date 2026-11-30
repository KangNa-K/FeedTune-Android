package cc.feedtune.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import cc.feedtune.android.core.DownloadActions
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.ListeningRecord
import cc.feedtune.android.core.PlaybackActions
import cc.feedtune.android.core.PlaybackMode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay

@Composable
internal fun rememberStatisticsClock(): Long {
    val now by produceState(System.currentTimeMillis()) {
        while (true) { delay(60_000); value = System.currentTimeMillis() }
    }
    return now
}

private data class StatisticsDay(val date: LocalDate, val time: Long)

@Composable
internal fun StatisticsScreen(
    mode: PlaybackMode, records: List<ListeningRecord>, episodes: List<Episode>, feeds: Map<String, Feed>,
    offlineIds: Set<String>, playback: PlaybackActions, downloads: DownloadActions, controller: LibraryUiController,
    onBack: (() -> Unit)?,
) {
    val app = LocalContext.current.applicationContext as cc.feedtune.android.FeedTuneApplication
    val allFeatures by app.repository.features.collectAsStateWithLifecycle()
    val allLibrary by app.repository.library.collectAsStateWithLifecycle()
    var allModes by rememberSaveable { mutableStateOf(false) }
    StatisticsContent(mode, if (allModes) allFeatures.listening else records,
        if (allModes) allLibrary.episodes else episodes, if (allModes) allLibrary.feeds.associateBy { it.id } else feeds,
        offlineIds, playback, downloads, controller, onBack, allModes) { allModes = it }
}

@Composable
private fun StatisticsContent(
    mode: PlaybackMode, records: List<ListeningRecord>, episodes: List<Episode>, feeds: Map<String, Feed>,
    offlineIds: Set<String>, playback: PlaybackActions, downloads: DownloadActions, controller: LibraryUiController,
    onBack: (() -> Unit)?, allModes: Boolean, onAllModes: (Boolean) -> Unit,
) {
    val now = rememberStatisticsClock()
    val today = remember(now) { statisticsLocalDate(now) }
    var range by rememberSaveable(mode.name) { mutableStateOf("本周") }
    var selectedDate by rememberSaveable { mutableStateOf(today.toString()) }
    val date = runCatching { LocalDate.parse(selectedDate) }.getOrDefault(today)
    val start = remember(range, today, date) { statisticsRangeStart(range, today, date) }
    val end = if (range == "指定日期") minOf(statisticsDayStart(date.plusDays(1)), now) else now
    val total = remember(records, start, end) { listeningTimeInRange(records, start, end) }
    val todayMs = remember(records, now, today) { listeningTimeInRange(records, statisticsDayStart(today), now) }
    val weekMs = remember(records, now, today) { listeningTimeInRange(records, statisticsWeekStart(now), now) }
    val byId = remember(episodes) { episodes.associateBy { it.id } }
    val times = remember(records, start, end) {
        records.groupBy { it.episodeId }.mapValues { (_, rows) -> listeningTimeInRange(rows, start, end) }.filterValues { it > 0 }
    }
    val ranked = remember(times, byId) { times.entries.sortedByDescending { it.value }.mapNotNull { byId[it.key] } }
    val lastHeard = remember(records, start, end, byId) {
        records.filter { recordTimeInRange(it, start, end) > 0 }.sortedByDescending { it.startedAt }
            .distinctBy { it.episodeId }.mapNotNull { byId[it.episodeId] }.take(12)
    }
    val days = remember(records, today, now) {
        (6L downTo 0L).map { ago ->
            val date = today.minusDays(ago)
            StatisticsDay(date, listeningTimeInRange(records, statisticsDayStart(date), minOf(statisticsDayStart(date.plusDays(1)), now)))
        }
    }
    val feedTimes = remember(records, start, end, byId) {
        records.mapNotNull { record ->
            val feedId = record.feedId.ifEmpty { byId[record.episodeId]?.feedId.orEmpty() }
            val time = recordTimeInRange(record, start, end)
            if (feedId.isEmpty() || time == 0L) null else feedId to time
        }.groupBy({ it.first }, { it.second }).mapValues { (_, rows) -> rows.sum() }.entries.sortedByDescending { it.value }
    }
    val historicalTitles = remember(records) { records.filter { it.feedTitle.isNotBlank() }.associate { it.feedId to it.feedTitle } }
    val scale = LocalDensity.current.fontScale
    LazyColumn(state = savedLibraryListState(), modifier = Modifier.testTag("statistics_page"), contentPadding = PaddingValues(bottom = 28.dp + LocalFloatingPlayerInset.current)) {
        if (onBack != null) item(key = "back") { CollectionBack(onBack) }
        item(key = "title") { LibrarySectionHeading("收听统计", "${if (allModes) "全部模式" else mode.label} · 实际收听时间") }
        item(key = "mode_scope") {
            Row(Modifier.padding(horizontal = 24.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!allModes, { onAllModes(false) }, label = { Text(mode.label) })
                FilterChip(allModes, { onAllModes(true) }, label = { Text("全部模式") })
            }
        }
        item(key = "range") {
            LazyRow(state = savedLibraryListState(), contentPadding = PaddingValues(horizontal = 24.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(listOf("今天", "本周", "本月", "今年", "全部", "指定日期"), key = { it }) { label ->
                    FilterChip(selected = range == label, onClick = { range = label }, label = { Text(label) }, modifier = Modifier.heightIn(min = 48.dp))
                }
            }
        }
        if (range == "指定日期") item(key = "date") {
            Column(Modifier.padding(horizontal = 24.dp)) {
                OutlinedTextField(selectedDate, { selectedDate = it }, label = { Text("日期 YYYY-MM-DD") },
                    isError = runCatching { LocalDate.parse(selectedDate) }.isFailure, singleLine = true)
                Row {
                    TextButton({ selectedDate = date.minusDays(1).toString() }) { Text("前一天") }
                    TextButton({ selectedDate = date.plusDays(1).coerceAtMost(today).toString() }, enabled = date < today) { Text("后一天") }
                }
            }
        }
        item(key = "summary") {
            Surface(Modifier.padding(horizontal = 20.dp, vertical = 12.dp).fillMaxWidth(), shape = LibraryShapes.Card, color = MaterialTheme.colorScheme.primaryContainer) {
                Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("$range，你听了", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
                    StatisticsDuration(total, "statistics_total", prominent = true, color = MaterialTheme.colorScheme.onPrimaryContainer)
                    Text("${times.size} 集内容 · ${feedTimes.size} 个${mode.itemLabel}", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onPrimaryContainer)
                    Text("只累计播放器记录的收听时长；暂停、拖动进度不会增加时长。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
                }
            }
        }
        item(key = "today_week") {
            BoxWithConstraints(Modifier.padding(horizontal = 20.dp)) {
                val summaries: @Composable (Modifier, String, Long) -> Unit = { modifier, title, time ->
                    Surface(modifier, shape = LibraryShapes.Card, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            StatisticsDuration(time, if (title == "今天") "statistics_today" else "statistics_week")
                        }
                    }
                }
                if (maxWidth >= 400.dp && scale < 1.4f) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    summaries(Modifier.weight(1f), "今天", todayMs); summaries(Modifier.weight(1f), "本周 · 周一至今", weekMs)
                } else Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    summaries(Modifier.fillMaxWidth(), "今天", todayMs); summaries(Modifier.fillMaxWidth(), "本周 · 周一至今", weekMs)
                }
            }
        }
        item(key = "days_heading") { LibrarySectionHeading("近 7 天", "按本地日期统计 · ${days.count { it.time > 0 }} 天有收听") }
        item(key = "days_chart") { StatisticsBars(days, today) }
        if (total == 0L) item(key = "empty") {
            EmptyLibraryState("这段时间，还没有收听记录", "听一会儿喜欢的${mode.label}，记录会在这里慢慢积累。", icon = Icons.Outlined.BarChart)
        }
        if (feedTimes.isNotEmpty()) {
            item(key = "feed_heading") { LibrarySectionHeading("$range · 常听的${mode.itemLabel}", "按实际收听时间排序") }
            items(feedTimes.take(8), key = { "feed:${it.key}" }) { entry ->
                Surface(Modifier.padding(horizontal = 20.dp, vertical = 2.dp).fillMaxWidth()
                    .animateItem(fadeInSpec = motionListFadeSpec(), placementSpec = motionListPlacementSpec(), fadeOutSpec = motionListFadeSpec()),
                    shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(feeds[entry.key]?.title ?: historicalTitles[entry.key] ?: "已移除的内容", style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(listeningDuration(entry.value), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                        LinearProgressIndicator(progress = { (entry.value.toFloat() / feedTimes.first().value.coerceAtLeast(1)).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
        if (ranked.isNotEmpty()) {
            item(key = "content_heading") { LibrarySectionHeading("$range · 听得最多", "${ranked.size} 集内容") }
            items(ranked.take(10), key = { "rank:${it.id}" }) { episode ->
                Column(Modifier.padding(top = 10.dp).animateItem(
                    fadeInSpec = motionListFadeSpec(), placementSpec = motionListPlacementSpec(), fadeOutSpec = motionListFadeSpec(),
                )) {
                    Text("累计收听 ${listeningDuration(times[episode.id] ?: 0)}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 28.dp, bottom = 6.dp))
                    LibraryEpisode(episode, feeds, ranked, mode, offlineIds, playback, downloads, controller)
                }
            }
        }
        if (lastHeard.isNotEmpty()) {
            item(key = "recent_heading") { LibrarySectionHeading("最近收听", "当前时间范围内，按最近收听排序") }
            items(lastHeard, key = { "recent:${it.id}" }) { episode ->
                Box(Modifier.testTag("statistics_recent:${episode.id}").animateItem(
                    fadeInSpec = motionListFadeSpec(), placementSpec = motionListPlacementSpec(), fadeOutSpec = motionListFadeSpec(),
                )) { LibraryEpisode(episode, feeds, lastHeard, mode, offlineIds, playback, downloads, controller) }
            }
        }
    }
}

@Composable
private fun StatisticsDuration(time: Long, tag: String, prominent: Boolean = false, color: Color = MaterialTheme.colorScheme.onSurface) {
    // Use the whole card width so a long total can wrap. Relative line height also scales with
    // accessibility text sizes and leaves room for the Chinese unit glyphs in the selected font.
    Text(
        listeningDuration(time), modifier = Modifier.fillMaxWidth().testTag(tag),
        style = if (prominent) MaterialTheme.typography.headlineLarge else MaterialTheme.typography.titleLarge,
        lineHeight = 1.35.em, fontWeight = FontWeight.Medium, softWrap = true, color = color,
    )
}

@Composable
private fun StatisticsBars(days: List<StatisticsDay>, today: LocalDate) {
    val maximum = days.maxOfOrNull { it.time }?.coerceAtLeast(1) ?: 1
    val dayFormat = DateTimeFormatter.ofPattern("M/d", Locale.SIMPLIFIED_CHINESE)
    val scale = LocalDensity.current.fontScale
    Surface(Modifier.padding(horizontal = 20.dp).fillMaxWidth(), shape = LibraryShapes.Card, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        if (scale >= 1.5f) Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            days.forEach { day ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${dayFormat.format(day.date)}${if (day.date == today) " · 今天" else ""} · ${listeningDuration(day.time)}", style = MaterialTheme.typography.bodyMedium)
                    LinearProgressIndicator(progress = { (day.time.toFloat() / maximum).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                }
            }
        } else Row(Modifier.padding(horizontal = 16.dp, vertical = 24.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Bottom) {
            days.forEach { day ->
                Column(
                    Modifier.weight(1f).clearAndSetSemantics { contentDescription = "${dayFormat.format(day.date)}，收听${listeningDuration(day.time)}" },
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.height(120.dp).fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
                        Box(Modifier.fillMaxWidth(0.65f).height((4 + 116 * day.time.toFloat() / maximum).dp).clip(RoundedCornerShape(12.dp))
                            .background(if (day.time == 0L) MaterialTheme.colorScheme.outlineVariant else if (day.date == today) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary))
                    }
                    Text(dayFormat.format(day.date), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
            }
        }
    }
}
