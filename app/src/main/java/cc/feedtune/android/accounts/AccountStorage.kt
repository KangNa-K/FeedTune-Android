package cc.feedtune.android.accounts

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface AccountStorage {
    fun read(): String?
    fun write(value: String)
}

/** Only ciphertext lives on disk. Neither the key nor the file enters library exports/backups. */
internal class KeystoreAccountStorage(
    context: Context,
    fileName: String = "platform_accounts.enc",
    private val alias: String = "feedtune.platform-accounts.v1",
) : AccountStorage {
    private val file = AtomicFile(File(context.noBackupFilesDir, fileName.also { require(it.matches(Regex("[a-zA-Z0-9_.-]+"))) }))

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
        }.generateKey()
    }

    override fun read(): String? {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return null
        val bytes = file.readFully()
        require(bytes.size in 30..262144 && bytes[0] == 1.toByte())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
        return cipher.doFinal(bytes.copyOfRange(13, bytes.size)).toString(Charsets.UTF_8)
    }

    override fun write(value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val bytes = byteArrayOf(1) + cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val output = file.startWrite()
        try { output.write(bytes); file.finishWrite(output) }
        catch (error: Exception) { file.failWrite(output); throw error }
    }
}

internal data class BilibiliAccount(val mid: Long, val name: String, val face: String?, val cookies: Map<String, String>) {
    override fun toString() = "BilibiliAccount(credentials=hidden)"
}

internal data class XiaoyuzhouAccount(
    val accessToken: String, val refreshToken: String, val deviceId: String, val nickname: String = "小宇宙用户",
) {
    override fun toString() = "XiaoyuzhouAccount(credentials=hidden)"
}

internal data class PlatformAccounts(
    val bilibili: BilibiliAccount? = null,
    val xiaoyuzhou: XiaoyuzhouAccount? = null,
    val deviceId: String = java.util.UUID.randomUUID().toString().uppercase(),
    val loaded: Boolean = false,
    val storageError: String? = null,
)

internal object AccountCodec {
    fun encode(accounts: PlatformAccounts): String = JSONObject().apply {
        put("deviceId", accounts.deviceId)
        accounts.bilibili?.let { account -> put("bilibili", JSONObject().apply {
            put("mid", account.mid); put("name", account.name); put("face", account.face)
            put("cookies", JSONObject(account.cookies))
        }) }
        accounts.xiaoyuzhou?.let { account -> put("xiaoyuzhou", JSONObject().apply {
            put("accessToken", account.accessToken); put("refreshToken", account.refreshToken)
            put("deviceId", account.deviceId); put("nickname", account.nickname)
        }) }
    }.toString()

    fun decode(raw: String): PlatformAccounts {
        val root = JSONObject(raw)
        return PlatformAccounts(
            deviceId = root.getString("deviceId").also { require(it.isNotBlank()) }, loaded = true,
            bilibili = root.optJSONObject("bilibili")?.let { data ->
                val cookies = data.getJSONObject("cookies")
                BilibiliAccount(data.getLong("mid"), data.getString("name"), data.optString("face").takeIf { it.startsWith("https://") },
                    cookies.keys().asSequence().associateWith { cookies.getString(it) }).also {
                    require(it.mid > 0 && it.cookies["SESSDATA"].orEmpty().isNotEmpty())
                }
            },
            xiaoyuzhou = root.optJSONObject("xiaoyuzhou")?.let {
                XiaoyuzhouAccount(it.getString("accessToken"), it.getString("refreshToken"), it.getString("deviceId"),
                    it.optString("nickname", "小宇宙用户")).also { account ->
                    require(account.accessToken.isNotBlank() && account.refreshToken.isNotBlank() && account.deviceId.isNotBlank())
                }
            },
        )
    }
}
