package cc.feedtune.android.backup

import cc.feedtune.android.core.LibrarySnapshot
import cc.feedtune.android.core.LocalFeatures
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class BackupSourceRoundTripTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun shortAndMobilePlatformSourcesSurviveBackupAndStayOutOfRssOpml() {
        mapOf(
            "https://163cn.tv/bmdrwWkJ" to "netease",
            "https://m.music.163.com/m/playlist?id=13964403714" to "netease",
            "https://bili2233.cn/example" to "bilibili",
        ).entries.forEachIndexed { index, (source, kind) ->
            val content = imported(SyntheticIosBackup.feed())
            val root = export("short-source-$index", content, source)
            assertEquals(kind, row(root).getString("source_kind"))
            assertEquals(source, BackupPackageReader.validateDirectory(root).content.feeds.single().sourceUrl)
            val output = ByteArrayOutputStream()
            BackupExporter.writeOpml(BackupExportSnapshot(LibrarySnapshot(feeds = content.feeds.map {
                it.copy(sourceUrl = source)
            }), LocalFeatures()), output)
            assertFalse(output.toString("UTF-8").contains(source))
        }
    }

    private fun imported(row: JSONObject): DecodedBackup = IosBackupDecoder.decode(SyntheticIosBackup.bytes(
        SyntheticIosBackup.manifest(version = 1, resources = emptyMap(),
            snapshot = SyntheticIosBackup.snapshot(feeds = listOf(row), episodes = emptyList()))))

    private fun export(name: String, content: DecodedBackup, source: String = content.feeds.single().sourceUrl): File {
        val root = File(temporary.root.canonicalFile, "$name.feedtunebackup")
        BackupExporter.writeDirectory(BackupExportSnapshot(
            LibrarySnapshot(feeds = content.feeds.map { it.copy(sourceUrl = source, customTitle = "Edited title") }),
            LocalFeatures()), root)
        return root
    }

    private fun row(root: File): JSONObject {
        val manifest = JSONObject(File(root, "manifest.json").readText())
        return JSONObject(String(Base64.getDecoder().decode(manifest.getString("snapshotData"))))
            .getJSONArray("feeds").getJSONObject(0)
    }

    @Test fun titleOnlyEditsPreserveOriginalResolvedAndUnknownIosMetadata() {
        for (kind in listOf("rss", "netease", "future-platform")) {
            val original = if (kind == "rss") "https://publisher.example.invalid/show"
                else "https://music.163.com/#/playlist?id=123"
            val incoming = SyntheticIosBackup.feed().put("source_kind", kind)
                .put("original_source_url", original)
                .put("resolved_source_url", "https://resolved.example.invalid/rss?token=old")
                .put("source_url", "stable-sync-source")
                .put("future_source_metadata", JSONObject().put("revision", 7))
            val content = imported(incoming)
            val root = export("untouched-$kind", content)
            val outgoing = row(root)
            for (key in listOf("id", "source_url", "source_kind", "original_source_url", "resolved_source_url"))
                assertEquals(key, incoming.getString(key), outgoing.getString(key))
            assertEquals(7, outgoing.getJSONObject("future_source_metadata").getInt("revision"))
            assertEquals(content.feeds.single().sourceUrl, BackupPackageReader.validateDirectory(root).content.feeds.single().sourceUrl)
            assertEquals(original, JSONObject(content.feeds.single().compatibilityJson!!).getString("original_source_url"))
        }
    }

    @Test fun editedPlatformAddressReplacesStaleSourceFieldsAndKeepsPortableIdentity() {
        val incoming = SyntheticIosBackup.feed().put("source_kind", "bilibili")
            .put("original_source_url", "https://space.bilibili.com/111")
            .put("resolved_source_url", "https://old.example.invalid/rss")
            .put("source_url", "stable-sync-source").put("future_source_metadata", "keep")
        val content = imported(incoming)
        val source = "https://music.163.com/#/playlist?id=456"
        val root = export("edited-platform", content, source)
        val outgoing = row(root)
        assertEquals(source, outgoing.getString("feed_url"))
        assertEquals(source, outgoing.getString("original_source_url"))
        assertEquals(source, outgoing.getString("resolved_source_url"))
        assertEquals("netease", outgoing.getString("source_kind"))
        assertEquals("old-feed", outgoing.getString("id"))
        assertEquals("stable-sync-source", outgoing.getString("source_url"))
        assertEquals("keep", outgoing.getString("future_source_metadata"))
        assertEquals(source, BackupPackageReader.validateDirectory(root).content.feeds.single().sourceUrl)
    }

    @Test fun editedPlatformToRssSourceIsRestorableAndIncludedInOpml() {
        val content = imported(SyntheticIosBackup.feed().put("source_kind", "bilibili")
            .put("original_source_url", "https://space.bilibili.com/111"))
        val source = "https://new.example.invalid/rss?access=renewed"
        val root = export("platform-to-rss", content, source)
        assertEquals("rss", row(root).getString("source_kind"))
        assertEquals(source, BackupPackageReader.validateDirectory(root).content.feeds.single().sourceUrl)
        val output = ByteArrayOutputStream()
        BackupExporter.writeOpml(BackupExportSnapshot(LibrarySnapshot(feeds = content.feeds.map {
            it.copy(sourceUrl = source)
        }), LocalFeatures()), output)
        assertTrue(output.toString("UTF-8").contains(source))
    }

    @Test fun rssEditedToNeteaseKeepsItsFragmentAndIsExcludedFromOpml() {
        val content = imported(SyntheticIosBackup.feed())
        val source = "https://music.163.com/#/playlist?id=789"
        val root = export("rss-to-platform", content, source)
        assertEquals("netease", row(root).getString("source_kind"))
        assertEquals(source, BackupPackageReader.validateDirectory(root).content.feeds.single().sourceUrl)
        val output = ByteArrayOutputStream()
        BackupExporter.writeOpml(BackupExportSnapshot(LibrarySnapshot(feeds = content.feeds.map {
            it.copy(sourceUrl = source)
        }), LocalFeatures()), output)
        assertFalse(output.toString("UTF-8").contains("music.163.com"))
    }
}
