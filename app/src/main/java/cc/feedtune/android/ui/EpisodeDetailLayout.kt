package cc.feedtune.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp

/** Both channel and collection details use the same card, pane and dock breakpoints. */
@Composable
internal fun EpisodeDetailLayout(
    tag: String,
    undockedContentWidth: Dp?,
    sidePlayerVisible: Boolean,
    listState: LazyListState,
    scopeId: String,
    showList: Boolean = false,
    card: @Composable (Modifier, Boolean, Boolean, Dp?) -> Unit,
    list: @Composable (Modifier, (@Composable () -> Unit)?, Boolean) -> Unit,
) {
    val scale = LocalDensity.current.fontScale
    val playerInset = LocalFloatingPlayerInset.current
    BoxWithConstraints(Modifier.fillMaxSize().testTag(tag).padding(LibraryShapes.ContentInset)) {
        val referenceWidth = undockedContentWidth?.minus(LibraryShapes.ContentInset * 2) ?: maxWidth
        val split = !sidePlayerVisible && feedDetailCanSplit(referenceWidth, maxWidth, scale)
        if (split) Row(
            Modifier.fillMaxSize().padding(bottom = playerInset).testTag("${tag}_split"),
            horizontalArrangement = Arrangement.spacedBy(LibraryShapes.CardGap),
        ) {
            card(Modifier.width(feedDetailCardWidth(referenceWidth)).fillMaxHeight(), true, false, null)
            list(Modifier.weight(1f).fillMaxHeight(), null, false)
        } else if (sidePlayerVisible) {
            list(Modifier.fillMaxSize(), {
                card(Modifier.fillMaxWidth().padding(bottom = LibraryShapes.CardGap), false, true, null)
            }, true)
        } else key(scopeId) {
            NarrowDetailPager(tag, listState, showList,
                card = { card(Modifier.fillMaxSize().padding(bottom = playerInset), true, false, maxHeight - playerInset) },
                list = { list(Modifier.fillMaxSize(), null, true) },
            )
        }
    }
}
