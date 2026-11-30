package cc.feedtune.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.material3.MaterialTheme
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Twelve smooth lobes, not a polygon with rounded corners or a stock circular mask. */
private object Cookie12Shape : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val path = Path()
        val radius = size.minDimension / 2f
        for (step in 0..360) {
            val angle = step * PI / 180.0 - PI / 2.0
            val r = radius * (.95 + .05 * cos(12.0 * angle))
            val x = size.width / 2f + (r * cos(angle)).toFloat()
            val y = size.height / 2f + (r * sin(angle)).toFloat()
            if (step == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        return Outline.Generic(path)
    }
}

@Composable
internal fun PlayerCookieCover(
    url: String?, title: String, playing: Boolean, active: Boolean,
    modifier: Modifier = Modifier, onOpen: () -> Unit,
) {
    var visible by remember { mutableStateOf(false) }
    val motion = rememberPlayerMotion(active && visible, playing)
    val phase = rememberPlayerPhase(motion)
    val rotationAllowed = LocalMotionPolicy.current.enabled
    val surface = MaterialTheme.colorScheme.surfaceContainerHigh
    Box(modifier.testTag("side_player_cover").clickable(role = Role.Button, onClickLabel = "打开完整播放器", onClick = onOpen).onGloballyPositioned { coordinates ->
        val bounds = coordinates.boundsInWindow()
        visible = coordinates.isAttached && bounds.width > 0f && bounds.height > 0f
    }) {
        Box(Modifier.fillMaxSize().graphicsLayer {
            // Only playback uses the rotating cookie; pause restores an upright square cover.
            rotationZ = if (playing && rotationAllowed) (phase.value * (360f / 24f)) % 360f else 0f
            shape = if (playing) Cookie12Shape else LibraryShapes.Card
            clip = true
        }.background(surface)) {
            Artwork(url, title, Modifier.fillMaxSize(), corner = 0.dp, describe = true)
        }
    }
}
