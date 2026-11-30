package cc.feedtune.android.ui

/** Source totals describe the channel; searches and filters only inspect loaded episodes. */
internal fun feedEpisodeCount(
    sourceEpisodeCount: Int?,
    loadedCount: Int,
    hasNextPage: Boolean,
    matchingCount: Int? = null,
): String {
    val loaded = loadedCount.coerceAtLeast(0)
    if (matchingCount != null) return "匹配 ${matchingCount.coerceAtLeast(0)} 集"
    val total = sourceEpisodeCount?.takeIf { it >= 0 }?.coerceAtLeast(loaded)
    return when {
        total != null -> "$total 集"
        hasNextPage -> "集数待更新"
        else -> "$loaded 集"
    }
}
