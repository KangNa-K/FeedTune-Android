package cc.feedtune.android.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk=[35],application=android.app.Application::class)
class NormalizationProcessorTest {
    private fun run(gain: Float, value: Short): Float {
        val processor=NormalizationProcessor()
        processor.configure(AudioProcessor.AudioFormat(48000,2,C.ENCODING_PCM_16BIT))
        processor.targetGain=gain;processor.flush()
        val buffer=ByteBuffer.allocateDirect(400).order(ByteOrder.nativeOrder())
        repeat(200) { buffer.putShort(value) };buffer.flip()
        processor.queueInput(buffer)
        val output=processor.output.order(ByteOrder.nativeOrder())
        assertEquals(0,buffer.remaining())
        return output.short/32768f
    }
    @Test fun quietAudioCanActuallyBeBoosted() { assertEquals(.25f,run(2f,4096),.0001f) }
    @Test fun gainOffPassesOriginalFullScaleThrough() { assertEquals(32767/32768f,run(1f,32767),.0001f) }
    @Test fun softwareGainCannotOverflowPcm() {
        assertTrue(run(4f,30000)<=AudioPolicy.CEILING)
        assertTrue(run(4f,-30000)>=-AudioPolicy.CEILING-.0001f)
    }
    @Test fun rendererReconfigurationDoesNotEraseANewerNormalizationTarget() {
        val processor=NormalizationProcessor()
        processor.configure(AudioProcessor.AudioFormat(22050,2,C.ENCODING_PCM_16BIT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        processor.targetGain=2f
        // A standby stream is reconfigured after the application has armed it.
        processor.reset()
        processor.configure(AudioProcessor.AudioFormat(48000,2,C.ENCODING_PCM_16BIT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        val input=ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        input.putShort(4096).putShort(4096).flip()
        processor.queueInput(input)
        assertEquals(.25f,processor.output.order(ByteOrder.nativeOrder()).short/32768f,.0001f)
        processor.reset()
    }
}
