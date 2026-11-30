package cc.feedtune.android.playback

/** Insert explicit upcoming choices without replacing the user's visible source order. */
object QueuePolicy {
    /** A pending-list click selects an existing item; it does not merge a new source. */
    fun existingSelectionIndex(selected: String, source: List<String>, queue: List<String>, currentIndex: Int): Int? {
        val index = queue.indexOf(selected).takeIf { it >= 0 } ?: return null
        val sameSource = source == queue ||
            (currentIndex in queue.indices && source == queue.drop(currentIndex + 1))
        return index.takeIf { sameSource }
    }

    fun build(selected: String, source: List<String>, manual: List<String>): List<String> {
        val pending = manual.distinct().filter { it != selected }
        val ordered = source.distinct().filter { it !in pending }.toMutableList()
        if (selected !in ordered) ordered.add(0, selected)
        ordered.addAll(ordered.indexOf(selected) + 1, pending)
        return ordered
    }
}
