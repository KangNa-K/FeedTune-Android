package cc.feedtune.android.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import kotlin.math.abs
import kotlin.math.exp

/** Speech presence boost and low-frequency attenuation, before normalization/limiting.
 * Unity bypass is bit-exact. Per-channel state prevents stereo bleed; all filter state
 * belongs to the renderer thread and resets on a seek or stream reconfiguration.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class DialogueEnhancementProcessor : BaseAudioProcessor() {
    @Volatile var enabled = false
    private var low = FloatArray(0)
    private var high = FloatArray(0)
    private var mix = 0f
    private var lowCoefficient = 0f
    private var highCoefficient = 0f
    override fun onConfigure(input: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (input.encoding != C.ENCODING_PCM_16BIT) throw AudioProcessor.UnhandledAudioFormatException(input)
        lowCoefficient = (1 - exp(-2 * Math.PI * 180 / input.sampleRate)).toFloat()
        highCoefficient = (1 - exp(-2 * Math.PI * 3200 / input.sampleRate)).toFloat()
        return input
    }
    override fun queueInput(inputBuffer: java.nio.ByteBuffer) {
        val channels = inputAudioFormat.channelCount
        val frames = inputBuffer.remaining() / (2 * channels)
        val output = replaceOutputBuffer(frames * channels * 2)
        val step = 1f / (inputAudioFormat.sampleRate * .02f)
        repeat(frames) {
            mix += ((if (enabled) 1f else 0f) - mix).coerceIn(-step, step)
            repeat(channels) { channel ->
                val sample = inputBuffer.short
                val original = sample / 32768f
                low[channel] += lowCoefficient * (original - low[channel])
                high[channel] += highCoefficient * (original - high[channel])
                val enhanced = original - .65f * low[channel] + .5f * (high[channel] - low[channel])
                // Soft-knee limiting applies only to the enhanced path.
                val magnitude = abs(enhanced)
                val limited = if (magnitude <= .75f) enhanced else
                    kotlin.math.sign(enhanced) * (.75f + .23f * (1f - exp(-(magnitude - .75f) / .23f)))
                if (mix == 0f) output.putShort(sample) else
                    output.putShort(((original + mix * (limited - original)) * 32768f).toInt().coerceIn(-32768, 32767).toShort())
            }
        }
        output.flip()
    }
    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        low = FloatArray(inputAudioFormat.channelCount.coerceAtLeast(0))
        high = FloatArray(low.size)
        mix = if (enabled) 1f else 0f
    }
    override fun onReset() { low = FloatArray(0); high = FloatArray(0); mix = 0f }
}
