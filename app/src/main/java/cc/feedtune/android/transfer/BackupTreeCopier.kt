package cc.feedtune.android.transfer

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.File
import java.io.IOException

/** Copy a SAF tree into a fresh, bounded private staging area before interpreting its manifest. */
internal class BackupTreeCopier(private val resolver: ContentResolver) {
    private var bytes = 0L
    private var entries = 0
    private val visited = mutableSetOf<String>()

    fun copy(tree: Uri, destination: File) {
        require(DocumentsContract.isTreeUri(tree)) { "请选择备份目录" }
        visit(tree, DocumentsContract.getTreeDocumentId(tree), destination, 0)
    }

    private fun visit(tree: Uri, id: String, destination: File, depth: Int) {
        BackupAssetFiles.interrupted()
        if (depth > 64 || !visited.add(id)) throw IOException("备份目录层级异常")
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS)
        val names = mutableSetOf<String>()
        resolver.query(children, columns, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                BackupAssetFiles.interrupted()
                if (++entries > 10_000) throw IOException("备份文件数量超过上限")
                val childId = cursor.getString(0) ?: throw IOException("备份文件标识无效")
                val name = cursor.getString(1) ?: throw IOException("备份文件名无效")
                if (name.isBlank() || name in listOf(".", "..") || name.any { it == '/' || it == '\\' || it.isISOControl() } ||
                    !names.add(name)) throw IOException("备份文件名无效或重复")
                val file = File(destination, name)
                val mime = cursor.getString(2)
                val flags = cursor.getInt(3)
                if (flags and Document.FLAG_VIRTUAL_DOCUMENT != 0) throw IOException("备份不能包含虚拟文件")
                if (mime == Document.MIME_TYPE_DIR) {
                    if (!file.mkdir()) throw IOException("无法创建备份子目录")
                    visit(tree, childId, file, depth + 1)
                } else {
                    if (!visited.add(childId)) throw IOException("备份包含重复文件引用")
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, childId)
                    resolver.openInputStream(uri)?.use { input -> file.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var fileBytes = 0L
                        while (true) {
                            BackupAssetFiles.interrupted()
                            val read = input.read(buffer)
                            if (read < 0) break
                            fileBytes += read
                            bytes += read
                            if (bytes > 2L * 1024 * 1024 * 1024 ||
                                (name == "manifest.json" && fileBytes > 16L * 1024 * 1024)) {
                                throw IOException("备份超过导入大小上限")
                            }
                            output.write(buffer, 0, read)
                        }
                    } } ?: throw IOException("无法读取备份文件")
                }
            }
        } ?: throw IOException("无法读取备份目录")
    }
}
