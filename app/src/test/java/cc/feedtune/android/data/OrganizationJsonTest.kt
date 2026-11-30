package cc.feedtune.android.data

import cc.feedtune.android.core.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class OrganizationJsonTest {
    @Test fun encodesExistingSwiftFieldNamesAndAppleReferenceDateWithoutUnixConversion() {
        val wire = OrganizationJson.encode(OrganizationSnapshot(tags = listOf(OrganizationTag(
            id = "12345678-1234-1234-1234-123456789ABC", name = "书籍", modeRaw = "audiobook", itemIDs = setOf("feed:source"), isPinned = true,
            modifiedAt = 816_000_000.125,
        )), smartLists = listOf(OrganizationSmartList(id = "ABCDEFAB-1234-1234-1234-123456789ABC", name = "规则", modeRaw = "podcast"))))
        val root = JSONObject(wire)
        val tag = root.getJSONArray("tags").getJSONObject(0)
        assertEquals(816_000_000.125, tag.getDouble("modifiedAt"), 0.0)
        assertFalse(tag.has("deletedAt"))
        assertEquals("feed:source", tag.getJSONArray("itemIDs").getString(0))
        val rules = root.getJSONArray("smartLists").getJSONObject(0).getJSONObject("rules")
        assertEquals("any", rules.getString("playback"))
        assertFalse(rules.has("maxDurationSeconds"))
        assertEquals(OrganizationJson.decode(wire), OrganizationJson.decode(OrganizationJson.encode(OrganizationJson.decode(wire))))
    }

    @Test fun unknownFutureModeAndStaleAssociationsAreKeptForExportButNotShownInCurrentModes() {
        val snapshot = OrganizationSnapshot(tags = listOf(OrganizationTag(
            id = "12345678-1234-1234-1234-123456789ABC", name = "未来", modeRaw = "future-mode", itemIDs = setOf("future:item", "feed:stale"), modifiedAt = -10.0,
        )))
        val decoded = OrganizationJson.decode(OrganizationJson.encode(snapshot))
        assertEquals(snapshot, decoded)
        PlaybackMode.entries.forEach { assertTrue(decoded.tags(it).isEmpty()) }
    }

    @Test fun prefixAwareIdentityRemapDoesNotRewriteGuidOrOtherModes() {
        val tag = OrganizationTag(id = "12345678-1234-1234-1234-123456789ABC", name = "混合", modeRaw = "podcast",
            itemIDs = setOf("feed:a", "episode:a", "feed:stale", "a"))
        val remapped = OrganizationJson.remap(OrganizationSnapshot(tags = listOf(tag)), mapOf("a" to "feed-new"), mapOf("a" to "episode-new"))
        assertEquals(setOf("feed:feed-new", "episode:episode-new", "feed:stale", "a"), remapped.tags.single().itemIDs)
    }
}
