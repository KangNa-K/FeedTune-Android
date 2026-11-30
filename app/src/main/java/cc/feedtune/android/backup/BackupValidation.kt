package cc.feedtune.android.backup

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.io.InterruptedIOException
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Base64

/** Messages deliberately omit archive paths, entity IDs, URLs and parser exception contents. */
class BackupFormatException(message: String) : IOException(message)

internal object BackupValidation {
    const val MANIFEST = "manifest.json"
    const val STATISTICS = "resources/ListeningStatistics/records.json"
    const val MAX_FILES = 10_000
    const val MAX_MANIFEST = 16L * 1024 * 1024
    const val MAX_BYTES = 2L * 1024 * 1024 * 1024

    fun fail(message: String): Nothing = throw BackupFormatException(message)

    fun ensureNotInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("备份读取已取消。")
    }

    fun path(raw: String): String {
        // Reject rather than reinterpret Windows separators, drives, URI schemes or NULs.
        if (raw.isEmpty() || raw.startsWith('/') || raw.any { it.isISOControl() || it == '\\' || it == ':' } ||
            raw.split('/').any { it.isEmpty() || it == "." || it == ".." }
        ) fail("备份包含不安全的相对路径。")
        return raw
    }

    fun json(bytes: ByteArray): JSONObject {
        val value = jsonValue(bytes)
        return value as? JSONObject ?: fail("备份 JSON 必须是对象。")
    }

    fun jsonValue(bytes: ByteArray): Any {
        try {
            ensureNotInterrupted()
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            // Android's JSONTokener alone accepts comments, unquoted keys, duplicate keys and
            // trailing commas. Validate strict JSON before using org.json for field access.
            JsonReader(StringReader(text)).use { reader ->
                reader.isLenient = false
                strictValue(reader, 0)
                if (reader.peek() != JsonToken.END_DOCUMENT) fail("备份 JSON 包含多余内容。")
            }
            val tokener = JSONTokener(text)
            val result = tokener.nextValue()
            ensureNotInterrupted()
            if (tokener.nextClean() != '\u0000') fail("备份 JSON 包含多余内容。")
            return result ?: fail("备份 JSON 无效。")
        } catch (error: InterruptedIOException) {
            throw error
        } catch (error: BackupFormatException) {
            throw error
        } catch (_: Exception) {
            fail("备份 JSON 无效。")
        }
    }

    private fun strictValue(reader: JsonReader, depth: Int) {
        ensureNotInterrupted()
        if (depth > 128) fail("备份 JSON 嵌套过深。")
        when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> {
                reader.beginObject()
                val keys = hashSetOf<String>()
                while (reader.hasNext()) {
                    if (!keys.add(reader.nextName())) fail("备份 JSON 包含重复字段。")
                    strictValue(reader, depth + 1)
                }
                reader.endObject()
            }
            JsonToken.BEGIN_ARRAY -> {
                reader.beginArray()
                while (reader.hasNext()) strictValue(reader, depth + 1)
                reader.endArray()
            }
            JsonToken.STRING, JsonToken.NUMBER -> reader.nextString()
            JsonToken.BOOLEAN -> reader.nextBoolean()
            JsonToken.NULL -> reader.nextNull()
            else -> fail("备份 JSON 结构无效。")
        }
        ensureNotInterrupted()
    }

    fun base64(value: String): ByteArray = try {
        Base64.getDecoder().decode(value)
    } catch (_: IllegalArgumentException) {
        fail("备份中的 Base64 数据无效。")
    }

    /** SyncDate fields are ISO strings. Numeric compatibility values use Swift's 2001 epoch. */
    fun date(value: Any?, numericSwiftDate: Boolean = true): Long? {
        if (value == null || value === JSONObject.NULL) return null
        try {
            return when (value) {
                is String -> {
                    if (value.isEmpty()) return null
                    OffsetDateTime.parse(value).toInstant().toEpochMilli()
                }
                is Number -> {
                    if (!numericSwiftDate) fail("manifest 日期必须为 ISO 8601 字符串。")
                    val millis = (value.toDouble() + 978_307_200.0) * 1000.0
                    if (!millis.isFinite() || millis <= Long.MIN_VALUE.toDouble() || millis >= Long.MAX_VALUE.toDouble()) {
                        fail("备份日期超出范围。")
                    }
                    Instant.ofEpochMilli(millis.toLong()).toEpochMilli()
                }
                else -> fail("备份日期类型无效。")
            }
        } catch (error: BackupFormatException) {
            throw error
        } catch (_: Exception) {
            fail("备份日期格式无效。")
        }
    }
}

internal fun JSONObject.value(key: String): Any? = opt(key).takeUnless { it === JSONObject.NULL }
internal fun JSONObject.text(key: String, default: String? = null): String? = when (val value = value(key)) {
    null -> default
    is String -> value
    else -> BackupValidation.fail("备份字符串字段类型无效。")
}
internal fun JSONObject.requiredText(key: String): String = text(key)?.takeIf { it.isNotBlank() }
    ?: BackupValidation.fail("备份缺少必要的字符串字段。")
internal fun JSONObject.number(key: String, default: Double = 0.0): Double {
    val value = value(key) ?: return default
    return (value as? Number)?.toDouble()?.takeIf { it.isFinite() }
        ?: BackupValidation.fail("备份数值字段无效。")
}
internal fun JSONObject.integer(key: String, default: Long? = null): Long {
    val value = value(key) ?: return default ?: BackupValidation.fail("备份缺少必要的整数字段。")
    // Byte counts and versions must not be silently truncated or rounded from floating point.
    return when (value) {
        is Int -> value.toLong()
        is Long -> value
        else -> BackupValidation.fail("备份整数字段类型无效。")
    }
}
internal fun JSONObject.flag(key: String): Boolean = when (val value = value(key)) {
    null -> false
    is Boolean -> value
    is Int -> when (value) { 0 -> false; 1 -> true; else -> BackupValidation.fail("备份布尔字段无效。") }
    else -> BackupValidation.fail("备份布尔字段类型无效。")
}
internal fun JSONObject.array(key: String, required: Boolean = false): JSONArray = when (val value = value(key)) {
    null -> if (required) BackupValidation.fail("备份缺少必要的数组。") else JSONArray()
    is JSONArray -> value
    else -> BackupValidation.fail("备份数组字段类型无效。")
}
internal fun JSONArray.objects(): List<JSONObject> = (0 until length()).map {
    opt(it) as? JSONObject ?: BackupValidation.fail("备份数组成员必须为对象。")
}
internal fun JSONObject.deleted(): Boolean = value("deleted_at") != null
