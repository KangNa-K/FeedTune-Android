package cc.feedtune.android.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

/** The only focus owner. Neither ExoPlayer may request focus or handle noisy events. */
internal class PlaybackFocus(context: Context, private val changed: (Int) -> Unit,
    private val noisy: () -> Unit) : AutoCloseable {
    private val context = context.applicationContext
    private val manager = context.getSystemService(AudioManager::class.java)
    private var owns = false
    private var requested = false
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
        .setAcceptsDelayedFocusGain(true)
        // Always dispatch MAY_DUCK to our listener. The logical episode can change
        // between music and speech while this same focus request remains held.
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener({ change ->
            owns = change == AudioManager.AUDIOFOCUS_GAIN || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
            if (change == AudioManager.AUDIOFOCUS_LOSS) requested = false
            changed(change)
        }, Handler(Looper.getMainLooper())).build()
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) noisy()
        }
    }
    init {
        ContextCompat.registerReceiver(this.context,receiver,IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),ContextCompat.RECEIVER_NOT_EXPORTED)
    }
    fun acquire(): Int {
        if (owns) return AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (requested) return AudioManager.AUDIOFOCUS_REQUEST_DELAYED
        val result = manager.requestAudioFocus(request)
        requested = result != AudioManager.AUDIOFOCUS_REQUEST_FAILED
        owns = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return result
    }
    fun abandon() {
        if (requested || owns) manager.abandonAudioFocusRequest(request)
        requested = false; owns = false
    }
    override fun close() { abandon(); context.unregisterReceiver(receiver) }
}
