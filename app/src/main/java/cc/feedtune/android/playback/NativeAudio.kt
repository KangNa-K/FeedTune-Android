package cc.feedtune.android.playback

/** Loading failure is observable: fixed crossfade works, smart analysis is unavailable. */
@androidx.annotation.Keep
internal object NativeAudio {
    val available = runCatching { System.loadLibrary("feedtune_audio"); true }.getOrDefault(false)
    external fun createDsp(plan: DoubleArray, incoming: Boolean, rate: Int): Long
    external fun processDsp(handle: Long, input: java.nio.ByteBuffer?, output: java.nio.ByteBuffer,
        frames: Int, channels: Int, offsetFrames: Long)
    external fun destroyDsp(handle: Long)
    external fun create(rate: Int): Long
    external fun add(handle: Long, stereo: FloatArray, frames: Int)
    external fun finish(handle: Long, complete: Boolean, peakScale: Float): ByteArray?
    external fun destroy(handle: Long)
    external fun summary(analysis: ByteArray): DoubleArray?
    external fun plan(mode: Int, crossfadeMs: Long, durationA: Long, durationB: Long, position: Long,
        a: ByteArray?, b: ByteArray?, vocalsA: LongArray, vocalsB: LongArray, sameFile: Boolean): DoubleArray?
}

internal data class AudioAnalysis(val bytes: ByteArray, val durationMs: Long, val complete: Boolean,
    val lufs: Float, val peak: Float) {
    companion object {
        fun read(bytes: ByteArray): AudioAnalysis? {
            if (!NativeAudio.available) return null
            val v = NativeAudio.summary(bytes) ?: return null
            return AudioAnalysis(bytes, v[0].toLong(), v[1] == 1.0, v[2].toFloat(), v[3].toFloat())
        }
    }
}

internal data class AutomationCurve(val points: DoubleArray) {
    fun at(seconds: Double, default: Float = 1f): Float {
        if(points.isEmpty())return default
        if(seconds<points[0])return points[1].toFloat()
        var index=0
        while(index+2<points.size && seconds>=points[index+2]) index+=2
        if(index+2>=points.size)return points[index+1].toFloat()
        val span=points[index+2]-points[index]
        val t=if(span>0)(seconds-points[index])/span else 1.0
        return (points[index+1]+(points[index+3]-points[index+1])*t).toFloat()
    }
}
internal data class TransitionPlan(val outMs: Long, val inMs: Long, val durationMs: Long,
    val switchMs: Long, val status: String, val curve: DoubleArray? = null,
    val style: Int = 1, val inDelayMs: Long = 0, val onBeat: Boolean = false,
    val automation: List<AutomationCurve> = emptyList()) {
    val usesDsp: Boolean get() = curve!=null && NativeAudio.available
    fun incomingPositionAt(outgoingPositionMs: Long): Long =
        (inMs+outgoingPositionMs-outMs-inDelayMs).coerceAtLeast(0)
    fun gains(elapsed: Long): Pair<Float, Float> {
        if(automation.size>=2) return automation[0].at(elapsed/1000.0) to automation[1].at(elapsed/1000.0)
        return AudioPolicy.equalPower((elapsed.toDouble()/durationMs).toFloat())
    }
    companion object {
        fun fromNative(values: DoubleArray,status: String): TransitionPlan {
            var index=12
            val controls=List(6) {
                val n=values[index++].toInt()
                AutomationCurve(values.copyOfRange(index,index+2*n)).also { index+=2*n }
            }
            return TransitionPlan(values[2].toLong(),values[3].toLong(),values[4].toLong(),values[5].toLong(),
                status,values,values[0].toInt(),values[8].toLong(),values[6]==1.0,controls)
        }
        fun fixed(durationA: Long, durationB: Long, position: Long, requestedMs: Long, status: String): TransitionPlan? {
            val length = minOf(requestedMs.coerceIn(1000, 12000), durationA / 3, durationB / 3, durationA-position-400)
            return if (length < 1000) null else TransitionPlan(durationA-length,0,length,length/2,status)
        }
    }
}
