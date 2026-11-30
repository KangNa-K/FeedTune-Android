package cc.feedtune.android.backup

import cc.feedtune.android.core.ListeningRecord
import cc.feedtune.android.core.PlaybackMode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Called only after the package reader has verified *all* resources, not during manifest preview. */
internal object BackupResourceDecoder {
    fun decode(root: File, content: DecodedBackup): DecodedBackup {
        val statsFile = content.resources.firstOrNull { it.path == BackupValidation.STATISTICS }
        val stats = statsFile?.let { boundedJson(File(root, it.path), 16 * 1024 * 1024) }
        val listening = stats?.let { bytes ->
            val rows = BackupValidation.jsonValue(bytes) as? JSONArray ?: BackupValidation.fail("收听统计必须为数组。")
            val ids = hashSetOf<String>()
            rows.objects().map { row ->
                BackupValidation.ensureNotInterrupted()
                val id = row.requiredText("id")
                if (!ids.add(id)) BackupValidation.fail("收听统计 ID 重复。")
                val start = BackupValidation.date(row.value("start")) ?: BackupValidation.fail("收听统计缺少开始时间。")
                val end = BackupValidation.date(row.value("end")) ?: BackupValidation.fail("收听统计缺少结束时间。")
                val seconds = row.number("seconds")
                // Validate at the source's precision. Valid iOS intervals can be shorter than 1 ms.
                val span = when {
                    row.value("start") is Number && row.value("end") is Number -> row.number("end") - row.number("start")
                    row.value("start") is String && row.value("end") is String -> java.time.Duration.between(
                        java.time.OffsetDateTime.parse(row.requiredText("start")), java.time.OffsetDateTime.parse(row.requiredText("end")))
                        .let { it.seconds + it.nano / 1_000_000_000.0 }
                    else -> (end - start) / 1000.0
                }
                if (start < 0 || end > 64_092_211_200_000L || span <= 0 || span > 86_400 || seconds <= 0 || seconds > span + .01)
                    BackupValidation.fail("收听统计时间或时长无效。")
                val oldFeed = row.requiredText("feedID")
                val oldEpisode = row.requiredText("episodeID")
                ListeningRecord(episodeId = content.episodeIdAliases[oldEpisode] ?: oldEpisode,
                    mode = when (row.requiredText("mode")) {
                        "music" -> PlaybackMode.MUSIC; "audiobook" -> PlaybackMode.AUDIOBOOK; "podcast" -> PlaybackMode.PODCAST
                        else -> BackupValidation.fail("收听统计播放模式无效。")
                    }, startedAt = start, listenedMs = (seconds * 1000).toLong().coerceAtLeast(1), portableId = id,
                    deviceId = row.requiredText("deviceID"), sessionId = row.requiredText("sessionID"),
                    feedId = content.feedIdAliases[oldFeed] ?: oldFeed, feedTitle = row.text("feedTitle", "").orEmpty())
            }
        }.orEmpty()
        val documents = content.documents.associateByTo(linkedMapOf()) { it.episodeId }
        val transcripts = linkedMapOf<String, String>()
        val warnings = content.warnings.toMutableSet()
        // iOS cache identity is SHA256(identity + newline + audioURL), never a guessed GUID-only match.
        val candidates = content.episodes.groupBy { episode ->
            val raw = BackupCompatibility.read(episode.compatibilityJson)
            BackupCompatibility.hash("${raw.text("identity") ?: episode.guid}\n${raw.text("audio_url") ?: episode.audioUrl}".toByteArray()) + ".json"
        }
        val portableTranscripts = content.resources.filter { it.path.startsWith("resources/LocalTranscripts/") && it.path.endsWith(".json") &&
            !it.path.endsWith(".checkpoint.json") && it.path.substringAfterLast('/') != "jobs.json" }
        for (resource in portableTranscripts) {
            BackupValidation.ensureNotInterrupted()
            val matches = candidates[resource.path.substringAfterLast('/')].orEmpty()
            if (matches.size != 1) {
                warnings += "部分本地逐字稿缺少唯一的单集与音频关联，未自动关联。"
                continue
            }
            val episode = matches.single()
            val raw = boundedJson(File(root, resource.path), 4 * 1024 * 1024).toString(Charsets.UTF_8)
            // Validate even when inline lyrics take precedence, while preserving original bytes for export.
            transcripts[episode.id] = resource.path
            val document = try { BackupDocuments.parse(episode.id, raw, "application/json", "iOS 本地逐字稿") }
                catch (error: java.io.InterruptedIOException) { throw error }
                catch (_: Exception) {
                    warnings += "部分本地逐字稿暂时无法阅读；原始资源已保留用于往返导出。"
                    null
                }
            if (document != null && documents[episode.id]?.cues.isNullOrEmpty()) documents[episode.id] = document
        }
        return content.copy(listening = listening, listeningJson = stats?.toString(Charsets.UTF_8),
            documents = documents.values.toList(), episodeTranscripts = transcripts,
            preservedResourcePaths = portableTranscripts.map { it.path }, warnings = warnings.toList())
    }

    private fun boundedJson(file: File, max: Int): ByteArray {
        if (file.length() > max) BackupValidation.fail("备份 JSON 资源超过读取上限。")
        file.inputStream().use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                BackupValidation.ensureNotInterrupted()
                val count = input.read(buffer)
                if (count < 0) break
                if (count > max - output.size()) BackupValidation.fail("备份 JSON 资源超过读取上限。")
                output.write(buffer, 0, count)
            }
            return output.toByteArray()
        }
    }
}
