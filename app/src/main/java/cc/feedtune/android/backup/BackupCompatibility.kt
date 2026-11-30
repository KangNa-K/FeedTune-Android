package cc.feedtune.android.backup

import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant

/** Raw Sync DTO remains at the top level. Private adjuncts never enter the exported Sync DTO. */
internal object BackupCompatibility {
    const val EXTRA = "_feedtuneBackup"
    fun read(raw: String?): JSONObject = raw?.let { BackupValidation.json(it.toByteArray()) } ?: JSONObject()
    fun extra(row: JSONObject): JSONObject = row.optJSONObject(EXTRA) ?: JSONObject().also { row.put(EXTRA, it) }
    fun dto(raw: String?): JSONObject = read(raw).apply { remove(EXTRA) }
    fun iso(millis: Long): String = Instant.ofEpochMilli(millis).toString()
    fun swift(millis: Long): Double = millis / 1000.0 - 978_307_200.0
    fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    fun fingerprint(text: String?, url: String?, type: String?): String? =
        cc.feedtune.android.text.IosLyricsTiming.sourceFingerprint(text, url, type)
}
