package cc.feedtune.android.playback

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.LibraryRepository
import cc.feedtune.android.core.PlaybackActions
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.core.PlayerSnapshot
import cc.feedtune.android.core.SleepTimerKind
import cc.feedtune.android.core.SleepTimerSelection
import cc.feedtune.android.core.SleepTimerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Mutations shared with the real-player unit fixture, before MediaController snapshot publication. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object PlaybackQueueEditing {
    fun remove(player: Player, index: Int, allowCurrent: Boolean = false) {
        if (index in 0 until player.mediaItemCount && (allowCurrent || index != player.currentMediaItemIndex)) {
            player.removeMediaItem(index)
        }
    }

    fun clear(player: Player) {
        // stop() alone retains playWhenReady; a subsequently populated queue must stay stopped.
        player.pause()
        player.stop()
        player.clearMediaItems()
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackConnection(private val context: Context, private val repository: LibraryRepository) : PlaybackActions {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(PlayerSnapshot())
    override val state = mutableState.asStateFlow()
    private var controller: MediaController? = null
    private val automaticMusicAttempts = mutableSetOf<String>()
    private val pending = ArrayDeque<(MediaController) -> Unit>()
    private val future = MediaController.Builder(context,
        SessionToken(context, ComponentName(context, PlaybackService::class.java)))
        .setListener(object : MediaController.Listener {
            override fun onExtrasChanged(controller: MediaController, extras: Bundle) = publish()
        }).buildAsync()

    init {
        future.addListener({
            runCatching { future.get() }.onSuccess { connected ->
                controller = connected
                connected.addListener(object : Player.Listener {
                    override fun onEvents(player: Player, events: Player.Events) = publish()
                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        mutableState.value = mutableState.value.copy(error = error.xiaoyuzhouPlaybackMessage()
                            ?: "播放失败，请检查网络或音频地址后重试。")
                    }
                })
                while (pending.isNotEmpty()) pending.removeFirst().invoke(connected)
                publish()
                scope.launch {
                    state.distinctUntilChanged { old, new -> old.episodeId == new.episodeId }
                        .collect { snapshot -> snapshot.episodeId?.let { autoMatchMusic(it) } }
                }
            }.onFailure { mutableState.value = mutableState.value.copy(error = "暂时无法连接播放服务，请重新打开应用。") }
        }, ContextCompat.getMainExecutor(context))
        scope.launch {
            while (true) { delay(500); publish() }
        }
        scope.launch {
            var knownIds = emptySet<String>()
            repository.library.collect { library ->
                val available = library.episodes.map(Episode::id).toSet()
                val removed = knownIds - available
                knownIds = available
                if (removed.isNotEmpty()) withController { player ->
                    val currentRemoved = player.currentMediaItem?.mediaId in removed
                    if (currentRemoved) player.pause()
                    for (index in player.mediaItemCount - 1 downTo 0) {
                        if (player.getMediaItemAt(index).mediaId in removed) player.removeMediaItem(index)
                    }
                    publish()
                }
                publish()
            }
        }
    }

    private suspend fun autoMatchMusic(episodeId: String) {
        if (episodeId in automaticMusicAttempts) return
        val library = repository.library.value
        val episode = library.episodes.firstOrNull { it.id == episodeId } ?: return
        if (library.feeds.firstOrNull { it.id == episode.feedId }?.mode != PlaybackMode.MUSIC) return
        if (!automaticMusicAttempts.add(episodeId)) return
        try {
            repository.autoMatchMusicMetadata(listOf(episode))
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Metadata lookup must not interrupt playback; explicit search can retry.
        }
    }

    override fun play(episode: Episode, source: List<Episode>) = withController { player ->
        (context.applicationContext as cc.feedtune.android.FeedTuneApplication).downloads.setPlaybackDemand(true)
        clearError()
        if (player.currentMediaItem?.mediaId == episode.id) {
            if (episode.played || player.playbackState == Player.STATE_ENDED) player.seekTo(0)
            if (player.playbackState == Player.STATE_IDLE || player.playerError != null) player.prepare()
            player.play()
            return@withController
        }
        val currentIds = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
        val existingIndex = QueuePolicy.existingSelectionIndex(episode.id, source.map(Episode::id), currentIds, player.currentMediaItemIndex)
        if (existingIndex != null) {
            player.seekTo(existingIndex, episode.positionMs.takeUnless { episode.played } ?: 0)
            if (player.playbackState == Player.STATE_IDLE || player.playerError != null) player.prepare()
            player.play()
            return@withController
        }
        val library = repository.library.value
        val mode = library.feeds.firstOrNull { it.id == episode.feedId }?.mode
        val validIds = library.feeds.filter { it.mode == mode }.map { it.id }.toSet()
        val manual = ((player.currentMediaItemIndex + 1).coerceAtLeast(0) until player.mediaItemCount)
            .map(player::getMediaItemAt)
            .filter { it.mediaMetadata.extras?.getBoolean(MANUAL) == true }
            .mapNotNull { item -> library.episodes.firstOrNull { it.id == item.mediaId && it.feedId in validIds } }
        val candidates = (source.filter { it.feedId in validIds } + manual + episode).associateBy { it.id }
        val order = QueuePolicy.build(episode.id, source.filter { it.feedId in validIds }.map { it.id }, manual.map { it.id })
        val items = order.mapNotNull { candidates[it]?.mediaItem(it in manual.map(Episode::id),mode) }
        player.setMediaItems(items, order.indexOf(episode.id), episode.positionMs.takeUnless { episode.played } ?: 0)
        player.prepare()
        player.play()
    }

    override fun prefetch(episodes: List<Episode>) {
        (context.applicationContext as? cc.feedtune.android.FeedTuneApplication)
            ?.downloads?.prefetchPlayback(episodes)
    }

    override fun toggle() = withController {
        clearError()
        if (it.isPlaying || it.playWhenReady && it.playbackState == Player.STATE_BUFFERING) it.pause()
        else {
            if (it.playbackState == Player.STATE_IDLE || it.playerError != null) it.prepare()
            if (it.playbackState == Player.STATE_ENDED) it.seekTo(0)
            it.play()
        }
    }
    override fun next() = withController { if (it.hasNextMediaItem()) it.seekToNextMediaItem() }
    override fun previous() = withController {
        if (it.currentPosition > 3000 || !it.hasPreviousMediaItem()) it.seekTo(0) else it.seekToPreviousMediaItem()
    }
    override fun seekTo(positionMs: Long) = withController { player ->
        val duration = player.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        player.seekTo(positionMs.coerceIn(0, duration))
    }
    override fun enqueue(episode: Episode) = withController { player ->
        val library = repository.library.value
        val current = library.episodes.firstOrNull { it.id == player.currentMediaItem?.mediaId }
        if (current != null && library.feeds.firstOrNull { it.id == current.feedId }?.mode !=
            library.feeds.firstOrNull { it.id == episode.feedId }?.mode) {
            mutableState.value = mutableState.value.copy(error = "请将同一播放模式的内容加入待播。")
            return@withController
        }
        if (player.currentMediaItem?.mediaId == episode.id) return@withController
        val existing = (0 until player.mediaItemCount).firstOrNull { player.getMediaItemAt(it).mediaId == episode.id }
        if (existing != null) player.removeMediaItem(existing)
        var insertion = if (player.mediaItemCount == 0) 0 else player.currentMediaItemIndex + 1
        while (insertion < player.mediaItemCount && player.getMediaItemAt(insertion).mediaMetadata.extras?.getBoolean(MANUAL) == true) insertion++
        player.addMediaItem(insertion, episode.mediaItem(manual = true, mode = library.feeds.firstOrNull { it.id == episode.feedId }?.mode))
        publish()
    }
    override fun removeFromQueue(index: Int) = withController { player ->
        if (index in 0 until player.mediaItemCount && index != player.currentMediaItemIndex) player.removeMediaItem(index)
    }
    override fun moveQueueItem(from: Int, to: Int) = withController { player ->
        if (from in 0 until player.mediaItemCount && to in 0 until player.mediaItemCount && from != to) {
            player.moveMediaItem(from,to)
        }
    }
    override fun clearUpcoming() = withController { player ->
        val from = (player.currentMediaItemIndex+1).coerceAtLeast(0)
        if (from < player.mediaItemCount) player.removeMediaItems(from,player.mediaItemCount)
    }
    override fun removeQueueItem(index: Int, allowCurrent: Boolean) = withController { player ->
        PlaybackQueueEditing.remove(player, index, allowCurrent)
        publish()
    }
    override fun clearQueue() = withController { player ->
        PlaybackQueueEditing.clear(player)
        publish()
    }
    override fun setShuffle(enabled: Boolean) = withController { it.shuffleModeEnabled = enabled }
    override fun setRepeatMode(mode: Int) = withController {
        if (mode in Player.REPEAT_MODE_OFF..Player.REPEAT_MODE_ALL) it.repeatMode = mode
    }
    override fun setSpeed(speed: Float) = setSpeed(speed, rememberChannel = true)
    override fun setSpeed(speed: Float, rememberChannel: Boolean) = withController {
        if (speed.isFinite()) it.sendCustomCommand(SessionCommand(SPEED_COMMAND, Bundle.EMPTY), Bundle().apply {
            putFloat("speed", speed.coerceIn(.5f, 3f)); putBoolean("channel", rememberChannel)
        })
    }
    override fun setDialogueEnhancement(enabled: Boolean, rememberChannel: Boolean) = withController {
        it.sendCustomCommand(SessionCommand(DIALOGUE_COMMAND, Bundle.EMPTY), Bundle().apply {
            putBoolean(DIALOGUE_ENABLED, enabled); putBoolean("channel", rememberChannel)
        })
    }
    override fun setSleepTimer(minutes: Int?) = withController {
        it.sendCustomCommand(SessionCommand(SLEEP_COMMAND, Bundle.EMPTY), Bundle().apply { putInt("minutes", minutes ?: 0) })
    }
    override fun setSleepTimerSelection(selection: SleepTimerSelection) = withController {
        it.sendCustomCommand(SessionCommand(SLEEP_COMMAND, Bundle.EMPTY), Bundle().apply {
            putString(SLEEP_KIND, selection.kind.name); putInt("minutes", selection.minutes); putInt(SLEEP_COUNT, selection.episodes)
        })
    }
    override fun replaySponsor(startMs: Long) = withController {
        it.sendCustomCommand(SessionCommand(SPONSOR_REPLAY_COMMAND, Bundle.EMPTY), Bundle().apply { putLong("start", startMs) })
    }
    override fun retrySponsorLookup() = withController {
        it.sendCustomCommand(SessionCommand(SPONSOR_RETRY_COMMAND, Bundle.EMPTY), Bundle.EMPTY)
    }
    override fun clearError() { mutableState.value = mutableState.value.copy(error = null) }

    private fun withController(action: (MediaController) -> Unit) {
        controller?.let(action) ?: run { pending.addLast(action) }
    }

    private fun publish() {
        val player = controller ?: return
        (context.applicationContext as cc.feedtune.android.FeedTuneApplication).downloads.setPlaybackDemand(
            player.isPlaying || player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)
        val item = player.currentMediaItem
        val episode = item?.mediaId?.let { id -> repository.library.value.episodes.firstOrNull { it.id == id } }
        mutableState.value = mutableState.value.copy(
            episodeId = item?.mediaId,
            title = episode?.title ?: item?.mediaMetadata?.title?.toString().orEmpty(),
            author = episode?.author ?: item?.mediaMetadata?.artist?.toString().orEmpty(),
            artworkUrl = episode?.artworkUrl ?: item?.mediaMetadata?.artworkUri?.toString(),
            isPlaying = player.isPlaying,
            isBuffering = player.playbackState == Player.STATE_BUFFERING,
            positionMs = player.currentPosition.coerceAtLeast(0),
            durationMs = player.duration.takeIf { it > 0 } ?: item?.mediaMetadata?.extras?.getLong(DURATION) ?: 0,
            speed = player.playbackParameters.speed,
            queueIds = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId },
            manualQueueIds = ((player.currentMediaItemIndex + 1).coerceAtLeast(0) until player.mediaItemCount)
                .map(player::getMediaItemAt)
                .filter { it.mediaMetadata.extras?.getBoolean(MANUAL) == true }
                .map { it.mediaId },
            sleepEndAt = player.sessionExtras.getLong(SLEEP_END).takeIf { it > 0 },
            shuffle = player.shuffleModeEnabled,
            repeatMode = player.repeatMode,
            canGoPrevious = player.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS) &&
                (player.hasPreviousMediaItem() || player.currentPosition > 0),
            canGoNext = player.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT) && player.hasNextMediaItem(),
            seekable = player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) && player.isCurrentMediaItemSeekable,
            transitionStatus = player.sessionExtras.getString(TRANSITION_STATUS) ?: "无缝衔接",
            normalizationActive = player.sessionExtras.getBoolean(NORMALIZATION_ACTIVE,false),
            sleepTimer = SleepTimerState(
                runCatching { SleepTimerKind.valueOf(player.sessionExtras.getString(SLEEP_KIND).orEmpty()) }.getOrDefault(SleepTimerKind.OFF),
                player.sessionExtras.getLong(SLEEP_END).takeIf { it > 0 }, player.sessionExtras.getInt(SLEEP_COUNT)),
            speedIsChannelOverride = player.sessionExtras.getBoolean(SPEED_CHANNEL),
            dialogueEnhancement = player.sessionExtras.getBoolean(DIALOGUE_ENABLED),
            dialogueIsChannelOverride = player.sessionExtras.getBoolean(DIALOGUE_CHANNEL),
            sponsorRanges = player.sessionExtras.getLongArray(SPONSOR_RANGES)?.toList()?.chunked(2)?.mapNotNull {
                if (it.size == 2) it[0] to it[1] else null
            }.orEmpty(),
            sponsorStatus = player.sessionExtras.getString(SPONSOR_STATUS),
        )
    }
}
