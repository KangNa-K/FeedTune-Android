package cc.feedtune.android.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.feedtune.android.FeedTuneApplication
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.settings.*
import coil.imageLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class SettingsCategory(val title: String, val subtitle: String, val icon: ImageVector)
private val categories = listOf(
    SettingsCategory("账号", "B 站账号", Icons.Outlined.AccountCircle),
    SettingsCategory("外观", "配色、字体与动态效果", Icons.Outlined.Palette),
    SettingsCategory("播放", "速度、衔接与音量", Icons.Outlined.GraphicEq),
    SettingsCategory("播放页", "主题与时间显示", Icons.Outlined.Tune),
    SettingsCategory("歌词与文本", "排版、翻译与时间", Icons.Outlined.Subtitles),
    SettingsCategory("资料库与存储", "播放列表、缓存与记录", Icons.Outlined.Storage),
    SettingsCategory("自动化与下载", "后台刷新、通知与自动下载", Icons.Outlined.Download),
    SettingsCategory("诊断", "记录与导出问题", Icons.Outlined.BugReport),
    SettingsCategory("关于", "版本、更新与开源许可", Icons.Outlined.Info),
)

@Composable
internal fun SettingsScreen(
    onDownloads: () -> Unit,
    onPlaylists: () -> Unit,
    importSettings: @Composable () -> Unit = {},
    navigation: SettingsNavigation = rememberSaveable(saver = SettingsNavigation.Saver) { SettingsNavigation() },
) {
    val context = LocalContext.current
    val app = context.applicationContext as FeedTuneApplication
    val settings = LocalAppSettings.current
    val motionPolicy = LocalMotionPolicy.current
    val focusManager = LocalFocusManager.current
    val accounts by app.accounts.state.collectAsStateWithLifecycle()
    val repository = LocalSettingsRepository.current
    val features = LocalContentRepository.current
    val scope = rememberCoroutineScope()
    var selected by navigation::category
    var accountPage by navigation::account
    val shellTitle = LocalCompactPageTitle.current
    var versionTaps by rememberSaveable { mutableIntStateOf(0) }
    var message by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf<String?>(null) }
    var report by remember { mutableStateOf<String?>(null) }
    var description by rememberSaveable { mutableStateOf("") }
    var streamBytes by remember { mutableLongStateOf(0) }
    var offlineBytes by remember { mutableLongStateOf(0) }
    var coverBytes by remember { mutableLongStateOf(0) }
    var working by remember { mutableStateOf(false) }
    // An explicit selector also lets users edit an idle mode without changing the
    // playing item or the main library UI. Default to the currently playing mode.
    var playbackModeName by rememberSaveable { mutableStateOf(app.repository.library.value.let { library ->
        val episode = library.episodes.firstOrNull { it.id == app.playback.state.value.episodeId }
        library.feeds.firstOrNull { it.id == episode?.feedId }?.mode?.name ?: PlaybackMode.PODCAST.name
    }) }
    LaunchedEffect(settings.seedSource, playbackModeName) {
        // A focused control can disappear when a conditional setting changes.
        focusManager.clearFocus(force = true)
    }
    fun refreshStorage() { scope.launch { streamBytes = app.downloads.streamingBytes(); offlineBytes = app.downloads.downloadBytes(); coverBytes = context.imageLoader.diskCache?.size ?: 0 } }
    LaunchedEffect(selected) { if (selected == "资料库与存储") refreshStorage() }
    fun operation(action: suspend () -> Unit) {
        if (working) return
        working = true
        scope.launch {
            try { action(); message = ""; refreshStorage() }
            catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; message = e.message ?: "操作失败，请重试" }
            finally { working = false }
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) operation {
            val data = app.diagnostics.export(description)
            withContext(Dispatchers.IO) { checkNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(data) } }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 760.dp
        Row(Modifier.fillMaxSize()) {
            if (wide || selected == null) {
                Column(Modifier.then(if (wide) Modifier.width(250.dp) else Modifier.fillMaxWidth()).verticalScroll(rememberScrollState()).padding(bottom = LocalFloatingPlayerInset.current).padding(16.dp)) {
                    if (shellTitle == null) Text("设置", style = MaterialTheme.typography.headlineLarge, modifier = Modifier.padding(12.dp, 16.dp))
                    categories.forEach { category ->
                        val isSelected = selected == category.title || wide && selected == null && category.title == "外观"
                        val categoryInk = if (isSelected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface
                        Surface(
                            color = if (isSelected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                            contentColor = categoryInk,
                            shape = RoundedCornerShape(24.dp), modifier = Modifier.padding(vertical = 3.dp).testTag("settings_category:${category.title}"),
                        ) {
                            ListItem(
                                headlineContent = { Text(category.title, fontWeight = FontWeight.Medium) },
                                supportingContent = { if (!wide) Text(category.subtitle) },
                                leadingContent = { Icon(category.icon, null) },
                                modifier = Modifier.clickable { selected = category.title; accountPage = null }.heightIn(min = 64.dp),
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent, headlineColor = categoryInk, leadingIconColor = categoryInk,
                                    supportingColor = if (isSelected) categoryInk else MaterialTheme.colorScheme.onSurfaceVariant),
                            )
                        }
                    }
                }
            }
            if (wide || selected != null) {
                val active = selected ?: "外观"
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).animateContentSize(
                    animationSpec = tween(motionPolicy.stateDuration, easing = PlayerEaseOut),
                ).padding(bottom = LocalFloatingPlayerInset.current).padding(horizontal = 24.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    if (shellTitle == null) Row(verticalAlignment = Alignment.CenterVertically) {
                        if (accountPage != null || !wide) IconButton(onClick = { if (accountPage != null) accountPage = null else selected = null }) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, if (accountPage != null) "返回账号" else "返回设置分类")
                        }
                        Text(if (active == "账号") accountPage ?: active else active, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(vertical = 16.dp))
                    }
                    AnimatedContent(
                        targetState = active to accountPage,
                        modifier = Modifier.fillMaxWidth(),
                        transitionSpec = {
                            if (!motionPolicy.enabled) fadeIn(tween(MotionFadeDuration)) togetherWith fadeOut(tween(MotionFadeDuration))
                            else (fadeIn(tween(motionPolicy.navigationDuration, easing = PlayerEaseOut)) +
                                slideInVertically(tween(motionPolicy.navigationDuration, easing = PlayerEaseOut)) { it / 24 }) togetherWith
                                (fadeOut(tween(motionPolicy.navigationDuration, easing = PlayerEaseOut)) +
                                    slideOutVertically(tween(motionPolicy.navigationDuration, easing = PlayerEaseOut)) { -it / 24 })
                        },
                        label = "settings_category",
                    ) { (category, accountRoute) ->
                    // AnimatedContent overlays its children; each category needs
                    // one layout root to stack all of its setting groups.
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    when (category) {
                        "账号" -> when (accountRoute) {
                            "B 站账号" -> BilibiliAccountSettings(app.accounts)
                            "小宇宙账号" -> if (settings.xiaoyuzhouLoginEnabled) XiaoyuzhouAccountSettings(app)
                            else -> SettingsGroup("账号", showTitle = shellTitle == null) {
                                Box(Modifier.testTag("settings_bilibili_account")) {
                                    ActionSetting("B 站账号", accounts.bilibili?.name ?: "未登录") { accountPage = "B 站账号" }
                                }
                                if (settings.xiaoyuzhouLoginEnabled) Box(Modifier.testTag("settings_xiaoyuzhou_account")) {
                                    ActionSetting("小宇宙登录账号", if (accounts.xiaoyuzhou == null) "未登录" else "已登录") { accountPage = "小宇宙账号" }
                                }
                            }
                        }
                        "外观" -> {
                            SettingsGroup("让界面成为你喜欢的样子") {
                                ChoiceSetting("明暗", settings.theme, ThemeMode.entries, { themeLabel(it) }) { repository.update { s -> s.copy(theme = it) } }
                                ChoiceSetting("主题颜色", settings.seedSource, SeedSource.entries, { when (it) { SeedSource.SYSTEM -> "系统颜色"; SeedSource.COVER -> "当前封面"; SeedSource.FIXED -> "固定颜色" } }) { repository.update { s -> s.copy(seedSource = it) } }
                                MotionVisibility(settings.seedSource == SeedSource.FIXED, motionPolicy) {
                                    SeedSetting(settings.seedColor) { color -> repository.update { it.copy(seedColor = color) } }
                                }
                                if (miSansFontResource() != 0) {
                                    ToggleSetting("MiSans 字体", "使用小米 MiSans 原版字体；关闭后使用系统字体", settings.useMiSans) { repository.update { s -> s.copy(useMiSans = it) } }
                                }
                                ToggleSetting("减少动态效果", "减少动画与波浪运动，保留轻柔的状态切换", settings.reducedMotion) { repository.update { s -> s.copy(reducedMotion = it) } }
                            }
                            SettingsGroup("随身的播放器") {
                                ToggleSetting("显示收藏按钮", "有足够空间时显示在迷你播放器", settings.miniFavorite) { repository.update { s -> s.copy(miniFavorite = it) } }
                                ToggleSetting("宽屏队列按钮", "在宽屏迷你播放器打开待播内容", settings.miniQueue) { repository.update { s -> s.copy(miniQueue = it) } }
                                ToggleSetting("波浪进度", "播放时流动，暂停或拖动时收平", settings.miniWave) { repository.update { s -> s.copy(miniWave = it) } }
                                ToggleSetting("宽屏停靠播放器", "内容区空间足够时，在右侧显示", settings.dockPlayer) { repository.update { s -> s.copy(dockPlayer = it) } }
                            }
                        }
                        "播放" -> {
                            SettingsGroup("收听习惯") {
                                SliderSetting("默认倍速", settings.defaultSpeed, .5f..3f, { "${String.format(java.util.Locale.ROOT, "%.2f", it)}×" }) { repository.update { s -> s.copy(defaultSpeed = it) } }
                                SliderSetting("后退", settings.rewindSeconds.toFloat(), 5f..60f, { "${it.toInt()} 秒" }) { repository.update { s -> s.copy(rewindSeconds = it.toInt()) } }
                                SliderSetting("前进", settings.forwardSeconds.toFloat(), 5f..60f, { "${it.toInt()} 秒" }) { repository.update { s -> s.copy(forwardSeconds = it.toInt()) } }
                                ToggleSetting("启动时继续播放", "打开后自动继续；默认只恢复位置", settings.resumeOnStart) { repository.update { s -> s.copy(resumeOnStart = it) } }
                            }
                            val playbackMode = PlaybackMode.valueOf(playbackModeName)
                            val advanced = settings.advancedPlayback(playbackMode)
                            SettingsGroup("按模式保存的播放设置", "只修改所选模式；未单独设置的模式沿用原有默认值。") {
                                ChoiceSetting("设置模式", playbackMode, PlaybackMode.entries, { it.label }) { playbackModeName = it.name }
                                key(playbackMode) {
                                    ChoiceSetting("衔接方式", advanced.transition, TrackTransition.entries, { when (it) { TrackTransition.GAPLESS -> "无缝"; TrackTransition.CROSSFADE -> "淡入淡出"; TrackTransition.SMART -> "智能混音" } }) { value -> repository.updateAdvancedPlayback(playbackMode) { it.copy(transition = value) } }
                                    MotionVisibility(advanced.transition != TrackTransition.GAPLESS, motionPolicy) {
                                        SliderSetting("淡入淡出时长", advanced.crossfadeSeconds.toFloat(), 1f..12f, { "${it.toInt()} 秒" }) { value -> repository.updateAdvancedPlayback(playbackMode) { it.copy(crossfadeSeconds = value.toInt()) } }
                                    }
                                    ToggleSetting("音量均衡", "根据音频响度调整，并限制峰值；无分析时保持原音量", advanced.normalizeVolume) { value -> repository.updateAdvancedPlayback(playbackMode) { it.copy(normalizeVolume = value) } }
                                    ToggleSetting("跳过静音", "播放时自动略过较长的静音段", advanced.skipSilence) { value -> repository.updateAdvancedPlayback(playbackMode) { it.copy(skipSilence = value) } }
                                }
                                Text("淡入淡出和智能混音仅用于音乐；播客与有声书保持完整顺序播放。智能混音数据不足时回退到淡入淡出。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(18.dp))
                            }
                        }
                        "播放页" -> {
                            SettingsGroup("显示") {
                                ChoiceSetting("播放器明暗", settings.playerTheme, ThemeMode.entries, { themeLabel(it) }) { repository.update { s -> s.copy(playerTheme = it) } }
                                ToggleSetting("显示剩余时间", "关闭时显示总时长", settings.remainingTime) { repository.update { s -> s.copy(remainingTime = it) } }
                            }
                        }
                        "歌词与文本" -> {
                            SettingsGroup("跟随每一段声音", "用于播放页的歌词与逐字稿") {
                                SliderSetting("字号", settings.playerLyricSize, 16f..96f, { "${it.toInt()} sp" }, tag = "settings_lyric_size") { repository.update { s -> s.copy(playerLyricSize = it) } }
                                SliderSetting("额外行距", settings.playerLyricSpacing, 0f..20f, { String.format(java.util.Locale.ROOT, "%.1f / 10 字号", it) }) { repository.update { s -> s.copy(playerLyricSpacing = it) } }
                                SliderSetting("字重", settings.playerLyricWeight.toFloat(), 100f..900f, { "${it.toInt()}" }) { repository.update { s -> s.copy(playerLyricWeight = it.toInt()) } }
                                ChoiceSetting("对齐", settings.playerLyricAlign, listOf(0, 1, 2), { when (it) { 0 -> "左对齐"; 1 -> "居中"; else -> "右对齐" } }) { repository.update { s -> s.copy(playerLyricAlign = it) } }
                                ToggleSetting("远行模糊", "淡化远离当前播放位置的歌词", settings.playerLyricBlur) { repository.update { s -> s.copy(playerLyricBlur = it) } }
                            }
                            SettingsGroup("阅读器与侧栏", "独立文本页与侧栏预览使用以下排版") {
                                ReaderTextSettings(settings, repository)
                            }
                            SettingsGroup("翻译与高亮", "文本来自自动匹配、发布者或资料库备份") {
                                ToggleSetting("显示翻译", "原始文本包含翻译时显示", settings.showTranslation) { repository.update { s -> s.copy(showTranslation = it) } }
                                ToggleSetting("显示音译", "原始文本包含音译时显示", settings.showRomanization) { repository.update { s -> s.copy(showRomanization = it) } }
                                ToggleSetting("逐字高亮", "仅含逐字时间的文件可用", settings.wordHighlight) { repository.update { s -> s.copy(wordHighlight = it) } }
                                Text("播放页可匹配歌词或逐字稿，并对带时间轴的文本进行时间校准。", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(18.dp))
                            }
                        }
                        "资料库与存储" -> {
                            importSettings()
                            BackupExportSettings()
                            // Home/library layout belongs to storage; background policies stay in AutomationSettings.
                            LibraryLayoutSettings()
                            SettingsGroup("整理") {
                                ActionSetting("播放列表", "管理名称、内容与顺序", onPlaylists)
                                ActionSetting("下载管理", "离线音频 ${bytesLabel(offlineBytes)}", onDownloads)
                            }
                            SettingsGroup("可清理缓存", "清理缓存保留手动下载、收藏和续听进度") {
                                SliderSetting("流式音频上限", settings.cacheLimitMb.toFloat(), 512f..51200f, { bytesLabel(it.toLong() * 1024 * 1024) }) { repository.update { s -> s.copy(cacheLimitMb = it.toInt()) } }
                                ActionSetting("清理流式音频缓存", bytesLabel(streamBytes)) { confirm = "流式音频缓存" }
                                ActionSetting("清理封面缓存", bytesLabel(coverBytes)) { confirm = "封面缓存" }
                                ActionSetting("清理发布者文本缓存", "保留你导入的文本和时间偏移") { confirm = "发布者文本缓存" }
                                ActionSetting("清除搜索历史", "保留资料库内容") { confirm = "搜索历史" }
                                ActionSetting("清除收听统计", "保留续听进度和已听状态") { confirm = "收听统计" }
                            }
                        }
                        "自动化与下载" -> AutomationSettings()
                        "诊断" -> {
                            SettingsGroup("帮助定位问题") {
                                ActionSetting("标记问题发生时间", "记录当前时刻") { app.diagnostics.markProblem(); message = "问题时间已标记" }
                                ToggleSetting("详细日志", "开启后记录 24 小时，到期自动停止", settings.diagnosticsUntil > System.currentTimeMillis()) { enabled -> repository.update { it.copy(diagnosticsUntil = if (enabled) System.currentTimeMillis() + 86400000 else 0) } }
                                OutlinedTextField(description, { description = it.take(8000) }, label = { Text("问题描述") }, modifier = Modifier.fillMaxWidth().padding(16.dp), minLines = 3)
                                ActionSetting("预览诊断报告", "设备信息、播放设置和日志大小") { report = app.diagnostics.summary() }
                                ActionSetting("导出诊断包", "保存 ZIP 文件到你选择的位置") { export.launch("FeedTune-diagnostics.zip") }
                                ActionSetting("清除旧日志", "移除本地记录文件") { confirm = "诊断日志" }
                            }
                        }
                        "关于" -> {
                          SettingsGroup("FeedTune") {
                            Text("把喜欢，听进日常。", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(20.dp))
                            Box(Modifier.testTag("settings_version")) {
                                ActionSetting("版本", "${cc.feedtune.android.BuildConfig.VERSION_NAME} (${cc.feedtune.android.BuildConfig.VERSION_CODE})") {
                                    if (!settings.xiaoyuzhouLoginEnabled) {
                                        versionTaps++
                                        if (versionTaps >= 7) {
                                            repository.update { it.copy(xiaoyuzhouLoginEnabled = true) }
                                            message = "已开启小宇宙账号入口，可在设置的账号分类中登录。"
                                        }
                                    }
                                }
                            }
                          }
                          Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                              AppUpdateSettings(app.updates)
                          }
                        }
                    }
                    }
                    }
                    if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (message.isNotBlank()) Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(16.dp)) {
                        Text(message, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                    }
                    Spacer(Modifier.height(80.dp))
                }
            }
        }
    }
    androidx.activity.compose.BackHandler(enabled = selected != null) { if (accountPage != null) accountPage = null else selected = null }
    if (confirm != null) FeedTuneAlertDialog(
        onDismissRequest = { confirm = null }, title = { Text("清除${confirm}？") },
        text = { Text(if (confirm == "收听统计") "收听记录将被移除；续听位置和已听状态会保留。" else "确认清除${confirm}。") },
        confirmButton = { TextButton(onClick = {
            val action = confirm; confirm = null
            operation { when (action) {
                "流式音频缓存" -> app.downloads.clearStreamingCache()
                "封面缓存" -> withContext(Dispatchers.IO) { context.imageLoader.diskCache?.clear(); context.imageLoader.memoryCache?.clear(); Unit }
                "发布者文本缓存" -> features.clearPublisherDocuments()
                "搜索历史" -> features.clearSearches()
                "收听统计" -> features.clearListening()
                "诊断日志" -> app.diagnostics.clear()
            } }
        }, modifier = Modifier.heightIn(min = 48.dp)) { Text("清除") } }, dismissButton = { TextButton(onClick = { confirm = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("取消") } },
    )
    if (report != null) FeedTuneAlertDialog(onDismissRequest = { report = null }, title = { Text("${if (selected == "关于") "开源许可" else "诊断报告"}") },
        text = { Text(report!!, Modifier.heightIn(max = dialogScrollMaxHeight(440.dp)).verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = { report = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("完成") } })
}

@Composable
private fun SettingsGroup(title: String, subtitle: String? = null, showTitle: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    val motionPolicy = LocalMotionPolicy.current
    Column(
        Modifier.animateContentSize(tween(motionPolicy.stateDuration, easing = PlayerEaseOut)),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (showTitle) Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 8.dp, bottom = 4.dp))
        if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 8.dp))
        Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) { Column(content = content) }
    }
}

@Composable
private fun MotionVisibility(visible: Boolean, policy: MotionPolicy, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        enter = if (policy.enabled) fadeIn(tween(policy.stateDuration, easing = PlayerEaseOut)) + expandVertically(tween(policy.stateDuration, easing = PlayerEaseOut))
        else fadeIn(tween(MotionFadeDuration)),
        exit = if (policy.enabled) fadeOut(tween(policy.stateDuration, easing = PlayerEaseOut)) + shrinkVertically(tween(policy.stateDuration, easing = PlayerEaseOut))
        else fadeOut(tween(MotionFadeDuration)),
        content = { content() },
    )
}
@Composable
private fun ToggleSetting(title: String, detail: String, value: Boolean, change: (Boolean) -> Unit) {
    ListItem(headlineContent = { Text(title) }, supportingContent = { Text(detail) }, trailingContent = { Switch(value, change) },
        modifier = Modifier.clickable { change(!value) }.heightIn(min = 72.dp), colors = ListItemDefaults.colors(containerColor = Color.Transparent))
}
@Composable
private fun ActionSetting(title: String, detail: String, onClick: () -> Unit) {
    ListItem(headlineContent = { Text(title) }, supportingContent = { Text(detail) }, trailingContent = { Icon(Icons.Outlined.ChevronRight, null) },
        modifier = Modifier.clickable(onClick = onClick).heightIn(min = 72.dp), colors = ListItemDefaults.colors(containerColor = Color.Transparent))
}
@Composable
private fun <T> ChoiceSetting(title: String, value: T, options: List<T>, label: (T) -> String, change: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        ListItem(headlineContent = { Text(title) }, supportingContent = { Text(label(value), color = MaterialTheme.colorScheme.primary) }, trailingContent = { Icon(Icons.Outlined.UnfoldMore, null) },
            modifier = Modifier.clickable { open = true }.heightIn(min = 72.dp), colors = ListItemDefaults.colors(containerColor = Color.Transparent))
        FeedTuneDropdownMenu(open, { open = false }) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(label(option)) }, leadingIcon = { Icon(Icons.Outlined.Tune, null) },
                    onClick = { open = false; change(option) },
                    trailingIcon = { if (value == option) Icon(Icons.Outlined.Check, "已选择") },
                )
            }
        }
    }
}
@Composable
private fun ReaderTextSettings(settings: AppSettings, repository: SettingsRepository) {
    SliderSetting("字号", settings.textSize, 14f..48f, { "${it.toInt()} sp" }, tag = "settings_text_size") { repository.update { s -> s.copy(textSize = it) } }
    SliderSetting("行距", settings.textLineHeight, 1.1f..2.5f, { String.format(java.util.Locale.ROOT, "%.1f", it) }) { repository.update { s -> s.copy(textLineHeight = it) } }
    ToggleSetting("加粗", "增强文本字重", settings.textBold) { repository.update { s -> s.copy(textBold = it) } }
    ToggleSetting("居中对齐", "关闭时左对齐", settings.textCentered) { repository.update { s -> s.copy(textCentered = it) } }
}
@Composable
private fun SliderSetting(title: String, value: Float, range: ClosedFloatingPointRange<Float>, format: (Float) -> String, tag: String? = null, change: (Float) -> Unit) {
    var draft by remember(value) { mutableFloatStateOf(value) }
    Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text(title, modifier = Modifier.weight(1f)); Text(format(draft), color = MaterialTheme.colorScheme.primary) }
        Slider(draft.coerceIn(range), { draft = it }, valueRange = range, onValueChangeFinished = { change(draft) }, modifier = if (tag != null) Modifier.testTag(tag) else Modifier)
    }
}
private fun themeLabel(mode: ThemeMode): String = when (mode) { ThemeMode.SYSTEM -> "跟随系统"; ThemeMode.LIGHT -> "亮色"; ThemeMode.DARK -> "暗色" }
@Composable
private fun SeedSetting(seed: Long, change: (Long) -> Unit) {
    var custom by remember { mutableStateOf(false) }
    var hex by remember(seed) { mutableStateOf("%06X".format(seed and 0xFFFFFF)) }
    var invalid by remember { mutableStateOf(false) }
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(0xFFB94235, 0xFF6750A4, 0xFF43655A, 0xFF49658B, 0xFF855068).forEach { value ->
                FilledIconButton(onClick = { change(value) }, colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color(value)), modifier = Modifier.size(48.dp)) {
                    if (seed == value) Icon(Icons.Outlined.Check, "已选择", tint = Color.White)
                }
            }
        }
        TextButton(onClick = { custom = true }, modifier = Modifier.heightIn(min = 48.dp)) { Text("自定义颜色 #${"%06X".format(seed and 0xFFFFFF)}") }
    }
    if (custom) FeedTuneAlertDialog(onDismissRequest = { custom = false }, title = { Text("自定义主题色") },
        text = { OutlinedTextField(hex, { hex = it.removePrefix("#").take(6); invalid = false }, label = { Text("六位 HEX") }, modifier = Modifier.fillMaxWidth(), singleLine = true, isError = invalid) },
        confirmButton = { TextButton(onClick = { val color = hex.takeIf { it.matches(Regex("[0-9a-fA-F]{6}")) }?.toLongOrNull(16); if (color != null) { change(0xFF000000 or color); custom = false } else invalid = true }, modifier = Modifier.heightIn(min = 48.dp)) { Text("应用") } },
        dismissButton = { TextButton(onClick = { custom = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("取消") } })
}
