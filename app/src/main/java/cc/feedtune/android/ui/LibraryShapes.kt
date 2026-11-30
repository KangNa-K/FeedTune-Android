package cc.feedtune.android.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp

/** Nested corners stay concentric: outer radius = inner radius + the shared inset. */
internal object LibraryShapes {
    val CardRadius = 24.dp
    val RowRadius = 16.dp
    val RowInset = 8.dp
    val PageInset = 8.dp
    val CardGap = 12.dp
    val ContentInset = CardGap
    val Shell = RoundedCornerShape(CardRadius + ContentInset)
    val Card = RoundedCornerShape(CardRadius)
    val CardArtworkRadius = CardRadius - ContentInset
    val Row = RoundedCornerShape(RowRadius)
    val InsetArtworkRadius = RowRadius - RowInset
}
