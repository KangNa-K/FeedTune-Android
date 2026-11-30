package cc.feedtune.android.playback

import cc.feedtune.android.data.BilibiliChapterSource
import cc.feedtune.android.data.BilibiliSponsorSegment
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32

internal data class SponsorCacheHit(val segments: List<BilibiliSponsorSegment>, val fresh: Boolean)

/** Public markers only: no URLs, cookies, account identity or library identifiers.
 * The service supplies a file in noBackupFilesDir, outside exports and OS backup.
 * Read/write on an IO dispatcher. Newest successful queries win the 64 slots;
 * reads never extend expiry, including while offline or after process recreation.
 */
internal class SponsorSegmentCache(private val file: File, private val now: () -> Long = System::currentTimeMillis) {
    private data class Entry(val fetchedAt: Long, val segments: List<BilibiliSponsorSegment>)
    private var entries: LinkedHashMap<BilibiliChapterSource, Entry>? = null

    @Synchronized fun lookup(source: BilibiliChapterSource): SponsorCacheHit? {
        val entry = loaded()[source] ?: return null
        val age = age(entry, now()) ?: return null
        val fresh = age < if (entry.segments.isEmpty()) EMPTY_TTL_MS else FRESH_TTL_MS
        return SponsorCacheHit(entry.segments.toList(), fresh)
    }

    /** Call only for a successful response, including a successful empty result.
     * Network failures never enter this path. Atomic replacement leaves both the
     * previous file and in-memory entries intact if persistence fails.
     */
    @Synchronized @Throws(IOException::class)
    fun recordSuccess(source: BilibiliChapterSource, segments: List<BilibiliSponsorSegment>) {
        if (segments.size > MAX_SEGMENTS) throw IOException("Too many sponsor markers to cache")
        val timestamp = now()
        if (timestamp < 0) throw IOException("Invalid sponsor cache clock")
        val next = LinkedHashMap(loaded().filterValues { age(it, timestamp) != null })
        next.remove(source)
        next[source] = Entry(timestamp, BilibiliSponsorSegment.normalize(segments).toList())
        while (next.size > MAX_ENTRIES) next.remove(next.keys.first())
        write(next)
        entries = next
    }

    private fun age(entry: Entry, timestamp: Long): Long? {
        // A clock rollback/future timestamp must not turn stale data fresh forever.
        if (timestamp < entry.fetchedAt || entry.fetchedAt < 0) return null
        val age = timestamp - entry.fetchedAt
        return age.takeIf { it < if (entry.segments.isEmpty()) EMPTY_TTL_MS else RETAIN_TTL_MS }
    }

    private fun loaded(): LinkedHashMap<BilibiliChapterSource, Entry> = entries ?: read().also { entries = it }

    private fun read(): LinkedHashMap<BilibiliChapterSource, Entry> = try {
        val length = file.length()
        if (length !in 20..MAX_FILE_BYTES.toLong()) throw IOException("Invalid sponsor cache size")
        val payload = DataInputStream(file.inputStream().buffered()).use { input ->
            if (input.readInt() != MAGIC || input.readInt() != VERSION) throw IOException("Unknown sponsor cache format")
            val size = input.readInt()
            if (size < 4 || size.toLong() + 20 != length) throw IOException("Invalid sponsor cache payload")
            val bytes = ByteArray(size).also(input::readFully)
            if (input.readLong() != CRC32().apply { update(bytes) }.value || input.read() != -1)
                throw IOException("Damaged sponsor cache")
            bytes
        }
        DataInputStream(ByteArrayInputStream(payload)).use { input ->
            val count = input.readInt()
            if (count !in 0..MAX_ENTRIES) throw IOException("Invalid sponsor cache count")
            val result = linkedMapOf<BilibiliChapterSource, Entry>()
            repeat(count) {
                val bvid = input.readUTF()
                val page = input.readInt()
                val cid = input.readLong()
                if (!bvid.matches(Regex("BV[0-9A-Za-z]{10}")) || page <= 0 || cid != -1L && cid <= 0)
                    throw IOException("Invalid sponsor cache identity")
                val source = BilibiliChapterSource.fromUrl("https://www.bilibili.com/video/$bvid?p=$page" +
                    if (cid == -1L) "" else "&cid=$cid") ?: throw IOException("Invalid sponsor cache source")
                val fetchedAt = input.readLong()
                val ranges = input.readInt()
                if (fetchedAt < 0 || ranges !in 0..MAX_SEGMENTS || source in result)
                    throw IOException("Invalid sponsor cache entry")
                val segments = List(ranges) { BilibiliSponsorSegment(input.readLong(), input.readLong()) }
                if (segments != BilibiliSponsorSegment.normalize(segments)) throw IOException("Invalid sponsor cache ranges")
                result[source] = Entry(fetchedAt, segments)
            }
            if (input.read() != -1) throw IOException("Unexpected sponsor cache data")
            result
        }
    } catch (_: Exception) { linkedMapOf() }

    private fun write(next: Map<BilibiliChapterSource, Entry>) {
        val payload = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeInt(next.size)
                next.forEach { (source, entry) ->
                    output.writeUTF(source.bvid)
                    output.writeInt(source.page)
                    output.writeLong(source.cid ?: -1)
                    output.writeLong(entry.fetchedAt)
                    output.writeInt(entry.segments.size)
                    entry.segments.forEach { output.writeLong(it.startMs); output.writeLong(it.endMs) }
                }
            }
        }.toByteArray()
        if (payload.size + 20 > MAX_FILE_BYTES) throw IOException("Sponsor cache is too large")
        val parent = file.absoluteFile.parentFile ?: throw IOException("Missing sponsor cache directory")
        if (!parent.isDirectory && !parent.mkdirs()) throw IOException("Cannot create sponsor cache directory")
        val temporary = File(parent, file.name + ".tmp")
        try {
            FileOutputStream(temporary).use { stream ->
                val output = DataOutputStream(stream)
                output.writeInt(MAGIC); output.writeInt(VERSION); output.writeInt(payload.size)
                output.write(payload)
                output.writeLong(CRC32().apply { update(payload) }.value)
                output.flush()
                stream.fd.sync()
            }
            // Supported since minSdk 26; never delete a good file before replace.
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temporary.delete() }
    }

    companion object {
        const val MAX_ENTRIES = 64
        const val FRESH_TTL_MS = 24 * 60 * 60 * 1000L
        const val EMPTY_TTL_MS = 5 * 60 * 1000L
        const val RETAIN_TTL_MS = 30 * 24 * 60 * 60 * 1000L
        private const val MAX_SEGMENTS = 2048
        private const val MAX_FILE_BYTES = 3 * 1024 * 1024
        private const val MAGIC = 0x46545343 // FTSC
        private const val VERSION = 1
    }
}
