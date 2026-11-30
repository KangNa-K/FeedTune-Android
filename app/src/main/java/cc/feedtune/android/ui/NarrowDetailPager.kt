package cc.feedtune.android.ui

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription

/** A fresh drag at the list's top returns to the card; reaching the top alone does not. */
@Composable
internal fun NarrowDetailPager(
    tag: String,
    listState: LazyListState,
    showList: Boolean,
    card: @Composable () -> Unit,
    list: @Composable () -> Unit,
) {
    val pager = rememberPagerState { 2 }
    var returnAllowed by remember { mutableStateOf(true) }
    val defaultConnection = PagerDefaults.pageNestedScrollConnection(pager, Orientation.Vertical)
    val connection = remember(pager, defaultConnection) {
        object : NestedScrollConnection by defaultConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (pager.currentPage == 1 && !returnAllowed && available.y > 0f && source == NestedScrollSource.UserInput) {
                    return Offset(0f, available.y)
                }
                return defaultConnection.onPostScroll(consumed, available, source)
            }
        }
    }
    LaunchedEffect(showList) {
        if (showList) pager.scrollToPage(1)
    }
    VerticalPager(
        state = pager,
        modifier = Modifier.fillMaxSize().testTag("${tag}_pager").semantics {
            stateDescription = if (pager.settledPage == 0) "频道信息，第 1 页，共 2 页" else "单集列表，第 2 页，共 2 页"
        }.pointerInput(listState) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                returnAllowed = !listState.canScrollBackward
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                } while (event.changes.any { it.pressed })
            }
        },
        pageNestedScrollConnection = connection,
        overscrollEffect = null,
    ) { page ->
        Box(Modifier.fillMaxSize().testTag(if (page == 0) "${tag}_card_page" else "${tag}_list_page")
            .then(if (page != pager.settledPage && !pager.isScrollInProgress) Modifier.clearAndSetSemantics {} else Modifier)) {
            if (page == 0) card() else list()
        }
    }
}
