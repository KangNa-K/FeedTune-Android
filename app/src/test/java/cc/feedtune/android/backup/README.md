# iOS backup decoder / package reader integration

Public Kotlin APIs (all in `cc.feedtune.android.backup`):

```kotlin
object IosBackupDecoder {
    fun decode(manifestBytes: ByteArray): DecodedBackup
}

object BackupPackageReader {
    fun prepareZip(input: InputStream, destination: File): PreparedBackup
    fun validateDirectory(directory: File): PreparedBackup
    fun ensureNotInterrupted(): Unit
}

class BackupFormatException(message: String) : IOException(message)
```

- No changes to `BackupModels.kt` or core models; constructors use named arguments and defaults for parallel model additions.
- Caller opens/closes `InputStream`. `prepareZip` leaves it open. Its destination must be an empty ordinary directory, or a new directory whose parent already exists. Ancestors must not be symlinks; use a canonical caller-owned staging path.
- `prepareZip` streams to `destination/input.zip`, validates ZIP headers, then extracts into `destination/package`. Both remain in staging. The ZIP input is also bounded (2 GiB + 64 MiB).
- `validateDirectory` accepts the package itself or a directory with exactly one top-level package folder. The wrapper name is arbitrary; repeated wrappers are rejected. No SAF access occurs here.
- Always resolve resource paths against **`PreparedBackup.root`**, which may be `destination/package/<wrapper>`. Do not use `destination` as the resource root.
- Every file must be `manifest.json` or declared in `files`; undeclared files, including `.DS_Store` / `__MACOSX` sidecars, fail. Empty directories are allowed but counted. All directory entries (files plus directories) are bounded to 10,000, a conservative file-count limit. Manifest is bounded to 16 MiB. Actual total uncompressed file bytes, including manifest, are bounded to 2 GiB.
- All declared resources are checked for exact byte count and SHA-256, including resources whose contents are not imported. ZIP CRC, central/local names, sizes, descriptors, parent conflicts and Unix file types are checked. ZIP64, split, encrypted, self-extracting, unsupported compression and ZIPs with unindexed local data are rejected.
- No recursive cleanup or library mutation occurs, including on failure. Caller waits for `runInterruptible(Dispatchers.IO)` to unwind before deleting staging. Copy, header, extraction, directory and hash loops check the interrupt flag, retain the flag and throw `InterruptedIOException`; decoder JSON traversal also checks cancellation.
- Invalid format/content throws `BackupFormatException` with sanitized messages. Filesystem and ZIP I/O may throw other `IOException`s. No network access or logging occurs.

Decoder behavior:

- Archive versions 1–3 and snapshot version 1. Base64 `snapshotData` is decoded independently. Outer `createdAt` / `episodeDetails.downloadedAt` use ISO 8601. Snapshot `SyncDate` strings accept fractional seconds and offsets; defensive numeric compatibility uses Swift's 2001 epoch, never Unix seconds. Default-encoded `organizationData` dates are not imported.
- RSS request selection: first valid HTTP URL in `feed_url`, `resolved_source_url`, `original_source_url`, `source_url`. iOS exports `source_url` as the stable ID in current code; `feed_url` is the refreshable URL. Request query is retained; IDs use `FeedIdentity`.
- Non-RSS `source_kind` retains the old feed ID and HTTP source (including platform fragment routes) plus entries, with explicit limitations in warnings. No HTTP source means an empty `sourceUrl` plus a warning; the entry is retained.
- Episode IDs are `FeedIdentity.episodeId(newFeedId, identity.trim())`. Old IDs and explicit feed aliases map playlist membership; declared row IDs outrank aliases. No matching on bare GUID/title and no fallback across member kinds. Ambiguous associations and tombstones are skipped. Nothing deletes the Android library.
- `favorite = is_favorite || is_saved`, playback seconds become milliseconds, `played_at` becomes the model's played boolean. Original played timestamps cannot be represented and the warning says so.
- Feed title/description customizations are applied. Artwork paths are `resources/PlaylistArtwork/<artworkFilename>`; download paths are `resources/Downloads/<downloadedRelativePath>`. Only safe, manifest-declared relative paths enter `feedArtwork` / `episodeDownloads`. `Episode.localPath` remains null until the importer copies the resource.
- Playlists and members retain manual order and mode; ties use creation/added time and then ID. The returned lists carry their ordering; no core fields were added.
- Warnings explicitly exclude lyrics, local transcripts, tags, smart lists, statistics, preferences/settings, playlist artwork/icon/visibility, and the original played timestamp. This is a partial migration.

Tests are entirely synthetic and use `.example.invalid` hosts or public platform route examples without credentials. No real backup data is accessed.

- `cc.feedtune.android.backup.IosBackupDecoderTest`: version compatibility, Base64/strict JSON, scoped IDs and aliases, memberships/order/modes, missing/ambiguous/conflicting relations, tombstones, dates, saved/favorite, customizations, platform preservation, unsafe paths and unsupported-data warnings.
- `cc.feedtune.android.backup.BackupPackageReaderTest`: package root/wrapper variants, ZIP headers/paths/types/duplicates, symlink ancestors/files/directories, manifest/resource limits, hash and size failures, ignored-resource verification, unknown version/truncation, undeclared files, cancellation and stream/staging ownership.
- Both test classes use the existing Robolectric runner at SDK 28 and `Config.NONE`; no dependencies or Gradle changes are needed. `SyntheticIosBackup.kt` creates fixtures in memory / JUnit temporary directories. Internal `BackupReadLimits` permits small streaming-limit tests; an additional test exercises the real 10,000-entry limit and a sparse file exercises the 2 GiB bound.

Execution status: tests authored and source reviewed; **not run in this task**, as requested. The owning coordinator task runs the unified Android build/tests. No iOS builds or writes were performed.
