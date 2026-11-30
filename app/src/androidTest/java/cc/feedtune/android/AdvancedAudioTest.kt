package cc.feedtune.android

import android.content.ComponentName
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.Bundle
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.playback.PlaybackService
import cc.feedtune.android.settings.AppSettings
import cc.feedtune.android.settings.TrackTransition
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.*

/** Real generated stereo music -> HTTP RSS -> repository -> service -> two ExoPlayer sinks.
 * active_audio_decks counts playing, nonzero-volume decks, not scheduled transitions.
 * Run independently of FirstPlaybackTest's optional force-stop/restore fixture.
 */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class AdvancedAudioTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application as FeedTuneApplication
    private lateinit var fixture: AdvancedMusicFixture
    private lateinit var original: AppSettings
    private lateinit var episodes: List<Episode>
    private lateinit var controller: MediaController
    private val observed = CopyOnWriteArrayList<String>()
    private val extraHistory = CopyOnWriteArrayList<String>()
    private val files = mutableListOf<File>()

    @Before fun start() {
        fixture=AdvancedMusicFixture()
        original=app.settings.settings.value
        app.settings.update { it.copy(transition=TrackTransition.CROSSFADE,crossfadeSeconds=4,
            normalizeVolume=false,defaultSpeed=1f,resumeOnStart=false) }
        waitFor(5000) { app.settings.settings.value.transition==TrackTransition.CROSSFADE && app.settings.settings.value.crossfadeSeconds==4 }
        runBlocking { app.repository.importFeed("${fixture.url}/music.xml",PlaybackMode.MUSIC) }
        waitFor(10000) { app.repository.library.value.episodes.count { it.audioUrl.startsWith(fixture.url) }==3 }
        episodes=app.repository.library.value.episodes.filter { it.audioUrl.startsWith(fixture.url) }.sortedBy { it.title }
        // The RSS is real HTTP. Durable WAVs also exercise analysis without network IO.
        runBlocking {
            episodes.forEachIndexed { index,episode ->
                val file=File(app.cacheDir,"advanced-${fixture.port}-$index.wav")
                file.writeBytes(fixture.audio[index]); files+=file
                app.repository.setDownloadedFile(episode.id,file.absolutePath)
            }
        }
        waitFor(5000) { app.repository.library.value.episodes.filter { it.audioUrl.startsWith(fixture.url) }.all { it.localPath!=null } }
        episodes=episodes.map { e -> app.repository.library.value.episodes.first { it.id==e.id } }
        lateinit var future: com.google.common.util.concurrent.ListenableFuture<MediaController>
        onMain {
            future=MediaController.Builder(compose.activity,SessionToken(compose.activity,
                ComponentName(compose.activity,PlaybackService::class.java)))
                .setListener(object : MediaController.Listener {
                    override fun onExtrasChanged(controller: MediaController, extras: Bundle) {
                        extraHistory.add("${android.os.SystemClock.elapsedRealtime()}: decks=${extras.getInt("active_audio_decks",-1)}, " +
                            "status=${extras.getString("transition_status")}, item=${controller.currentMediaItem?.mediaId}, " +
                            "alignment=${if(extras.containsKey("beat_alignment_ms"))extras.getLong("beat_alignment_ms") else null}, " +
                            "${extras.getString("transition_detail")}")
                        if(extraHistory.size>80)extraHistory.removeAt(0)
                    }
                }).buildAsync()
        }
        controller=future.get(15,TimeUnit.SECONDS)
        onMain {
            controller.addListener(object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                    mediaItem?.mediaId?.let(observed::add)
                }
            })
            app.playback.setShuffle(false); app.playback.setRepeatMode(Player.REPEAT_MODE_OFF)
            app.playback.play(episodes[0],episodes)
        }
        waitFor(15000) { app.playback.state.value.isPlaying && app.playback.state.value.durationMs>0 }
    }
    @After fun cleanUp() {
        if (::controller.isInitialized) onMain {
            controller.pause(); controller.clearMediaItems(); controller.release()
        }
        if (::original.isInitialized) {
            app.settings.update { original }
            waitFor(5000) { app.settings.settings.value==original }
        }
        if (::fixture.isInitialized) {
            runBlocking { app.repository.library.value.feeds.filter { it.sourceUrl.startsWith(fixture.url) }
                .forEach { app.repository.deleteFeed(it.id) } }
            fixture.close()
        }
        files.forEach(File::delete)
    }
    @Test fun actualOverlapMakesExactlyOneLogicalHandoff() {
        val expected=episodes.map(Episode::id)
        onMain { app.playback.seekTo(13_000) }
        waitFor(12000) { audibleDecks()==2 && app.playback.state.value.transitionStatus.contains("交叉淡化") }
        assertEquals(expected,app.playback.state.value.queueIds)
        waitFor(10000) { app.playback.state.value.episodeId==episodes[1].id }
        waitFor(8000) { audibleDecks()==1 }
        // Listen beyond the old deck's end. It must never auto-advance the logical queue.
        val position=app.playback.state.value.positionMs
        waitFor(5000) { app.playback.state.value.positionMs>position+1200 }
        assertEquals(episodes[1].id,app.playback.state.value.episodeId)
        assertEquals(1,observed.count { it==episodes[1].id })
        assertEquals(0,observed.count { it==episodes[2].id })
        assertEquals(expected,app.playback.state.value.queueIds)
        assertNull(app.playback.state.value.error)
    }
    @Test fun pauseSeekReorderAndClearCancelTheOldOverlap() {
        onMain { app.playback.seekTo(13_000) }
        waitFor(12000) { audibleDecks()==2 }
        onMain { app.playback.toggle() }
        waitFor(5000) { !app.playback.state.value.isPlaying && audibleDecks()==0 }
        val logical=app.playback.state.value.episodeId
        onMain { app.playback.seekTo(0); app.playback.moveQueueItem(1,2); app.playback.setShuffle(true); app.playback.setRepeatMode(Player.REPEAT_MODE_ALL) }
        waitFor(5000) { app.playback.state.value.shuffle && app.playback.state.value.repeatMode==Player.REPEAT_MODE_ALL &&
            app.playback.state.value.queueIds==listOf(episodes[0].id,episodes[2].id,episodes[1].id) }
        assertEquals(logical,app.playback.state.value.episodeId)
        onMain { app.playback.setShuffle(false); app.playback.clearUpcoming(); app.playback.toggle() }
        waitFor(8000) { app.playback.state.value.isPlaying && audibleDecks()==1 }
        assertEquals(listOf(episodes[0].id),app.playback.state.value.queueIds)
        val position=app.playback.state.value.positionMs
        waitFor(5000) { app.playback.state.value.positionMs>position+1000 }
        assertEquals(episodes[0].id,app.playback.state.value.episodeId)
        assertEquals(0,observed.count { it==episodes[1].id || it==episodes[2].id })
    }
    @Test fun focusInterruptionStopsBothDecksAndDoesNotReviveAStaleFade() {
        onMain { app.playback.seekTo(13_000) }
        waitFor(12000) { audibleDecks()==2 }
        val manager=compose.activity.getSystemService(AudioManager::class.java)
        val request=AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setOnAudioFocusChangeListener({},Handler(Looper.getMainLooper())).build()
        try {
            var result=0
            onMain { result=manager.requestAudioFocus(request) }
            assertEquals("Test focus request must be granted",AudioManager.AUDIOFOCUS_REQUEST_GRANTED,result)
            waitFor(5000) { !app.playback.state.value.isPlaying && audibleDecks()==0 }
            val logical=app.playback.state.value.episodeId
            onMain { app.playback.seekTo(0); manager.abandonAudioFocusRequest(request) }
            waitFor(8000) { app.playback.state.value.isPlaying && audibleDecks()==1 }
            val before=app.playback.state.value.positionMs
            waitFor(5000) { app.playback.state.value.positionMs>before+1000 }
            assertEquals(logical,app.playback.state.value.episodeId)
            assertEquals(0,observed.count { it==episodes[1].id || it==episodes[2].id })
        } finally { onMain { manager.abandonAudioFocusRequest(request) } }
    }
    @Test fun smartAndMeasuredNormalizationUseRealLocalAudio() {
        app.settings.update { it.copy(transition=TrackTransition.SMART,normalizeVolume=true) }
        waitFor(15000) { app.playback.state.value.normalizationActive }
        onMain { app.playback.seekTo(12_000) }
        waitFor(12000) { audibleDecks()==2 }
        val status=app.playback.state.value.transitionStatus
        assertTrue("Native analysis must be in the installed build: $status",status.startsWith("智能衔接："))
        assertFalse("Must not claim analysis while using fallback: $status",status.contains("回退"))
        waitFor(8000) { app.playback.state.value.episodeId==episodes[1].id }
        assertTrue(app.playback.state.value.normalizationActive)
    }
    @Test fun nativeBeatMixRetainsRealBassAutomationAndMeasuresClockAlignment() {
        app.settings.update { it.copy(transition=TrackTransition.SMART,normalizeVolume=false) }
        runBlocking { app.repository.importFeed("${fixture.url}/beats.xml",PlaybackMode.MUSIC) }
        waitFor(10000) { app.repository.library.value.episodes.count { it.audioUrl.startsWith("${fixture.url}/beat-") }==2 }
        val beats=app.repository.library.value.episodes.filter { it.audioUrl.startsWith("${fixture.url}/beat-") }.sortedBy { it.title }
        runBlocking { beats.forEachIndexed { i,e ->
            val file=File(app.cacheDir,"advanced-beat-${fixture.port}-$i.wav")
            file.writeBytes(fixture.beatAudio[i]);files+=file
            app.repository.setDownloadedFile(e.id,file.absolutePath)
        } }
        waitFor(5000) { app.repository.library.value.episodes.filter { it.audioUrl.startsWith("${fixture.url}/beat-") }.all { it.localPath!=null } }
        val local=beats.map { e -> app.repository.library.value.episodes.first { it.id==e.id } }
        onMain { app.playback.play(local[0],local) }
        waitFor(15000) { app.playback.state.value.transitionStatus.contains("节拍混音与低频交换") }
        waitFor(35000) { audibleDecks()==2 && app.playback.state.value.transitionStatus.contains("节拍混音与低频交换") }
        waitFor(10000) {
            var aligned=false
            onMain {
                val extra=controller.sessionExtras
                aligned=extra.containsKey("beat_alignment_ms") && abs(extra.getLong("beat_alignment_ms"))<=15
            }
            aligned
        }
        waitFor(25000) { app.playback.state.value.episodeId==local[1].id }
        assertEquals(1,observed.count { it==local[1].id })
        assertEquals(local.map(Episode::id),app.playback.state.value.queueIds)
        assertNull(app.playback.state.value.error)
    }
    private fun audibleDecks(): Int {
        var count=0
        onMain { count=controller.sessionExtras.getInt("active_audio_decks",0) }
        return count
    }
    // AudioTrack/media clocks keep running while Compose waits for idleness. A fade
    // updates the main thread every 5 ms; runOnIdle can skip its entire overlap and
    // return the final one-deck value. MainSync samples without waiting for UI idle.
    private fun onMain(action: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync { action() }
    private fun waitFor(timeout: Long, condition: () -> Boolean) {
        val deadline=android.os.SystemClock.elapsedRealtime()+timeout
        while (android.os.SystemClock.elapsedRealtime()<deadline) {
            if(condition())return
            Thread.sleep(50)
        }
        assertTrue("Timed out; state=${app.playback.state.value}; extras history=${extraHistory.joinToString("\n")}",condition())
    }
}

private class AdvancedMusicFixture : AutoCloseable {
    private val server=ServerSocket(0)
    private val workers=Executors.newCachedThreadPool()
    val port get() = server.localPort
    val url="http://127.0.0.1:$port"
    val audio=List(3) { wave(it) }
    val beatAudio by lazy { List(2) { beatWave() } }
    init { workers.execute {
        while(!server.isClosed) {
            val socket=runCatching { server.accept() }.getOrNull() ?: break
            workers.execute { socket.use { runCatching { serve(it) } } }
        }
    } }
    private fun serve(socket: Socket) {
        socket.soTimeout=5000
        val input=socket.getInputStream().bufferedReader()
        val path=input.readLine()?.split(' ')?.getOrNull(1) ?: return
        val headers=mutableMapOf<String,String>()
        while(true) {
            val line=input.readLine() ?: break
            if(line.isBlank())break
            headers[line.substringBefore(':').lowercase()]=line.substringAfter(':').trim()
        }
        val feed=path.endsWith(".xml")
        val beats=path=="/beats.xml"
        val body=if(feed) ("""<?xml version="1.0"?><rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel><title>Advanced music $port</title><description>Generated chords, rhythm and measured peaks</description>"""+
            (if(beats)0..1 else 0..2).joinToString("") {
                val name=if(beats)"beat-$it" else "$it"
                val bytes=if(beats)beatAudio[it] else audio[it]
                val seconds=if(beats)40 else 18
                """<item><guid>advanced-$port-$name</guid><title>Music $it</title><itunes:duration>$seconds</itunes:duration><enclosure url="$url/$name.wav" type="audio/wav" length="${bytes.size}"/></item>""" }+
            "</channel></rss>").toByteArray() else if(path.startsWith("/beat-"))beatAudio[path.removePrefix("/beat-").substringBefore('.').toInt()] else audio[path.removePrefix("/").substringBefore('.').toInt().coerceIn(0,2)]
        val range=headers["range"]?.removePrefix("bytes=")
        val start=range?.substringBefore('-')?.toIntOrNull()?.coerceIn(0,body.size-1) ?: 0
        val end=range?.substringAfter('-',"")?.toIntOrNull()?.coerceIn(start,body.size-1) ?: body.lastIndex
        val status=if(range==null) "200 OK" else "206 Partial Content"
        val response=buildString {
            append("HTTP/1.1 $status\r\nContent-Type: ${if(feed) "application/rss+xml" else "audio/wav"}\r\n")
            append("Content-Length: ${end-start+1}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n")
            if(range!=null)append("Content-Range: bytes $start-$end/${body.size}\r\n")
            append("\r\n")
        }
        socket.getOutputStream().apply { write(response.toByteArray());write(body,start,end-start+1);flush() }
    }
    override fun close() { server.close();workers.shutdownNow() }
    private fun beatWave(): ByteArray {
        val rate=22050;val frames=rate*40
        val b=ByteBuffer.allocate(44+frames*4).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36+frames*4).put("WAVEfmt ".toByteArray())
        b.putInt(16).putShort(1).putShort(2).putInt(rate).putInt(rate*4).putShort(4).putShort(16)
        b.put("data".toByteArray()).putInt(frames*4)
        val random=java.util.Random(7)
        val chords=arrayOf(intArrayOf(60,64,67),intArrayOf(55,59,62),intArrayOf(57,60,64),intArrayOf(53,57,60))
        for(i in 0 until frames) {
            val t=i.toDouble()/rate-.5
            var value=0.0
            if(t>=0 && t<38.4) {
                val bar=(t/1.92).toInt();val beat=(t/.48).toInt()
                val beatTime=t-beat*.48
                val intoBar=t-bar*1.92
                val envelope=minOf(1.0,intoBar/.02,(1.92-intoBar)/.02)
                for(note in chords[bar%4]) {
                    val hz=440*2.0.pow((note-69)/12.0)
                    value+=.06*envelope*sin(2*PI*hz*intoBar)
                }
                if(beat%2==0)value+=.6*exp(-beatTime/.08)*sin(2*PI*(50*beatTime+3*(1-exp(-beatTime/.03))))
                else value+=.3*(random.nextDouble()*2-1)*exp(-beatTime/.05)+.2*sin(2*PI*190*beatTime)*exp(-beatTime/.04)
                val hat=t%.24
                value+=.08*(random.nextDouble()*2-1)*exp(-hat/.01)
            }
            val sample=(value*32767).toInt().coerceIn(-32768,32767).toShort()
            b.putShort(sample).putShort(sample)
        }
        return b.array()
    }
    private fun wave(track: Int): ByteArray {
        val rate=22050;val frames=rate*18
        val b=ByteBuffer.allocate(44+frames*4).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36+frames*4).put("WAVEfmt ".toByteArray())
        b.putInt(16).putShort(1).putShort(2).putInt(rate).putInt(rate*4).putShort(4).putShort(16)
        b.put("data".toByteArray()).putInt(frames*4)
        for(i in 0 until frames) {
            val t=i.toDouble()/rate
            // .2 s leading and .5 s trailing silence avoid a continuous-album plan;
            // low-amplitude triads and kick/snare impulses give real, nonzero analysis.
            val local=t-.2
            var x=0.0
            if(local>=0 && t<17.5) {
                val root=261.625565*2.0.pow(track/12.0)
                for(ratio in doubleArrayOf(1.0,1.25,1.5))x+=.035*sin(2*PI*root*ratio*local)
                val beat=local%.5
                x+=.12*exp(-beat/0.035)*sin(2*PI*65*beat)
                if(t>10.0)x*=10.0.pow(-(t-10.0)*6/20)
            }
            val sample=(x*32767).toInt().coerceIn(-32768,32767).toShort()
            b.putShort(sample).putShort(sample)
        }
        return b.array()
    }
}
