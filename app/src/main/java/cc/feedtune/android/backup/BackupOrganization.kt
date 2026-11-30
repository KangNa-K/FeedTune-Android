package cc.feedtune.android.backup

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Match the existing iOS organization validation before any database mutation. */
internal object BackupOrganization {
    fun validate(value: JSONObject): String {
        if (value.integer("version") != 1L) BackupValidation.fail("不支持的标签和智能列表版本。")
        for (kind in listOf("tags", "smartLists")) {
            val ids = hashSetOf<String>()
            for (row in value.array(kind, required = true).objects()) {
                val id = row.requiredText("id")
                if (runCatching { UUID.fromString(id).toString().equals(id, true) }.getOrDefault(false).not() ||
                    !ids.add(id.lowercase())) BackupValidation.fail("标签或智能列表 ID 无效或重复。")
                row.requiredText("name")
                row.requiredText("modeRaw")
                if (BackupValidation.date(row.value("modifiedAt")) == null) BackupValidation.fail("整理信息缺少修改日期。")
                BackupValidation.date(row.value("deletedAt"))
                if (kind == "tags") {
                    row.flag("isPinned")
                    strings(row.array("itemIDs", required = true))
                } else {
                    val rules = row.optJSONObject("rules") ?: BackupValidation.fail("智能列表规则无效。")
                    strings(rules.array("sourceFeedIDs", required = true))
                    rules.flag("favoritesOnly"); rules.flag("downloadedOnly")
                    if (rules.requiredText("playback") !in setOf("any", "unplayed", "inProgress", "completed"))
                        BackupValidation.fail("智能列表播放规则无效。")
                    if (rules.value("maxDurationSeconds") != null && rules.number("maxDurationSeconds") <= 0)
                        BackupValidation.fail("智能列表时长上限无效。")
                    if (rules.value("publishedWithinDays") != null && rules.integer("publishedWithinDays") <= 0)
                        BackupValidation.fail("智能列表发布天数无效。")
                }
            }
        }
        return value.toString()
    }

    fun remap(raw: String, feedIds: Map<String, String>, episodeIds: Map<String, String>): String {
        val value = BackupValidation.json(raw.toByteArray())
        validate(value)
        for (tag in value.array("tags").objects()) {
            val mapping = if (tag.text("modeRaw") == "music") episodeIds else feedIds
            tag.put("itemIDs", JSONArray(strings(tag.array("itemIDs")).map { mapping[it] ?: it }))
        }
        for (list in value.array("smartLists").objects()) {
            val rules = list.getJSONObject("rules")
            rules.put("sourceFeedIDs", JSONArray(strings(rules.array("sourceFeedIDs")).map { feedIds[it] ?: it }))
        }
        return value.toString()
    }

    private fun strings(array: JSONArray): List<String> = (0 until array.length()).map {
        array.opt(it) as? String ?: BackupValidation.fail("整理信息的关联 ID 必须为字符串。")
    }
}
