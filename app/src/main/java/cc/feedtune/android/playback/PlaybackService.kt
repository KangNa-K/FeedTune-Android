package cc.feedtune.android.playback

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import cc.feedtune.android.FeedTuneApplication
import cc.feedtune.android.MainActivity
import cc.feedtune.android.core.LocalContentRepository
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.core.SleepTimerKind
import cc.feedtune.android.core.SleepTimerSelection
import cc.feedtune.android.data.BilibiliChapterSource
import cc.feedtune.android.data.BilibiliSponsorClient
import cc.feedtune.android.settings.AppSettings
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.*
import java.io.File

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val app get() = application as FeedTuneApplication
    private lateinit var player: TransitionPlayer
    private lateinit var session: MediaSession
    private lateinit var store: PlaybackSessionStore
    private lateinit var preferenceStore: PlaybackPreferenceStore
    private var preferences = PlaybackPreferences()
    private var playbackSettings = AppSettings()
    private val sleepTimers = SleepTimerPolicy()
    private var preferencesLoaded = false
    private val pendingPreferences = ArrayDeque<() -> Unit>()
    private var currentMode = PlaybackMode.PODCAST
    private var currentFeedId: String? = null
    private var scopedEpisodeId: String? = null
    private var scopedSpeed = 1f
    private var restoredFallback: Pair<String, Float>? = null
    private val sponsorLookup = BilibiliSponsorClient()
    private lateinit var sponsorSegments: SponsorSegmentLookup
    private val sponsorPolicy = SponsorPlaybackPolicy()
    private var sponsorJob: Job? = null
    private var sponsorEpisodeId: String? = null
    private var sponsorSource: BilibiliChapterSource? = null
    private var sponsorCacheHit: SponsorCacheHit? = null
    private var sponsorStatus: String? = null
    private lateinit var chapterLoader: PlaybackChapterLoader
    private lateinit var transcriptLoader: PlaybackTranscriptLoader
    private val preferenceWrites = kotlinx.coroutines.channels.Channel<PlaybackPreferences>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    private var restoring = false
    private val clock = ListeningClock()
    private val modes = mutableMapOf<String,PlaybackMode>()
    private val local get() = app.repository as? LocalContentRepository

    override fun onCreate() {
        super.onCreate()
        store = PlaybackSessionStore(this)
        preferenceStore = PlaybackPreferenceStore(this)
        sponsorSegments = SponsorSegmentLookup(
            SponsorSegmentCache(File(noBackupFilesDir, "playback/sponsor-segments-v1.bin")), sponsorLookup::segments)
        // One writer preserves command order even when several controls change together.
        app.applicationScope.launch {
            for (value in preferenceWrites) runCatching { preferenceStore.write(value) }
        }
        player = TransitionPlayer.create(this,app.downloads.playbackDataSourceFactory,app.repository,local,app.downloads.analysisDataSourceFactory,::publishExtras)
        chapterLoader = PlaybackChapterLoader(scope) { id, duration -> local?.loadChapters(id, duration) }
        transcriptLoader = PlaybackTranscriptLoader(scope) { id -> local?.loadAutomaticTranscript(id) }
        player.onTailProgress={ id,position,duration ->
            app.applicationScope.launch { runCatching { app.repository.savePlaybackProgress(id,position,duration) } }
        }
        player.onEpisodeCompleted = { item ->
            val mode = itemMode(item)
            val stop = sleepTimers.completed(mode)
            syncSleepTimer()
            savePreferences()
            if (stop) player.pause()
        }
        session = MediaSession.Builder(this,player)
            .setSessionActivity(PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setCallback(object : MediaSession.Callback {
                override fun onConnectAsync(mediaSession: MediaSession, controller: MediaSession.ControllerInfo): ListenableFuture<MediaSession.ConnectionResult> {
                    if (controller.packageName != packageName && !controller.isTrusted) return Futures.immediateFuture(MediaSession.ConnectionResult.reject())
                    val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                        .add(SessionCommand(SLEEP_COMMAND,Bundle.EMPTY))
                        .add(SessionCommand(SPEED_COMMAND,Bundle.EMPTY))
                        .add(SessionCommand(SPONSOR_REPLAY_COMMAND,Bundle.EMPTY))
                        .add(SessionCommand(SPONSOR_RETRY_COMMAND,Bundle.EMPTY))
                        .add(SessionCommand(DIALOGUE_COMMAND,Bundle.EMPTY)).build()
                    return Futures.immediateFuture(MediaSession.ConnectionResult.AcceptedResultBuilder(mediaSession,controller)
                        .setAvailableSessionCommands(commands).build())
                }
                override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo,
                    customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
                    if (customCommand.customAction !in setOf(SLEEP_COMMAND, SPEED_COMMAND, DIALOGUE_COMMAND, SPONSOR_REPLAY_COMMAND, SPONSOR_RETRY_COMMAND))
                        return Futures.immediateFuture(SessionResult(androidx.media3.session.SessionError.ERROR_NOT_SUPPORTED))
                    val request = Bundle(args)
                    // DataStore/session reads may suspend while the controller
                    // selects another item. Keep each command in its original scope.
                    val item = player.currentMediaItem
                    val mode = itemMode(item)
                    val feedId = itemFeedId(item)
                    val action = { applyPreferenceCommand(customCommand.customAction, request, mode, feedId, item?.mediaId) }
                    if (preferencesLoaded) action() else pendingPreferences.addLast(action)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
            }).build()
        player.addListener(PlaybackProgressListener { id, position, duration, manualSeek ->
            app.applicationScope.launch { runCatching {
                if (manualSeek) app.repository.saveProgress(id, position, duration)
                else app.repository.savePlaybackProgress(id, position, duration)
            } }
        })
        player.addListener(object : Player.Listener {
            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                val item = player.currentMediaItem
                // Trusted system controllers may use the standard player speed
                // command instead of our custom scoped command. Persist it too,
                // without treating an internal restore/handoff as a user change.
                if (!preferencesLoaded || restoring || item?.mediaId != scopedEpisodeId ||
                    itemMode(item) != currentMode || itemFeedId(item) != currentFeedId ||
                    playbackParameters.speed != player.playbackParameters.speed ||
                    playbackParameters.speed == scopedSpeed) return
                preferences = preferences.withSpeed(currentMode, currentFeedId, playbackParameters.speed, channel = true)
                applyScopedPreferences()
                savePreferences()
            }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                applyScopedPreferences()
                sponsorPolicy.clearReplay()
                loadSponsorSegments()
                refreshChapters()
            }
            override fun onEvents(player: Player, events: Player.Events) {
                accountListening()
                if (events.contains(Player.EVENT_TIMELINE_CHANGED) || events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED)) refreshChapters()
                if (events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED) ||
                    events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) ||
                    events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED) ||
                    events.contains(Player.EVENT_TIMELINE_CHANGED) ||
                    events.contains(Player.EVENT_PLAYBACK_PARAMETERS_CHANGED) ||
                    events.contains(Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED) ||
                    events.contains(Player.EVENT_REPEAT_MODE_CHANGED)) checkpoint()
            }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (oldPosition.mediaItem == null) return
                accountListening()
                checkpoint()
            }
        })
        scope.launch { app.settings.settings.collect {
            playbackSettings = it
            applyAdvancedSettings()
        } }
        scope.launch {
            app.accounts.state.collect { refreshTranscript() }
        }
        scope.launch {
            // A library restore or channel-mode edit can resolve an old session's
            // identity without producing a MediaItem transition.
            val sources = DownloadedSourceChanges()
            app.repository.library.collect { library ->
                if (sources.hasChanged(library.episodes)) player.refreshDownloadedSources()
                player.refreshLibraryMetadata(library.episodes)
                val item = player.currentMediaItem
                refreshChapters()
                applyAdvancedSettings()
                if (preferencesLoaded && item != null &&
                    (itemMode(item) != currentMode || itemFeedId(item) != currentFeedId)) applyScopedPreferences()
            }
        }
        scope.launch {
            while (isActive) {
                delay(250)
                if (player.isPlaying && player.currentMediaItem?.mediaId == sponsorEpisodeId) {
                    val duration = player.duration.takeIf { it > 0 } ?: 0
                    sponsorPolicy.skipTarget(player.currentPosition, duration)?.let { target ->
                        player.skipSponsorTo(target)
                    }
                }
            }
        }
        scope.launch {
            // stateIn's initial AppSettings is not evidence that DataStore has loaded.
            // Apply the real settings before deciding whether a checkpoint may resume.
            val loadedSettings = app.settings.awaitLoaded()
            playbackSettings = loadedSettings
            applyAdvancedSettings()
            preferences = runCatching { preferenceStore.read() }.getOrDefault(PlaybackPreferences())
            sleepTimers.restore(preferences.timers, System.currentTimeMillis(), SystemClock.elapsedRealtime())
            // Expired duration timers must not cause an old checkpoint to autoplay.
            val expiredModes = preferences.timers.filterValues {
                it.kind == SleepTimerKind.DURATION && (it.endAt ?: 0) <= System.currentTimeMillis()
            }.keys
            val saved = store.read()
            if (saved != null && player.mediaItemCount==0) {
                restoring = true
                try {
                    // Scoped preferences win; old sessions without them retain checkpoint speed.
                    restoredFallback = saved.items[saved.index].mediaId to saved.speed
                    player.setMediaItems(saved.items,saved.index,saved.position)
                    player.setPlaybackSpeed(saved.speed)
                    player.shuffleModeEnabled = saved.shuffle
                    player.repeatMode = saved.repeatMode
                    preferencesLoaded = true
                    applyScopedPreferences()
                    if (loadedSettings.resumeOnStart && saved.wasPlaying && currentMode !in expiredModes) {
                        player.prepare(); player.play()
                    }
                } finally { restoring = false }
            } else {
                preferencesLoaded = true
                applyScopedPreferences()
            }
            while (pendingPreferences.isNotEmpty()) pendingPreferences.removeFirst().invoke()
            savePreferences()
        }
        scope.launch {
            var ticks=0
            while (isActive) {
                delay(1000)
                val before = sleepTimers.snapshot()
                if (sleepTimers.tick(currentMode, SystemClock.elapsedRealtime(), System.currentTimeMillis())) player.pause()
                if (before != sleepTimers.snapshot()) {
                    syncSleepTimer(); savePreferences()
                }
                accountListening()
                if (++ticks%5==0 && player.isPlaying) checkpoint()
            }
        }
    }
    private fun refreshChapters() {
        val episode = app.repository.library.value.episodes.firstOrNull { it.id == player.currentMediaItem?.mediaId }
        chapterLoader.update(episode, player.duration.takeIf { it > 0 } ?: 0)
        refreshTranscript()
    }
    private fun refreshTranscript() {
        val library = app.repository.library.value
        val episode = library.episodes.firstOrNull { it.id == player.currentMediaItem?.mediaId }
        val feed = library.feeds.firstOrNull { it.id == episode?.feedId }
        transcriptLoader.update(episode, feed, app.accounts.state.value.xiaoyuzhou)
    }
    private fun loadSponsorSegments(force: Boolean = false) {
        val item = player.currentMediaItem
        val source = BilibiliChapterSource.fromUrl(item?.mediaMetadata?.extras?.getString(REMOTE_URL).orEmpty())
        val sameSource = sponsorEpisodeId == item?.mediaId && sponsorSource == source
        if (!force && sameSource) return
        sponsorJob?.cancel()
        sponsorEpisodeId = item?.mediaId
        sponsorSource = source
        if (!sameSource) {
            sponsorPolicy.setRanges(emptyList())
            sponsorCacheHit = null
        }
        sponsorStatus = null
        if (source == null) { publishExtras(); return }
        sponsorStatus = if (sponsorPolicy.ranges.isEmpty()) "正在查询赞助片段" else "正在更新赞助片段"
        publishExtras()
        val id = sponsorEpisodeId
        sponsorJob = scope.launch {
            fun isCurrent() = player.currentMediaItem?.mediaId == id && sponsorSource == source
            fun cacheStatus(hit: SponsorCacheHit): String =
                (if (hit.fresh) "本地缓存" else "较早的本地缓存") + "：" +
                    if (hit.segments.isEmpty()) "暂无赞助片段" else "自动跳过 ${hit.segments.size} 段赞助内容"
            val result = sponsorSegments.load(source, force) { hit ->
                if (!isCurrent()) throw CancellationException("Sponsor source changed")
                // A prior online result may have failed to persist. A forced
                // retry must not replace those newer live ranges with old disk
                // markers while waiting for the network (or on another failure).
                if (!sameSource || sponsorPolicy.ranges.isEmpty() || sponsorPolicy.ranges == hit.segments) {
                    sponsorPolicy.setRanges(hit.segments)
                    sponsorCacheHit = hit
                }
                sponsorStatus = sponsorCacheHit?.let { cacheStatus(it) +
                    if (force || !hit.fresh) "，正在联网更新" else "" } ?: "正在更新赞助片段"
                publishExtras()
            }
            ensureActive()
            if (!isCurrent()) return@launch
            when (result) {
                is SponsorLookupResult.Cached -> sponsorStatus = cacheStatus(result.hit)
                is SponsorLookupResult.Updated -> {
                    sponsorPolicy.setRanges(result.segments)
                    sponsorCacheHit = null
                    sponsorStatus = (if (result.segments.isEmpty()) "在线查询：暂无赞助片段" else
                        "在线查询：自动跳过 ${result.segments.size} 段赞助内容") +
                        if (result.persisted) "，已缓存到本机" else "，本地缓存保存失败，可重试"
                }
                is SponsorLookupResult.Failed -> {
                    if (sponsorCacheHit != null && result.cached == null) {
                        sponsorPolicy.setRanges(emptyList()) // Cached data exceeded its hard retention bound.
                        sponsorCacheHit = null
                    }
                    sponsorStatus = when {
                        sponsorCacheHit != null -> cacheStatus(sponsorCacheHit!!) + "；联网更新失败，可重试"
                        sponsorPolicy.ranges.isNotEmpty() -> "赞助片段更新失败，已保留现有片段，可重试"
                        else -> "赞助片段暂不可用，可重试"
                    }
                }
            }
            publishExtras()
        }
    }
    private fun itemMode(item: MediaItem?): PlaybackMode = playbackMode(item, app.repository.library.value)
    private fun itemFeedId(item: MediaItem?): String? =
        app.repository.library.value.episodes.firstOrNull { it.id == item?.mediaId }?.feedId
            ?: item?.mediaMetadata?.extras?.getString(FEED_ID)?.takeIf(String::isNotBlank)
    private fun applyScopedPreferences() {
        // Advanced settings must also switch during startup, before the separate
        // speed/dialogue/session preference read has finished.
        applyAdvancedSettings()
        if (!preferencesLoaded) return
        val item = player.currentMediaItem
        currentMode = itemMode(item)
        currentFeedId = itemFeedId(item)
        if (restoredFallback?.first != item?.mediaId) restoredFallback = null
        val speed = preferences.speed(currentMode, currentFeedId, restoredFallback?.second ?: app.settings.settings.value.defaultSpeed)
        scopedEpisodeId = item?.mediaId
        scopedSpeed = speed
        // Avoid cancelling an already-running two-deck handoff at the same speed.
        if (player.playbackParameters.speed != speed) player.setPlaybackSpeed(speed)
        player.setDialogueEnhancement(preferences.dialogue(currentMode, currentFeedId))
        syncSleepTimer()
    }
    private fun applyAdvancedSettings() {
        if (!::player.isInitialized) return
        player.updateSettings(playbackSettings.forPlaybackMode(itemMode(player.currentMediaItem)))
        publishExtras()
    }
    private fun applyPreferenceCommand(command: String, args: Bundle, mode: PlaybackMode, feedId: String?, episodeId: String?) {
        when (command) {
            SLEEP_COMMAND -> {
                val kind = args.getString(SLEEP_KIND)?.let { runCatching { SleepTimerKind.valueOf(it) }.getOrNull() }
                val selection = if (kind == null) args.getInt("minutes", 0).let {
                    if (it > 0) SleepTimerSelection.duration(it) else SleepTimerSelection.Off
                } else SleepTimerSelection(kind, args.getInt("minutes"), args.getInt(SLEEP_COUNT))
                sleepTimers.select(mode, selection, System.currentTimeMillis(), SystemClock.elapsedRealtime())
                syncSleepTimer()
            }
            SPEED_COMMAND -> {
                val speed = args.getFloat("speed", Float.NaN)
                if (!speed.isFinite()) return
                preferences = preferences.withSpeed(mode, feedId, speed, args.getBoolean("channel", true))
                applyScopedPreferences()
            }
            DIALOGUE_COMMAND -> {
                preferences = preferences.withDialogue(mode, feedId, args.getBoolean(DIALOGUE_ENABLED), args.getBoolean("channel", true))
                applyScopedPreferences()
            }
            SPONSOR_REPLAY_COMMAND -> {
                if (player.currentMediaItem?.mediaId != episodeId || episodeId != sponsorEpisodeId) return
                val range = sponsorPolicy.allow(args.getLong("start", -1)) ?: return
                player.seekTo(range.startMs)
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                player.play()
            }
            SPONSOR_RETRY_COMMAND -> if (player.currentMediaItem?.mediaId == episodeId) loadSponsorSegments(force = true)
        }
        savePreferences(); publishExtras(); checkpoint()
    }
    private fun syncSleepTimer() {
        val timer = sleepTimers.state(currentMode)
        player.setCompletionSleepTimer(timer.countsEpisodes, timer.remainingEpisodes == 1)
        publishExtras()
    }
    private fun savePreferences() {
        if (preferencesLoaded) preferenceWrites.trySend(preferences.copy(timers = sleepTimers.snapshot()))
    }
    private fun publishExtras() {
        if (!::session.isInitialized || !::player.isInitialized) return
        session.setSessionExtras(Bundle().apply {
            val timer = sleepTimers.state(currentMode)
            putLong(SLEEP_END,timer.endAt ?: 0)
            putString(SLEEP_KIND,timer.kind.name)
            putInt(SLEEP_COUNT,timer.remainingEpisodes)
            putBoolean(SPEED_CHANNEL,preferences.hasChannelSpeed(currentMode,currentFeedId))
            putBoolean(DIALOGUE_CHANNEL,preferences.hasChannelDialogue(currentMode,currentFeedId))
            putBoolean(DIALOGUE_ENABLED,preferences.dialogue(currentMode,currentFeedId))
            val advancedMode = itemMode(player.currentMediaItem)
            val advanced = playbackSettings.advancedPlayback(advancedMode)
            putString("advanced_mode", advancedMode.name)
            putString("advanced_transition", advanced.transition.name)
            putInt("advanced_crossfade_seconds", advanced.crossfadeSeconds)
            putBoolean("advanced_normalize_volume", advanced.normalizeVolume)
            putBoolean("advanced_skip_silence", player.skipSilenceEnabled)
            putLongArray(SPONSOR_RANGES,sponsorPolicy.ranges.flatMap { listOf(it.startMs,it.endMs) }.toLongArray())
            putString(SPONSOR_STATUS,sponsorStatus)
            putString(TRANSITION_STATUS,player.transitionStatus)
            putBoolean(NORMALIZATION_ACTIVE,player.normalizationActive)
            putInt(ACTIVE_AUDIO_DECKS,player.activeAudioDecks)
            putString("transition_detail",player.transitionDetail)
            player.beatAlignmentMs?.let { putLong("beat_alignment_ms",it) }
        })
    }
    private fun accountListening(stopping: Boolean = false) {
        if (!::player.isInitialized) return
        val id=player.currentMediaItem?.mediaId
        if (id != null) {
            val episode=app.repository.library.value.episodes.firstOrNull { it.id==id }
            app.repository.library.value.feeds.firstOrNull { it.id==episode?.feedId }?.mode?.let { modes[id]=it }
        }
        val chunks=clock.update(id,!stopping && player.isPlaying,SystemClock.elapsedRealtime(),System.currentTimeMillis())
        chunks.forEach { chunk ->
            val mode=modes[chunk.id] ?: return@forEach
            val repository=local ?: return@forEach
            app.applicationScope.launch { runCatching { repository.recordListening(chunk.id,mode,chunk.startedAt,chunk.listenedMs) } }
        }
    }
    private fun checkpoint() {
        if (!::player.isInitialized || restoring) return
        val items=(0 until player.mediaItemCount).map(player::getMediaItemAt)
        val index=player.currentMediaItemIndex.coerceAtLeast(0)
        val position=player.currentPosition.coerceAtLeast(0)
        val duration=player.duration.takeIf { it>0 } ?: player.currentMediaItem?.mediaMetadata?.extras?.getLong(DURATION) ?: 0
        val id=player.currentMediaItem?.mediaId
        val speed=player.playbackParameters.speed
        val shuffle=player.shuffleModeEnabled
        val repeat=player.repeatMode
        val playing=player.playWhenReady
        app.applicationScope.launch {
            runCatching { store.write(items,index,position,speed,shuffle,repeat,playing) }
            if(id!=null) runCatching { app.repository.savePlaybackProgress(id,position,duration) }
        }
    }
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession = session
    override fun onDestroy() {
        accountListening(stopping=true); checkpoint(); savePreferences(); preferenceWrites.close(); scope.cancel()
        session.release(); player.release()
        super.onDestroy()
    }
}
