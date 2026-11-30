package cc.feedtune.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.feedtune.android.accounts.KeystoreAccountStorage
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AccountVaultTest {
    @Test fun keystoreCiphertextRoundTripsAndDetectsTamperingWithoutTouchingTheRealAccount() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = UUID.randomUUID().toString()
        val name = "account-vault-test-$id.enc"
        val alias = "feedtune.account-test.$id"
        val file = File(context.noBackupFilesDir, name)
        val plaintext = """{"accessToken":"synthetic-secret-$id","refreshToken":"synthetic-refresh"}"""
        try {
            val storage = KeystoreAccountStorage(context, name, alias)
            storage.write(plaintext)
            assertEquals(plaintext, storage.read())
            assertEquals(plaintext, KeystoreAccountStorage(context, name, alias).read())
            val encrypted = file.readBytes()
            assertFalse(encrypted.toString(Charsets.ISO_8859_1).contains("synthetic-secret"))
            assertFalse(encrypted.toString(Charsets.ISO_8859_1).contains("refreshToken"))
            encrypted[encrypted.lastIndex] = (encrypted.last().toInt() xor 1).toByte()
            file.writeBytes(encrypted)
            try { storage.read(); fail("Tampered credentials must be rejected") } catch (_: javax.crypto.AEADBadTagException) { }
        } finally {
            file.delete()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
        }
    }
}
