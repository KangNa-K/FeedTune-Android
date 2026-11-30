package cc.feedtune.android

import android.app.Application
import cc.feedtune.android.data.RoomLibraryRepository
import cc.feedtune.android.downloads.DownloadCoordinator
import cc.feedtune.android.playback.PlaybackConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class FeedTuneApplication : Application(), coil.ImageLoaderFactory {
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val settings by lazy { cc.feedtune.android.settings.SettingsRepository(this) }
    val diagnostics by lazy { cc.feedtune.android.settings.DiagnosticsStore(this, settings) }
    internal val accounts by lazy { cc.feedtune.android.accounts.PlatformAccountStore(
        cc.feedtune.android.accounts.KeystoreAccountStorage(this), applicationScope) }
    val repository by lazy { RoomLibraryRepository(this, accounts::bilibiliCookie).also { it.configurePlatformAccounts(accounts) } }
    val downloads by lazy { DownloadCoordinator(this, repository) }
    val playback by lazy { PlaybackConnection(this, repository) }
    val transfers by lazy { cc.feedtune.android.transfer.LibraryTransferCoordinator(this, repository, applicationScope) }
    val updates by lazy { cc.feedtune.android.updates.UpdateController(this, applicationScope) }
    override fun newImageLoader(): coil.ImageLoader = coil.ImageLoader.Builder(this)
        .diskCache { coil.disk.DiskCache.Builder().directory(java.io.File(cacheDir, "cover_images")).maxSizeBytes(64L * 1024 * 1024).build() }
        .build()
    override fun onCreate() {
        super.onCreate()
        cc.feedtune.android.automation.LibraryAutomation.initialize(this)
        applicationScope.launch { repository.repairChannelMetadata() }
        applicationScope.launch {
            settings.settings.collect { downloads.setStreamingLimit(it.cacheLimitMb) }
        }
        applicationScope.launch {
            var previous = ""
            playback.state.collect { state ->
                val event = "${state.episodeId}:${state.isPlaying}:${state.error != null}:${state.transitionStatus}"
                if (event != previous) {
                    diagnostics.event("playback", "playing=${state.isPlaying} error=${state.error != null} ${state.transitionStatus}")
                    previous = event
                }
            }
        }
    }
}
