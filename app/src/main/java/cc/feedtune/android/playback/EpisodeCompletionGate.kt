package cc.feedtune.android.playback

/** Deduplicates ENDED / end-of-item callbacks. AUTO_TRANSITION opens the next pass,
 * including repeat-one where the media ID and playlist index remain unchanged.
 */
internal class EpisodeCompletionGate {
    private var reported = false
    var seekedToEnd = false
        private set
    fun manualSeek(position: Long, duration: Long) {
        reported = false
        seekedToEnd = duration > 0 && position >= duration
    }
    fun nextPass() { reported = false; seekedToEnd = false }
    fun naturalEnd(): Boolean {
        if (reported || seekedToEnd) return false
        reported = true
        return true
    }
}
