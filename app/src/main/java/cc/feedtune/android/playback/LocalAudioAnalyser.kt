package cc.feedtune.android.playback

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Process
import androidx.media3.common.MediaItem
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.DataSpec
import cc.feedtune.android.core.LibraryRepository
import kotlinx.coroutines.*
import java.io.File
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.Executors

/** Decode only existing local bytes. The cache reader has no upstream factory. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class LocalAudioAnalyser(
    private val directory: File,
    private val repository: LibraryRepository,
    private val analysisFactory: CacheDataSource.Factory,
    private val onReady: () -> Unit,
) : AutoCloseable {
    private val dispatcher = Executors.newSingleThreadExecutor { task -> Thread({
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        task.run()
    }, "FeedTune-local-analysis") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val results = object : LinkedHashMap<String, AudioAnalysis>(16,.75f,true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AudioAnalysis>?) = size > 32
    }
    private val sourceHashes = mutableMapOf<String,String>()
    private val pending = mutableSetOf<String>()
    private val attempts = mutableMapOf<String,Long>()
    // Main-thread calls only; workers return on Main before touching these maps.
    fun get(item: MediaItem?): AudioAnalysis? = item?.let { sourceHashes[sourceIdentity(it)]?.let(results::get) }
    fun select(item: MediaItem) {
        sourceHashes.remove(sourceIdentity(item))
        attempts.remove(sourceIdentity(item))
        request(item)
    }
    fun request(item: MediaItem) {
        if (!NativeAudio.available) return
        val key = sourceIdentity(item)
        if (key in pending || sourceHashes[key]?.let(results::containsKey) == true) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - (attempts[key] ?: -60_000L) < 5_000) return
        attempts[key] = now
        if (attempts.size > 128) attempts.remove(attempts.keys.first())
        pending += key
        // Capture mutable library data on Main. File decoding never consults the network.
        val episode = repository.library.value.episodes.firstOrNull { it.id == item.mediaId }
        val path = episode?.localPath
        scope.launch {
            var contentKey: String? = null
            val result = try {
                directory.mkdirs()
                localFile(item,path)?.let { (file,temporary) ->
                    try {
                        // URI/mtime are never the persistent cache identity. Stream the
                        // full file through SHA-256 off Main; include algorithm+wire versions.
                        val digest = MessageDigest.getInstance("SHA-256")
                        digest.update("CirrusAnalysis4-FeedTune2-stereoBS1770".toByteArray())
                        file.inputStream().use { input ->
                            val buffer=ByteArray(64*1024)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n=input.read(buffer)
                                if(n<0)break
                                digest.update(buffer,0,n)
                            }
                        }
                        val hash=digest.digest().joinToString("") { "%02x".format(it) }
                        contentKey=hash
                        val cacheFile=File(directory,"$hash.analysis")
                        val cached=cacheFile.takeIf { it.isFile && it.length() in 1..8_388_608 }
                            ?.readBytes()?.let(AudioAnalysis::read)
                        cached ?: decode(file)?.also { analysis ->
                            val writing=File(directory,"$hash.part")
                            writing.writeBytes(analysis.bytes)
                            if(!writing.renameTo(cacheFile)) writing.delete()
                            directory.listFiles()?.filter { it.extension=="analysis" }
                                ?.sortedByDescending { it.lastModified() }?.drop(64)?.forEach { it.delete() }
                        }
                    } finally { if(temporary)file.delete() }
                }
            } catch(cancelled: CancellationException) { throw cancelled }
            catch(_: Exception) { null }
            withContext(Dispatchers.Main.immediate) {
                pending-=key
                if(result!=null && contentKey!=null) {
                    results[contentKey!!]=result
                    sourceHashes[key]=contentKey!!
                    if(sourceHashes.size>128)sourceHashes.remove(sourceHashes.keys.first())
                }
                onReady()
            }
        }
    }
    private fun sourceIdentity(item: MediaItem): String {
        val episode = repository.library.value.episodes.firstOrNull { it.id == item.mediaId }
        val uri = item.localConfiguration?.uri
        val file = episode?.localPath?.let(::File) ?: uri?.takeIf { it.scheme == "file" }?.path?.let(::File)
        val identity = "source|${item.mediaId}|${item.localConfiguration?.uri}|${file?.absolutePath}|${file?.length()}|${file?.lastModified()}"
        return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") { "%02x".format(it) }
    }
    private suspend fun localFile(item: MediaItem, path: String?): Pair<File,Boolean>? {
        path?.let(::File)?.takeIf { it.isFile && it.length()>0 }?.let { return it to false }
        val uri = item.localConfiguration?.uri ?: return null
        if (uri.scheme == "file") return uri.path?.let(::File)?.takeIf { it.isFile }?.let { it to false }
        if (uri.scheme !in listOf("http","https")) return null
        val cache = analysisFactory.cache ?: return null
        val key = item.localConfiguration?.customCacheKey ?: uri.toString()
        val length = ContentMetadata.getContentLength(cache.getContentMetadata(key))
        if (length <= 0 || length > 512L*1024*1024 || !cache.isCached(key,0,length)) return null
        val file = File(directory,"cache-${MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).take(8).joinToString("") { "%02x".format(it) }}.audio")
        val source = CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(null).createDataSource()
        try {
            source.open(DataSpec.Builder().setUri(uri).setKey(key).setLength(length).build())
            file.outputStream().use { output ->
                val buffer = ByteArray(64*1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = source.read(buffer,0,buffer.size)
                    if (n == -1) break
                    output.write(buffer,0,n)
                }
            }
            return if (file.length() == length) file to true else { file.delete(); null }
        } catch (e: Exception) { file.delete(); throw e }
        finally { source.close() }
    }
    private suspend fun decode(file: File): AudioAnalysis? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var handle = 0L
        try {
            extractor.setDataSource(file.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return null
            val format = extractor.getTrackFormat(track)
            if (format.containsKey(MediaFormat.KEY_DURATION) && format.getLong(MediaFormat.KEY_DURATION) > 2*60*60*1_000_000L) return null
            // BS.1770 port is stereo. Unsupported layouts fall back without false measurement.
            if (format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) !in 1..2) return null
            extractor.selectTrack(track)
            if (format.getString(MediaFormat.KEY_MIME)=="audio/raw") return decodeRaw(extractor,format)
            val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = decoder
            decoder.configure(format,null,null,0); decoder.start()
            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            var inputEnded = false
            var outputEnded = false
            var lastOutput = android.os.SystemClock.elapsedRealtime()
            val info = MediaCodec.BufferInfo()
            var samples = 0L
            while (!outputEnded) {
                currentCoroutineContext().ensureActive()
                if (!inputEnded) {
                    val index = decoder.dequeueInputBuffer(5_000)
                    if (index >= 0) {
                        val buffer = decoder.getInputBuffer(index)!!
                        val count = extractor.readSampleData(buffer,0)
                        if (count < 0) { decoder.queueInputBuffer(index,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputEnded = true }
                        else { decoder.queueInputBuffer(index,0,count,extractor.sampleTime,0); extractor.advance() }
                    }
                }
                val index = decoder.dequeueOutputBuffer(info,5_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val output = decoder.outputFormat
                    val newRate = output.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (handle != 0L && newRate != rate) return null
                    rate = newRate; channels = output.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    if (channels !in 1..2) return null
                    encoding = if (output.containsKey(MediaFormat.KEY_PCM_ENCODING)) output.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                    if (encoding != AudioFormat.ENCODING_PCM_16BIT && encoding != AudioFormat.ENCODING_PCM_FLOAT) return null
                } else if (index >= 0) {
                    try {
                        if (handle == 0L) { handle = NativeAudio.create(rate); if (handle == 0L) return null }
                        val buffer = decoder.getOutputBuffer(index)!!.order(ByteOrder.nativeOrder())
                        buffer.position(info.offset); buffer.limit(info.offset+info.size)
                        val bytesPerSample = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
                        val frames = info.size / bytesPerSample / channels
                        // Mono is duplicated with -3 dB per channel to preserve mono energy.
                        val stereo = FloatArray(frames*2)
                        for (i in 0 until frames) {
                            fun sample() = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) buffer.float else buffer.short/32768f
                            val left = sample()
                            val right = if (channels == 2) sample() else left
                            val weight = if (channels == 1) .70710677f else 1f
                            stereo[i*2] = left*weight; stereo[i*2+1] = right*weight
                        }
                        NativeAudio.add(handle,stereo,frames)
                        samples += frames
                        if (samples > rate.toLong()*2*60*60) return null
                        lastOutput = android.os.SystemClock.elapsedRealtime()
                        outputEnded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    } finally { decoder.releaseOutputBuffer(index,false) }
                }
                if (android.os.SystemClock.elapsedRealtime()-lastOutput > 15_000) return null
                yield()
            }
            val bytes = NativeAudio.finish(handle,true,if (channels==1) 1.41421356f else 1f) ?: return null
            val result = AudioAnalysis.read(bytes) ?: return null
            // Reject truncated decodes even when the platform reports an EOS.
            val expected = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION)/1000 else result.durationMs
            return result.takeIf { kotlin.math.abs(it.durationMs-expected) <= maxOf(500L,expected/100) }
        } finally {
            if (handle != 0L) NativeAudio.destroy(handle)
            runCatching { codec?.stop() }; codec?.release(); extractor.release()
        }
    }
    private suspend fun decodeRaw(extractor: MediaExtractor,format: MediaFormat): AudioAnalysis? {
        val rate=format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels=format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val encoding=if(format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
        if(channels !in 1..2 || encoding !in listOf(AudioFormat.ENCODING_PCM_16BIT,AudioFormat.ENCODING_PCM_FLOAT))return null
        val handle=NativeAudio.create(rate)
        if(handle==0L)return null
        try {
            val buffer=java.nio.ByteBuffer.allocateDirect(512*1024).order(ByteOrder.nativeOrder())
            var framesRead=0L
            while(true) {
                currentCoroutineContext().ensureActive()
                buffer.clear()
                val n=extractor.readSampleData(buffer,0)
                if(n<0)break
                buffer.position(0);buffer.limit(n)
                val frames=n/(if(encoding==AudioFormat.ENCODING_PCM_FLOAT)4 else 2)/channels
                val samples=FloatArray(frames*2)
                for(i in 0 until frames) {
                    fun sample()=if(encoding==AudioFormat.ENCODING_PCM_FLOAT)buffer.float else buffer.short/32768f
                    val left=sample();val right=if(channels==2)sample() else left
                    val weight=if(channels==1).70710677f else 1f
                    samples[2*i]=left*weight;samples[2*i+1]=right*weight
                }
                NativeAudio.add(handle,samples,frames)
                framesRead+=frames
                if(framesRead>rate.toLong()*2*60*60)return null
                if(!extractor.advance())break
                yield()
            }
            val result=NativeAudio.finish(handle,true,if(channels==1)1.41421356f else 1f)?.let(AudioAnalysis::read) ?: return null
            val expected=if(format.containsKey(MediaFormat.KEY_DURATION))format.getLong(MediaFormat.KEY_DURATION)/1000 else result.durationMs
            return result.takeIf { kotlin.math.abs(it.durationMs-expected)<=maxOf(500L,expected/100) }
        } finally { NativeAudio.destroy(handle) }
    }
    override fun close() { scope.cancel(); dispatcher.close() }
}
