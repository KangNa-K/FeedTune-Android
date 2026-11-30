package cc.feedtune.android.ui

import cc.feedtune.android.core.PlaybackMode

internal enum class PlaylistContentKind { EMPTY, EPISODES, FEEDS, MIXED }

internal fun playlistContentKind(feedIds: List<String>, episodeIds: List<String>): PlaylistContentKind = when {
    feedIds.isNotEmpty() && episodeIds.isNotEmpty() -> PlaylistContentKind.MIXED
    feedIds.isNotEmpty() -> PlaylistContentKind.FEEDS
    episodeIds.isNotEmpty() -> PlaylistContentKind.EPISODES
    else -> PlaylistContentKind.EMPTY
}

internal fun playlistKindLabel(kind: PlaylistContentKind, mode: PlaybackMode): String = when (kind) {
    PlaylistContentKind.EMPTY -> "空列表 · 待选择类型"
    PlaylistContentKind.EPISODES -> if (mode == PlaybackMode.MUSIC) "歌曲列表" else "单集列表"
    PlaylistContentKind.FEEDS -> "${mode.itemLabel}集合"
    PlaylistContentKind.MIXED -> "旧列表 · 需要整理成员类型"
}

/** A selection or reorder is based on one saved version and must preserve all unresolved IDs. */
internal data class PlaylistOrderDraft(val baseIds: List<String>, val ids: List<String> = baseIds) {
    fun move(id: String, targetId: String): PlaylistOrderDraft {
        val from = ids.indexOf(id)
        val to = ids.indexOf(targetId)
        if (from < 0 || to < 0 || from == to) return this
        return copy(ids = ids.toMutableList().apply { add(to, removeAt(from)) })
    }

    fun commitAgainst(latestIds: List<String>, otherMemberIds: List<String> = emptyList()): List<String>? =
        ids.takeIf { latestIds == baseIds && otherMemberIds.isEmpty() }
}
