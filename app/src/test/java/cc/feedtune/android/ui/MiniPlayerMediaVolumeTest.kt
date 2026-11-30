package cc.feedtune.android.ui

import android.app.Application
import android.content.Intent
import android.media.AudioManager
import android.os.Looper
import android.provider.Settings
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAudioManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class,
    shadows = [MiniPlayerMediaVolumeTest.LimitedAudioManager::class])
@LooperMode(LooperMode.Mode.PAUSED)
class MiniPlayerMediaVolumeTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val audio get() = context.getSystemService(AudioManager::class.java)
    private val resolver get() = context.contentResolver
    private val shadow get() = shadowOf(audio) as LimitedAudioManager
    private val volumeUri get() = Settings.System.getUriFor("volume_music_speaker")
    private val volumeIntent get() = Intent("android.media.VOLUME_CHANGED_ACTION")

    @Before fun allowPrivateReceiverOnOlderAndroid() {
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
    }

    @Test fun openingRegistersBeforePublishingTheCurrentSystemVolume() {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 3, 0)
        val values = mutableListOf<MiniPlayerMediaVolume>()
        val observation = observeMiniPlayerMediaVolume(audio, context) {
            assertEquals(1, shadowOf(resolver).getContentObservers(volumeUri).size)
            assertEquals(1, shadowOf(context).getReceiversForIntent(volumeIntent).size)
            values += it
        }
        try {
            assertEquals(listOf(readMiniPlayerMediaVolume(audio)), values)
        } finally {
            observation.close()
        }
    }

    @Test fun externalVolumeChangesRefreshTheOpenPopupWithoutWritingVolume() {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 2, 0)
        val values = mutableListOf<MiniPlayerMediaVolume>()
        val observation = observeMiniPlayerMediaVolume(audio, context, values::add)
        try {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)
            val writes = shadow.writes
            notifyVolumeChanged()

            assertEquals(2, values.size)
            assertEquals(5, values.last().value)
            assertEquals(audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC), values.last().maximum)
            assertEquals("An observer must never restore a cached slider value", writes, shadow.writes)
        } finally {
            observation.close()
        }
    }

    @Test fun externalRangeChangesRefreshBothMaximumAndValue() {
        val values = mutableListOf<MiniPlayerMediaVolume>()
        val observation = observeMiniPlayerMediaVolume(audio, context, values::add)
        try {
            shadow.setStreamMaxVolume(6)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, 4, 0)
            notifyVolumeChanged()

            assertEquals(MiniPlayerMediaVolume(4, 6), values.last())
        } finally {
            observation.close()
        }
    }

    @Test fun rapidExternalChangesRefreshWithoutWaitingForSettingsPersistence() {
        val values = mutableListOf<MiniPlayerMediaVolume>()
        val observation = observeMiniPlayerMediaVolume(audio, context, values::add)
        try {
            for (value in listOf(2, 4, 2)) {
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0)
                // A stale broadcast payload must not override the actual current value.
                context.sendBroadcast(volumeIntent.putExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", 9))
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(value, values.last().value)
            }
            assertEquals("No settings notification is needed for immediate refresh", 4, values.size)
        } finally {
            observation.close()
        }
    }

    @Test fun routeAndMuteBroadcastsAlsoReadBackTheCurrentStreamState() {
        val values = mutableListOf<MiniPlayerMediaVolume>()
        val observation = observeMiniPlayerMediaVolume(audio, context, values::add)
        try {
            shadow.setStreamMaxVolume(6)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, 3, 0)
            context.sendBroadcast(Intent("android.media.STREAM_DEVICES_CHANGED_ACTION"))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(MiniPlayerMediaVolume(3, 6), values.last())

            audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            context.sendBroadcast(Intent("android.media.STREAM_MUTE_CHANGED_ACTION"))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(MiniPlayerMediaVolume(0, 6), values.last())
        } finally {
            observation.close()
        }
    }

    @Test fun sliderWriteReadsBackAcceptedVolumeAndTheRangeAfterTheWrite() {
        shadow.setStreamMaxVolume(15)
        shadow.acceptedLimit = 4
        shadow.maximumAfterWrite = 6

        val actual = setMiniPlayerMediaVolume(audio, 12f)

        assertEquals(12, shadow.lastRequested)
        assertEquals(MiniPlayerMediaVolume(4, 6), actual)
        assertEquals(readMiniPlayerMediaVolume(audio), actual)
    }

    @Test fun sliderWriteUsesTheCurrentRangeInsteadOfThePreviouslyDisplayedMaximum() {
        shadow.setStreamMaxVolume(15)
        val displayed = readMiniPlayerMediaVolume(audio)
        shadow.setStreamMaxVolume(5)

        val actual = setMiniPlayerMediaVolume(audio, displayed.maximum.toFloat())

        assertEquals(5, shadow.lastRequested)
        assertEquals(MiniPlayerMediaVolume(5, 5), actual)
        assertEquals(0, setMiniPlayerMediaVolume(audio, -2f).value)
        assertEquals(0, shadow.lastRequested)
    }

    @Test fun aRouteWithNoAdjustableRangePreservesItsActualZeroMaximum() {
        shadow.setStreamMaxVolume(0)

        assertEquals(MiniPlayerMediaVolume(0, 0), setMiniPlayerMediaVolume(audio, 9f))
        assertEquals(0, shadow.lastRequested)
    }

    @Test fun closingUnregistersAndIgnoresAlreadyQueuedCallbacks() {
        val values = mutableListOf<MiniPlayerMediaVolume>()
        val observation = observeMiniPlayerMediaVolume(audio, context, values::add)
        val observer = shadowOf(resolver).getContentObservers(volumeUri).single()
        val receiver = shadowOf(context).getReceiversForIntent(volumeIntent).single()
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 1, 0)
        observer.dispatchChange(false)

        observation.close()
        observation.close()
        receiver.onReceive(context, volumeIntent)
        shadowOf(Looper.getMainLooper()).idle()
        notifyVolumeChanged()
        context.sendBroadcast(volumeIntent)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(shadowOf(resolver).getContentObservers(volumeUri).isEmpty())
        assertTrue(shadowOf(context).getReceiversForIntent(volumeIntent).isEmpty())
        assertEquals("A callback queued before close must not reach disposed UI", 1, values.size)
    }

    @Test fun reopeningReadsChangesMadeWhileClosedAndDoesNotAccumulateObservers() {
        val oldValues = mutableListOf<MiniPlayerMediaVolume>()
        observeMiniPlayerMediaVolume(audio, context, oldValues::add).close()
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 2, 0)
        notifyVolumeChanged()
        val values = mutableListOf<MiniPlayerMediaVolume>()
        val observation = observeMiniPlayerMediaVolume(audio, context, values::add)
        try {
            assertEquals(1, oldValues.size)
            assertEquals(listOf(readMiniPlayerMediaVolume(audio)), values)
            assertEquals(1, shadowOf(resolver).getContentObservers(volumeUri).size)
            assertEquals(1, shadowOf(context).getReceiversForIntent(volumeIntent).size)
        } finally {
            observation.close()
        }
        assertTrue(shadowOf(resolver).getContentObservers(volumeUri).isEmpty())
        assertTrue(shadowOf(context).getReceiversForIntent(volumeIntent).isEmpty())
    }

    @Test fun failedInitialReadbackDoesNotLeakAnObserver() {
        val failure = IllegalStateException("Popup disposed during initial delivery")
        try {
            observeMiniPlayerMediaVolume(audio, context) { throw failure }
            fail("Expected the delivery failure")
        } catch (actual: IllegalStateException) {
            assertSame(failure, actual)
        }
        assertTrue(shadowOf(resolver).getContentObservers(volumeUri).isEmpty())
        assertTrue(shadowOf(context).getReceiversForIntent(volumeIntent).isEmpty())
    }

    private fun notifyVolumeChanged() {
        resolver.notifyChange(volumeUri, null)
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Simulate a system safe-volume cap and a route changing while accepting a write. */
    @Implements(AudioManager::class)
    class LimitedAudioManager : ShadowAudioManager() {
        var acceptedLimit = Int.MAX_VALUE
        var maximumAfterWrite: Int? = null
        var lastRequested = -1
        var writes = 0

        @Implementation
        override fun setStreamVolume(streamType: Int, index: Int, flags: Int) {
            writes++
            lastRequested = index
            maximumAfterWrite?.let { setStreamMaxVolume(it) }
            super.setStreamVolume(streamType, minOf(index, acceptedLimit), flags)
        }
    }
}
