package cc.feedtune.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Radio
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.feedtune.android.core.Episode

// Adapted from CirrusMusic ui/app/{FmCard,LikedTile,WeekTile}.qml (MIT).
// Home-only shapes keep the hero distinct from the quieter supporting cards.
internal val CirrusHomeCardRadius = 24.dp
internal val CirrusHomeCardShape = RoundedCornerShape(CirrusHomeCardRadius)
internal val CirrusHomeHeroShape = RoundedCornerShape(32.dp)
internal val CirrusHomeContentInset = 16.dp
internal val CirrusHomeCompactVerticalInset = 12.dp

@Composable
internal fun CirrusHomeNextCard(
    episode: Episode?, fromQueue: Boolean, modifier: Modifier, importEnabled: Boolean,
    onImport: () -> Unit, onPlay: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val action = if (episode == null) onImport else onPlay
    Surface(onClick = action, enabled = episode != null || importEnabled,
        modifier = modifier.testTag("home_next"), shape = CirrusHomeCardShape,
        color = colors.surfaceContainer, contentColor = colors.onSurface) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val height = maxHeight
            val strip = maxHeight < 120.dp || LocalDensity.current.fontScale > 1.3f
            val inset = CirrusHomeContentInset
            val buttonSize = if (strip) 56.dp else minOf(112.dp, maxHeight - inset * 2)
            val iconSize = if (strip) 40.dp else if (height >= 168.dp) 44.dp else 28.dp
            if (!strip) Box(Modifier.padding(inset).size(iconSize)
                .background(colors.primary.copy(alpha = .08f), CircleShape), contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.Radio, null, Modifier.size(24.dp), tint = colors.onSurfaceVariant)
            }
            Row(Modifier.fillMaxSize().padding(inset), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (strip) Box(Modifier.size(iconSize).background(colors.primary.copy(alpha = .08f), CircleShape),
                    contentAlignment = Alignment.Center) { Icon(Icons.Outlined.Radio, null, Modifier.size(24.dp), tint = colors.onSurfaceVariant) }
                Column(Modifier.weight(1f).then(if (strip) Modifier else Modifier.align(Alignment.Bottom)),
                    verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("接下来听", style = if (strip) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(episode?.title ?: "添加 RSS，开始你的收听", style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (episode != null && height >= 220.dp) Text(if (fromQueue) "来自待播队列" else "来自订阅更新",
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                FilledIconButton(onClick = action, enabled = episode != null || importEnabled,
                    modifier = Modifier.size(buttonSize).testTag("home_next_play"),
                    shape = if (strip) CircleShape else HomeFlowerShape,
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = colors.secondaryContainer,
                        contentColor = colors.onSecondaryContainer)) {
                    Icon(if (episode == null) Icons.Outlined.Add else Icons.Filled.PlayArrow,
                        if (episode == null) "添加 RSS" else "播放接下来听", Modifier.size(if (strip) 24.dp else 36.dp))
                }
            }
        }
    }
}

@Composable
internal fun CirrusHomeFavoriteTile(count: Int, modifier: Modifier, onPlay: () -> Unit, onOpen: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = onOpen, modifier = modifier.testTag("home_favorites"), shape = CirrusHomeCardShape,
        color = colors.surfaceContainerLow, contentColor = colors.onSurface) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val detailed = maxHeight >= 112.dp && LocalDensity.current.fontScale <= 1.3f
            val inset = CirrusHomeContentInset
            val verticalInset = if (detailed) inset else CirrusHomeCompactVerticalInset
            val heart = minOf(maxWidth, maxHeight) * .9f
            Icon(Icons.Filled.Favorite, null, Modifier.align(Alignment.BottomEnd)
                .offset(x = heart * .2f, y = heart * .2f).size(heart), tint = colors.primary.copy(alpha = .08f))
            Column(Modifier.align(if (detailed) Alignment.TopStart else Alignment.CenterStart)
                .padding(horizontal = inset, vertical = verticalInset), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("喜欢的声音", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant,
                    fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("home_favorites_caption"))
                Text("$count 集", style = if (detailed) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("home_favorites_count"))
            }
            if (detailed) FilledIconButton(onClick = onPlay, enabled = count > 0,
                modifier = Modifier.align(Alignment.BottomStart).padding(start = inset, bottom = inset).size(48.dp).testTag("home_favorites_play"),
                colors = IconButtonDefaults.filledIconButtonColors(containerColor = colors.secondaryContainer, contentColor = colors.onSecondaryContainer)) {
                Icon(Icons.Filled.PlayArrow, "播放喜欢的声音", Modifier.size(24.dp))
            }
        }
    }
}

internal data class CirrusDurationPart(val value: Long, val unit: String)

internal fun cirrusWeekDurationParts(ms: Long): List<CirrusDurationPart> {
    val minutes = ms.coerceAtLeast(0) / 60_000
    return if (minutes >= 60) listOf(CirrusDurationPart(minutes / 60, "小时"), CirrusDurationPart(minutes % 60, "分"))
    else listOf(CirrusDurationPart(minutes, "分"))
}

@Composable
internal fun CirrusHomeWeekTile(ms: Long, days: List<Long>, todayIndex: Int, modifier: Modifier, onOpen: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = onOpen, modifier = modifier, shape = CirrusHomeCardShape,
        color = colors.surfaceContainerLow, contentColor = colors.onSurface) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val detailed = maxHeight >= 112.dp && LocalDensity.current.fontScale <= 1.3f
            val spacious = maxHeight >= 160.dp
            val inset = CirrusHomeContentInset
            val verticalInset = if (detailed) inset else CirrusHomeCompactVerticalInset
            val chartHeight = (maxHeight - 120.dp).coerceIn(16.dp, 48.dp)
            val contentWidth = maxWidth - inset * 2
            Column(Modifier.fillMaxSize().padding(horizontal = inset, vertical = verticalInset),
                verticalArrangement = Arrangement.spacedBy(2.dp, if (detailed) Alignment.Top else Alignment.CenterVertically)) {
                Text("本周听了", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("home_week_caption"))
                val parts = cirrusWeekDurationParts(ms)
                val numberSize = (contentWidth.value / (parts.sumOf { it.value.toString().length } * .56f +
                    if (parts.size > 1) 1.65f else .8f)).coerceIn(24f, if (spacious) 52f else 40f)
                Text(if (!detailed) listeningDuration(ms).let { androidx.compose.ui.text.AnnotatedString(it) } else buildAnnotatedString {
                    parts.forEachIndexed { index, part ->
                        if (index > 0) append(" ")
                        withStyle(SpanStyle(fontSize = (if (index == 0) numberSize else numberSize * .43f).sp,
                            fontWeight = if (index == 0) FontWeight.SemiBold else FontWeight.Medium)) { append(part.value.toString()) }
                        withStyle(SpanStyle(fontSize = 14.sp, color = colors.onSurfaceVariant, fontWeight = FontWeight.Medium)) { append(part.unit) }
                    }
                }, style = if (detailed) MaterialTheme.typography.displaySmall.copy(lineHeight = (numberSize + 4).sp) else MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold, color = colors.onSurface,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("home_week_duration"))
                if (detailed) {
                    Spacer(Modifier.weight(1f))
                    Row(Modifier.fillMaxWidth().height(chartHeight).testTag("home_week_chart")
                        .semantics { contentDescription = "本周一至周日实际收听时间" }, verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        val top = days.maxOrNull()?.coerceAtLeast(1) ?: 1
                        val dot = minOf(16.dp, contentWidth / 10)
                        repeat(7) { index ->
                            Box(Modifier.width(dot).height(maxOf(dot, chartHeight * (days.getOrElse(index) { 0L }.toFloat() / top)))
                                .clip(CircleShape).background(when {
                                    index == todayIndex -> colors.primary
                                    index > todayIndex -> colors.outlineVariant.copy(alpha = .5f)
                                    else -> colors.outlineVariant
                                }).testTag("home_week_day:$index"))
                        }
                    }
                }
            }
        }
    }
}
