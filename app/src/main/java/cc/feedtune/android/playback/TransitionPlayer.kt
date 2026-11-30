package cc.feedtune.android.playback

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.*
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import cc.feedtune.android.core.LibraryRepository
import cc.feedtune.android.core.LocalContentRepository
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.settings.AppSettings
import cc.feedtune.android.settings.TrackTransition
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.io.File

/**
 * One session player, two physical decks. The delegated playlist remains the sole queue.
 * A prepared clone has the exact MediaItems, cache keys and shuffle permutation. At the
 * logical switch we redirect the facade to the already-playing incoming deck, without
 * seeking/restarting either audible decoder. The old deck is discarded after its tail.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class TransitionPlayer private constructor(
    private val context: Context,
    private val sourceFactory: CacheDataSource.Factory,
    analysisFactory: CacheDataSource.Factory,
    private val repository: LibraryRepository,
    private val localRepository: LocalContentRepository?,
    private val notifyStatus: () -> Unit,
    first: Deck,
) : ForwardingSimpleBasePlayer(first.player) {
    private class Deck(val player: ExoPlayer, val gain: NormalizationProcessor, val dialogue: DialogueEnhancementProcessor,
        val clock: DeckOutputClock) {
        var disposed = false
        var preparedWire: DoubleArray? = null
        var automationPrepared = false
        var updatingSources = false
        val metadata = ReplayGainMetadata()
        var normalized = false
        var peakBound = 1f
        val completion = EpisodeCompletionGate()
    }
    private var active = first
    private var standby: Deck? = null
    private var tail: Deck? = null
    private val handler = Handler(Looper.getMainLooper())
    private var released = false
    private var settings = AppSettings()
    private var settingsMode: PlaybackMode? = null
    private var desiredPlay = false
    private var suppressed = false
    private var userVolume = 1f
    private var duck = 1f
    private var generation = 0L
    private var candidateIndex = C.INDEX_UNSET
    private var candidateId: String? = null
    private var blockedCandidate: String? = null
    private var blockedStatus = "无缝衔接：下一首预载失败"
    private var plan: TransitionPlan? = null
    private var planInputs: PlanInputs? = null
    private var outgoingAutomationArmed = false
    private var running: Running? = null
    private var lastLogicalId: String? = null
    var onTailProgress: ((String,Long,Long) -> Unit)? = null
    var onEpisodeCompleted: ((MediaItem) -> Unit)? = null
    private var episodeTimerArmed = false
    private var stopAtNextEnd = false
    private var dialogueEnabled = false
    private var status = "无缝衔接"
    private var publishedDecks = -1
    private val analyser = LocalAudioAnalyser(File(context.cacheDir,"audio_analysis"),repository,analysisFactory) {
        if (!released) { updateNormalization(active); standby?.let(::updateNormalization); refreshPlan() }
    }
    private data class PlanInputs(val outId: String,val inId: String,val durationA: Long,val durationB: Long,
        val analysisA: AudioAnalysis?,val analysisB: AudioAnalysis?,val vocalsA: List<Long>,val vocalsB: List<Long>,
        val transition: TrackTransition,val crossfadeSeconds: Int,val sameFile: Boolean)
    private data class Running(val token: Long, val outgoing: Deck, val incoming: Deck,
        val plan: TransitionPlan, val origin: Long, var switched: Boolean = false, var incomingStarted: Boolean = false,
        var alignmentCorrecting: Boolean = false, var corrections: Int = 0, var aligned: Boolean = false,
        var seekStartedAt: Long = 0, var seekTargetMs: Long = 0, var seekLatencyMs: Long = 0,
        var checkedAfter: Long = 0, var alignmentPublishedAt: Long = 0)
    private val focus = PlaybackFocus(context, ::onFocusChange) {
        if (!released) { pause(); setStatus("已暂停：音频设备断开") }
    }
    private val tick = object : Runnable {
        override fun run() {
            if (released) return
            tickPlayback()
            val until=plan?.let { it.outMs-active.player.currentPosition }
            handler.postDelayed(this, if (running != null || until!=null && until<300) 5L else 100L)
        }
    }
    init { attach(first); handler.post(tick) }

    val transitionStatus: String get() = status
    var beatAlignmentMs: Long? = null
        private set
    val activeAudioDecks: Int get() = listOfNotNull(active,standby,tail).distinct().count { it.player.isPlaying && it.player.volume > .0001f }
    val normalizationActive: Boolean get() = active.normalized && settings.normalizeVolume
    val skipSilenceEnabled: Boolean get() = active.player.skipSilenceEnabled
    val transitionDetail: String get() = "out=${active.player.currentPosition}, rendered=${active.gain.processedPositionUs/1000}, " +
        "standby=${standby?.player?.playbackState}, in=${standby?.player?.currentPosition}, " +
        "start=${plan?.outMs}, armed=$outgoingAutomationArmed, generation=$generation, " +
        "sinkOut=${active.clock.positionUs(System.nanoTime()/1000)?.div(1000)}, " +
        "sinkIn=${standby?.clock?.positionUs(System.nanoTime()/1000)?.div(1000)}, " +
        "corrections=${running?.corrections}, seekOutputLatency=${running?.seekLatencyMs}"
    fun updateSettings(value: AppSettings) {
        val mode = mode(active.player.currentMediaItem)
        val modeChanged = settingsMode != mode
        if (settings == value && !modeChanged) return
        val transitionChanged = settings.transition != value.transition || settings.crossfadeSeconds != value.crossfadeSeconds ||
            settings.skipSilence != value.skipSilence || modeChanged
        settings = value
        settingsMode = mode
        if (transitionChanged) cancelTransition()
        listOfNotNull(active, standby, tail).forEach { it.player.skipSilenceEnabled = settings.skipSilence }
        listOfNotNull(active, standby, tail).distinct().forEach(::updateNormalization)
        refreshPlan()
    }
    fun setCompletionSleepTimer(armed: Boolean, stopAtEnd: Boolean) {
        if (armed && !episodeTimerArmed) cancelTransition()
        episodeTimerArmed = armed
        stopAtNextEnd = armed && stopAtEnd
        active.player.pauseAtEndOfMediaItems = stopAtNextEnd && !active.completion.seekedToEnd
    }
    fun setDialogueEnhancement(enabled: Boolean) {
        dialogueEnabled = enabled
        listOfNotNull(active, standby, tail).forEach { it.dialogue.enabled = enabled }
    }
    fun skipSponsorTo(positionMs: Long) {
        // An automatic sponsor jump to EOF still finishes a playback pass. Only
        // handleSeek (a user/media-controller seek) suppresses completion at EOF.
        cancelTransition()
        active.player.seekTo(positionMs)
    }
    private fun completed(deck: Deck, item: MediaItem?) {
        if (deck !== active || deck.disposed || item == null || !deck.completion.naturalEnd()) return
        onEpisodeCompleted?.invoke(item)
    }
    private fun attach(deck: Deck) {
        deck.player.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (released || deck.disposed || deck !== active || running != null) return
                if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM && stopAtNextEnd) {
                    completed(deck, deck.player.currentMediaItem)
                    desiredPlay = false; suppressed = false; focus.abandon(); invalidateState()
                }
            }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (released || deck.disposed || deck !== active || running != null) return
                if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                    completed(deck, oldPosition.mediaItem)
                    // Also reset for repeat-one, whose media ID and index do not change.
                    deck.completion.nextPass()
                    deck.player.pauseAtEndOfMediaItems = stopAtNextEnd
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) { if (!released) publishDeckCount() }
            override fun onMetadata(metadata: Metadata) { if (!deck.disposed) { deck.metadata.add(metadata); updateNormalization(deck) } }
            override fun onTracksChanged(tracks: Tracks) {
                if (deck.disposed) return
                for (group in tracks.groups) for (i in 0 until group.length) {
                    if (group.isTrackSelected(i)) group.getTrackFormat(i).metadata?.let(deck.metadata::add)
                }
                updateNormalization(deck)
            }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (deck.disposed) return
                deck.metadata.clear()
                // Controller seeks are already classified in handleSeek. Resetting
                // here would lose its explicit seek-to-EOF suppression on a new item.
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED && !deck.updatingSources) {
                    deck.completion.nextPass()
                }
                if (deck === active && running == null) {
                    // An automatic gapless handoff invalidates any previous candidate.
                    cancelTransition()
                    mediaItem?.let(analyser::select)
                    lastLogicalId = mediaItem?.mediaId
                    blockedCandidate = null
                }
                updateNormalization(deck)
            }
            override fun onPlayerError(error: PlaybackException) {
                if (deck.disposed) return
                Log.w("FeedTuneAudio","Deck error ${error.errorCodeName}, active=${deck===active}, standby=${deck===standby}",error)
                if (deck === standby || deck === running?.incoming && running?.switched == false) {
                    blockCandidate(candidateId,"无缝衔接：下一首读取失败（${error.errorCodeName}）")
                } else if (deck === active) {
                    cancelTransition(); desiredPlay = false; suppressed = false; focus.abandon()
                    invalidateState()
                    setStatus("播放失败，衔接已取消")
                } else if (deck === tail) finishTransition()
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (released || deck.disposed) return
                if (deck === standby && playbackState == Player.STATE_READY && running == null) refreshPlan()
                if (running?.alignmentCorrecting==true && deck === running?.incoming && playbackState==Player.STATE_READY) {
                    // READY only describes decoded data. Keep the correction pending until
                    // the replacement AudioTrack has a stable advancing output clock.
                    deck.player.play()
                }
                if(deck===standby && running==null && playbackState==Player.STATE_BUFFERING) {
                    disarmOutgoing()
                    plan?.let { setStatus("${it.status}：正在预载") }
                }
                if (running != null && running?.alignmentCorrecting!=true && playbackState == Player.STATE_BUFFERING &&
                    (deck === running?.incoming || deck === running?.outgoing)) {
                    // Keep whichever deck is logical; do not advance a fade over missing audio.
                    cancelTransition(); setStatus("无缝衔接：缓冲中止了淡化")
                }
                val overlap=running
                if(overlap!=null && deck===overlap.incoming && playbackState==Player.STATE_ENDED) {
                    if(overlap.switched) finishTransition()
                    else { cancelTransition();setStatus("无缝衔接：下一首提前结束") }
                }
                if (deck === active && playbackState == Player.STATE_ENDED && running == null) {
                    completed(deck, deck.player.currentMediaItem)
                    desiredPlay = false; focus.abandon(); invalidateState()
                }
            }
        })
    }
    override fun getState(): State = super.getState().buildUpon()
        .setVolume(userVolume)
        .setPlayWhenReady(desiredPlay,Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        .setPlaybackSuppressionReason(if (suppressed) Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS else Player.PLAYBACK_SUPPRESSION_REASON_NONE)
        .setSeekBackIncrementMs(settings.rewindSeconds.coerceAtLeast(1)*1000L)
        .setSeekForwardIncrementMs(settings.forwardSeconds.coerceAtLeast(1)*1000L)
        .build()

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (!playWhenReady) {
            desiredPlay = false; suppressed = false; duck=1f; cancelTransition(); active.player.pause(); focus.abandon()
        } else {
            when (focus.acquire()) {
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> { duck=1f; desiredPlay = true; suppressed = false; active.player.play() }
                AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> { desiredPlay = true; suppressed = true; active.player.pause() }
                else -> { desiredPlay = false; suppressed = false; active.player.pause(); setStatus("已暂停：未获得音频焦点") }
            }
        }
        invalidateState(); return done()
    }
    private fun onFocusChange(change: Int) {
        if (released) return
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                duck = 1f; suppressed = false
                if (desiredPlay) active.player.play()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                cancelTransition()
                if (mode(active.player.currentMediaItem) == PlaybackMode.MUSIC) duck = .2f
                else { suppressed = true; active.player.pause() }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> { cancelTransition(); suppressed = true; active.player.pause() }
            AudioManager.AUDIOFOCUS_LOSS -> { cancelTransition(); desiredPlay = false; suppressed = false; active.player.pause(); focus.abandon() }
        }
        applyVolumes(); invalidateState()
    }
    override fun handlePrepare(): ListenableFuture<*> { active.player.prepare(); return done() }
    override fun handleStop(): ListenableFuture<*> {
        cancelTransition(); desiredPlay = false; suppressed = false; active.player.stop(); focus.abandon(); return done()
    }
    override fun handleSetVolume(volume: Float, flags: Int): ListenableFuture<*> {
        userVolume = volume.coerceIn(0f,1f); applyVolumes(); return done()
    }
    override fun handleSetAudioAttributes(audioAttributes: AudioAttributes, handleAudioFocus: Boolean): ListenableFuture<*> {
        active.player.setAudioAttributes(audioAttributes,false)
        standby?.player?.setAudioAttributes(audioAttributes,false)
        return done()
    }
    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
        cancelTransition(); active.player.playbackParameters = playbackParameters; return done()
    }
    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
        cancelTransition(); active.player.repeatMode = repeatMode; return done()
    }
    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> {
        cancelTransition(); active.player.shuffleModeEnabled = shuffleModeEnabled; return done()
    }
    override fun handleSetMediaItems(mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
        cancelTransition(); blockedCandidate = null
        active.completion.nextPass()
        val startDuration = mediaItems.getOrNull(startIndex)?.mediaMetadata?.extras?.getLong(DURATION) ?: 0
        active.player.setMediaItems(resolveDownloadedSources(mediaItems),startIndex,startPositionMs)
        active.completion.manualSeek(startPositionMs, startDuration)
        active.player.pauseAtEndOfMediaItems = stopAtNextEnd && !active.completion.seekedToEnd
        return done()
    }
    override fun handleAddMediaItems(index: Int, mediaItems: MutableList<MediaItem>): ListenableFuture<*> {
        cancelTransition(); active.player.addMediaItems(index,resolveDownloadedSources(mediaItems)); return done()
    }
    override fun handleMoveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int): ListenableFuture<*> {
        cancelTransition(); active.player.moveMediaItems(fromIndex,toIndex,newIndex); return done()
    }
    override fun handleReplaceMediaItems(fromIndex: Int, toIndex: Int, mediaItems: MutableList<MediaItem>): ListenableFuture<*> {
        cancelTransition()
        val items = resolveDownloadedSources(mediaItems)
        val sameIdentities = toIndex - fromIndex == items.size && items.indices.all {
            active.player.getMediaItemAt(fromIndex + it).mediaId == items[it].mediaId
        }
        if (sameIdentities) {
            active.updatingSources = true
            try {
                active.player.playWhenReady = desiredPlay && !suppressed
                active.player.replaceSourcesPreservingPosition(fromIndex, toIndex, items)
            } finally { active.updatingSources = false }
        } else active.player.replaceMediaItems(fromIndex,toIndex,items)
        return done()
    }
    private fun resolveDownloadedSources(items: List<MediaItem>): List<MediaItem> {
        val episodes = repository.library.value.episodes.associateBy { it.id }
        return items.map { it.withDownloadedSource(episodes) }
    }
    fun refreshLibraryMetadata(episodes: List<cc.feedtune.android.core.Episode>) {
        if (released) return
        val byId = episodes.associateBy { it.id }
        // Metadata updates also reach preloaded decks; keep a running crossfade alive.
        for (deck in listOfNotNull(active, standby, tail).distinct()) {
            val p = deck.player
            val order = p.shuffleOrder
            for (index in 0 until p.mediaItemCount) {
                val item = p.getMediaItemAt(index)
                val updated = item.withLibraryMetadata(byId)
                if (updated != item) p.replaceMediaItem(index, updated)
            }
            p.setShuffleOrder(order)
        }
    }
    fun refreshDownloadedSources() {
        if (released) return
        val items = (0 until mediaItemCount).map(::getMediaItemAt)
        val updated = resolveDownloadedSources(items)
        val changed = items.indices.filter { items[it] != updated[it] }
        if (changed.isEmpty()) return
        // Use the facade's replace path so its transition cancellation and state
        // publication also apply to background downloads, not only UI commands.
        val from = changed.first()
        val to = changed.last() + 1
        replaceMediaItems(from, to, updated.subList(from, to))
    }
    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int): ListenableFuture<*> {
        cancelTransition(); active.player.removeMediaItems(fromIndex,toIndex); return done()
    }
    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        cancelTransition(); blockedCandidate = null
        val sameItem = mediaItemIndex == active.player.currentMediaItemIndex
        val targetDuration = if (sameItem) duration(active) else if (mediaItemIndex in 0 until active.player.mediaItemCount)
            active.player.getMediaItemAt(mediaItemIndex).mediaMetadata.extras?.getLong(DURATION) ?: 0 else 0
        if (!sameItem) active.completion.nextPass()
        active.completion.manualSeek(positionMs, targetDuration)
        active.player.pauseAtEndOfMediaItems = stopAtNextEnd && !active.completion.seekedToEnd
        active.player.seekTo(mediaItemIndex,positionMs)
        return done()
    }
    private fun mode(item: MediaItem?): PlaybackMode = playbackMode(item, repository.library.value)
    private fun duration(deck: Deck): Long = deck.player.duration.takeIf { it > 0 }
        ?: deck.player.currentMediaItem?.mediaMetadata?.extras?.getLong(DURATION) ?: 0
    private fun mediaDuration(item: MediaItem): Long = analyser.get(item)?.durationMs
        ?: item.mediaMetadata.extras?.getLong(DURATION) ?: 0
    private fun vocals(item: MediaItem?): LongArray {
        val document=item?.let { localRepository?.features?.value?.documents?.get(it.mediaId) } ?: return longArrayOf()
        val cues=document.cues.filter { it.startMs>=0 }.sortedBy { it.startMs }
        return cues.mapIndexedNotNull { index,cue ->
            val start=(cue.startMs+document.offsetMs).coerceAtLeast(0)
            val rawEnd=cue.endMs.takeIf { it>cue.startMs } ?: cues.getOrNull(index+1)?.startMs ?: return@mapIndexedNotNull null
            val end=(rawEnd+document.offsetMs).coerceAtLeast(0)
            if(end>start) listOf(start,end) else null
        }.flatten().take(20000).toLongArray()
    }

    private fun tickPlayback() {
        val p = active.player
        val id = p.currentMediaItem?.mediaId
        if (id != lastLogicalId && running == null) {
            lastLogicalId = id; blockedCandidate = null; cancelTransition(); updateNormalization(active)
        }
        val overlap = running
        if (overlap != null) {
            if (overlap.token != generation) { cancelTransition(); return }
            val elapsed=elapsed(overlap)
            if(!overlap.incomingStarted && elapsed>=overlap.plan.inDelayMs) {
                overlap.incomingStarted=true
                overlap.checkedAfter=android.os.SystemClock.elapsedRealtime()+400
                overlap.incoming.player.play()
            }
            if(overlap.plan.usesDsp && (overlap.outgoing.gain.dspFailed || overlap.incoming.gain.dspFailed)) {
                blockCandidate(candidateId,"无缝衔接：当前音频格式不支持PCM混音");return
            }
            if(overlap.alignmentCorrecting && overlap.incoming.player.isPlaying) {
                val atUs=System.nanoTime()/1000
                overlap.incoming.clock.positionUs(atUs)?.let { positionUs ->
                    overlap.seekLatencyMs=DeckOutputClock.seekLatencyMs(overlap.seekStartedAt,
                        overlap.seekTargetMs,positionUs,atUs,overlap.incoming.player.playbackParameters.speed)
                    overlap.alignmentCorrecting=false
                    overlap.checkedAfter=android.os.SystemClock.elapsedRealtime()+100
                    Log.d("FeedTuneAudio","Seek output resumed; latency=${overlap.seekLatencyMs}ms; $transitionDetail")
                }
            }
            if(overlap.plan.onBeat && overlap.incomingStarted && overlap.incoming.player.isPlaying &&
                !overlap.switched && !overlap.alignmentCorrecting && android.os.SystemClock.elapsedRealtime()>=overlap.checkedAfter) {
                val now=android.os.SystemClock.elapsedRealtime()
                val atUs=System.nanoTime()/1000
                val outUs=overlap.outgoing.clock.positionUs(atUs)
                val inUs=overlap.incoming.clock.positionUs(atUs)
                if(outUs==null || inUs==null) {
                    // Do not spend a correction on old player snapshots or seek masking.
                    overlap.aligned=false
                    overlap.checkedAfter=now+20
                    applyVolumes()
                    if(elapsed>=overlap.plan.durationMs)blockCandidate(candidateId,"无缝衔接：节拍输出时钟不可用")
                    return
                }
                overlap.checkedAfter=now+100
                val drift=((outUs-overlap.plan.outMs*1000)-
                    (inUs-overlap.plan.inMs*1000+overlap.plan.inDelayMs*1000))/1000
                beatAlignmentMs=drift
                Log.d("FeedTuneAudio","Beat output drift=${drift}ms; outUs=$outUs, inUs=$inUs; $transitionDetail")
                if(kotlin.math.abs(drift)>15) {
                    overlap.aligned=false
                    if(overlap.corrections<3 && elapsed<overlap.plan.durationMs-700) {
                        // Target the predicted audible output, not decoder READY. A completed
                        // correction measures seek-to-output latency for the next prediction.
                        overlap.corrections++;overlap.alignmentCorrecting=true;overlap.seekStartedAt=atUs
                        val aligned=TransitionTiming.correctionTarget(overlap.plan,outUs/1000,
                            overlap.seekLatencyMs,overlap.outgoing.player.playbackParameters.speed)
                        overlap.seekTargetMs=aligned.coerceAtLeast(0)
                        overlap.incoming.clock.reset()
                        overlap.incoming.player.seekTo(overlap.seekTargetMs)
                        overlap.checkedAfter=now+600
                    } else {
                        blockCandidate(candidateId,"无缝衔接：音频输出时钟未能对齐节拍");return
                    }
                } else overlap.aligned=true
                // Keep clock checks timely without sending session bundles/UI updates
                // on every 5 ms automation tick.
                if(now-overlap.alignmentPublishedAt>=250) {
                    overlap.alignmentPublishedAt=now
                    notifyStatus()
                }
            }
            if (!overlap.switched && elapsed >= overlap.plan.switchMs && overlap.incomingStarted &&
                (!overlap.plan.onBeat || overlap.aligned)) promote(overlap)
            applyVolumes()
            if (elapsed >= overlap.plan.durationMs) {
                if(overlap.plan.onBeat && !overlap.aligned) blockCandidate(candidateId,"无缝衔接：节拍校时未完成")
                else finishTransition()
            }

            return
        }
        if (settings.normalizeVolume || settings.transition == TrackTransition.SMART) p.currentMediaItem?.let(analyser::request)
        if (episodeTimerArmed) { setStatus("完整播放：按集睡眠定时"); return }
        if (settings.transition == TrackTransition.GAPLESS) { setStatus("无缝衔接"); return }
        if (mode(p.currentMediaItem) != PlaybackMode.MUSIC) {
            setStatus("完整播放：播客/有声书不混音"); return
        }
        val next = p.nextMediaItemIndex
        if (next == C.INDEX_UNSET || p.repeatMode == Player.REPEAT_MODE_ONE || next == p.currentMediaItemIndex) {
            setStatus(if (p.repeatMode == Player.REPEAT_MODE_ONE) "无缝衔接：单曲循环" else "无缝衔接：没有下一首"); return
        }
        val item = p.getMediaItemAt(next)
        if (mode(item) != PlaybackMode.MUSIC) { setStatus("完整播放：下一项不是音乐"); return }
        if (settings.normalizeVolume || settings.transition == TrackTransition.SMART) analyser.request(item)
        if (!desiredPlay || suppressed || !p.isPlaying || duration(active) <= 0) return
        if (duration(active)-p.currentPosition > 60_000) {
            if (settings.transition == TrackTransition.SMART) setStatus(if (NativeAudio.available) "智能衔接：等待本地分析" else "智能衔接回退：原生分析不可用")
            else setStatus("交叉淡化：等待曲尾")
            return
        }
        if(blockedCandidate==item.mediaId) { setStatus(blockedStatus); return }
        if (candidateId != item.mediaId || candidateIndex != next) {
            cancelTransition()
            candidateId = item.mediaId; candidateIndex = next
            val incoming = createDeck(context,sourceFactory)
            incoming.dialogue.enabled = dialogueEnabled
            incoming.player.skipSilenceEnabled = settings.skipSilence
            standby = incoming; attach(incoming)
            incoming.player.playbackParameters = p.playbackParameters
            incoming.player.repeatMode = p.repeatMode
            incoming.player.setMediaItems((0 until p.mediaItemCount).map(p::getMediaItemAt),next,0)
            // Copy the realized shuffle order, not a new random seed/order.
            incoming.player.setShuffleOrder(p.shuffleOrder)
            incoming.player.shuffleModeEnabled = p.shuffleModeEnabled
            incoming.player.volume = 0f
            updateNormalization(incoming)
            refreshPlan()
            if(incoming.player.playbackState==Player.STATE_IDLE)incoming.player.prepare()
        }
        val incoming = standby ?: return
        val prepared = incoming.player.playbackState == Player.STATE_READY
        val mix = plan
        if (mix != null && p.currentPosition >= mix.outMs) {
            if (!prepared) {
                // A temporary BUFFERING state is not a source error. Keep the same
                // decoder, remove stale outgoing automation and plan ahead of its PCM.
                reschedule("下一首仍在准备");return
            }
            // A seek or slow preparation may have consumed the overlap. Never cut to a
            // stale scheduled position, and never apply a one-second curve to 100 ms.
            if (!TransitionTiming.hasRoom(mix,p.currentPosition)) {
                blockCandidate(item.mediaId,"无缝衔接：剩余时间不足");return
            }
            if(!outgoingAutomationArmed || !TransitionTiming.canCatchUp(mix,p.currentPosition)) {
                reschedule("重新安排衔接起点");return
            }
            val actual=mix
            p.pauseAtEndOfMediaItems=true
            val overlap=Running(generation,active,incoming,actual,p.currentPosition)
            running=overlap
            if(actual.inDelayMs==0L) {
                overlap.incomingStarted=true
                overlap.checkedAfter=android.os.SystemClock.elapsedRealtime()+400
                val phase=actual.incomingPositionAt(p.currentPosition)
                // Catch up a short main-thread scheduling delay on the incoming media
                // clock. Keep all original curves/beat offsets; verify actual alignment.
                if(phase>incoming.player.currentPosition+10) {
                    overlap.alignmentCorrecting=true
                    overlap.seekStartedAt=System.nanoTime()/1000
                    overlap.seekTargetMs=phase
                    incoming.clock.reset()
                    incoming.player.seekTo(phase)
                }
                incoming.player.play()
            }

            setStatus(actual.status)
            applyVolumes()
        }
    }
    private fun refreshPlan(positionFloor: Long? = null) {
        if (running != null || released) return
        val incoming = standby ?: return
        val p = active.player
        val aItem = p.currentMediaItem ?: return
        val bItem = incoming.player.currentMediaItem ?: return
        val a = analyser.get(aItem); val b = analyser.get(bItem)
        val da = duration(active); val db = duration(incoming).takeIf { it>0 } ?: mediaDuration(bItem)
        if (db <= 0) { plan = null; setStatus("无缝衔接：下一首时长未知"); return }
        val va=vocals(aItem);val vb=vocals(bItem)
        val sameFile=aItem.localConfiguration?.uri == bItem.localConfiguration?.uri
        val inputs=PlanInputs(aItem.mediaId,bItem.mediaId,da,db,a,b,va.toList(),vb.toList(),
            settings.transition,settings.crossfadeSeconds,sameFile)
        // READY is not a new musical input. Recomputing at every READY moves the
        // start near the deadline, changes the wire and restarts the just-ready
        // decoder again. Freeze a plan until analysis/settings/queue actually change.
        if(positionFloor==null && inputs==planInputs) { armOutgoingIfReady(); return }
        disarmOutgoing()
        planInputs=inputs
        val position=maxOf(p.currentPosition,active.gain.processedPositionUs/1000,positionFloor ?: 0)
        val native = if (NativeAudio.available) NativeAudio.plan(
            if (settings.transition == TrackTransition.SMART) 2 else 1,
            settings.crossfadeSeconds.coerceIn(1,12)*1000L,da,db,position,
            a?.bytes,b?.bytes,va,vb,sameFile) else null
        if (native != null) {
            if (native[4] < 250) {
                plan = null
                active.gain.clearTransition();incoming.gain.clearTransition()
                setStatus(when(native[1].toInt()) {
                    3 -> "无缝衔接：同一音源"
                    7 -> "无缝衔接：连续录音"
                    else -> "无缝衔接：不适合交叠"
                }); return
            }
            val text = when {
                settings.transition == TrackTransition.CROSSFADE -> "交叉淡化"
                a == null || b == null -> "智能衔接回退：缺少本地分析，6秒淡化"
                native[0].toInt() == 3 -> "智能衔接：节拍混音与低频交换"
                native[0].toInt() == 4 -> "智能衔接：高通扫频与回声收尾"
                native[0].toInt() == 2 -> "智能衔接：自然收尾"
                native[6] == 1.0 -> "智能衔接：对拍淡化"
                native[7].toInt() == 2 -> "智能衔接：调性避让短淡化"
                else -> "智能衔接：曲尾淡化"
            }
            plan = TransitionPlan.fromNative(native,text)
        } else {
            plan = TransitionPlan.fixed(da,db,position,
                if (settings.transition == TrackTransition.SMART) 6000 else settings.crossfadeSeconds.coerceIn(1,12)*1000L,
                if (settings.transition == TrackTransition.SMART) "智能衔接回退：原生分析不可用，6秒淡化" else "交叉淡化")
        }
        val scheduled=plan ?: return
        if(scheduled.usesDsp) {
            incoming.gain.arm(scheduled,true)
        } else { active.gain.clearTransition();incoming.gain.clearTransition() }
        val start=scheduled.inMs
        // Recreate the paused stream when arming PCM automation so pre-rendered audio
        // cannot bypass the newly scheduled incoming gain or bass filter.
        val wire=scheduled.curve
        val sameWire=(incoming.preparedWire==null && wire==null) || incoming.preparedWire?.contentEquals(wire ?: doubleArrayOf())==true
        if(!incoming.automationPrepared || !sameWire || incoming.player.currentPosition!=start) {
            incoming.preparedWire=wire;incoming.automationPrepared=true
            val items=(0 until incoming.player.mediaItemCount).map(incoming.player::getMediaItemAt)
            val index=incoming.player.currentMediaItemIndex
            incoming.player.resetPlaylistPreservingShuffle(items,index,start)
            incoming.player.prepare()
        }
        armOutgoingIfReady()
    }
    private fun armOutgoingIfReady() {
        val scheduled=plan ?: return
        val incoming=standby ?: return
        if(!incoming.automationPrepared || incoming.player.playbackState!=Player.STATE_READY) {
            setStatus("${scheduled.status}：正在预载");return
        }
        if(!outgoingAutomationArmed) {
            val rendered=maxOf(active.player.currentPosition,active.gain.processedPositionUs/1000)
            if(!TransitionTiming.canArm(scheduled,rendered)) { reschedule("PCM缓冲已到达计划起点");return }
            if(scheduled.usesDsp)active.gain.arm(scheduled,false)
            outgoingAutomationArmed=true
        }
        setStatus("${scheduled.status}：已预载")
    }
    private fun disarmOutgoing() {
        active.gain.clearTransition()
        val flush=outgoingAutomationArmed && running==null &&
            plan?.let { active.gain.processedPositionUs/1000>=it.outMs }==true
        outgoingAutomationArmed=false
        if(flush && active.player.playbackState!=Player.STATE_IDLE)active.player.seekTo(active.player.currentPosition)
    }
    private fun reschedule(reason: String) {
        Log.d("FeedTuneAudio","Reschedule: $reason; $transitionDetail")
        val position=TransitionTiming.replanPosition(active.player.currentPosition,active.gain.processedPositionUs/1000)
        disarmOutgoing()
        refreshPlan(position)
        if(plan==null)blockCandidate(candidateId,"无缝衔接：准备时间不足，保留完整播放")
    }
    private fun blockCandidate(id: String?,reason: String) {
        blockedCandidate=id;blockedStatus=reason
        Log.w("FeedTuneAudio","$reason; $transitionDetail")
        cancelTransition();setStatus(reason)
    }
    private fun promote(overlap: Running) {
        if (overlap.switched || overlap.token != generation) return
        overlap.switched = true
        active = overlap.incoming; standby = null; tail = overlap.outgoing
        setPlayer(active.player)
        lastLogicalId = active.player.currentMediaItem?.mediaId
        blockedCandidate = null
        notifyStatus()
    }
    private fun finishTransition() {
        val overlap = running ?: return
        if (!overlap.switched) promote(overlap)
        running = null; tail = null; standby = null
        saveTail(overlap.outgoing)
        overlap.outgoing.disposed = true
        overlap.outgoing.player.pause(); overlap.outgoing.player.release()
        active.player.pauseAtEndOfMediaItems = stopAtNextEnd
        active.gain.clearTransition()
        candidateId = null; candidateIndex = C.INDEX_UNSET; plan = null; planInputs=null; outgoingAutomationArmed=false
        applyVolumes(); setStatus("${overlap.plan.status}：已完成")
    }
    private fun cancelTransition() {
        generation++
        val overlap = running
        val queuedAutomation=outgoingAutomationArmed &&
            plan?.let { active.gain.processedPositionUs/1000>=it.outMs }==true
        running = null
        active.gain.clearTransition()
        outgoingAutomationArmed=false;planInputs=null
        beatAlignmentMs=null
        // Before the logical switch retain outgoing; afterwards retain incoming.
        val discard = if (overlap != null) {
            if (overlap.switched) overlap.outgoing else overlap.incoming
        } else standby
        standby = null; tail = null; plan = null; candidateId = null; candidateIndex = C.INDEX_UNSET
        discard?.takeIf { it !== active }?.let {
            if(overlap?.switched==true)saveTail(it)
            it.disposed = true; it.player.pause(); it.player.release()
        }
        active.player.pauseAtEndOfMediaItems = stopAtNextEnd && !active.completion.seekedToEnd
        if((overlap!=null || queuedAutomation) && active.player.playbackState!=Player.STATE_IDLE) active.player.seekTo(active.player.currentPosition)
        applyVolumes()
        if(overlap!=null || discard!=null)setStatus("无缝衔接：衔接已取消")
    }
    private fun saveTail(deck: Deck) {
        val item=deck.player.currentMediaItem ?: return
        val length=duration(deck)
        onTailProgress?.invoke(item.mediaId,deck.player.currentPosition.coerceIn(0,length.coerceAtLeast(0)),length)
    }
    private fun updateNormalization(deck: Deck) {
        if (deck.disposed) return
        val analysis = analyser.get(deck.player.currentMediaItem)?.takeIf { it.complete }
        val gain = if (!settings.normalizeVolume) null else deck.metadata.gain
            ?: analysis?.let { AudioPolicy.normalization(it.lufs,it.peak) }
        deck.normalized = gain != null
        deck.gain.targetGain = gain ?: 1f
        deck.peakBound = if (gain != null) AudioPolicy.CEILING else 1f
        if (settings.normalizeVolume) deck.player.currentMediaItem?.let(analyser::request)
        if (!released) notifyStatus()
    }
    private fun elapsed(overlap: Running): Long = if(!overlap.switched)
        (overlap.outgoing.player.currentPosition-overlap.plan.outMs).coerceAtLeast(0)
        else (overlap.incoming.player.currentPosition-overlap.plan.inMs+overlap.plan.inDelayMs).coerceAtLeast(0)
    private fun applyVolumes() {
        val overlap = running
        if (overlap == null) { active.player.volume = userVolume*duck; publishDeckCount(); return }
        val (a,b) = overlap.plan.gains(elapsed(overlap))
        if(overlap.plan.usesDsp) {
            // Each original Cirrus mixer applies soft limiting. Two bounded decks at
            // this shared master ceiling also bound a correlated mix, including echoes.
            val master=if(overlap.plan.style in 3..4) AudioPolicy.CEILING/2 else
                AudioPolicy.overlapHeadroom(a,b,overlap.outgoing.peakBound,overlap.incoming.peakBound)
            overlap.outgoing.player.volume=userVolume*duck*master
            overlap.incoming.player.volume=userVolume*duck*master
        } else {
            val headroom=AudioPolicy.overlapHeadroom(a,b,overlap.outgoing.peakBound,overlap.incoming.peakBound)
            overlap.outgoing.player.volume=userVolume*duck*a*headroom
            overlap.incoming.player.volume=userVolume*duck*b*headroom
        }
        publishDeckCount()
    }
    private fun publishDeckCount() {
        val count=activeAudioDecks
        if (count!=publishedDecks) { publishedDecks=count; notifyStatus() }
    }
    private fun setStatus(value: String) {
        if (status != value) { status = value; notifyStatus() }
    }
    override fun handleRelease(): ListenableFuture<*> {
        released = true; handler.removeCallbacks(tick); cancelTransition(); analyser.close(); focus.close()
        active.disposed = true; active.player.release(); return done()
    }
    companion object {
        fun create(context: Context, factory: CacheDataSource.Factory, repository: LibraryRepository,
            local: LocalContentRepository?, analysisFactory: CacheDataSource.Factory, onStatus: () -> Unit): TransitionPlayer =
            TransitionPlayer(context,factory,analysisFactory,repository,local,onStatus,createDeck(context,factory))
        private fun done(): ListenableFuture<*> = Futures.immediateVoidFuture()
        private fun createDeck(context: Context, factory: CacheDataSource.Factory): Deck {
            val gain = NormalizationProcessor()
            val dialogue = DialogueEnhancementProcessor()
            val outputClock = DeckOutputClock()
            val renderers = object : DefaultRenderersFactory(context) {
                override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink {
                    val sink=DefaultAudioSink.Builder(context).setAudioProcessors(arrayOf(dialogue, gain)).setEnableFloatOutput(false)
                        .build()
                    return object : ForwardingAudioSink(sink) {
                        private var offsetUs=0L
                        private var playing=false
                        // All sink calls and sampling stay on this deck's renderer thread.
                        override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
                            val position=super.getCurrentPositionUs(sourceEnded)
                            if(playing && position!=AudioSink.CURRENT_POSITION_NOT_SET) {
                                outputClock.observe(position-offsetUs,System.nanoTime()/1000,super.getPlaybackParameters().speed)
                            }
                            return position
                        }
                        override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
                            offsetUs=outputStreamOffsetUs;outputClock.reset()
                            super.setOutputStreamOffsetUs(outputStreamOffsetUs)
                        }
                        override fun play() { outputClock.reset();playing=true;super.play() }
                        override fun pause() { playing=false;outputClock.reset();super.pause() }
                        override fun flush() { outputClock.reset();super.flush() }
                        override fun reset() { playing=false;outputClock.reset();super.reset() }
                        override fun handleDiscontinuity() { outputClock.reset();super.handleDiscontinuity() }
                    }
                }
            }
            val player = ExoPlayer.Builder(context,renderers)
                .setMediaSourceFactory(DefaultMediaSourceFactory(factory))
                // Start after a small playable prefix, then keep a larger
                // forward reserve like iOS's preferredForwardBufferDuration.
                // The prefix preheater supplies the first bytes for provider
                // streams, so the default multi-second startup gate is wasteful.
                .setLoadControl(DefaultLoadControl.Builder()
                    .setBufferDurationsMs(15_000, 60_000, 1_000, 2_000)
                    .setPrioritizeTimeOverSizeThresholds(true)
                    .build())
                .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),false)
                .setHandleAudioBecomingNoisy(false).setWakeMode(C.WAKE_MODE_LOCAL).build()
            // A PCM processor must never be bypassed by hardware audio offload.
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setAudioOffloadPreferences(TrackSelectionParameters.AudioOffloadPreferences.Builder()
                    .setAudioOffloadMode(TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED).build()).build()
            return Deck(player,gain,dialogue,outputClock)
        }
    }
}
