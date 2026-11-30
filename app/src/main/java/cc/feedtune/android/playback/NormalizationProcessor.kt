package cc.feedtune.android.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** PCM normalization and exact Cirrus automation, before Media3's speed processor.
 * Commands are immutable snapshots. All JNI DSP ownership stays on the renderer thread.
 * StreamMetadata.positionOffsetUs anchors frame 0 to media time, including after seeks.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class NormalizationProcessor : BaseAudioProcessor() {
    @Volatile var targetGain = 1f
    @Volatile var appliedGain = 1f
        private set
    @Volatile var processedPositionUs = 0L
        private set
    @Volatile var dspFailed = false
        private set
    @Volatile var transitionEnergy = 0f
        private set
    private data class Command(val plan: TransitionPlan,val incoming: Boolean)
    @Volatile private var command: Command? = null
    private var consumed: Command? = null
    private var dsp = 0L
    private var streamStartUs = 0L
    private var framesProcessed = 0L
    private var scratchIn = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())
    private var scratchOut = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())
    fun arm(plan: TransitionPlan,incoming: Boolean) {
        val existing=command
        if(existing?.incoming==incoming && existing.plan.curve?.contentEquals(plan.curve ?: doubleArrayOf())==true)return
        command=Command(plan,incoming)
    }
    fun clearTransition() { command=null; transitionEnergy=0f }
    override fun onConfigure(input: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (input.encoding != C.ENCODING_PCM_16BIT) throw AudioProcessor.UnhandledAudioFormatException(input)
        return input
    }
    private fun updateDsp() {
        val requested=command
        if(requested===consumed)return
        if(dsp!=0L)NativeAudio.destroyDsp(dsp)
        dsp=0;consumed=requested;dspFailed=false
        if(requested!=null && requested.plan.usesDsp && inputAudioFormat.channelCount in 1..2) {
            dsp=NativeAudio.createDsp(requested.plan.curve!!,requested.incoming,inputAudioFormat.sampleRate)
            dspFailed=dsp==0L
        } else if(requested!=null) dspFailed=true
    }
    override fun queueInput(inputBuffer: ByteBuffer) {
        updateDsp()
        val channels=inputAudioFormat.channelCount
        val frames=inputBuffer.remaining()/2/channels
        val output=replaceOutputBuffer(frames*channels*2)
        val target=targetGain.coerceIn(.01f,4f)
        val step=1f/(inputAudioFormat.sampleRate*channels*.02f).coerceAtLeast(1f)
        if(dsp==0L || channels !in 1..2) {
            repeat(frames*channels) {
                appliedGain+=(target-appliedGain).coerceIn(-step,step)
                val result=inputBuffer.short/32768f*appliedGain
                val bounded=if(abs(appliedGain-1f)<.00001f && target==1f)result else result.coerceIn(-AudioPolicy.CEILING,AudioPolicy.CEILING)
                output.putShort((bounded*32768f).toInt().coerceIn(-32768,32767).toShort())
            }
        } else {
            ensureScratch(frames)
            scratchIn.clear()
            for(i in 0 until frames) {
                appliedGain+=(target-appliedGain).coerceIn(-step*channels,step*channels)
                fun normalized(value: Short): Float {
                    val x=value/32768f*appliedGain
                    return if(abs(appliedGain-1f)<.00001f && target==1f)x else x.coerceIn(-AudioPolicy.CEILING,AudioPolicy.CEILING)
                }
                val left=normalized(inputBuffer.short)
                val right=if(channels==2)normalized(inputBuffer.short) else left
                scratchIn.putFloat(left);scratchIn.putFloat(right)
            }
            process(scratchIn,scratchOut,frames,framesProcessed)
            scratchOut.position(0)
            var energy=0.0
            repeat(frames) {
                val left=scratchOut.float;val right=scratchOut.float
                energy+=left*left+right*right
                output.putShort((left*32768f).toInt().coerceIn(-32768,32767).toShort())
                if(channels==2)output.putShort((right*32768f).toInt().coerceIn(-32768,32767).toShort())
            }
            transitionEnergy=if(frames>0)kotlin.math.sqrt(energy/(frames*2)).toFloat() else 0f
        }
        framesProcessed+=frames
        processedPositionUs=streamStartUs+framesProcessed*1_000_000L/inputAudioFormat.sampleRate
        output.flip()
    }
    private fun ensureScratch(frames: Int) {
        val required=frames*8
        if(scratchIn.capacity()<required) {
            scratchIn=ByteBuffer.allocateDirect(required).order(ByteOrder.nativeOrder())
            scratchOut=ByteBuffer.allocateDirect(required).order(ByteOrder.nativeOrder())
        }
    }
    private fun process(input: ByteBuffer?,output: ByteBuffer,frames: Int,offset: Long) {
        val c=consumed ?: return
        val anchorUs=(if(c.incoming)c.plan.inMs-c.plan.inDelayMs else c.plan.outMs)*1000
        val offsetFrames=(streamStartUs-anchorUs)*inputAudioFormat.sampleRate/1_000_000L+offset
        NativeAudio.processDsp(dsp,input,output,frames,inputAudioFormat.channelCount,offsetFrames)
    }
    override fun onQueueEndOfStream() {
        updateDsp()
        val c=consumed ?: return
        // Media3 drains this output before reporting ENDED. An echo must ring past the
        // source file's EOF; it cannot be represented by releasing the outgoing deck early.
        if(dsp==0L || c.incoming || c.plan.style!=4)return
        val endUs=(c.plan.outMs+c.plan.durationMs)*1000
        val frames=((endUs-processedPositionUs).coerceAtLeast(0)*inputAudioFormat.sampleRate/1_000_000L)
            .coerceAtMost(inputAudioFormat.sampleRate*4L).toInt()
        if(frames<=0)return
        ensureScratch(frames)
        process(null,scratchOut,frames,framesProcessed)
        scratchOut.position(0)
        val output=replaceOutputBuffer(frames*inputAudioFormat.channelCount*2)
        repeat(frames) {
            val left=scratchOut.float;val right=scratchOut.float
            output.putShort((left*32768f).toInt().coerceIn(-32768,32767).toShort())
            if(inputAudioFormat.channelCount==2)output.putShort((right*32768f).toInt().coerceIn(-32768,32767).toShort())
        }
        framesProcessed+=frames;processedPositionUs=endUs;output.flip()
    }
    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        if(dsp!=0L)NativeAudio.destroyDsp(dsp)
        dsp=0;consumed=null
        streamStartUs=streamMetadata.positionOffsetUs.takeIf { it!=C.TIME_UNSET } ?: 0
        framesProcessed=0;processedPositionUs=streamStartUs
        appliedGain=targetGain.coerceIn(.01f,4f)
    }
    override fun onReset() {
        if(dsp!=0L)NativeAudio.destroyDsp(dsp)
        // Renderer/sink resets also occur when a prepared deck is reconfigured.
        // Main's newer immutable command and normalization target must survive;
        // clearing them here can race with arming the replacement stream.
        dsp=0;consumed=null;dspFailed=false;transitionEnergy=0f
        appliedGain=targetGain.coerceIn(.01f,4f)
        framesProcessed=0;processedPositionUs=0
    }
}
