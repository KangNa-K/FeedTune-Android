package cc.feedtune.android.backup

import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.EpisodeDocument
import cc.feedtune.android.core.ListeningRecord
import cc.feedtune.android.core.LibrarySnapshot
import cc.feedtune.android.core.LocalFeatures
import cc.feedtune.android.core.Feed
import cc.feedtune.android.core.LibraryPlaylist
import java.io.File

data class BackupResource(val path: String, val sha256: String, val byteCount: Long)
data class DecodedBackup(
    val feeds: List<Feed>,
    val episodes: List<Episode>,
    val playlists: List<LibraryPlaylist>,
    /** Episode ID -> resource path relative to the package root. Never iOS absolute paths. */
    val episodeDownloads: Map<String, String> = emptyMap(),
    /** Feed ID -> resource path relative to the package root. */
    val feedArtwork: Map<String, String> = emptyMap(),
    val resources: List<BackupResource> = emptyList(),
    val warnings: List<String> = emptyList(),
    val documents: List<EpisodeDocument> = emptyList(),
    val listening: List<ListeningRecord> = emptyList(),
    /** Original iOS organization IDs; remap through the maps below in the restore transaction. */
    val organizationJson: String? = null,
    val feedIdAliases: Map<String, String> = emptyMap(),
    val episodeIdAliases: Map<String, String> = emptyMap(),
    val playlistArtwork: Map<String, String> = emptyMap(),
    /** Episode ID -> verified local-transcript JSON; keep these assets for byte-preserving export. */
    val episodeTranscripts: Map<String, String> = emptyMap(),
    /** Verified finalized transcript resources, including payloads that cannot be uniquely linked/read. */
    val preservedResourcePaths: List<String> = emptyList(),
    /** Validated original records retain end timestamps and sub-millisecond precision. */
    val listeningJson: String? = null,
    /** JSON object keyed by portable preference namespace; never accounts or running jobs. */
    val androidSettingsJson: String? = null,
    /** Versioned JSON bundle containing skipped feed/episode/list/member tombstones. */
    val deletedRecordsJson: String? = null,
)

/** Must be read under the repository's single read transaction, never from two live StateFlows. */
data class BackupExportSnapshot(
    val library: LibrarySnapshot,
    val features: LocalFeatures,
    val organizationJson: String? = null,
    val listeningJson: String? = null,
    /** Original resource path -> app-owned file; optional for original local transcript preservation. */
    val preservedResources: Map<String, String> = emptyMap(),
    /** JSON object keyed by portable preference namespace. Captured separately from Room. */
    val androidSettingsJson: String? = null,
    /** Versioned JSON bundle containing Android and imported iOS tombstones. */
    val deletedRecordsJson: String? = null,
)

data class PreparedBackup(val root: File, val content: DecodedBackup)
data class BackupRestoreResult(val feedsAdded: Int, val episodesAdded: Int, val playlistsAdded: Int, val skippedFeeds: Int)
