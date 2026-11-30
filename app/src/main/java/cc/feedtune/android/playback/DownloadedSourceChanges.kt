package cc.feedtune.android.playback

import cc.feedtune.android.core.Episode

/** Progress/favorite emissions must not stat every downloaded file on the main thread. */
internal class DownloadedSourceChanges {
    private var paths: Map<String, String?>? = null

    fun hasChanged(episodes: List<Episode>): Boolean {
        val current = episodes.associate { it.id to it.localPath }
        if (current == paths) return false
        paths = current
        return true
    }
}
