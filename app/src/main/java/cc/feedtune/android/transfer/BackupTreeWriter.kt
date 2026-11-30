package cc.feedtune.android.transfer

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import cc.feedtune.android.backup.BackupPackageReader
import java.io.File
import java.io.IOException

/** Creates one new package below a user-selected parent; never replaces an existing directory. */
internal class BackupTreeWriter(private val resolver: ContentResolver) {
    fun write(source: File, parentTree: Uri): String {
        require(DocumentsContract.isTreeUri(parentTree))
        val prepared = BackupPackageReader.validateDirectory(source)
        val parent = DocumentsContract.buildDocumentUriUsingTree(parentTree, DocumentsContract.getTreeDocumentId(parentTree))
        val created = DocumentsContract.createDocument(resolver, parent, Document.MIME_TYPE_DIR, source.name)
            ?: throw IOException("无法创建备份文件夹")
        var complete = false
        try {
            val directories = linkedMapOf("" to created)
            // Write manifest last: an interrupted remote provider write is not a restorable package.
            val paths = prepared.content.resources.map { it.path }.sorted() + "manifest.json"
            for (path in paths) {
                BackupAssetFiles.interrupted()
                val parts = path.split('/')
                var current = ""
                for (part in parts.dropLast(1)) {
                    val next = if (current.isEmpty()) part else "$current/$part"
                    if (next !in directories) directories[next] = DocumentsContract.createDocument(resolver,
                        directories.getValue(current), Document.MIME_TYPE_DIR, part) ?: throw IOException("无法创建资源目录")
                    current = next
                }
                val document = DocumentsContract.createDocument(resolver, directories.getValue(current),
                    if (path.endsWith(".json")) "application/json" else "application/octet-stream", parts.last())
                    ?: throw IOException("无法创建备份文件")
                val sourceFile = File(prepared.root, path)
                val expected = sourceFile.length()
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                var copied = 0L
                resolver.openOutputStream(document, "w")?.use { output -> sourceFile.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        BackupAssetFiles.interrupted()
                        val count = input.read(buffer)
                        if (count < 0) break
                        copied += count; digest.update(buffer, 0, count); output.write(buffer, 0, count)
                    }
                } } ?: throw IOException("无法写入备份文件")
                if (copied != expected) throw IOException("备份写入不完整")
                // Read back bytes from the provider; accepting a successful close is insufficient.
                val readDigest = java.security.MessageDigest.getInstance("SHA-256")
                var readCount = 0L
                resolver.openInputStream(document)?.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        BackupAssetFiles.interrupted()
                        val count = input.read(buffer)
                        if (count < 0) break
                        readCount += count; readDigest.update(buffer, 0, count)
                    }
                } ?: throw IOException("无法回读导出的备份")
                if (readCount != expected || !digest.digest().contentEquals(readDigest.digest())) throw IOException("导出资源回读校验失败")
            }
            BackupAssetFiles.interrupted()
            complete = true
            return created.toString()
        } finally {
            if (!complete) runCatching { DocumentsContract.deleteDocument(resolver, created) }
        }
    }
}
