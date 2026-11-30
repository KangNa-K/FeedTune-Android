# M1 organization integration contract

Files owned by organization work: core/Organization.kt, data/OrganizationDatabase.kt, data/RoomOrganizationRepository.kt, ui/OrganizationScreen.kt, ui/LibraryScreens.kt, organization tests. Do not edit iOS.

Owning main task must register `OrganizationTagEntity::class, OrganizationSmartListEntity::class` in LibraryDatabase v4, add `abstract fun organizationDao(): OrganizationDao`, and invoke `migrateOrganization(db)` inside MIGRATION_3_4. That helper owns exact CREATE statements in OrganizationDatabase.kt; no content foreign keys intentionally preserve orphan associations and tombstones.

RoomLibraryRepository, after its scope initialization, exposes:
```kotlin
val organization: cc.feedtune.android.core.OrganizationActions = RoomOrganizationRepository(database, scope, now)
```
UI obtains this property from the existing LocalContentRepository instance when it is RoomLibraryRepository. Fake repositories can omit organization; the entry is only displayed when supported.

Backup entry points: `organization.exportJson(): String`, `organization.restoreJson(json, feedAliases, episodeAliases)` (suspend). Alias maps are original raw feed/episode IDs → current raw IDs, with no prefix; tags preserve `feed:` / `episode:` in itemIDs and sourceFeedIDs remain raw. `OrganizationJson.decode/encode/remap` are public preflight helpers. Decode before starting a wider backup transaction; restore itself is atomic and local-first for both live UUIDs and tombstones. Existing records win as a whole, irrespective of incoming timestamp. New records retain timestamps, tombstones, modeRaw, stale IDs and rules. Export uses exact iOS organization v1 wire names and seconds since 2001-01-01. For reverse aliasing export, call OrganizationJson.remap on the decoded exported snapshot.

`applyTags(mode, itemIDs, changes)` validates every object/tag and commits atomically; UI stages mixed memberships and only sends explicitly changed tags. If a record disappears during selection, the whole operation fails without partial changes, and the draft can retry.

No Gradle invocation is performed by this work to avoid contention. Main runs integrated compilation and tests after registration.

## Handoff status

LibraryScreens.kt ownership released to main after de-duplicating snapshot imported playlists against features.playlists IDs. Organization entry is reachable from both library and home; pinned tags open their result directly via collection routes `organization` and `organization:tag:<UUID>`. No sidebar changes required.

Business verification performed without Gradle: production Organization.kt + OrganizationJson object (extracted unchanged to an external harness) and the repository's OrganizationQueryTest/OrganizationJsonTest cases ran with the project Kotlin 2.4.10 compiler and JUnit 4.13.2: **18 passed**. JSON test runner annotations alone were omitted in that external JVM harness, using the real org.json JVM implementation. Seven Room repository tests in OrganizationRepositoryTest cover atomic batch/mode validation, no-op edits, deletion/tombstones, local-first reimport, invalid input rollback, sub-millisecond date precision/clock rollback, and external DAO observation. Main owns their integrated execution; this work did not run Gradle or claim device/UI acceptance.

Main integration build-2 log showed compilation succeeded with the organization UI (after main supplied OrganizationCheckRow). Subsequent small UI refinements retained that helper, fixed menu dismissal, prune deleted selections, and clear completed batch selection. Final integrated build remains main's responsibility.
