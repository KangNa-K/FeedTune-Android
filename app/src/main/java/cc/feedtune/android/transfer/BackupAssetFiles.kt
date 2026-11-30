package cc.feedtune.android.transfer

import cc.feedtune.android.backup.BackupResource
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.security.MessageDigest

internal object BackupAssetFiles {
    fun matches(file: File, resource: BackupResource): Boolean = file.isFile &&
        file.length() == resource.byteCount && digest(file) == resource.sha256.lowercase()

    fun copyVerified(source: File, destination: File, resource: BackupResource) {
        source.inputStream().use { input -> destination.outputStream().use { output ->
            val buffer = ByteArray(64 * 1024)
            var count = 0L
            while (true) {
                interrupted()
                val read = input.read(buffer)
                if (read < 0) break
                count += read
                if (count > resource.byteCount) throw IOException("资源大小不符")
                output.write(buffer, 0, read)
            }
        } }
        if (!matches(destination, resource)) throw IOException("资源校验失败")
    }

    private fun digest(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                interrupted()
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    fun interrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("导入已取消")
    }
}
