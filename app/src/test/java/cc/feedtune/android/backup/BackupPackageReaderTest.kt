package cc.feedtune.android.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class BackupPackageReaderTest {
    @get:Rule val temporary = TemporaryFolder()
    private val fixture = SyntheticIosBackup

    // macOS /var is a symlink; give the reader a canonical staging ancestor as on Android.
    private fun folder(name: String): File = File(temporary.root.canonicalFile, name)
    private fun prepare(bytes: ByteArray, name: String = "staging", limits: BackupReadLimits = BackupReadLimits()): PreparedBackup =
        BackupPackageReader.prepareZip(ByteArrayInputStream(bytes), folder(name), limits)

    @Test fun acceptsRootZipAndVerifiesEveryDeclaredResource() {
        val prepared = prepare(fixture.zip())
        assertEquals(File(folder("staging"), "package"), prepared.root)
        assertTrue(File(prepared.root, "manifest.json").isFile)
        assertEquals(3, prepared.content.resources.size)
        assertEquals("synthetic audio", File(prepared.root, fixture.AUDIO).readText())
        assertTrue(File(folder("staging"), "input.zip").isFile)
    }

    @Test fun acceptsAnySingleTopLevelWrapperInZipAndCopiedDirectory() {
        val prepared = prepare(fixture.zip(wrapper = "任意名称.feedtunebackup/"))
        assertEquals("任意名称.feedtunebackup", prepared.root.name)
        val parent = folder("tree").apply { mkdirs() }
        val root = fixture.directory(File(parent, "任意其他名称"))
        assertEquals(root, BackupPackageReader.validateDirectory(parent).root)
        assertEquals(root, BackupPackageReader.validateDirectory(root).root)
    }

    @Test fun acceptsLegacyV1WithoutListeningStatisticsAndV2WithStatistics() {
        for (version in 1..2) {
            val resources = fixture.resources(version)
            val prepared = prepare(fixture.zip(fixture.manifest(version, resources = resources), resources), "version-$version")
            assertEquals(version + 1, prepared.content.resources.size)
        }
    }

    @Test fun supportsExplicitZipDirectoryEntriesRegardlessOfOrder() {
        val source = folder("dirs.zip")
        ZipOutputStream(source.outputStream()).use { zip ->
            val resources = fixture.resources()
            val manifest = fixture.bytes(fixture.manifest(resources = resources))
            val entries = linkedMapOf("wrapper/" to byteArrayOf(), "wrapper/resources/" to byteArrayOf(),
                "wrapper/manifest.json" to manifest)
            resources.forEach { (path, bytes) -> entries["wrapper/$path"] = bytes }
            // Explicit parent after its file is valid, not a duplicate entry.
            entries["wrapper/resources/Downloads/"] = byteArrayOf()
            entries.forEach { (name, bytes) -> zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() }
        }
        val prepared = source.inputStream().use { BackupPackageReader.prepareZip(it, folder("with-dirs")) }
        assertEquals("wrapper", prepared.root.name)
    }

    @Test fun rejectsHashMismatchForMediaAndForIgnoredStatistics() {
        for (path in listOf(fixture.AUDIO, BackupValidation.STATISTICS)) {
            val resources = fixture.resources()
            val manifest = fixture.manifest(resources = resources)
            resources[path] = ByteArray(resources.getValue(path).size) { 'x'.code.toByte() }
            assertThrows(BackupFormatException::class.java) {
                prepare(fixture.zip(manifest, resources), if (path == fixture.AUDIO) "bad-audio" else "bad-stats")
            }
        }
    }

    @Test fun rejectsWrongSizeMissingResourceAndUndeclaredFiles() {
        val resources = fixture.resources()
        val wrongSize = fixture.manifest(resources = resources)
        wrongSize.getJSONArray("files").getJSONObject(0).put("byteCount", resources.getValue(fixture.AUDIO).size + 1)
        assertThrows(BackupFormatException::class.java) { prepare(fixture.zip(wrongSize), "wrong-size") }
        assertThrows(BackupFormatException::class.java) {
            prepare(fixture.zip(resources = resources.filterKeys { it != fixture.AUDIO }), "missing-resource")
        }
        assertThrows(BackupFormatException::class.java) {
            prepare(fixture.zip(extra = mapOf("resources/not-declared.txt" to byteArrayOf(1))), "unlisted")
        }
        assertThrows(BackupFormatException::class.java) {
            prepare(fixture.zip(extra = mapOf(".DS_Store" to byteArrayOf(1))), "sidecar")
        }
    }

    @Test fun directoryUsesSameSizeHashAndUnlistedFilePolicy() {
        val root = fixture.directory(folder("directory"))
        File(root, fixture.AUDIO).writeText("Synthetic audio") // same byte count, different hash
        assertThrows(BackupFormatException::class.java) { BackupPackageReader.validateDirectory(root) }
        File(root, fixture.AUDIO).writeText("synthetic audio")
        File(root, "extra.txt").writeText("extra")
        assertThrows(BackupFormatException::class.java) { BackupPackageReader.validateDirectory(root) }
    }

    @Test fun rejectsUnknownVersionsAndMalformedManifestBeforeReturningPreparedBackup() {
        assertThrows(BackupFormatException::class.java) { prepare(fixture.zip(fixture.manifest().put("formatVersion", 4)), "future") }
        assertThrows(BackupFormatException::class.java) {
            prepare(fixture.zipEntries(mapOf("manifest.json" to "{".toByteArray())), "malformed")
        }
        assertThrows(BackupFormatException::class.java) { prepare(fixture.zip().let { it.copyOf(it.size - 10) }, "truncated") }
    }

    @Test fun rejectsMultipleWrappersOrRepeatedWrapperDepth() {
        assertThrows(BackupFormatException::class.java) { prepare(fixture.zip(wrapper = "one/two/"), "too-deep") }
        assertThrows(BackupFormatException::class.java) {
            prepare(fixture.zip(wrapper = "one/", extra = mapOf("two/file.txt" to byteArrayOf(1))), "two-roots")
        }
    }

    @Test fun rejectsTraversalAbsoluteDriveBackslashAndEmptyComponents() {
        val unsafe = listOf("../escape", "a/../../escape", "/absolute", "C:/absolute", "a\\escape", "a//escape", "a/./escape")
        for ((index, name) in unsafe.withIndex()) {
            assertThrows(BackupFormatException::class.java) { prepare(fixture.zipEntries(mapOf(name to byteArrayOf(1))), "unsafe-$index") }
        }
        assertFalse(File(temporary.root.canonicalFile, "escape").exists())
    }

    @Test fun rejectsTraversalHiddenOnlyInLocalHeader() {
        val zip = fixture.zipEntries(mapOf("aa/file" to byteArrayOf(1)))
        val bytes = zip.copyOf()
        // Only the local name changes; the central directory still looks safe.
        "../file".toByteArray().copyInto(bytes, 30)
        assertThrows(BackupFormatException::class.java) { prepare(bytes) }
    }

    @Test fun rejectsDuplicateFileAndFileDirectoryPathsBeforeExtraction() {
        val original = fixture.zipEntries(linkedMapOf("file-a" to byteArrayOf(1), "file-b" to byteArrayOf(2)))
        val duplicate = fixture.renameZipEntry(original, "file-b", "file-a")
        assertThrows(BackupFormatException::class.java) { prepare(duplicate, "duplicate") }
        val conflict = fixture.zipEntries(linkedMapOf("same" to byteArrayOf(1), "same/" to byteArrayOf()))
        assertThrows(BackupFormatException::class.java) { prepare(conflict, "same-path") }
        val parent = fixture.zipEntries(linkedMapOf("parent/file" to byteArrayOf(1), "parent" to byteArrayOf(2)))
        assertThrows(BackupFormatException::class.java) { prepare(parent, "parent-file") }
    }

    @Test fun rejectsUnixSymlinkAndSpecialFileBitsInCentralDirectory() {
        for (mode in listOf(0xa1ff, 0x21ff, 0x11ff)) { // symlink, device, FIFO
            val bytes = fixture.zip()
            val central = fixture.centralOffset(bytes)
            bytes[central + 5] = 3 // Unix creator OS
            bytes[central + 40] = (mode and 255).toByte()
            bytes[central + 41] = (mode ushr 8).toByte()
            assertThrows(BackupFormatException::class.java) { prepare(bytes, "mode-$mode") }
        }
    }

    @Test fun rejectsSymlinkedDirectoryResourceRootAndDestinationAncestors() {
        val outside = folder("outside").apply { mkdirs() }
        File(outside, "track.mp3").writeText("synthetic audio")
        val root = fixture.directory(folder("symlinked-resource"))
        val downloaded = File(root, fixture.AUDIO)
        downloaded.delete()
        Files.createSymbolicLink(downloaded.toPath(), File(outside, "track.mp3").toPath())
        assertThrows(BackupFormatException::class.java) { BackupPackageReader.validateDirectory(root) }
        val rootLink = folder("root-link")
        Files.createSymbolicLink(rootLink.toPath(), root.toPath())
        assertThrows(BackupFormatException::class.java) { BackupPackageReader.validateDirectory(rootLink) }
        val ancestor = folder("ancestor-link")
        Files.createSymbolicLink(ancestor.toPath(), outside.toPath())
        assertThrows(BackupFormatException::class.java) {
            BackupPackageReader.prepareZip(ByteArrayInputStream(fixture.zip()), File(ancestor, "staging"))
        }
        // A symlinked empty directory must also fail, even if it contains no declared resources.
        val cleanRoot = fixture.directory(folder("directory-link"))
        Files.createSymbolicLink(File(cleanRoot, "empty-directory").toPath(), outside.toPath())
        assertThrows(BackupFormatException::class.java) { BackupPackageReader.validateDirectory(cleanRoot) }
    }

    @Test fun enforcesProductionFileCountLimitUsingSmallZeroByteEntries() {
        val entries = (0..BackupValidation.MAX_FILES).associate { "entry-$it" to byteArrayOf() }
        assertThrows(BackupFormatException::class.java) { prepare(fixture.zipEntries(entries)) }
    }

    @Test fun enforcesManifestAndTotalByteLimitsInZipAndDirectory() {
        val manifest = fixture.manifest()
        val manifestSize = fixture.bytes(manifest).size.toLong()
        val manifestLimits = BackupReadLimits(maxManifestBytes = manifestSize - 1)
        assertThrows(BackupFormatException::class.java) { prepare(fixture.zip(manifest), "manifest-limit", manifestLimits) }
        val resources = fixture.resources()
        val total = manifestSize + resources.values.sumOf { it.size.toLong() }
        val totalLimits = BackupReadLimits(maxBytes = total - 1)
        assertThrows(BackupFormatException::class.java) { prepare(fixture.zip(manifest), "zip-total-limit", totalLimits) }
        val root = fixture.directory(folder("limits-tree"), manifest, resources)
        assertThrows(BackupFormatException::class.java) { BackupPackageReader.validateDirectory(root, manifestLimits) }
        assertThrows(BackupFormatException::class.java) { BackupPackageReader.validateDirectory(root, totalLimits) }
        assertThrows(BackupFormatException::class.java) { BackupPackageReader.validateDirectory(root, BackupReadLimits(maxFiles = 2)) }
    }

    @Test fun boundedInputCopyDoesNotTrustCompressedArchiveSize() {
        val zip = fixture.zip()
        assertThrows(BackupFormatException::class.java) {
            prepare(zip, limits = BackupReadLimits(maxArchiveBytes = zip.size.toLong() - 1))
        }
        assertTrue(File(folder("staging"), "input.zip").exists()) // Caller performs cleanup.
    }

    @Test fun rejectsZipBombDeclaredSizeBeforeAnyResourceIsInflated() {
        val resources = fixture.resources().apply { put(fixture.AUDIO, ByteArray(1024 * 1024)) }
        assertThrows(BackupFormatException::class.java) {
            prepare(fixture.zip(fixture.manifest(resources = resources), resources), limits = BackupReadLimits(maxBytes = 64L * 1024))
        }
        assertFalse(File(folder("staging"), "package").exists())
    }

    @Test fun directoryCountsActualSparseFileBytesWithoutLoadingHugeResource() {
        val root = fixture.directory(folder("sparse-tree"))
        RandomAccessFile(File(root, fixture.AUDIO), "rw").use { it.setLength(BackupValidation.MAX_BYTES + 1) }
        assertThrows(BackupFormatException::class.java) { BackupPackageReader.validateDirectory(root) }
    }

    @Test fun refusesNonEmptyDestinationAndDoesNotDeleteCallerFiles() {
        val staging = folder("staging").apply { mkdirs() }
        val sentinel = File(staging, "caller.txt").apply { writeText("keep") }
        assertThrows(BackupFormatException::class.java) { prepare(fixture.zip()) }
        assertEquals("keep", sentinel.readText())
    }

    @Test fun leavesInputOwnershipWithCaller() {
        var closed = false
        val source = object : ByteArrayInputStream(fixture.zip()) { override fun close() { closed = true; super.close() } }
        BackupPackageReader.prepareZip(source, folder("staging"))
        assertFalse(closed)
        source.close()
        assertTrue(closed)
    }

    @Test fun interruptionDuringChunkReadStopsBeforeWritingAndKeepsInterruptFlag() {
        val zip = fixture.zip()
        val delegate = ByteArrayInputStream(zip)
        val interruptedInput = object : InputStream() {
            override fun read(): Int = delegate.read()
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val result = delegate.read(buffer, offset, minOf(length, 64))
                Thread.currentThread().interrupt()
                return result
            }
        }
        try {
            assertThrows(InterruptedIOException::class.java) { BackupPackageReader.prepareZip(interruptedInput, folder("cancelled")) }
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(0L, File(folder("cancelled"), "input.zip").length())
            assertFalse(File(folder("cancelled"), "package").exists())
        } finally { Thread.interrupted() }
    }

    @Test fun preInterruptedDirectoryAndZipCallsFailWithInterruptedIOException() {
        val root = fixture.directory(folder("valid-tree"))
        try {
            Thread.currentThread().interrupt()
            assertThrows(InterruptedIOException::class.java) { BackupPackageReader.validateDirectory(root) }
            assertThrows(InterruptedIOException::class.java) { prepare(fixture.zip()) }
            assertThrows(InterruptedIOException::class.java) { BackupPackageReader.ensureNotInterrupted() }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
    }
}
