package cc.feedtune.android.core

/** Stable library identity for full audio that must be resolved with the current account. */
object XiaoyuzhouPaidAudio {
    private const val PREFIX = "xiaoyuzhou-paid://episode/"
    private val idPattern = Regex("[0-9a-f]{24}")

    fun locator(id: String): String {
        require(id.matches(idPattern)) { "Invalid Xiaoyuzhou episode ID" }
        return PREFIX + id
    }

    fun episodeId(url: String): String? = url.takeIf { it.startsWith(PREFIX) }
        ?.removePrefix(PREFIX)?.takeIf { it.matches(idPattern) }
}

val Episode.isPaid: Boolean get() = XiaoyuzhouPaidAudio.episodeId(audioUrl) != null
