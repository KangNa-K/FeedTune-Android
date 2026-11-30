package cc.feedtune.android.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.ContextCompat
import kotlin.math.roundToInt

internal data class MiniPlayerMediaVolume(val value: Int = 0, val maximum: Int = 1)

internal fun readMiniPlayerMediaVolume(audio: AudioManager): MiniPlayerMediaVolume {
    val maximum = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(0)
    val value = audio.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, maximum)
    return MiniPlayerMediaVolume(value, maximum)
}

internal fun setMiniPlayerMediaVolume(audio: AudioManager, requested: Float): MiniPlayerMediaVolume {
    // The route (and its range) may have changed since the slider was last drawn.
    val maximum = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(0)
    audio.setStreamVolume(AudioManager.STREAM_MUSIC, requested.roundToInt().coerceIn(0, maximum), 0)
    // Safe-volume limits and fixed-volume routes can accept a different value.
    return readMiniPlayerMediaVolume(audio)
}

internal fun observeMiniPlayerMediaVolume(
    audio: AudioManager,
    context: Context,
    onChanged: (MiniPlayerMediaVolume) -> Unit,
): AutoCloseable {
    val resolver = context.contentResolver
    var closed = false
    val handler = Handler(Looper.getMainLooper())
    fun refresh() {
        // Unregistering does not remove callbacks already queued on the handler.
        if (!closed) onChanged(readMiniPlayerMediaVolume(audio))
    }
    val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            refresh()
        }
    }
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refresh()
        }
    }
    // Volume settings have device-specific suffixes; read AudioManager rather than
    // the setting's stored value, which may describe a different output route.
    resolver.registerContentObserver(Settings.System.CONTENT_URI, true, observer)
    var receiverRegistered = false
    try {
        // AudioManager has no public stream-volume listener. Its system broadcasts
        // notify immediately, even when deferred settings persistence coalesces writes.
        // Treat them only as refresh hints; never use their cached volume extras.
        val filter = IntentFilter().apply {
            addAction("android.media.VOLUME_CHANGED_ACTION")
            addAction("android.media.STREAM_MUTE_CHANGED_ACTION")
            addAction("android.media.STREAM_DEVICES_CHANGED_ACTION")
        }
        ContextCompat.registerReceiver(context, receiver, filter, null, handler, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
        // Register first so an external change cannot be lost between read and listen.
        refresh()
    } catch (failure: Throwable) {
        closed = true
        if (receiverRegistered) context.unregisterReceiver(receiver)
        resolver.unregisterContentObserver(observer)
        throw failure
    }
    return AutoCloseable {
        if (!closed) {
            closed = true
            try {
                context.unregisterReceiver(receiver)
            } finally {
                resolver.unregisterContentObserver(observer)
            }
        }
    }
}
