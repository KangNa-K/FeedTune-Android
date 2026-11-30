#!/usr/bin/env python3
"""Compile a read-only harness from CURRENT iOS sources and validate a generated directory.
Usage: python3 verify_ios_contract.py /path/to/RSSMusic /path/to/FeedTune.feedtunebackup [...]
This verifies the actual Codable/archive/statistics/organization contract, not SwiftData restore.
No Gradle, no edits to iOS, no real libraries/accounts. Requires macOS and Xcode Swift.
"""
from pathlib import Path
import subprocess
import sys
import tempfile


def main():
    if len(sys.argv) < 3:
        raise SystemExit(__doc__)
    app = Path(sys.argv[1]).resolve() / "FeedTune/App"
    packages = [Path(value).resolve() for value in sys.argv[2:]]
    for package in packages:
        if not (package / "manifest.json").is_file():
            raise SystemExit(f"Missing manifest.json: {package}")
    # Use exact production Codable declarations; omit only the unrelated SwiftData outbox.
    sync = (app / "LibrarySyncModels.swift").read_text().replace("import SwiftData\n", "")
    sync = sync[:sync.index("/// Retained only so existing local SwiftData schemas")]
    harness = r'''
import Foundation

@main struct BackupContractHarness {
    static func main() throws {
        guard CommandLine.arguments.count == 2 else { throw NSError(domain: "Usage", code: 1) }
        let root = URL(fileURLWithPath: CommandLine.arguments[1], isDirectory: true)
        let manifest = try LibraryBackupArchive.decodeManifest(Data(contentsOf: root.appendingPathComponent("manifest.json")))
        let snapshot = try JSONDecoder().decode(SyncSnapshot.self, from: manifest.snapshotData)
        for entry in manifest.files {
            let file = try LibraryBackupArchive.existingFileURL(for: entry.path, in: root)
            try LibraryBackupArchive.verify(Data(contentsOf: file), against: entry)
        }
        let statisticsData = try LibraryBackupArchive.listeningStatisticsData(in: root, manifest: manifest)
        let records = try statisticsData.map { try LibraryBackupArchive.decodeListeningStatistics($0) } ?? []
        let feedIDs = Set(snapshot.feeds.map(\.id))
        let episodeIDs = Set(snapshot.episodes.map(\.id))
        let playlistIDs = Set(snapshot.playlists.map(\.id))
        let activeFeedIDs = Set(snapshot.feeds.filter { $0.deletedAt == nil }.map(\.id))
        let activeEpisodeIDs = Set(snapshot.episodes.filter { $0.deletedAt == nil }.map(\.id))
        let activePlaylistIDs = Set(snapshot.playlists.filter { $0.deletedAt == nil }.map(\.id))
        let activeEntriesAreLinked = snapshot.playlistEntries.filter { $0.deletedAt == nil }.allSatisfy { entry in
            guard activePlaylistIDs.contains(entry.playlistID) else { return false }
            switch entry.memberKind {
            case "feed": return entry.feedID.map(activeFeedIDs.contains) == true
            case "episode": return entry.episodeID.map(activeEpisodeIDs.contains) == true
            default: return false
            }
        }
        guard feedIDs.count == snapshot.feeds.count, episodeIDs.count == snapshot.episodes.count,
              playlistIDs.count == snapshot.playlists.count,
              snapshot.episodes.filter({ $0.deletedAt == nil }).allSatisfy({ activeFeedIDs.contains($0.feedID) }),
              activeEntriesAreLinked else { throw LibraryBackupArchiveError.invalidSnapshot }
        if let organization = manifest.organizationData {
            try LibraryOrganizationStore.validate(JSONDecoder().decode(LibraryOrganizationSnapshot.self, from: organization))
        }
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .iso8601
        let reencoded = try LibraryBackupArchive.encodeManifest(manifest)
        _ = try decoder.decode(LibraryBackupManifest.self, from: reencoded)
        print("iOS contract passed: \(snapshot.feeds.count) feeds, \(snapshot.episodes.count) episodes, \(snapshot.playlists.count) lists, \(snapshot.playlistEntries.count) list entries, \(records.count) statistics, \(manifest.files.count) verified resources")
    }
}
'''
    with tempfile.TemporaryDirectory(prefix="feedtune-ios-contract-") as directory:
        stage = Path(directory)
        (stage / "SyncDTOs.swift").write_text(sync)
        (stage / "Harness.swift").write_text(harness)
        executable = stage / "verify"
        subprocess.run(["xcrun", "swiftc", "-parse-as-library", "-o", str(executable),
                        str(stage / "SyncDTOs.swift"), str(stage / "Harness.swift"),
                        str(app / "LibraryBackupArchive.swift"), str(app / "LibraryOrganization.swift"),
                        str(app / "ListeningStatistics.swift"), str(app / "ListeningStatisticsStore.swift")], check=True)
        for package in packages:
            subprocess.run([str(executable), str(package)], check=True)


if __name__ == "__main__":
    main()
