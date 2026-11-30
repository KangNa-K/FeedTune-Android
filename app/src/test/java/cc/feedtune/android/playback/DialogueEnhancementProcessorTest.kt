package cc.feedtune.android.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class DialogueEnhancementProcessorTest {
    private fun render(enabled: Boolean, samples: ShortArray, channels: Int = 1): ShortArray {
        val processor = DialogueEnhancementProcessor()
        processor.enabled = enabled
        processor.configure(AudioProcessor.AudioFormat(48000, channels, C.ENCODING_PCM_16BIT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        val input = ByteBuffer.allocateDirect(samples.size * 2).order(ByteOrder.nativeOrder())
        samples.forEach(input::putShort); input.flip()
        processor.queueInput(input)
        assertFalse(input.hasRemaining())
        val output = processor.output.order(ByteOrder.nativeOrder())
        return ShortArray(output.remaining() / 2) { output.short }
    }
    @Test fun disabledProcessorIsBitExactIncludingFullScaleStereo() {
        val samples = shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE, 1, -1, 0, 16384)
        assertArrayEquals(samples, render(false, samples, 2))
    }
    @Test fun attenuatesBassAndBoostsSpeechPresenceWithoutStereoLeak() {
        fun ratio(frequency: Int): Double {
            val original = ShortArray(48000) { (sin(2 * PI * frequency * it / 48000) * 4096).toInt().toShort() }
            val enhanced = render(true, original)
            fun rms(values: ShortArray) = sqrt(values.drop(2400).sumOf { it.toDouble().pow(2) } / (values.size - 2400))
            return rms(enhanced) / rms(original)
        }
        assertTrue(ratio(60) < .6)
        assertTrue(ratio(1500) > 1.2)
        val stereo = ShortArray(4800) { if (it % 2 == 0) 12000 else 0 }
        assertTrue(render(true, stereo, 2).filterIndexed { index, _ -> index % 2 == 1 }.all { it == 0.toShort() })
    }
    @Test fun enhancedFullScaleIsBoundedAndToggleSurvivesRendererReset() {
        val samples = ShortArray(48000) { if (it % 2 == 0) Short.MAX_VALUE else Short.MIN_VALUE }
        assertTrue(render(true, samples).all { abs(it.toInt()) <= 32113 })
        val processor = DialogueEnhancementProcessor()
        processor.enabled = true
        processor.reset()
        assertTrue(processor.enabled)
    }
}
