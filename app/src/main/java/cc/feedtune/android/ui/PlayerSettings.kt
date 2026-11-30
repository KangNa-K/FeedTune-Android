package cc.feedtune.android.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cc.feedtune.android.core.PlaybackActions
import cc.feedtune.android.settings.*
import kotlin.math.roundToInt

@Composable
internal fun ColumnScope.PlayerSettingsContent(playback: PlaybackActions, onDismiss: () -> Unit) {
    val settings = LocalAppSettings.current
    val repository = LocalSettingsRepository.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("播放页设置", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
        IconButton(onDismiss) { Icon(Icons.Outlined.Close, "关闭播放页设置") }
    }
    LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).testTag("player_settings"), contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 40.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            SettingHeading("外观")
            SettingChoices("播放页主题", ThemeMode.entries, settings.playerTheme, ::themeName) { v -> repository.update { it.copy(playerTheme = v) } }
            SettingToggle("减少动态效果", "减少动画与波浪运动", settings.reducedMotion) { v -> repository.update { it.copy(reducedMotion = v) } }
            SettingToggle("显示剩余时长", "进度条右侧显示剩余时间", settings.remainingTime) { v -> repository.update { it.copy(remainingTime = v) } }
        }
        item {
            SettingHeading("迷你播放器")
            SettingToggle("收藏按钮", "在浮动播放器显示收藏", settings.miniFavorite) { v -> repository.update { it.copy(miniFavorite = v) } }
            SettingToggle("宽屏队列按钮", "在宽屏迷你播放器显示队列", settings.miniQueue) { v -> repository.update { it.copy(miniQueue = v) } }
            SettingToggle("波浪进度", "播放时流动，暂停或拖动时收平", settings.miniWave) { v -> repository.update { it.copy(miniWave = v) } }
            SettingToggle("宽屏侧边播放器", "在主界面使用封面色侧栏", settings.dockPlayer) { v -> repository.update { it.copy(dockPlayer = v) } }
        }
        item {
            SettingHeading("播放控制")
            SettingChoices("默认倍速", listOf(.5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f), settings.defaultSpeed, { "${playerSpeedLabel(it)}×" }) { v ->
                repository.update { it.copy(defaultSpeed = v) }; playback.setSpeed(v)
            }
            SettingChoices("后退秒数", listOf(5, 10, 15, 20, 30, 60), settings.rewindSeconds, { "$it 秒" }) { v -> repository.update { it.copy(rewindSeconds = v) } }
            SettingChoices("前进秒数", listOf(5, 10, 15, 20, 30, 60), settings.forwardSeconds, { "$it 秒" }) { v -> repository.update { it.copy(forwardSeconds = v) } }
        }
        item {
            SettingHeading("文本")
            SettingSlider("歌词字号 · ${"%.1f".format(settings.playerLyricSize)} sp", settings.playerLyricSize, 16f..96f, 79, tag = "player_lyric_size") { v -> repository.update { it.copy(playerLyricSize = v.roundToInt().toFloat()) } }
            SettingSlider("额外行距 · ${"%.1f".format(settings.playerLyricSpacing)} / 10 字号", settings.playerLyricSpacing, 0f..20f, 19) { v -> repository.update { it.copy(playerLyricSpacing = v.roundToInt().toFloat()) } }
            SettingSlider("字重 · ${settings.playerLyricWeight}", settings.playerLyricWeight.toFloat(), 100f..900f) { v -> repository.update { it.copy(playerLyricWeight = v.roundToInt()) } }
            SettingChoices("歌词对齐", listOf(0, 1, 2), settings.playerLyricAlign, { when (it) { 0 -> "左对齐"; 1 -> "居中"; else -> "右对齐" } }) { v -> repository.update { it.copy(playerLyricAlign = v) } }
            SettingToggle("远行模糊", "淡化远离当前播放位置的歌词", settings.playerLyricBlur) { v -> repository.update { it.copy(playerLyricBlur = v) } }
            SettingToggle("翻译", "显示文件中已有的翻译", settings.showTranslation) { v -> repository.update { it.copy(showTranslation = v) } }
            SettingToggle("罗马音", "显示文件中已有的罗马音", settings.showRomanization) { v -> repository.update { it.copy(showRomanization = v) } }
            SettingToggle("逐字高亮", "仅对提供真实逐字时间的内容生效", settings.wordHighlight) { v -> repository.update { it.copy(wordHighlight = v) } }
        }
        item {
            SettingHeading("应用主题")
            SettingChoices("主题", ThemeMode.entries, settings.theme, ::themeName) { v -> repository.update { it.copy(theme = v) } }
            SettingChoices("颜色来源", SeedSource.entries, settings.seedSource, { when (it) { SeedSource.SYSTEM -> "系统"; SeedSource.COVER -> "封面"; SeedSource.FIXED -> "固定" } }) { v -> repository.update { it.copy(seedSource = v) } }
            if (settings.seedSource == SeedSource.FIXED) {
                SettingChoices("固定颜色", listOf(0xFFB94235L, 0xFF6750A4L, 0xFF006A60L, 0xFF38618CL, 0xFF7C5800L), settings.seedColor, { when (it) { 0xFFB94235L -> "珊瑚"; 0xFF6750A4L -> "鸢尾"; 0xFF006A60L -> "青绿"; 0xFF38618CL -> "海蓝"; else -> "琥珀" } }) { v -> repository.update { it.copy(seedColor = v) } }
            }
            if (miSansFontResource() != 0) {
                SettingToggle("MiSans 字体", "关闭后使用系统字体；本应用使用了 MiSans 字体", settings.useMiSans) { v -> repository.update { it.copy(useMiSans = v) } }
            }
        }
    }
}

private fun themeName(mode: ThemeMode) = when (mode) { ThemeMode.SYSTEM -> "跟随系统"; ThemeMode.LIGHT -> "浅色"; ThemeMode.DARK -> "深色" }

@Composable
private fun SettingHeading(title: String) {
    Text(title, Modifier.padding(top = 8.dp, bottom = 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun SettingToggle(title: String, description: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).toggleable(checked, role = Role.Switch, onValueChange = onChange).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked, onCheckedChange = null)
    }
}

@Composable
private fun <T> SettingChoices(title: String, values: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    Column(Modifier.padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            values.forEach { value -> FilterChip(selected == value, { onSelect(value) }, { Text(label(value)) }, modifier = Modifier.heightIn(min = 48.dp)) }
        }
    }
}

@Composable
private fun SettingSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, steps: Int = 0, tag: String? = null, onChange: (Float) -> Unit) {
    Column {
        Text(label, style = MaterialTheme.typography.bodyLarge)
        Slider(value.coerceIn(range), onChange, valueRange = range, steps = steps, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).then(if (tag != null) Modifier.testTag(tag) else Modifier).semantics { contentDescription = label })
    }
}
