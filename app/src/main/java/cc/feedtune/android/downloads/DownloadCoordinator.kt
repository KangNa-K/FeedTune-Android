package cc.feedtune.android.downloads

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.Util
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.scheduler.Requirements
import cc.feedtune.android.automation.AutomationSettingsStore
import cc.feedtune.android.core.DownloadActions
import cc.feedtune.android.core.DownloadProgress
import cc.feedtune.android.core.DownloadStatus
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.LibraryRepository
import cc.feedtune.android.playback.BilibiliAudioUrlResolver
import cc.feedtune.android.playback.BilibiliAudioDataSource
import cc.feedtune.android.playback.XiaoyuzhouAudioResolver
import androidx.media3.datasource.ResolvingDataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class DownloadCoordinator(private val context: Context, private val repository: LibraryRepository) : DownloadActions {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableDownloads = MutableStateFlow<Map<String, DownloadProgress>>(emptyMap())
    override val downloads = mutableDownloads.asStateFlow()
    private val cacheDirectory = File(context.filesDir, "audio_cache")
    private val offlineDirectory = File(context.filesDir, "offline_audio")
    private val database = StandaloneDatabaseProvider(context)
    private val cache = SimpleCache(cacheDirectory, NoOpCacheEvictor(), database)
    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS).build()
    private val bilibiliAudio = BilibiliAudioUrlResolver(
        client = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build(),
        cookieProvider = { (context.applicationContext as cc.feedtune.android.FeedTuneApplication).accounts.bilibiliCookie() },
    )
    private val xiaoyuzhouAudio = XiaoyuzhouAudioResolver { id ->
        (context.applicationContext as cc.feedtune.android.FeedTuneApplication).accounts.resolveAudio(id)
    }
    private val upstream = DefaultDataSource.Factory(context, ResolvingDataSource.Factory(BilibiliAudioDataSource.Factory(
        OkHttpDataSource.Factory(http).setUserAgent("FeedTune-Android/1"), bilibiliAudio), xiaoyuzhouAudio))
    private val streamEvictor = StreamingCacheEvictor(1024L * 1024 * 1024)
    private val streamCache = SimpleCache(File(context.cacheDir, "stream_audio"), streamEvictor, database)
    private val streamingFactory = CacheDataSource.Factory().setCache(streamCache)
        .setUpstreamDataSourceFactory(upstream).setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    // Separate HTTP calls can be cancelled without interrupting audible playback/downloads.
    private val preheatHttp = http.newBuilder().dispatcher(okhttp3.Dispatcher())
        .callTimeout(8, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build()
    private val preheatFactory = CacheDataSource.Factory().setCache(streamCache)
        .setUpstreamDataSourceFactory(DefaultDataSource.Factory(context, ResolvingDataSource.Factory(BilibiliAudioDataSource.Factory(
            OkHttpDataSource.Factory(preheatHttp).setUserAgent("FeedTune-Android/1"), bilibiliAudio), xiaoyuzhouAudio)))
        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    val analysisDataSourceFactory = CacheDataSource.Factory().setCache(streamCache).setUpstreamDataSourceFactory(null)
    val playbackDataSourceFactory = CacheDataSource.Factory().setCache(cache)
        .setUpstreamDataSourceFactory(streamingFactory).setCacheWriteDataSinkFactory(null)
        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    val manager = DownloadManager(context, database, cache, upstream, Executors.newFixedThreadPool(2))
    private val exporting = mutableSetOf<String>()
    private val cancelled = mutableSetOf<String>()
    private val controlVersions = mutableMapOf<String, Long>()
    private val policyReady = CompletableDeferred<Unit>()
    private val offlineLocks = ConcurrentHashMap<String, Mutex>()
    private var playbackPrefetchJob: Job? = null
    private var playbackPrefetchKey: String? = null
    private var playbackDemand = false
    private var prefetchGeneration = 0L
    @Volatile private var lastPrefetchAttemptedIds = emptySet<String>()
    @Volatile private var lastPrefetchCompletedIds = emptySet<String>()

    init {
        manager.maxParallelDownloads = 2
        // Fail closed until persisted settings arrive; applies to both manual and automatic jobs.
        manager.requirements = Requirements(Requirements.NETWORK_UNMETERED or Requirements.DEVICE_STORAGE_NOT_LOW)
        manager.pauseDownloads()
        scope.launch {
            val preferences = AutomationSettingsStore.get(context)
            cancelled.addAll(preferences.cancelledDownloads())
            cancelled.forEach(manager::removeDownload)
            policyReady.complete(Unit)
            preferences.changes.collect { settings ->
                manager.requirements = Requirements((if (settings.downloadsUnmeteredOnly)
                    Requirements.NETWORK_UNMETERED else Requirements.NETWORK) or Requirements.DEVICE_STORAGE_NOT_LOW)
                if (settings.downloadsPaused) manager.pauseDownloads() else manager.resumeDownloads()
            }
        }
        manager.addListener(object : DownloadManager.Listener {
            override fun onDownloadChanged(manager: DownloadManager, download: Download, finalException: Exception?) {
                if (!policyReady.isCompleted) return
                update(download)
                if (download.state == Download.STATE_COMPLETED) export(download)
            }
            override fun onDownloadRemoved(manager: DownloadManager, download: Download) {
                mutableDownloads.value = mutableDownloads.value - download.request.id
            }
            override fun onInitialized(manager: DownloadManager) {
                scope.launch(Dispatchers.IO) {
                    policyReady.await()
                    manager.downloadIndex.getDownloads().use { cursor ->
                        while (cursor.moveToNext()) {
                            val download = cursor.download
                            withContext(Dispatchers.Main) {
                                update(download)
                                if (download.state == Download.STATE_COMPLETED) export(download)
                            }
                        }
                    }
                }
            }
        })
        scope.launch {
            while (true) {
                delay(1000)
                manager.currentDownloads.forEach(::update)
            }
        }
        scope.launch {
            var previous = emptySet<String>()
            repository.library.collect { library ->
                val existing = library.episodes.map(Episode::id).toSet()
                val removed = previous - existing
                previous = existing
                removed.forEach(::remove)
            }
        }
    }

    override fun download(episode: Episode) {
        if (episode.localPath?.let(::File)?.isFile == true) return
        val uri = android.net.Uri.parse(episode.audioUrl)
        val type = Util.inferContentType(uri)
        if (type != C.CONTENT_TYPE_OTHER) {
            mutableDownloads.value = mutableDownloads.value + (episode.id to DownloadProgress(
                DownloadStatus.FAILED, error = "此版本支持下载 MP3、M4A 等单文件音频；流媒体可在线播放。"))
            return
        }
        val request = DownloadRequest.Builder(episode.id, uri).setCustomCacheKey(episode.id)
            .setData(episode.title.toByteArray(Charsets.UTF_8)).build()
        val version = (controlVersions[episode.id] ?: 0) + 1
        controlVersions[episode.id] = version
        mutableDownloads.value = mutableDownloads.value + (episode.id to DownloadProgress(DownloadStatus.QUEUED))
        scope.launch {
            policyReady.await()
            AutomationSettingsStore.get(context).reviveDownload(episode.id)
            if (controlVersions[episode.id] != version) return@launch
            cancelled.remove(episode.id)
            try {
                DownloadService.sendAddDownload(context, AudioDownloadService::class.java, request, 0, true)
                DownloadService.sendSetStopReason(context, AudioDownloadService::class.java, episode.id, 0, true)
            } catch (_: IllegalStateException) {
                // Background foreground-service restrictions must not discard the requested job.
                manager.addDownload(request)
                DownloadRecoveryWorker.schedule(context)
            }
        }
    }

    /** Idempotently persist an automatic request before acknowledging the refresh outbox. */
    internal suspend fun enqueueAutomatic(episode: Episode) {
        if (!cc.feedtune.android.automation.AutomationPolicy.downloadable(episode)) return
        awaitInitialized()
        val existing = withContext(Dispatchers.IO) { manager.downloadIndex.getDownload(episode.id) }
        // Preserve explicit user pauses, failures and cancellation/removal already in progress.
        if (existing != null) return
        val accepted = withContext(Dispatchers.Main.immediate) {
            if (episode.id in cancelled) return@withContext false
            val uri = Uri.parse(episode.audioUrl)
            if (Util.inferContentType(uri) != C.CONTENT_TYPE_OTHER) return@withContext false
            val request = DownloadRequest.Builder(episode.id, uri).setCustomCacheKey(episode.id)
                .setData(episode.title.toByteArray(Charsets.UTF_8)).build()
            cancelled.remove(episode.id)
            manager.addDownload(request)
            true
        }
        if (!accepted) return
        withTimeout(15_000) {
            while (withContext(Dispatchers.IO) { manager.downloadIndex.getDownload(episode.id) } == null) {
                if (withContext(Dispatchers.Main.immediate) { episode.id in cancelled }) return@withTimeout
                delay(100)
            }
        }
    }

    internal suspend fun awaitInitialized() = withTimeout(30_000) {
        policyReady.await()
        while (!withContext(Dispatchers.Main.immediate) { manager.isInitialized }) delay(100)
    }

    fun downloadBatch(episodes: Collection<Episode>) {
        episodes.distinctBy(Episode::id).forEach { episode ->
            val state = downloads.value[episode.id]?.status
            if (state != DownloadStatus.COMPLETED && state != DownloadStatus.DOWNLOADING && state != DownloadStatus.QUEUED)
                download(episode)
        }
    }

    fun pauseAll() {
        manager.pauseDownloads()
        scope.launch { AutomationSettingsStore.get(context).update { it.copy(downloadsPaused = true) } }
    }

    fun retryAll(episodes: Collection<Episode>) {
        scope.launch {
            AutomationSettingsStore.get(context).update { it.copy(downloadsPaused = false) }
            DownloadRecoveryWorker.schedule(context)
        }
        val retryIds = downloads.value.filterValues { it.status == DownloadStatus.FAILED }.keys
        downloadBatch(episodes.filter { it.id in retryIds })
    }

    /** Cancel unfinished jobs only; completed offline audio is removed through the existing UI. */
    fun cancelPending() {
        downloads.value.filterValues { it.status != DownloadStatus.COMPLETED }.keys.forEach(::remove)
        scope.launch { AutomationSettingsStore.get(context).cancelDownloads(emptySet(), includePending = true).forEach(::remove) }
    }

    fun resumeAll() {
        scope.launch {
            AutomationSettingsStore.get(context).update { it.copy(downloadsPaused = false) }
            DownloadRecoveryWorker.schedule(context)
        }
    }

    /** Resolve provider URLs and warm the first bytes before the play tap. */
    fun prefetchPlayback(episodes: List<Episode>) {
        val network = context.getSystemService(android.net.ConnectivityManager::class.java)
        val power = context.getSystemService(android.os.PowerManager::class.java)
        if (playbackDemand || network.isActiveNetworkMetered || power.isPowerSaveMode) return
        val candidates = episodes.asSequence()
            .filter(::isPlaybackPreheatCandidate)
            .filterNot { streamCache.isCached(it.id, 0, PLAYBACK_PREFETCH_BYTES) }
            .distinctBy(Episode::id)
            .take(2)
            .toList()
        if (candidates.isEmpty()) return
        val key = candidates.joinToString("|") { it.id }
        if (playbackPrefetchKey == key && playbackPrefetchJob?.isActive == true) return

        cancelPlaybackPrefetch()
        val generation = prefetchGeneration
        lastPrefetchAttemptedIds = candidates.mapTo(linkedSetOf(), Episode::id)
        lastPrefetchCompletedIds = emptySet()
        playbackPrefetchKey = key
        playbackPrefetchJob = scope.launch(Dispatchers.IO) {
            try {
                for (episode in candidates) {
                    ensureActive()
                    try {
                        val bytes = prefetchPlaybackPrefix(episode)
                        Log.i("FeedTunePreheat", "host=${Uri.parse(episode.audioUrl).host} bytes=$bytes cached=${streamCache.getCachedLength(episode.id, 0, PLAYBACK_PREFETCH_BYTES)}")
                    }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) {
                        Log.w("FeedTunePreheat", "host=${Uri.parse(episode.audioUrl).host} failed=${failure.javaClass.simpleName}:${failure.message}")
                    }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (prefetchGeneration == generation) {
                        lastPrefetchCompletedIds = candidates.mapTo(linkedSetOf(), Episode::id)
                        playbackPrefetchKey = null
                        playbackPrefetchJob = null
                    }
                }
            }
        }
    }

    fun setPlaybackDemand(active: Boolean) {
        playbackDemand = active
        if (active) cancelPlaybackPrefetch()
    }

    private fun cancelPlaybackPrefetch() {
        prefetchGeneration++
        playbackPrefetchJob?.cancel()
        preheatHttp.dispatcher.cancelAll()
        playbackPrefetchKey = null
        playbackPrefetchJob = null
    }

    internal suspend fun awaitPlaybackPrefetch() {
        withContext(Dispatchers.Main.immediate) { playbackPrefetchJob }?.join()
    }

    internal fun hasPlaybackPrefix(episodeId: String): Boolean = streamCache.getCachedLength(episodeId, 0, PLAYBACK_PREFETCH_BYTES) > 0
    internal fun playbackPrefixBytes(episodeId: String): Long = streamCache.getCachedLength(episodeId, 0, PLAYBACK_PREFETCH_BYTES)
    internal fun hasAttemptedPlaybackPreheat(episodeId: String): Boolean = episodeId in lastPrefetchAttemptedIds
    internal fun hasCompletedPlaybackPreheat(episodeId: String): Boolean = episodeId in lastPrefetchCompletedIds

    private suspend fun prefetchPlaybackPrefix(episode: Episode): Long = withContext(Dispatchers.IO) {
        // Share URL resolution with play, then check cancellation before opening any CDN request.
        bilibiliAudio.resolveAudioCandidates(episode.audioUrl)
        currentCoroutineContext().ensureActive()
        val source = preheatFactory.createDataSource()
        try {
            val spec = DataSpec.Builder()
                .setUri(Uri.parse(episode.audioUrl))
                .setKey(episode.id)
                .setPosition(0)
                .setLength(PLAYBACK_PREFETCH_BYTES)
                .setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
                .build()
            val available = source.open(spec)
            val target = if (available == C.LENGTH_UNSET.toLong()) PLAYBACK_PREFETCH_BYTES
            else minOf(available, PLAYBACK_PREFETCH_BYTES)
            val buffer = ByteArray(32 * 1024)
            var received = 0L
            while (received < target) {
                currentCoroutineContext().ensureActive()
                val count = source.read(buffer, 0, minOf(buffer.size.toLong(), target - received).toInt())
                if (count == C.RESULT_END_OF_INPUT) break
                received += count
            }
            received
        } finally {
            source.close()
        }
    }

    private fun isPlaybackPreheatCandidate(episode: Episode): Boolean {
        if (episode.localPath?.let(::File)?.run { isFile && length() > 0 } == true) return false
        val uri = runCatching { Uri.parse(episode.audioUrl) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        return host == "www.bilibili.com" || host == "bilibili.com" || host.endsWith(".bilibili.com") ||
            host == "dts-api.xiaoyuzhoufm.com" || host == "media.xyzcdn.net"
    }

    override fun pause(episodeId: String) {
        manager.setStopReason(episodeId, 1)
    }

    override fun remove(episodeId: String) {
        cancelled.add(episodeId)
        val version = (controlVersions[episodeId] ?: 0) + 1
        controlVersions[episodeId] = version
        mutableDownloads.value = mutableDownloads.value - episodeId
        scope.launch {
            // Persist cancellation before removing the durable Media3 request; a reboot must not
            // revive it from an unacknowledged refresh outbox.
            AutomationSettingsStore.get(context).cancelDownloads(setOf(episodeId))
            offlineLock(episodeId).withLock {
                if (controlVersions[episodeId] != version) return@withLock
                manager.removeDownload(episodeId)
                withContext(Dispatchers.IO) { File(offlineDirectory, safeFilename(episodeId)).delete() }
                repository.setDownloadedFile(episodeId, null)
            }
        }
    }

    private fun update(download: Download) {
        val id = download.request.id
        if (id in cancelled) return
        // Completion is published only after a real offline file has been materialized.
        val status = when (download.state) {
            Download.STATE_COMPLETED -> if (File(offlineDirectory, safeFilename(id)).isFile) DownloadStatus.COMPLETED else DownloadStatus.DOWNLOADING
            Download.STATE_STOPPED -> DownloadStatus.PAUSED
            Download.STATE_FAILED -> DownloadStatus.FAILED
            Download.STATE_DOWNLOADING -> if (manager.downloadsPaused) DownloadStatus.PAUSED else DownloadStatus.DOWNLOADING
            else -> if (manager.downloadsPaused) DownloadStatus.PAUSED else DownloadStatus.QUEUED
        }
        mutableDownloads.value = mutableDownloads.value + (id to DownloadProgress(status,
            download.bytesDownloaded, download.contentLength,
            if (download.state == Download.STATE_FAILED) "下载失败，请检查网络后重试。" else null))
    }

    private fun export(download: Download) {
        val id = download.request.id
        if (id in cancelled) return
        if (!exporting.add(id)) return
        val version = controlVersions[id]
        scope.launch {
            try {
              offlineLock(id).withLock {
                val file = withContext(Dispatchers.IO) {
                    offlineDirectory.mkdirs()
                    val destination = File(offlineDirectory, safeFilename(id))
                    if (!destination.isFile || destination.length() != download.contentLength && download.contentLength > 0) {
                        val temporary = File(offlineDirectory, safeFilename(id) + ".part")
                        val source = CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(null).createDataSource()
                        try {
                            source.open(androidx.media3.datasource.DataSpec.Builder()
                                .setUri(download.request.uri).setKey(download.request.customCacheKey ?: id).build())
                            temporary.outputStream().use { output ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    val count = source.read(buffer, 0, buffer.size)
                                    if (count == C.RESULT_END_OF_INPUT) break
                                    output.write(buffer, 0, count)
                                }
                            }
                            check(temporary.length() > 0) { "空音频文件" }
                            check(download.contentLength <= 0 || temporary.length() == download.contentLength) { "离线音频不完整" }
                            check(temporary.renameTo(destination)) { "无法保存离线文件" }
                        } finally { source.close(); temporary.delete() }
                    }
                    destination
                }
                if (id in cancelled || controlVersions[id] != version) {
                    withContext(Dispatchers.IO) { file.delete() }
                    return@launch
                }
                repository.setDownloadedFile(id, file.absolutePath)
                if (id in cancelled || controlVersions[id] != version) {
                    withContext(Dispatchers.IO) { file.delete() }
                    repository.setDownloadedFile(id, null)
                    return@launch
                }
                // The durable file is canonical; remove the duplicate transfer cache.
                withContext(Dispatchers.IO) { cache.removeResource(download.request.customCacheKey ?: id) }
                mutableDownloads.value = mutableDownloads.value + (id to DownloadProgress(DownloadStatus.COMPLETED, file.length(), file.length()))
              }
            } catch (_: Exception) {
                if (id !in cancelled && controlVersions[id] == version) mutableDownloads.value = mutableDownloads.value + (id to DownloadProgress(DownloadStatus.FAILED,
                    error = "离线文件保存失败，请检查可用空间后重试。"))
            } finally {
                exporting.remove(id)
                // A fast cancel/retry may complete while the previous file export was unwinding.
                if (id !in cancelled && controlVersions[id] != version) {
                    val latest = withContext(Dispatchers.IO) { manager.downloadIndex.getDownload(id) }
                    if (latest?.state == Download.STATE_COMPLETED) export(latest)
                }
            }
        }
    }

    suspend fun setStreamingLimit(megabytes: Int) = withContext(Dispatchers.IO) {
        streamEvictor.setLimit(streamCache, megabytes.toLong().coerceIn(512, 51200) * 1024 * 1024)
    }
    suspend fun streamingBytes(): Long = withContext(Dispatchers.IO) { streamCache.cacheSpace }
    suspend fun downloadBytes(): Long = withContext(Dispatchers.IO) { offlineDirectory.listFiles()?.sumOf { it.length() } ?: 0 }
    suspend fun clearStreamingCache() = withContext(Dispatchers.IO) {
        streamCache.keys.toList().forEach(streamCache::removeResource)
        File(context.cacheDir, "audio_analysis").listFiles()?.filter { it.extension == "analysis" }?.forEach { it.delete() }
        Unit
    }

    private fun safeFilename(id: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(id.toByteArray()).joinToString("") { "%02x".format(it) } + ".audio"

    private fun offlineLock(id: String): Mutex = offlineLocks.getOrPut(id) { Mutex() }

    private companion object {
        const val PLAYBACK_PREFETCH_BYTES = 128L * 1024L
    }
}
