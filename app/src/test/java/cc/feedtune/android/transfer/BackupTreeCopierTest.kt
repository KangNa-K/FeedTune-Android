package cc.feedtune.android.transfer

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class BackupTreeCopierTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context get() = RuntimeEnvironment.getApplication()
    private val nodes = linkedMapOf<String, List<Node>>()
    private val files = mutableMapOf<String, File>()
    private val tree = DocumentsContract.buildTreeDocumentUri("synthetic.backups", "root")

    private data class Node(val id: String, val name: String, val directory: Boolean = false, val flags: Int = 0)

    @Before fun setup() {
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
                val columns = projection ?: emptyArray()
                return MatrixCursor(columns).apply {
                    nodes[DocumentsContract.getDocumentId(uri)].orEmpty().forEach { node ->
                        addRow(columns.map<String, Any?> { column -> when (column) {
                            Document.COLUMN_DOCUMENT_ID -> node.id
                            Document.COLUMN_DISPLAY_NAME -> node.name
                            Document.COLUMN_MIME_TYPE -> if (node.directory) Document.MIME_TYPE_DIR else "application/octet-stream"
                            Document.COLUMN_FLAGS -> node.flags
                            else -> null
                        } }.toTypedArray())
                    }
                }
            }
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
                ParcelFileDescriptor.open(files.getValue(DocumentsContract.getDocumentId(uri)), ParcelFileDescriptor.MODE_READ_ONLY)
            override fun getType(uri: Uri) = "application/octet-stream"
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        }
        provider.attachInfo(context, ProviderInfo().apply { authority = "synthetic.backups" })
        ShadowContentResolver.registerProviderInternal("synthetic.backups", provider)
    }

    @Test fun copiesNestedDocumentTreeWithOpaqueDocumentIds() {
        nodes["root"] = listOf(Node("opaque:manifest", "manifest.json"), Node("opaque:folder", "resources", true))
        nodes["opaque:folder"] = listOf(Node("not-a-path", "audio.mp3"))
        files["opaque:manifest"] = temporary.newFile().apply { writeText("{}") }
        files["not-a-path"] = temporary.newFile().apply { writeText("synthetic audio") }
        val destination = temporary.newFolder()
        BackupTreeCopier(context.contentResolver).copy(tree, destination)
        assertEquals("{}", File(destination, "manifest.json").readText())
        assertEquals("synthetic audio", File(destination, "resources/audio.mp3").readText())
    }

    @Test fun rejectsTraversalDisplayNameBeforeOpeningOrWritingFile() {
        nodes["root"] = listOf(Node("attack", "../outside.mp3"))
        val destination = temporary.newFolder()
        assertThrows(IOException::class.java) { BackupTreeCopier(context.contentResolver).copy(tree, destination) }
        assertTrue(destination.listFiles()!!.isEmpty())
        assertFalse(File(destination.parentFile, "outside.mp3").exists())
    }

    @Test fun rejectsVirtualDocumentsAndDuplicateDisplayNames() {
        nodes["root"] = listOf(Node("virtual", "manifest.json", flags = Document.FLAG_VIRTUAL_DOCUMENT))
        assertThrows(IOException::class.java) { BackupTreeCopier(context.contentResolver).copy(tree, temporary.newFolder()) }
        nodes["root"] = listOf(Node("one", "same.json"), Node("two", "same.json"))
        files["one"] = temporary.newFile().apply { writeText("one") }
        files["two"] = temporary.newFile().apply { writeText("two") }
        val destination = temporary.newFolder()
        assertThrows(IOException::class.java) { BackupTreeCopier(context.contentResolver).copy(tree, destination) }
        assertEquals("one", File(destination, "same.json").readText())
    }

    @Test fun rejectsProviderCyclesAndRepeatedDocumentReferences() {
        nodes["root"] = listOf(Node("root", "again", true))
        assertThrows(IOException::class.java) { BackupTreeCopier(context.contentResolver).copy(tree, temporary.newFolder()) }
        nodes["root"] = listOf(Node("same-id", "one.json"), Node("same-id", "two.json"))
        files["same-id"] = temporary.newFile().apply { writeText("same") }
        assertThrows(IOException::class.java) { BackupTreeCopier(context.contentResolver).copy(tree, temporary.newFolder()) }
    }
}
