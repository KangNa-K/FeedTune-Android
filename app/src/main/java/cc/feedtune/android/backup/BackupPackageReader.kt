package cc.feedtune.android.backup

import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipFile

/**
 * Reads caller-owned staging only. No SAF, network, database writes or recursive cleanup.
 *
 * prepareZip requires an empty destination directory (or creates it). It streams the input
 * to destination/input.zip, checks the central AND local headers, then streams extraction
 * into destination/package. Both staging files remain caller-owned, even on failure.
 * PreparedBackup.root is the actual package root, possibly inside one wrapper directory.
 * Only manifest.json and declared resources are accepted; even ignored resources are hashed.
 * ZIP64, encrypted and split ZIPs are rejected (the supported package fits classic ZIP limits).
 */
object BackupPackageReader {
    fun prepareZip(input: InputStream, destination: File): PreparedBackup =
        prepareZip(input, destination, BackupReadLimits())

    fun validateDirectory(directory: File): PreparedBackup = validateDirectory(directory, BackupReadLimits())

    /** Also used by the coordinator if it needs the same interruption semantics. */
    fun ensureNotInterrupted() = BackupValidation.ensureNotInterrupted()

    internal fun prepareZip(input: InputStream, destination: File, limits: BackupReadLimits): PreparedBackup {
        ensureNotInterrupted()
        checkAncestors(destination)
        if (!destination.exists()) Files.createDirectory(destination.toPath())
        if (!directoryAttributes(destination).isDirectory || children(destination).isNotEmpty()) {
            BackupValidation.fail("ZIP 目标必须是空的普通目录。")
        }
        val archive = File(destination, "input.zip")
        // input remains owned by the caller; no heap-sized readBytes() or recursive cleanup.
        Files.newOutputStream(archive.toPath(), CREATE_NEW, WRITE).use { output ->
            val buffer = ByteArray(CHUNK_SIZE)
            var copied = 0L
            while (true) {
                ensureNotInterrupted()
                val count = input.read(buffer)
                ensureNotInterrupted()
                if (count < 0) break
                if (count == 0) continue
                if (count > limits.maxArchiveBytes - copied) BackupValidation.fail("ZIP 输入超过大小限制。")
                copied += count
                output.write(buffer, 0, count)
                ensureNotInterrupted()
            }
        }
        val entries = ZipHeaders.read(archive, limits)
        val payload = File(destination, "package")
        Files.createDirectory(payload.toPath())
        var written = 0L
        ZipFile(archive).use { zip ->
            val zipEntries = zip.entries().toList()
            if (zipEntries.size != entries.size) BackupValidation.fail("ZIP 文件目录不一致。")
            for ((index, entry) in zipEntries.withIndex()) {
                ensureNotInterrupted()
                val expected = entries[index]
                if (entry.name != expected.name || entry.size != expected.size || entry.crc != expected.crc ||
                    entry.method != expected.method || entry.isDirectory != expected.directory
                ) BackupValidation.fail("ZIP 条目与目录信息不一致。")
                val path = BackupValidation.path(entry.name.removeSuffix("/"))
                val target = File(payload, path)
                checkAncestors(target)
                if (expected.directory) {
                    Files.createDirectories(target.toPath())
                    zip.getInputStream(entry).use { source ->
                        ensureNotInterrupted()
                        val byte = source.read()
                        ensureNotInterrupted()
                        if (byte != -1 || expected.crc != 0L) BackupValidation.fail("ZIP 目录条目损坏。")
                    }
                    continue
                }
                Files.createDirectories(target.parentFile!!.toPath())
                val perFileLimit = if (target.name == BackupValidation.MANIFEST) limits.maxManifestBytes else limits.maxBytes
                var fileBytes = 0L
                val crc = CRC32()
                zip.getInputStream(entry).use { source ->
                    Files.newOutputStream(target.toPath(), CREATE_NEW, WRITE).use { output ->
                        val buffer = ByteArray(CHUNK_SIZE)
                        while (true) {
                            ensureNotInterrupted()
                            val count = source.read(buffer)
                            ensureNotInterrupted()
                            if (count < 0) break
                            if (count == 0) continue
                            if (count > perFileLimit - fileBytes || count > limits.maxBytes - written ||
                                count > expected.size - fileBytes
                            ) BackupValidation.fail("ZIP 实际解压大小超过声明或限制。")
                            fileBytes += count
                            written += count
                            crc.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                            ensureNotInterrupted()
                        }
                    }
                }
                if (fileBytes != expected.size || crc.value != expected.crc) BackupValidation.fail("ZIP 大小或 CRC 校验失败。")
            }
        }
        ensureNotInterrupted()
        return validateDirectory(payload, limits)
    }

    internal fun validateDirectory(directory: File, limits: BackupReadLimits): PreparedBackup {
        ensureNotInterrupted()
        checkAncestors(directory)
        if (!directoryAttributes(directory).isDirectory) BackupValidation.fail("备份根目录无效。")
        val root = if (Files.exists(File(directory, BackupValidation.MANIFEST).toPath(), NOFOLLOW_LINKS)) directory else {
            val top = children(directory)
            if (top.size != 1 || !directoryAttributes(top.single()).isDirectory) {
                BackupValidation.fail("备份必须位于根目录或单一顶层文件夹内。")
            }
            top.single()
        }
        val files = linkedMapOf<String, File>()
        val pending = ArrayDeque<File>().apply { add(root) }
        var count = 0
        var bytes = 0L
        while (pending.isNotEmpty()) {
            ensureNotInterrupted()
            val current = pending.removeLast()
            for (file in children(current)) {
                ensureNotInterrupted()
                if (++count > limits.maxFiles) BackupValidation.fail("备份文件/目录项超过 10000 限制。")
                val attrs = directoryAttributes(file)
                val relative = BackupValidation.path(root.toPath().relativize(file.toPath()).toString().replace(File.separatorChar, '/'))
                if (attrs.isDirectory) pending.add(file) else {
                    if (!attrs.isRegularFile) BackupValidation.fail("备份包含非常规文件或符号链接。")
                    if (attrs.size() > limits.maxBytes - bytes) BackupValidation.fail("备份总大小超过 2 GiB 限制。")
                    bytes += attrs.size()
                    files[relative] = file
                }
            }
        }
        val manifestFile = files[BackupValidation.MANIFEST] ?: BackupValidation.fail("备份缺少 manifest.json。")
        val manifest = readManifest(manifestFile, limits.maxManifestBytes)
        ensureNotInterrupted()
        val content = IosBackupDecoder.decode(manifest)
        ensureNotInterrupted()
        val expected = content.resources.mapTo(hashSetOf()) { it.path }.apply { add(BackupValidation.MANIFEST) }
        // Explicit strict policy, including .DS_Store and __MACOSX sidecars.
        if (files.keys != expected) BackupValidation.fail("备份资源缺失或包含 manifest 未声明的文件。")
        for (resource in content.resources) {
            ensureNotInterrupted()
            val file = files.getValue(resource.path)
            checkAncestors(file)
            if (directoryAttributes(file).size() != resource.byteCount) BackupValidation.fail("备份资源字节数不一致。")
            val digest = MessageDigest.getInstance("SHA-256")
            var actual = 0L
            Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { stream ->
                val buffer = ByteArray(CHUNK_SIZE)
                while (true) {
                    ensureNotInterrupted()
                    val size = stream.read(buffer)
                    ensureNotInterrupted()
                    if (size < 0) break
                    if (size == 0) continue
                    if (size > resource.byteCount - actual) BackupValidation.fail("备份资源字节数发生变化。")
                    actual += size
                    digest.update(buffer, 0, size)
                    ensureNotInterrupted()
                }
            }
            if (actual != resource.byteCount || !digest.digest().contentEquals(hexBytes(resource.sha256))) {
                BackupValidation.fail("备份资源 SHA-256 或字节数校验失败。")
            }
        }
        ensureNotInterrupted()
        return PreparedBackup(root, BackupResourceDecoder.decode(root, content))
    }

    private fun readManifest(file: File, limit: Long): ByteArray {
        if (directoryAttributes(file).size() > limit) BackupValidation.fail("manifest 超过 16 MiB 限制。")
        Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(CHUNK_SIZE)
            while (true) {
                ensureNotInterrupted()
                val count = input.read(buffer)
                ensureNotInterrupted()
                if (count < 0) break
                if (count == 0) continue
                if (count > limit - output.size()) BackupValidation.fail("manifest 超过 16 MiB 限制。")
                output.write(buffer, 0, count)
                ensureNotInterrupted()
            }
            return output.toByteArray()
        }
    }

    private fun hexBytes(hash: String): ByteArray = ByteArray(32) { index -> hash.substring(index * 2, index * 2 + 2).toInt(16).toByte() }

    private fun children(directory: File): List<File> {
        ensureNotInterrupted()
        // Stream the inventory rather than allocating an unbounded File.listFiles() array.
        return Files.newDirectoryStream(directory.toPath()).use { stream ->
            val result = ArrayList<File>()
            for (path in stream) {
                ensureNotInterrupted()
                if (result.size >= BackupValidation.MAX_FILES) BackupValidation.fail("备份目录项超过 10000 限制。")
                result += path.toFile()
            }
            result
        }
    }

    private fun directoryAttributes(file: File): BasicFileAttributes {
        ensureNotInterrupted()
        val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (attrs.isSymbolicLink) BackupValidation.fail("备份路径包含符号链接。")
        return attrs
    }

    private fun checkAncestors(file: File) {
        val absolute = file.toPath().toAbsolutePath()
        // Normalize only for comparison; never normalize away traversal before validating it.
        if (absolute != absolute.normalize()) BackupValidation.fail("备份路径包含非规范组件。")
        var current = absolute.root
        for (component in absolute) {
            ensureNotInterrupted()
            current = current.resolve(component)
            if (Files.isSymbolicLink(current)) BackupValidation.fail("备份路径包含符号链接目录。")
            if (current != absolute && Files.exists(current, NOFOLLOW_LINKS) && !Files.isDirectory(current, NOFOLLOW_LINKS)) {
                BackupValidation.fail("备份父路径不是目录。")
            }
        }
    }

    private const val CHUNK_SIZE = 64 * 1024
}

/** Smaller limits exercise real streaming limits in tests without writing multi-gigabyte fixtures. */
internal data class BackupReadLimits(
    val maxFiles: Int = BackupValidation.MAX_FILES,
    val maxManifestBytes: Long = BackupValidation.MAX_MANIFEST,
    val maxBytes: Long = BackupValidation.MAX_BYTES,
    val maxArchiveBytes: Long = BackupValidation.MAX_BYTES + 64L * 1024 * 1024,
)

/** ZipInputStream/ZipEntry do not expose Unix symlink bits. Check the central directory first. */
private object ZipHeaders {
    data class Entry(val name: String, val directory: Boolean, val size: Long, val crc: Long, val method: Int)

    fun read(file: File, limits: BackupReadLimits): List<Entry> = RandomAccessFile(file, "r").use { zip ->
        BackupPackageReader.ensureNotInterrupted()
        val length = zip.length()
        if (length < 22) BackupValidation.fail("ZIP 文件不完整。")
        val tailSize = minOf(length, 65_557).toInt()
        val tail = ByteArray(tailSize)
        zip.seek(length - tailSize)
        readFully(zip, tail)
        BackupPackageReader.ensureNotInterrupted()
        val end = (tailSize - 22 downTo 0).firstOrNull { index ->
            u32(tail, index) == 0x06054b50L && index + 22 + u16(tail, index + 20) == tailSize
        } ?: BackupValidation.fail("ZIP 缺少完整的目录结束记录。")
        val count = u16(tail, end + 10)
        val centralSize = u32(tail, end + 12)
        val centralOffset = u32(tail, end + 16)
        val endOffset = length - tailSize + end
        if (u16(tail, end + 4) != 0 || u16(tail, end + 6) != 0 || u16(tail, end + 8) != count ||
            count == 65_535 || centralSize == 0xffffffffL || centralOffset == 0xffffffffL ||
            centralOffset + centralSize != endOffset
        ) BackupValidation.fail("不支持分卷、ZIP64 或目录损坏的 ZIP。")
        if (count == 0 || count > limits.maxFiles) BackupValidation.fail("ZIP 为空或文件/目录项超过 10000 限制。")
        val result = ArrayList<Entry>(count)
        val seen = hashMapOf<String, Boolean>()
        val ranges = mutableListOf<LongRange>()
        var declaredTotal = 0L
        zip.seek(centralOffset)
        repeat(count) {
            BackupPackageReader.ensureNotInterrupted()
            val header = ByteArray(46)
            readFully(zip, header)
            if (u32(header, 0) != 0x02014b50L) BackupValidation.fail("ZIP 目录条目损坏。")
            val flags = u16(header, 8)
            val method = u16(header, 10)
            val crc = u32(header, 16)
            val compressed = u32(header, 20)
            val size = u32(header, 24)
            val nameSize = u16(header, 28)
            val extraSize = u16(header, 30)
            val commentSize = u16(header, 32)
            val attrs = u32(header, 38)
            val localOffset = u32(header, 42)
            val fileType = (attrs ushr 16).toInt() and 0xf000
            if (fileType !in setOf(0, 0x8000, 0x4000) || flags and 1 != 0 || method !in setOf(0, 8) ||
                u16(header, 34) != 0 || compressed == 0xffffffffL || size == 0xffffffffL || localOffset >= centralOffset
            ) BackupValidation.fail("ZIP 包含符号链接、特殊文件、加密或不支持的条目。")
            val nameBytes = ByteArray(nameSize)
            readFully(zip, nameBytes)
            val name = try {
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(nameBytes)).toString()
            } catch (_: Exception) { BackupValidation.fail("ZIP 文件名不是有效 UTF-8。") }
            val directory = name.endsWith('/')
            if ((fileType == 0x4000 || attrs and 0x10L != 0L) && !directory || fileType == 0x8000 && directory) {
                BackupValidation.fail("ZIP 文件与目录类型冲突。")
            }
            val path = BackupValidation.path(name.removeSuffix("/"))
            if (seen.put(path, directory) != null) BackupValidation.fail("ZIP 包含重复路径。")
            if (directory && (size != 0L || compressed != 0L && method == 0)) BackupValidation.fail("ZIP 目录包含文件数据。")
            if (size > limits.maxBytes - declaredTotal) BackupValidation.fail("ZIP 声明解压大小超过 2 GiB 限制。")
            declaredTotal += size
            if (path.substringAfterLast('/') == BackupValidation.MANIFEST && size > limits.maxManifestBytes) {
                BackupValidation.fail("manifest 超过 16 MiB 限制。")
            }
            val next = zip.filePointer + extraSize + commentSize
            if (next > centralOffset + centralSize) BackupValidation.fail("ZIP 目录越界。")
            // Compare local names and metadata too: a traversal hidden only in a local header fails.
            zip.seek(localOffset)
            val local = ByteArray(30)
            readFully(zip, local)
            if (u32(local, 0) != 0x04034b50L || u16(local, 6) != flags || u16(local, 8) != method ||
                u16(local, 26) != nameSize
            ) BackupValidation.fail("ZIP 本地条目与中央目录不一致。")
            val localName = ByteArray(nameSize)
            readFully(zip, localName)
            if (!localName.contentEquals(nameBytes)) BackupValidation.fail("ZIP 本地路径与中央目录不一致。")
            if (flags and 8 == 0 && (u32(local, 14) != crc || u32(local, 18) != compressed || u32(local, 22) != size)) {
                BackupValidation.fail("ZIP 本地大小或 CRC 与中央目录不一致。")
            }
            val dataEnd = zip.filePointer + u16(local, 28) + compressed
            if (dataEnd > centralOffset) BackupValidation.fail("ZIP 条目数据越界。")
            var recordEnd = dataEnd
            if (flags and 8 != 0) {
                zip.seek(dataEnd)
                val first = ByteArray(4)
                readFully(zip, first)
                val signed = u32(first, 0) == 0x08074b50L
                val descriptor = ByteArray(if (signed) 12 else 8)
                readFully(zip, descriptor)
                val descriptorCrc = if (signed) u32(descriptor, 0) else u32(first, 0)
                val descriptorCompressed = u32(descriptor, if (signed) 4 else 0)
                val descriptorSize = u32(descriptor, if (signed) 8 else 4)
                if (descriptorCrc != crc || descriptorCompressed != compressed || descriptorSize != size) {
                    BackupValidation.fail("ZIP 数据描述符损坏或使用了 ZIP64。")
                }
                recordEnd = zip.filePointer
                if (recordEnd > centralOffset) BackupValidation.fail("ZIP 数据描述符越界。")
            }
            ranges += localOffset until recordEnd
            result += Entry(name, directory, size, crc, method)
            zip.seek(next)
            BackupPackageReader.ensureNotInterrupted()
        }
        if (zip.filePointer != centralOffset + centralSize) BackupValidation.fail("ZIP 目录长度不一致。")
        val sortedRanges = ranges.sortedBy { it.first }
        if (sortedRanges.first().first != 0L || sortedRanges.last().last + 1 != centralOffset ||
            sortedRanges.zipWithNext().any { (first, second) -> first.last + 1 != second.first }
        ) {
            BackupValidation.fail("ZIP 条目数据重叠或包含目录未声明的数据。")
        }
        // Reject a file used as another entry's parent, independent of entry order.
        for ((path, _) in seen) {
            BackupPackageReader.ensureNotInterrupted()
            var parent = path.substringBeforeLast('/', "")
            while (parent.isNotEmpty()) {
                if (seen[parent] == false) BackupValidation.fail("ZIP 文件与目录路径冲突。")
                parent = parent.substringBeforeLast('/', "")
            }
        }
        result
    }

    private fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 255) or ((bytes[offset + 1].toInt() and 255) shl 8)
    private fun u32(bytes: ByteArray, offset: Int): Long = u16(bytes, offset).toLong() or (u16(bytes, offset + 2).toLong() shl 16)

    private fun readFully(file: RandomAccessFile, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            BackupPackageReader.ensureNotInterrupted()
            val count = file.read(bytes, offset, minOf(64 * 1024, bytes.size - offset))
            BackupPackageReader.ensureNotInterrupted()
            if (count < 0) BackupValidation.fail("ZIP 头部或目录被截断。")
            if (count == 0) continue
            offset += count
        }
    }
}
