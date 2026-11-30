package cc.feedtune.android.core

import kotlinx.coroutines.flow.StateFlow

data class TransferPreview(
    val title: String,
    val feedCount: Int,
    val episodeCount: Int = 0,
    val playlistCount: Int = 0,
    val offlineCount: Int = 0,
    val warnings: List<String> = emptyList(),
    val hasAndroidSettings: Boolean = false,
)

data class TransferState(
    val busy: Boolean = false,
    val message: String = "",
    val preview: TransferPreview? = null,
    val report: String? = null,
    val error: String? = null,
    val exporting: Boolean = false,
)

interface LibraryTransferActions {
    val state: StateFlow<TransferState>
    fun prepareOpml(uri: String, mode: PlaybackMode)
    fun prepareBackup(uri: String, directory: Boolean)
    /** Directory uses a SAF parent tree; ZIP and OPML use a newly created SAF document. */
    fun exportBackup(uri: String, directory: Boolean, includeDownloads: Boolean = false) {}
    fun exportOpml(uri: String) {}
    fun confirmImport()
    fun confirmImport(restoreAndroidSettings: Boolean) { confirmImport() }
    fun dismiss()
    fun cancel()
}
